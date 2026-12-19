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
    // znaki zmieniające ograniczenie prędkości (tylko do logiki limitu, bez ostrzeżeń)
    EXPRESSWAY("Droga ekspresowa"),          // D-7
    EXPRESSWAY_END("Koniec drogi ekspresowej"), // D-8
    MOTORWAY("Autostrada"),                  // D-9
    MOTORWAY_END("Koniec autostrady"),       // D-10
    LIVING("Strefa zamieszkania"),           // D-40
    LIVING_END("Koniec strefy zamieszkania"), // D-41
    ;
    /** znak zmienia ograniczenie prędkości (D-7…D-10, D-40/D-41) */
    val forLimit get() = ordinal >= EXPRESSWAY.ordinal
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
            if (ar < 0.5f || ar > 1.4f) continue
            val fill = cnt.toFloat() / (bw * bh)
            if (fill < 0.15f || fill > 0.95f) continue   // pionowa D-40: biały kwadrat zajmuje większość
            val hit = if (ar >= 0.7f && fill >= 0.3f) classify(nv21, w, h, minX, minY, maxX, maxY2) else null
            (hit ?: if (ar <= 0.85f) portrait(nv21, w, h, minX, minY, maxX, maxY2) else null)?.let { out += it }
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
        // znak „koniec” (D-8, D-10): czerwony pas zasłania część symbolu – porównujemy bez komórek pasa
        val striped = square && redDiag(nv21, w, h, x0, y0, x1, y1) > 0.25f
        val use = if (round) DISC_CELLS else if (striped) NO_DIAG_CELLS else ALL_CELLS
        if (wf < 0.06f || wf > 0.6f) return null
        // najpierw zwykłe znaki (nakazy, przejście) – jak dotąd
        var best: Tpl? = null; var bestS = -1f; var second = -1f
        for (t in TEMPLATES) {
            if (t.square != square) continue
            val s = ncc(grid, t.g, use)
            if (s > bestS) { second = bestS; bestS = s; best = t } else if (s > second) second = s
        }
        val normalBest = bestS
        // D-9/D-7 też biorą udział jako „nie zgłaszaj” – żeby z daleka nie wyszło z nich przejście (D-6)
        if (square) for (t in LIMIT_TEMPLATES) {
            val s = ncc(grid, t.g, use)
            if (s > bestS) { second = bestS; bestS = s; best = NEG } else if (s > second) second = s
        }
        // znaki autostrady / ekspresowej osobno i ostrzej (zmieniają limit na 120/140; z daleka D-9 myli się z D-6)
        if (square && bw >= 22) {
            var lb: Tpl? = null; var lbS = -1f
            for (t in LIMIT_TEMPLATES) { val s = ncc(grid, t.g, use); if (s > lbS) { lbS = s; lb = t } }
            val l = lb?.sign
            if (l != null && lbS >= (if (striped) 0.62f else 0.7f) && lbS - normalBest >= 0.1f && !embedded(nv21, w, h, x0, y0, x1, y1)) {
                val s2 = if (!striped) l else if (l == BlueSign.MOTORWAY) BlueSign.MOTORWAY_END else BlueSign.EXPRESSWAY_END
                return BlueHit(s2, x0, y0, x1 + 1, y1 + 1, lbS)
            }
        }
        val b = best ?: return null
        val sign = b.sign ?: return null              // znak, którego nie zgłaszamy (prosto, skręt…)
        if (bestS < MIN_NCC || bestS - second < 0.06f) return null
        return BlueHit(sign, x0, y0, x1 + 1, y1 + 1, bestS)
    }

    /**
     * D-40 / D-41: niebieski prostokąt pionowy, w górnej części biały kwadrat z obrazkiem (dom, ludzie),
     * u dołu pas niebieski. D-41 – to samo z czerwonym pasem ukośnie. D-3 (jednokierunkowa) ma tylko
     * strzałkę – w górze mało bieli, strzałka schodzi na dół.
     */
    private fun portrait(nv21: ByteArray, w: Int, h: Int, x0: Int, y0: Int, x1: Int, y1: Int): BlueHit? {
        val bw = x1 - x0 + 1; val bh = y1 - y0 + 1
        if (bw < MIN_PX) return null
        var blueY = 0L; var nb = 0
        for (yy in y0..y1) for (xx in x0..x1) if (mask[yy * w + xx].toInt() != 0) { blueY += nv21[yy * w + xx].toInt() and 0xFF; nb++ }
        if (nb == 0) return null
        val bgY = (blueY / nb).toInt()
        val frame = w * h
        var upW = 0; var upN = 0; var loW = 0; var loN = 0; var edW = 0; var edN = 0
        var tW = 0; var tN = 0; var mW = 0; var mN = 0; var lW = 0; var lN = 0; var rW = 0; var rN = 0
        for (yy in y0..y1) for (xx in x0..x1) {
            val fy = (yy - y0 + 0.5f) / bh; val fx = (xx - x0 + 0.5f) / bw
            val yv = nv21[yy * w + xx].toInt() and 0xFF
            val uvi = frame + (yy shr 1) * w + (xx and 1.inv())
            val v = (nv21[uvi].toInt() and 0xFF) - 128
            val u = (nv21[uvi + 1].toInt() and 0xFF) - 128
            val white = yv > bgY + 45 && abs(u) < 28 && abs(v) < 28
            val wi = if (white) 1 else 0
            if (fy in 0.1f..0.6f && fx in 0.15f..0.85f) { upW += wi; upN++ }
            if (fy > 0.82f && fx in 0.15f..0.85f) { loW += wi; loN++ }
            if ((fx < 0.06f || fx > 0.94f) && fy in 0.2f..0.8f) { edW += wi; edN++ }
            // brzegi białego kwadratu: górny pas, dolny pas, lewy i prawy bok – w D-40 wszędzie biało,
            // w „P” (parking) prawy dół litery i dół są niebieskie
            if (fy in 0.08f..0.2f && fx in 0.15f..0.85f) { tW += wi; tN++ }
            if (fy in 0.48f..0.6f && fx in 0.15f..0.85f) { mW += wi; mN++ }
            if (fx in 0.12f..0.24f && fy in 0.12f..0.6f) { lW += wi; lN++ }
            if (fx in 0.76f..0.88f && fy in 0.12f..0.6f) { rW += wi; rN++ }
        }
        if (upN == 0 || loN == 0 || edN == 0) return null
        val up = upW.toFloat() / upN; val lo = loW.toFloat() / loN; val ed = edW.toFloat() / edN
        val fT = tW.toFloat() / tN.coerceAtLeast(1); val fM = mW.toFloat() / mN.coerceAtLeast(1)
        val fL = lW.toFloat() / lN.coerceAtLeast(1); val fR = rW.toFloat() / rN.coerceAtLeast(1)
        if (up < 0.5f || up > 0.95f || lo > 0.15f || ed > 0.3f) return null
        if (minOf(fT, fM, fL, fR) < 0.4f) return null
        val end = redDiag(nv21, w, h, x0, y0, x1, y1) > 0.25f
        return BlueHit(if (end) BlueSign.LIVING_END else BlueSign.LIVING, x0, y0, x1 + 1, y1 + 1, up)
    }

    /** udział czerwonych pikseli wzdłuż przekątnej lewy dół → prawy góra (pas „koniec”) */
    private fun redDiag(nv21: ByteArray, w: Int, h: Int, x0: Int, y0: Int, x1: Int, y1: Int): Float {
        val frame = w * h
        var hit = 0; var n = 0
        val steps = maxOf(10, x1 - x0)
        for (k in 1 until steps) {
            val t = k / steps.toFloat()
            if (t < 0.15f || t > 0.85f) continue
            val px = (x0 + (x1 - x0) * t).toInt()
            val py = (y1 - (y1 - y0) * t).toInt()
            n++
            var any = false
            val tol = maxOf(1, (y1 - y0) / 12)
            for (dy in -tol..tol) {
                val yy = (py + dy).coerceIn(0, h - 1)
                val uvi = frame + (yy shr 1) * w + (px and 1.inv())
                val v = (nv21[uvi].toInt() and 0xFF) - 128
                val u = (nv21[uvi + 1].toInt() and 0xFF) - 128
                if (v > 22 && v > u + 30) { any = true; break }
            }
            if (any) hit++
        }
        return if (n == 0) 0f else hit.toFloat() / n
    }

    /** wokół znaku tło tablicy kierunkowej (zieleń / błękit) – znak jest jej częścią */
    private fun embedded(nv21: ByteArray, w: Int, h: Int, x0: Int, y0: Int, x1: Int, y1: Int): Boolean {
        val m = maxOf(3, (x1 - x0) / 3)
        val frame = w * h
        var board = 0; var n = 0
        for (yy in (y0 - m).coerceAtLeast(0)..(y1 + m).coerceAtMost(h - 1) step 2) for (xx in (x0 - m).coerceAtLeast(0)..(x1 + m).coerceAtMost(w - 1) step 2) {
            if (xx in x0..x1 && yy in y0..y1) continue
            val uvi = frame + (yy shr 1) * w + (xx and 1.inv())
            val v = (nv21[uvi].toInt() and 0xFF) - 128
            val u = (nv21[uvi + 1].toInt() and 0xFF) - 128
            n++
            if ((v < -25 && abs(u) < 25) || (u > 24 && v < 0)) board++
        }
        return n > 0 && board > n * 0.35f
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
        /** bez pasa od lewego dołu do prawego góry */
        private val NO_DIAG_CELLS = (0 until G * G).filter { i -> abs(i % G + i / G - (G - 1)) > 1 }.toIntArray()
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

        /** znaki zmieniające limit (porównywane osobno, z ostrzejszym progiem) */
        private val NEG = Tpl(null, true, FloatArray(G * G))
        private val LIMIT_TEMPLATES: List<Tpl> = listOf(
            // D-9 autostrada: kładka (poziomy pas u góry) nad dwiema jezdniami zbiegającymi się w głąb
            tpl(BlueSign.MOTORWAY, true) { u, v ->
                val bridge = v in -0.62f..-0.4f && abs(u) < 0.78f
                val road = v in -0.32f..0.78f && run {
                    val half = 0.18f + (v + 0.32f) / 1.1f * 0.55f   // szerokość jezdni rośnie ku dołowi
                    val gap = 0.03f + (v + 0.32f) / 1.1f * 0.08f    // pas zieleni na środku
                    abs(u) < half && abs(u) > gap
                }
                bridge || road
            },
            // D-7 droga ekspresowa: samochód od przodu (kabina, nadwozie, koła)
            tpl(BlueSign.EXPRESSWAY, true) { u, v ->
                val cabin = v in -0.5f..-0.08f && abs(u) < 0.35f + (v + 0.5f) * 0.55f && !(v in -0.42f..-0.16f && abs(u) < 0.25f + (v + 0.42f) * 0.5f)
                val body = v in -0.08f..0.4f && abs(u) < 0.66f && !(v in 0.05f..0.2f && abs(abs(u) - 0.42f) < 0.12f)
                val wheels = v in 0.4f..0.62f && abs(abs(u) - 0.45f) < 0.13f
                cabin || body || wheels
            },
        )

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
