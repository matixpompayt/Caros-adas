package pl.mati.caros.adas.core

/**
 * Trójkątne znaki ostrzegawcze (A-…): żółte wnętrze, czerwona obwódka, wierzchołek w górę.
 *
 * Na razie tylko znajdowanie i śledzenie: w obrazie 640×360 piktogram ma 20–30 px i „Uwaga piesi”
 * (A-16) myli się z „!”, sarną czy dziećmi. Dlatego dla każdego mijanego znaku zapisujemy jego
 * największe ujęcie wycięte z pełnej klatki kamerki (1280×720) – z takich zdjęć da się zbudować
 * rozpoznawanie piktogramów. Zdarzenia:
 *  - [Event.Best] – w bieżącym śladzie pojawiło się większe ujęcie (warto teraz wyciąć je z pełnej klatki),
 *  - [Event.Done] – znak minięty (ślad z ≥ [CONFIRM] trafień) – zapisz najlepsze wycięcie.
 */
class WarnSigns {

    data class Hit(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width get() = right - left
        val cx get() = (left + right) / 2
        val cy get() = (top + bottom) / 2
    }

    sealed class Event(val hit: Hit) {
        class Best(hit: Hit) : Event(hit)
        class Done(hit: Hit, val hits: Int) : Event(hit)
    }

    private var mask = ByteArray(0)
    private var stack = IntArray(0)
    private val track = ArrayList<Hit>()
    private var best: Hit? = null
    private var lastT = 0L

    val tracking get() = track.isNotEmpty()

    fun reset() { track.clear(); best = null }

    fun process(nv21: ByteArray, w: Int, h: Int, tMs: Long): Event? {
        val raw = find(nv21, w, h).maxByOrNull { it.width }
        if (raw == null) {
            if (track.isNotEmpty() && tMs - lastT > GONE_MS) return finish()
            return null
        }
        val last = track.lastOrNull()
        var done: Event? = null
        if (last != null && !near(last, raw)) done = finish()
        track += raw
        lastT = tMs
        val b = best
        if (b == null || raw.width > b.width) { best = raw; if (done == null) return Event.Best(raw) }
        return done
    }

    private fun finish(): Event? {
        val b = best
        val n = track.size
        track.clear(); best = null
        if (b == null || n < CONFIRM || b.width < MIN_SAVE_PX) return null
        return Event.Done(b, n)
    }

    private fun near(a: Hit, b: Hit): Boolean {
        val d = kotlin.math.hypot((a.cx - b.cx).toDouble(), (a.cy - b.cy).toDouble())
        val sz = maxOf(a.width, b.width)
        return d < sz * 1.3 + 14 && b.width < a.width * 2.2f && a.width < b.width * 2.2f
    }

    /** trójkąty w klatce; prostokąt = zewnętrzny obrys (czerwona obwódka) */
    fun find(nv21: ByteArray, w: Int, h: Int): List<Hit> {
        val frame = w * h
        if (mask.size != frame) { mask = ByteArray(frame); stack = IntArray(frame) }
        val maxY = (h * 0.65f).toInt()
        for (y in 0 until maxY) {
            val uvRow = frame + (y shr 1) * w
            for (x in 0 until w) {
                val uvi = uvRow + (x and 1.inv())
                val v = (nv21[uvi].toInt() and 0xFF) - 128
                val u = (nv21[uvi + 1].toInt() and 0xFF) - 128
                val yy = nv21[y * w + x].toInt() and 0xFF
                mask[y * w + x] = when {
                    u < -40 && v > 12 && yy > 110 -> 1        // żółte
                    v > 30 && v > u + 40 -> 2                 // czerwone
                    else -> 0
                }
            }
        }
        val out = ArrayList<Hit>()
        for (start in 0 until maxY * w) {
            if (mask[start].toInt() != 1) continue
            var sp = 0; stack[sp++] = start; mask[start] = 3
            var minX = w; var maxX = -1; var minY = h; var maxYb = -1; var cnt = 0
            var sumTopW = 0; var sumBotW = 0
            while (sp > 0) {
                val p = stack[--sp]; cnt++
                val x = p % w; val y = p / w
                if (x < minX) minX = x; if (x > maxX) maxX = x; if (y < minY) minY = y; if (y > maxYb) maxYb = y
                if (x > 0 && mask[p - 1].toInt() == 1) { mask[p - 1] = 3; stack[sp++] = p - 1 }
                if (x < w - 1 && mask[p + 1].toInt() == 1) { mask[p + 1] = 3; stack[sp++] = p + 1 }
                if (y > 0 && y < maxY && mask[p - w].toInt() == 1) { mask[p - w] = 3; stack[sp++] = p - w }
                if (y < maxY - 1 && mask[p + w].toInt() == 1) { mask[p + w] = 3; stack[sp++] = p + w }
            }
            val bw = maxX - minX + 1; val bh = maxYb - minY + 1
            if (bw < 10 || bh < 8 || bw > 200) continue
            val fill = cnt.toFloat() / (bw * bh)
            if (fill < 0.25f || fill > 0.8f) continue
            val ar = bw.toFloat() / bh
            if (ar < 0.8f || ar > 1.6f) continue
            // wierzchołek w górę: w górnej ćwiartce dużo mniej żółtego niż w dolnej
            val q = maxOf(1, bh / 4)
            for (y in minY until minY + q) for (x in minX..maxX) if (mask[y * w + x].toInt() == 3) sumTopW++
            for (y in maxYb - q + 1..maxYb) for (x in minX..maxX) if (mask[y * w + x].toInt() == 3) sumBotW++
            if (sumTopW >= sumBotW * 0.8f) continue
            // czerwona obwódka dookoła; jej zasięg = zewnętrzny obrys znaku
            val m = maxOf(3, bw / 4)
            var red = 0; var n = 0
            var rx0 = minX; var rx1 = maxX; var ry0 = minY; var ry1 = maxYb
            for (y in (minY - m).coerceAtLeast(0)..(maxYb + m).coerceAtMost(maxY - 1)) for (x in (minX - m).coerceAtLeast(0)..(maxX + m).coerceAtMost(w - 1)) {
                if (x in minX..maxX && y in minY..maxYb) continue
                n++
                if (mask[y * w + x].toInt() == 2) {
                    red++
                    if (x < rx0) rx0 = x; if (x > rx1) rx1 = x; if (y < ry0) ry0 = y; if (y > ry1) ry1 = y
                }
            }
            if (n == 0 || red < n * 0.08f) continue
            // obwódka także pod spodem (podstawa trójkąta) – szczyt żółtego domu pod czerwonym dachem jej nie ma
            var rb = 0; var nb = 0
            for (y in (maxYb + 1)..(maxYb + m).coerceAtMost(maxY - 1)) for (x in minX..maxX) { nb++; if (mask[y * w + x].toInt() == 2) rb++ }
            if (nb == 0 || rb < nb * 0.12f) continue
            out += Hit(rx0, ry0, rx1 + 1, ry1 + 1)
        }
        return out
    }

    companion object {
        const val CONFIRM = 2
        const val GONE_MS = 500L
        /** mniejszych nie zapisujemy – i tak nic na nich nie widać */
        const val MIN_SAVE_PX = 16
    }
}
