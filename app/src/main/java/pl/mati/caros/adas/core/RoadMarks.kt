package pl.mati.caros.adas.core

import kotlin.math.abs
import kotlin.math.roundToInt

enum class MarkType { CROSSWALK, HATCH }

/** Oznakowanie na jezdni: [x] środek w bok (m), [z] odległość (m), [width] szerokość (m). */
data class RoadMark(val type: MarkType, val x: Float, val z: Float, val width: Float)

/**
 * Oznakowanie poziome z „widoku z góry”: co 1 m odległości (5–22 m) profil jasności w poprzek drogi (co 0,1 m).
 *  - zebra (P-10): ≥ 4 pasy 0,3–0,85 m co 0,75–1,4 m, w kolejnych pasmach w tym samym miejscu (pasy wzdłuż drogi),
 *  - powierzchnia wyłączona (P-21, kreskowanie przed wysepką): szerokie (≥ 0,35 m) jasne odcinki, które z każdym
 *    metrem odległości przesuwają się w bok (ukośne pasy). Linie pasa są wąskie, więc się nie łapią.
 * Potwierdzenie: ≥ 3 trafienia w ~1 s.
 */
class RoadMarks {

    private class Run(val x0: Float, val x1: Float) {
        val c get() = (x0 + x1) / 2f
        val w get() = x1 - x0
    }

    private var laneLines: List<LaneLine> = emptyList()
    private val prof = IntArray(N)
    private val sorted = IntArray(N)
    private val hits = HashMap<MarkType, ArrayDeque<Pair<Long, RoadMark>>>()
    private val frames = ArrayDeque<Long>()

    fun reset() { hits.clear(); frames.clear() }

    /** surowe (niepotwierdzone) przejście z ostatniej klatki – do testów */
    var lastRaw: RoadMark? = null
        private set

    /** potwierdzone oznakowanie w tej klatce (najbliższe każdego typu) */
    fun process(yPlane: ByteArray, w: Int, h: Int, cam: Cam, tMs: Long, speedKmh: Float?, lanes: List<LaneLine> = emptyList()): List<RoadMark> {
        laneLines = lanes
        val bands = ArrayList<Pair<Float, Array<Boolean>>>()
        val runsBy = ArrayList<List<Run>>()
        var z = Z0
        while (z <= Z1) {
            val m = band(yPlane, w, h, cam, z)
            bands += z to (m ?: Array(N) { false })
            runsBy += if (m == null) emptyList() else runs(m)
            z += DZ
        }
        // dalej niż 22 m pasma co 1 m zlewają się w jeden rząd obrazu – tam bierzemy kolejne rzędy obrazu
        // (do ~50 m), żeby zebrę złapać 2–3 s przed przejściem, a nie 1 s (zgłoszenie: „jestem już na pasach”)
        val far = ArrayList<Pair<Float, Array<Boolean>>>()
        val farRuns = ArrayList<List<Run>>()
        val yNear = cam.toImage(0f, Z1).y.roundToInt() - 1
        val yFar = cam.toImage(0f, Z_FAR).y.roundToInt()
        var py = yNear
        while (py >= yFar && py > cam.yh + 2) {
            val zz = cam.heightM * cam.f / (py - cam.yh)
            val m = band(yPlane, w, h, cam, zz)
            far += zz to (m ?: Array(N) { false })
            farRuns += if (m == null) emptyList() else runs(m)
            py--
        }
        val found = ArrayList<RoadMark>()
        lastRaw = crosswalk(bands, runsBy) ?: crosswalk(far, farRuns, far = true)
        lastRaw?.let { found += it }
        hatch(bands, runsBy)?.let { m -> if (lanes.none { abs(it.xAt(m.z) - m.x) < 0.5f && m.width < 1.2f }) found += m }

        // potwierdzanie w czasie (odległość przesuwamy o przejechaną drogę)
        val v = (speedKmh ?: 0f) / 3.6f
        frames.addLast(tMs)
        while (frames.isNotEmpty() && tMs - frames.first() > WINDOW_MS) frames.removeFirst()
        val out = ArrayList<RoadMark>()
        for (t in MarkType.values()) {
            val q = hits.getOrPut(t) { ArrayDeque() }
            while (q.isNotEmpty() && tMs - q.first().first > WINDOW_MS) q.removeFirst()
            val cur = found.firstOrNull { it.type == t }
            if (cur != null) q.addLast(tMs to cur)
            // kreskowanie: ≥ 4 trafienia i w ≥ 40% klatek z ostatniej sekundy (pojedyncze błyski odpadają)
            val need = if (t == MarkType.HATCH) maxOf(CONFIRM_HATCH, (frames.size * 2 + 4) / 5) else CONFIRM
            if (q.size >= need && cur != null) {
                // spójność: przewidywana odległość z najstarszego trafienia ±4 m
                val (t0, m0) = q.first()
                val pred = m0.z - v * (tMs - t0) / 1000f
                if (abs(pred - cur.z) < maxOf(4f, cur.z * 0.2f)) out += cur
            }
        }
        return out
    }

    /** jasne miejsca w paśmie odległości z: profil w poprzek, jasno = wyraźnie ponad medianę asfaltu */
    private fun band(y: ByteArray, w: Int, h: Int, cam: Cam, z: Float): Array<Boolean>? {
        val py = cam.toImage(0f, z).y.roundToInt()
        if (py <= cam.yh + 2 || py >= cam.yb - 1 || py >= h - 1) return null
        var valid = 0
        var red = 0
        val uvRow = w * h + (py shr 1) * w
        for (i in 0 until N) {
            val x = X0 + i * DX
            val px = cam.toImage(x, z).x.roundToInt()
            if (px < 1 || px >= w - 1) { prof[i] = -1; continue }
            val v = (y[uvRow + (px and 1.inv())].toInt() and 0xFF) - 128
            if (v > 30) red++
            val row = py * w
            prof[i] = ((y[row + px - 1].toInt() and 0xFF) + 2 * (y[row + px].toInt() and 0xFF) + (y[row + px + 1].toInt() and 0xFF)) / 4
            valid++
        }
        if (valid < N / 2) return null
        // dużo czerwieni w rzędzie: biało-czerwone barierki / płot budowy (prążki jak zebra) – to nie jezdnia
        if (red > valid * 0.12f) return null
        var n = 0
        for (i in 0 until N) if (prof[i] >= 0) sorted[n++] = prof[i]
        java.util.Arrays.sort(sorted, 0, n)
        val med = sorted[n / 2]
        return Array(N) { i -> prof[i] >= 0 && prof[i] > med + THR && prof[i] > 60 }
    }

    private fun runs(m: Array<Boolean>): List<Run> {
        val out = ArrayList<Run>()
        var s = -1
        for (i in 0..N) {
            val on = i < N && m[i]
            if (on && s < 0) s = i
            if (!on && s >= 0) { out += Run(X0 + s * DX, X0 + i * DX); s = -1 }
        }
        return out
    }

    /** zebra: periodyczne pasy wzdłuż drogi, przynajmniej w 2 kolejnych pasmach, w tych samych miejscach */
    private fun crosswalk(bands: List<Pair<Float, Array<Boolean>>>, runsBy: List<List<Run>>, far: Boolean = false): RoadMark? {
        var prev: List<Run>? = null
        for (i in bands.indices) {
            val chain = zebraChain(runsBy[i])
            if (chain != null && prev != null) {
                // wyrównanie z poprzednim pasmem: środki pasów w tych samych miejscach (±0,25 m)
                val tol = if (far) 0.35f else 0.25f
                val aligned = chain.count { r -> prev!!.any { abs(it.c - r.c) < tol } }
                if (aligned >= 3) {
                    val x0 = chain.first().x0; val x1 = chain.last().x1
                    // musi przecinać naszą drogę (z daleka środek często zasłania auto przed nami – wystarczy,
                    // że pasy sięgają do naszego albo sąsiedniego pasa)
                    val reach = if (far) 2.5f else 1.0f
                    if (x0 < reach && x1 > -reach) return RoadMark(MarkType.CROSSWALK, (x0 + x1) / 2f, if (far) bands[i - 1].first else bands[i].first - DZ, x1 - x0)
                }
            }
            prev = chain
        }
        return null
    }

    private fun zebraChain(rs: List<Run>): List<Run>? {
        val cand = rs.filter { it.w in 0.25f..0.9f }
        var best: List<Run>? = null
        var i = 0
        while (i < cand.size) {
            val ch = arrayListOf(cand[i])
            var j = i + 1
            while (j < cand.size) {
                val gap = cand[j].c - ch.last().c
                if (gap in 0.7f..1.45f && (ch.size < 2 || abs(gap - (ch[1].c - ch[0].c)) < 0.35f)) { ch += cand[j]; j++ } else break
            }
            if (ch.size >= 4 && (best == null || ch.size > best.size)) best = ch
            i = maxOf(j, i + 1)
        }
        return best
    }

    /** kreskowanie: szerokie jasne odcinki przesuwające się w bok o ≥ 0,4 m na metr odległości, w ≥ 3 pasmach z rzędu */
    private fun hatch(bands: List<Pair<Float, Array<Boolean>>>, runsBy: List<List<Run>>): RoadMark? {
        // szerokie jasne odcinki, nie na wykrytych liniach pasa (linie w nocy „puchną” od odblasku)
        val wide = runsBy.mapIndexed { bi, rs ->
            val z = Z0 + bi * DZ
            rs.filter { r -> r.w in 0.35f..1.3f && laneLines.none { abs(it.xAt(z) - r.c) < 0.45f } }
        }
        val masks = wide.map { rs -> BooleanArray(N).also { m -> for (r in rs) for (k in idx(r.x0) until idx(r.x1)) m[k] = true } }
        val shifts = (0 until bands.size - 1).map { i ->
            if (wide[i].isEmpty() || wide[i + 1].isEmpty()) null else diagonalShift(masks[i], masks[i + 1])
        }
        for (i in 0 until shifts.size - 2) {
            // trzy kolejne ukosy (kierunku nie sprawdzamy – przy pasach co 2 m przesunięcie o 1 m wygląda tak samo w obie strony)
            if (shifts[i] == null || shifts[i + 1] == null || shifts[i + 2] == null) continue
            // kreskowanie: kilka pasów (≥ 5 na 4 pasma), w każdym paśmie coś jest
            if ((i..i + 3).any { wide[it].isEmpty() } || (i..i + 3).sumOf { wide[it].size } < 5) continue
            val rs = (i..i + 3).flatMap { wide[it] }
            val x0 = rs.minOf { it.x0 }; val x1 = rs.maxOf { it.x1 }
            return RoadMark(MarkType.HATCH, (x0 + x1) / 2f, bands[i].first, x1 - x0)
        }
        return null
    }

    private fun idx(x: Float) = ((x - X0) / DX).roundToInt().coerceIn(0, N)

    /** przesunięcie (m) najlepiej nakładające b na a; null, gdy to nie ukos */
    private fun diagonalShift(a: BooleanArray, b: BooleanArray): Float? {
        fun overlap(sh: Int): Float {
            var inter = 0; var uni = 0
            for (i in 0 until N) {
                val j = i + sh
                val va = a[i]
                val vb = j in 0 until N && b[j]
                if (va && vb) inter++
                if (va || vb) uni++
            }
            return if (uni == 0) 0f else inter.toFloat() / uni
        }
        if (overlap(0) > 0.3f) return null            // stoi w miejscu – nie ukos (zebra, linia)
        var best = 0f; var bestS = 0
        for (sh in -25..25) {
            if (abs(sh) < 4) continue                 // < 0,4 m na metr – za mało ukośne
            val o = overlap(sh)
            if (o > best) { best = o; bestS = sh }
        }
        return if (best >= 0.45f) bestS * DX else null
    }

    companion object {
        const val X0 = -5f
        const val DX = 0.1f
        const val N = 101                // −5 … +5 m
        const val Z0 = 5f
        const val Z1 = 22f
        /** najdalej szukamy zebry (rzędy obrazu) */
        const val Z_FAR = 50f
        const val DZ = 1f
        const val THR = 24
        const val WINDOW_MS = 1000L
        const val CONFIRM = 3
        const val CONFIRM_HATCH = 4
    }
}
