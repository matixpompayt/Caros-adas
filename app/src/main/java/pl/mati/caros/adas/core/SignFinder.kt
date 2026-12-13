package pl.mati.caros.adas.core

/**
 * Szuka znaków zakazu z czerwoną obwódką (ograniczenie prędkości): czerwony pierścień, w środku jasno.
 * Pracuje na połowie rozdzielczości. Zwraca ramki (piksele pełnej klatki) – odczyt liczby robi OCR.
 */
object SignFinder {

    data class Candidate(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val size get() = maxOf(right - left, bottom - top)
    }

    private var mask = ByteArray(0)
    private var stack = IntArray(0)

    fun find(nv21: ByteArray, w: Int, h: Int, maxY: Float = 0.75f): List<Candidate> {
        val sw = w / 2
        val sh = (h * maxY).toInt() / 2
        if (mask.size != sw * sh) { mask = ByteArray(sw * sh); stack = IntArray(sw * sh) }
        val frame = w * h
        // maska czerwieni
        for (y in 0 until sh) {
            val fy = y * 2
            val uvRow = frame + (fy shr 1) * w
            for (x in 0 until sw) {
                val fx = x * 2
                val yy = (nv21[fy * w + fx].toInt() and 0xFF) - 16
                val uvi = uvRow + fx
                val v = (nv21[uvi].toInt() and 0xFF) - 128
                val u = (nv21[uvi + 1].toInt() and 0xFF) - 128
                val y1 = 1192 * yy.coerceAtLeast(0)
                val r = ((y1 + 1634 * v) shr 10).coerceIn(0, 255)
                val g = ((y1 - 833 * v - 400 * u) shr 10).coerceIn(0, 255)
                val b = ((y1 + 2066 * u) shr 10).coerceIn(0, 255)
                mask[y * sw + x] = if (r > 80 && r - g > 45 && r - b > 30 && r * 10 > g * 16) 1 else 0
            }
        }
        val out = ArrayList<Candidate>()
        // spójne obszary (8-sąsiedztwo)
        for (start in 0 until sw * sh) {
            if (mask[start].toInt() != 1) continue
            var sp = 0
            stack[sp++] = start
            mask[start] = 2
            var minX = sw; var minY = sh; var maxX = 0; var maxY2 = 0; var cnt = 0
            while (sp > 0) {
                val p = stack[--sp]
                val px = p % sw; val py = p / sw
                cnt++
                if (px < minX) minX = px; if (px > maxX) maxX = px
                if (py < minY) minY = py; if (py > maxY2) maxY2 = py
                for (dy in -1..1) {
                    val ny = py + dy
                    if (ny < 0 || ny >= sh) continue
                    for (dx in -1..1) {
                        val nx = px + dx
                        if (nx < 0 || nx >= sw) continue
                        val q = ny * sw + nx
                        if (mask[q].toInt() == 1) { mask[q] = 2; stack[sp++] = q }
                    }
                }
            }
            val bw = maxX - minX + 1
            val bh = maxY2 - minY + 1
            if (bw < 7 || bh < 7 || bw > 90 || bh > 90) continue
            val aspect = bw.toFloat() / bh
            if (aspect < 0.7f || aspect > 1.4f) continue
            val fill = cnt.toFloat() / (bw * bh)
            if (fill < 0.12f || fill > 0.6f) continue        // pierścień, nie pełne koło / plama
            if (!hollow(nv21, w, minX, minY, bw, bh, sw)) continue
            out += Candidate(minX * 2, minY * 2, (maxX + 1) * 2, (maxY2 + 1) * 2)
        }
        return out.sortedByDescending { it.size }.take(3)
    }

    /** środek: prawie bez czerwieni i jaśniejszy niż obwódka */
    private fun hollow(nv21: ByteArray, w: Int, x0: Int, y0: Int, bw: Int, bh: Int, sw: Int): Boolean {
        val cx0 = x0 + bw * 3 / 10; val cx1 = x0 + bw * 7 / 10
        val cy0 = y0 + bh * 3 / 10; val cy1 = y0 + bh * 7 / 10
        var red = 0; var n = 0; var lumIn = 0L
        for (y in cy0..cy1) for (x in cx0..cx1) {
            n++
            if (mask[y * sw + x].toInt() != 0) red++
            lumIn += nv21[(y * 2) * w + x * 2].toInt() and 0xFF
        }
        if (n == 0 || red > n * 0.15f) return false
        // jasność pierścienia (piksele maski w ramce)
        var lumRing = 0L; var m = 0
        for (y in y0 until y0 + bh) for (x in x0 until x0 + bw) {
            if (mask[y * sw + x].toInt() == 0) continue
            lumRing += nv21[(y * 2) * w + x * 2].toInt() and 0xFF; m++
        }
        if (m == 0) return false
        return lumIn / n > lumRing / m + 15
    }
}

/**
 * Ograniczenie prędkości z kolejnych odczytów znaku: ta sama wartość 2 razy w ciągu 4 s = obowiązuje.
 * Trzyma do następnego znaku (albo 30 min).
 */
class SpeedLimitTracker {
    private val reads = ArrayDeque<Pair<Long, Int>>()
    var limit: Int? = null
        private set
    var setAt = 0L
        private set

    /** zwraca true, gdy właśnie zmieniło się ograniczenie */
    @Synchronized
    fun add(tMs: Long, value: Int): Boolean {
        if (value !in VALID) return false
        reads.addLast(tMs to value)
        while (reads.isNotEmpty() && tMs - reads.first().first > 4000) reads.removeFirst()
        if (reads.count { it.second == value } >= 2 && limit != value) {
            limit = value; setAt = tMs
            return true
        }
        if (limit == value) setAt = tMs
        return false
    }

    @Synchronized
    fun current(tMs: Long): Int? {
        if (limit != null && tMs - setAt > 30 * 60_000L) limit = null
        return limit
    }

    @Synchronized
    fun reset() { reads.clear(); limit = null }

    companion object {
        val VALID = setOf(5, 10, 20, 30, 40, 50, 60, 70, 80, 90, 100, 110, 120, 130, 140)

        /** liczba z tekstu OCR („50”, „5O”, „km 70”…) */
        fun parse(text: String): Int? {
            val t = text.uppercase().replace('O', '0').replace('D', '0').replace('I', '1').replace('L', '1')
                .replace('S', '5').replace('B', '8').replace('Z', '2')
            val n = Regex("""\d{2,3}""").findAll(t).map { it.value.toInt() }.firstOrNull { it in VALID }
            return n
        }
    }
}
