package pl.mati.caros.adas.core

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.sqrt

/** Rozpoznane niebieskie znaki. */
enum class BlueSign(val label: String) {
    KEEP_RIGHT("Wysepka – omiń z prawej"),   // C-9
    KEEP_LEFT("Wysepka – omiń z lewej"),     // C-10
    ROUNDABOUT("Rondo"),                     // C-12
    CROSSING("Przejście dla pieszych"),      // D-6
}

data class BlueHit(val sign: BlueSign, val left: Int, val top: Int, val right: Int, val bottom: Int, val score: Float) {
    val size get() = maxOf(right - left, bottom - top)
}

/**
 * Niebieskie znaki nakazu (koło) i informacyjne (kwadrat): maska niebieskiego → spójne obszary prawie kwadratowe →
 * kształt (rogi niebieskie = kwadrat, puste = koło) → biały symbol w środku porównany z wzorcami 12×12
 * (korelacja). Wzorce innych znaków (prosto, skręt, jednokierunkowa) są po to, żeby ich nie pomylić.
 * Potwierdzenie: ten sam znak w ≥ 3 z ostatnich 6 klatek.
 */
class BlueSigns {

    private var mask = ByteArray(0)
    private var stack = IntArray(0)
    private val recent = ArrayDeque<BlueHit?>()

    fun reset() = recent.clear()

    /** potwierdzony znak w tej klatce albo null */
    fun process(nv21: ByteArray, w: Int, h: Int, maxY: Float = 0.7f): BlueHit? {
        val raw = find(nv21, w, h, maxY).maxByOrNull { it.size * it.score }
        recent.addLast(raw)
        while (recent.size > 6) recent.removeFirst()
        if (raw == null) return null
        val same = recent.count { it != null && it.sign == raw.sign }
        return if (same >= CONFIRM) raw else null
    }

    /** wszystkie kandydaty w klatce (bez potwierdzania) */
    fun find(nv21: ByteArray, w: Int, h: Int, maxY: Float = 0.7f): List<BlueHit> {
        val sh = (h * maxY).toInt()
        if (mask.size != w * sh) { mask = ByteArray(w * sh); stack = IntArray(w * sh) }
        val frame = w * h
        for (y in 0 until sh) {
            val uvRow = frame + (y shr 1) * w
            for (x in 0 until w) {
                val uvi = uvRow + (x and 1.inv())
                val v = (nv21[uvi].toInt() and 0xFF) - 128
                val u = (nv21[uvi + 1].toInt() and 0xFF) - 128
                val yy = nv21[y * w + x].toInt() and 0xFF
                // niebieski znak (≈ RGB 0,87,166): mocne U, ujemne V, ciemniejszy od nieba
                mask[y * w + x] = if (u > 24 && v < 0 && yy < 150) 1 else 0
            }
        }
        val out = ArrayList<BlueHit>()
        for (start in 0 until w * sh) {
            if (mask[start].toInt() != 1) continue
            var sp = 0
            stack[sp++] = start
            mask[start] = 2
            var minX = w; var minY = sh; var maxX = 0; var maxY2 = 0; var cnt = 0
            while (sp > 0) {
                val p = stack[--sp]
                val px = p % w; val py = p / w
                cnt++
                if (px < minX) minX = px; if (px > maxX) maxX = px
                if (py < minY) minY = py; if (py > maxY2) maxY2 = py
                if (px > 0 && mask[p - 1].toInt() == 1) { mask[p - 1] = 2; stack[sp++] = p - 1 }
                if (px < w - 1 && mask[p + 1].toInt() == 1) { mask[p + 1] = 2; stack[sp++] = p + 1 }
                if (py > 0 && mask[p - w].toInt() == 1) { mask[p - w] = 2; stack[sp++] = p - w }
                if (py < sh - 1 && mask[p + w].toInt() == 1) { mask[p + w] = 2; stack[sp++] = p + w }
            }
            val bw = maxX - minX + 1; val bh = maxY2 - minY + 1
            if (bw < MIN_PX || bh < MIN_PX || bw > w / 4 || bh > h / 3) continue
            val ar = bw.toFloat() / bh
            if (ar < 0.7f || ar > 1.4f) continue
            val fill = cnt.toFloat() / (bw * bh)
            if (fill < 0.3f || fill > 0.95f) continue
            classify(nv21, w, h, minX, minY, maxX, maxY2)?.let { out += it }
        }
        return out
    }

    private val grid = FloatArray(G * G)

    private fun classify(nv21: ByteArray, w: Int, h: Int, x0: Int, y0: Int, x1: Int, y1: Int): BlueHit? {
        // kształt: niebieskie rogi → kwadrat (D-6), puste → koło (C-…)
        val bw = x1 - x0 + 1; val bh = y1 - y0 + 1
        val cs = maxOf(1, bw / 7)
        var cornerBlue = 0; var cornerN = 0
        for ((cx, cy) in listOf(x0 to y0, x1 - cs + 1 to y0, x0 to y1 - cs + 1, x1 - cs + 1 to y1 - cs + 1)) {
            for (yy in cy until cy + cs) for (xx in cx until cx + cs) { cornerN++; if (mask[yy * w + xx].toInt() != 0) cornerBlue++ }
        }
        val square = cornerBlue > cornerN * 0.6f
        val round = cornerBlue < cornerN * 0.3f
        if (!square && !round) return null
        // biały symbol: jaśniej niż niebieskie tło i bez koloru
        var blueY = 0L; var nb = 0
        for (yy in y0..y1) for (xx in x0..x1) if (mask[yy * w + xx].toInt() != 0) { blueY += nv21[yy * w + xx].toInt() and 0xFF; nb++ }
        if (nb == 0) return null
        val bgY = (blueY / nb).toInt()
        val frame = w * h
        java.util.Arrays.fill(grid, 0f)
        val cnt = FloatArray(G * G)
        for (yy in y0..y1) for (xx in x0..x1) {
            val gx = ((xx - x0) * G / bw).coerceIn(0, G - 1)
            val gy = ((yy - y0) * G / bh).coerceIn(0, G - 1)
            val yv = nv21[yy * w + xx].toInt() and 0xFF
            val uvi = frame + (yy shr 1) * w + (xx and 1.inv())
            val v = (nv21[uvi].toInt() and 0xFF) - 128
            val u = (nv21[uvi + 1].toInt() and 0xFF) - 128
            if (round) {
                // tylko wnętrze koła – biała obwódka znaku leży w rogach ramki
                val du = (xx - x0 + 0.5f) / bw * 2f - 1f; val dv = (yy - y0 + 0.5f) / bh * 2f - 1f
                if (du * du + dv * dv > DISC2) continue
            }
            val white = yv > bgY + 45 && abs(u) < 28 && abs(v) < 28
            if (white) grid[gy * G + gx] += 1f
            cnt[gy * G + gx] += 1f
        }
        var whiteSum = 0f; var cells = 0
        for (i in grid.indices) { if (cnt[i] > 0f) { grid[i] /= cnt[i]; whiteSum += grid[i]; cells++ } }
        val wf = if (cells == 0) 0f else whiteSum / cells
        val use = if (round) DISC_CELLS else ALL_CELLS
        if (wf < 0.06f || wf > 0.6f) return null
        var best: Tpl? = null; var bestS = -1f; var second = -1f
        for (t in TEMPLATES) {
            if (t.square != square) continue
            val s = ncc(grid, t.g, use)
            if (s > bestS) { second = bestS; bestS = s; best = t } else if (s > second) second = s
        }
        val b = best ?: return null
        val sign = b.sign ?: return null              // znak, którego nie zgłaszamy (prosto, skręt…)
        if (bestS < MIN_NCC || bestS - second < 0.06f) return null
        return BlueHit(sign, x0, y0, x1 + 1, y1 + 1, bestS)
    }

    /** korelacja znormalizowana po komórkach [use] */
    private fun ncc(a: FloatArray, b: FloatArray, use: IntArray): Float {
        var ma = 0f; var mb = 0f
        for (i in use) { ma += a[i]; mb += b[i] }
        ma /= use.size; mb /= use.size
        var num = 0f; var da = 0f; var db = 0f
        for (i in use) { val x = a[i] - ma; val y = b[i] - mb; num += x * y; da += x * x; db += y * y }
        return if (da <= 1e-6f || db <= 1e-6f) 0f else num / sqrt(da * db)
    }

    private class Tpl(val sign: BlueSign?, val square: Boolean, val g: FloatArray)

    companion object {
        const val G = 12
        const val MIN_PX = 12
        const val MIN_NCC = 0.55f
        const val CONFIRM = 3
        /** wnętrze koła (u²+v² w jednostkach ramki) */
        const val DISC2 = 0.72f
        private val ALL_CELLS = IntArray(G * G) { it }
        private val DISC_CELLS = (0 until G * G).filter { i ->
            val u = -1f + 2f * (i % G + 0.5f) / G; val v = -1f + 2f * (i / G + 0.5f) / G
            u * u + v * v <= DISC2
        }.toIntArray()

        /** wzorzec z funkcji: (u, v) w [−1, 1], v w dół → biały? (8×8 próbek na komórkę) */
        private fun tpl(sign: BlueSign?, square: Boolean, f: (Float, Float) -> Boolean): Tpl {
            val g = FloatArray(G * G)
            val s = 8
            for (gy in 0 until G) for (gx in 0 until G) {
                var n = 0
                for (sy in 0 until s) for (sx in 0 until s) {
                    val u = -1f + 2f * (gx + (sx + 0.5f) / s) / G
                    val v = -1f + 2f * (gy + (sy + 0.5f) / s) / G
                    if (f(u, v)) n++
                }
                g[gy * G + gx] = n / (s * s).toFloat()
            }
            return Tpl(sign, square, g)
        }

        /** odcinek grubości th od (ax,ay) do (bx,by) */
        private fun seg(u: Float, v: Float, ax: Float, ay: Float, bx: Float, by: Float, th: Float): Boolean {
            val dx = bx - ax; val dy = by - ay
            val t = (((u - ax) * dx + (v - ay) * dy) / (dx * dx + dy * dy)).coerceIn(0f, 1f)
            return hypot(u - (ax + t * dx), v - (ay + t * dy)) < th / 2f
        }

        /** trójkąt (grot) */
        private fun tri(u: Float, v: Float, ax: Float, ay: Float, bx: Float, by: Float, cx: Float, cy: Float): Boolean {
            fun s(px: Float, py: Float, qx: Float, qy: Float, rx: Float, ry: Float) = (px - rx) * (qy - ry) - (qx - rx) * (py - ry)
            val d1 = s(u, v, ax, ay, bx, by); val d2 = s(u, v, bx, by, cx, cy); val d3 = s(u, v, cx, cy, ax, ay)
            val neg = d1 < 0 || d2 < 0 || d3 < 0; val pos = d1 > 0 || d2 > 0 || d3 > 0
            return !(neg && pos)
        }

        /** strzałka od (ax,ay) w kierunku (bx,by), grot na końcu */
        private fun arrow(u: Float, v: Float, ax: Float, ay: Float, bx: Float, by: Float, th: Float = 0.2f, head: Float = 0.42f): Boolean {
            val dx = bx - ax; val dy = by - ay; val l = hypot(dx, dy); val nx = dx / l; val ny = dy / l
            val hx = bx - nx * head; val hy = by - ny * head
            if (seg(u, v, ax, ay, hx, hy, th)) return true
            val px = -ny * head * 0.6f; val py = nx * head * 0.6f
            return tri(u, v, bx, by, hx + px, hy + py, hx - px, hy - py)
        }

        private fun inDisc(u: Float, v: Float) = u * u + v * v < DISC2

        private val TEMPLATES: List<Tpl> = listOf(
            // C-9: strzałka w dół w prawo
            tpl(BlueSign.KEEP_RIGHT, false) { u, v -> inDisc(u, v) && arrow(u, v, -0.45f, -0.45f, 0.5f, 0.5f) },
            // C-10: w dół w lewo
            tpl(BlueSign.KEEP_LEFT, false) { u, v -> inDisc(u, v) && arrow(u, v, 0.45f, -0.45f, -0.5f, 0.5f) },
            // C-12: trzy strzałki po okręgu
            tpl(BlueSign.ROUNDABOUT, false) { u, v ->
                val r = hypot(u, v); val a = Math.toDegrees(atan2(v.toDouble(), u.toDouble())).toFloat()
                val ring = r in 0.3f..0.55f && ((a + 360f) % 120f) < 85f
                ring
            },
            // C-5 prosto, C-2/C-4 skręt, C-7/C-8 (prosto lub w bok) – tylko żeby ich nie mylić
            tpl(null, false) { u, v -> inDisc(u, v) && arrow(u, v, 0f, 0.6f, 0f, -0.6f) },
            tpl(null, false) { u, v -> inDisc(u, v) && (seg(u, v, -0.2f, 0.6f, -0.2f, -0.1f, 0.2f) || arrow(u, v, -0.3f, -0.1f, 0.6f, -0.1f)) },
            tpl(null, false) { u, v -> inDisc(u, v) && (seg(u, v, 0.2f, 0.6f, 0.2f, -0.1f, 0.2f) || arrow(u, v, 0.3f, -0.1f, -0.6f, -0.1f)) },
            tpl(null, false) { u, v -> inDisc(u, v) && (arrow(u, v, 0f, 0.6f, 0f, -0.6f, 0.18f, 0.35f) || arrow(u, v, 0f, 0.15f, 0.6f, -0.2f, 0.18f, 0.35f)) },
            // D-6: biały trójkąt (z pieszym w środku – ciemniejszy środek)
            tpl(BlueSign.CROSSING, true) { u, v ->
                tri(u, v, 0f, -0.75f, -0.75f, 0.65f, 0.75f, 0.65f) && !(hypot(u, v - 0.1f) < 0.2f)
            },
            // D-3 jednokierunkowa (pionowa strzałka), D-… parking (litera P) – nie zgłaszamy
            tpl(null, true) { u, v -> arrow(u, v, 0f, 0.7f, 0f, -0.7f, 0.25f, 0.45f) },
            tpl(null, true) { u, v -> seg(u, v, -0.25f, -0.6f, -0.25f, 0.6f, 0.22f) || (hypot(u + 0.05f, v + 0.25f) in 0.18f..0.38f && u > -0.25f) },
        )
    }
}
