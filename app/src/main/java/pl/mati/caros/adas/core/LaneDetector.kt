package pl.mati.caros.adas.core

import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * Wykrywanie linii pasa na kanale Y (jasność) klatki NV21.
 * 1) w każdym rzędzie szuka jasnych pasków o szerokości ~15 cm (szerokość w px liczona z geometrii),
 * 2) przelicza punkty na ziemię (X/Z w metrach),
 * 3) RANSAC + dopasowanie X = a + bZ (+cZ²) osobno dla lewej i prawej linii,
 * 4) wygładzanie w czasie.
 */
class LaneDetector {

    class Result(val left: LaneLine?, val right: LaneLine?, val points: List<Pt>)

    private var left: LaneLine? = null
    private var right: LaneLine? = null
    private var leftMiss = 99
    private var rightMiss = 99
    private var leftHits = 0
    private var rightHits = 0
    private val rnd = Random(7)

    /** punkty z poprzednich klatek – linie przerywane mają w jednej klatce mało punktów */
    private val history = ArrayDeque<Pair<Long, List<Pt>>>()

    fun reset() {
        left = null; right = null; leftMiss = 99; rightMiss = 99; leftHits = 0; rightHits = 0
        history.clear()
    }

    /**
     * [speedKmh] / [tMs] – gdy podane, punkty z ostatnich ~0,5 s są przesuwane o przejechaną drogę
     * i dokładane do dopasowania (kreski linii przerywanej „wypełniają” przerwy).
     */
    fun process(yPlane: ByteArray, w: Int, h: Int, cam: Cam, speedKmh: Float? = null, tMs: Long = -1L): Result {
        val pts = ArrayList<Pt>(512)
        val yStart = (cam.yh + cam.heightM * cam.f / MAX_Z).roundToInt().coerceAtLeast(cam.yh.toInt() + 4)
        val yEnd = (cam.yb.toInt() - 1).coerceAtMost(h - 1)
        val prefix = IntArray(w + 1)
        var y = yEnd
        while (y >= yStart) {
            val dy = y - cam.yh
            val pxPerM = dy / cam.heightM
            val wm = (MARK_W * pxPerM).roundToInt().coerceIn(2, 40)
            val row = y * w
            for (x in 0 until w) prefix[x + 1] = prefix[x] + (yPlane[row + x].toInt() and 0xFF)
            val half = wm / 2
            val xLo = (cam.cx + (-SCAN_X - cam.offsetM) * pxPerM).toInt().coerceAtLeast(half + wm + 1)
            val xHi = (cam.cx + (SCAN_X - cam.offsetM) * pxPerM).toInt().coerceAtMost(w - half - wm - 2)
            var runStart = -1
            var bestX = 0
            var bestR = 0
            var x = xLo
            while (x <= xHi) {
                val c0 = x - half
                val c1 = c0 + wm
                val center = (prefix[c1] - prefix[c0]) / wm
                val l = (prefix[c0] - prefix[c0 - wm]) / wm
                val r = (prefix[c1 + wm] - prefix[c1]) / wm
                val resp = center - maxOf(l, r)
                if (resp > THR && center > 60) {
                    if (runStart < 0) { runStart = x; bestR = 0 }
                    if (resp > bestR) { bestR = resp; bestX = x }
                } else if (runStart >= 0) {
                    cam.toGround(bestX.toFloat(), y.toFloat())?.let { pts.add(it) }
                    runStart = -1
                }
                x++
            }
            if (runStart >= 0) cam.toGround(bestX.toFloat(), y.toFloat())?.let { pts.add(it) }
            y -= ROW_STEP
        }

        // akumulacja: bieżące + przesunięte punkty z poprzednich klatek
        val fitPts: List<Pt>
        if (tMs >= 0) {
            while (history.isNotEmpty() && (tMs - history.first().first > HIST_MS || history.first().first > tMs)) history.removeFirst()
            val v = (speedKmh ?: 0f) / 3.6f
            val acc = ArrayList<Pt>(pts.size * 3)
            acc.addAll(pts)
            for ((t, old) in history) {
                val dz = v * (tMs - t) / 1000f
                for (p in old) { val z = p.y - dz; if (z > 1.5f) acc += Pt(p.x, z) }
            }
            history.addLast(tMs to pts)
            fitPts = acc
        } else fitPts = pts

        val lPts = fitPts.filter { p -> left?.let { abs(p.x - it.xAt(p.y)) < TRACK_GATE } ?: (p.x in -2.6f..-0.4f) }
        val rPts = fitPts.filter { p -> right?.let { abs(p.x - it.xAt(p.y)) < TRACK_GATE } ?: (p.x in 0.4f..2.6f) }
        var nl = fit(lPts, left != null)
        var nr = fit(rPts, right != null)
        if (nl != null && nr != null) {
            val lw = nr.a - nl.a
            if (lw < 2.3f || lw > 4.9f) { nl = null; nr = null }
        }

        left = smooth(left, nl)
        right = smooth(right, nr)
        if (nl != null) { leftHits++; leftMiss = 0 } else leftMiss++
        if (nr != null) { rightHits++; rightMiss = 0 } else rightMiss++
        if (leftMiss >= KEEP) { left = null; leftHits = 0 }
        if (rightMiss >= KEEP) { right = null; rightHits = 0 }

        return Result(
            if (leftHits >= CONFIRM) left else null,
            if (rightHits >= CONFIRM) right else null,
            pts,
        )
    }

    private fun smooth(prev: LaneLine?, cur: LaneLine?): LaneLine? {
        if (cur == null) return prev
        if (prev == null) return cur
        val k = 0.45f
        return LaneLine(
            prev.a + (cur.a - prev.a) * k,
            prev.b + (cur.b - prev.b) * k,
            prev.c + (cur.c - prev.c) * k,
            cur.zMin, cur.zMax,
        )
    }

    private fun tol(z: Float) = 0.08f + 0.006f * z

    private fun fit(p: List<Pt>, tracking: Boolean): LaneLine? {
        // śledzona linia: wystarczy mniej punktów (przerwa między kreskami)
        val minIn = if (tracking) MIN_INLIERS_TRACK else MIN_INLIERS
        val minSpan = if (tracking) MIN_SPAN_TRACK else MIN_SPAN
        if (p.size < minIn) return null
        var bestIn: List<Pt> = emptyList()
        repeat(RANSAC_IT) {
            val p1 = p[rnd.nextInt(p.size)]
            val p2 = p[rnd.nextInt(p.size)]
            val dz = p2.y - p1.y
            if (abs(dz) < 2f) return@repeat
            val b = (p2.x - p1.x) / dz
            if (abs(b) > MAX_SLOPE) return@repeat
            val a = p1.x - b * p1.y
            val inl = p.filter { abs(it.x - (a + b * it.y)) < tol(it.y) }
            if (inl.size > bestIn.size) bestIn = inl
        }
        if (bestIn.size < minIn) return null
        val zMin = bestIn.minOf { it.y }
        val zMax = bestIn.maxOf { it.y }
        if (zMax - zMin < minSpan) return null
        val quad = zMax - zMin > 15f && bestIn.size >= 14
        val coef = leastSquares(bestIn, quad) ?: return null
        val c = coef[2].coerceIn(-0.004f, 0.004f)
        if (abs(coef[1]) > MAX_SLOPE) return null
        return LaneLine(coef[0], coef[1], c, zMin, zMax)
    }

    /** X = a + bZ (+cZ²), metoda najmniejszych kwadratów (równania normalne, eliminacja Gaussa) */
    private fun leastSquares(p: List<Pt>, quad: Boolean): FloatArray? {
        val n = if (quad) 3 else 2
        val m = Array(n) { DoubleArray(n + 1) }
        for (q in p) {
            val z = q.y.toDouble()
            val basis = if (quad) doubleArrayOf(1.0, z, z * z) else doubleArrayOf(1.0, z)
            for (i in 0 until n) {
                for (j in 0 until n) m[i][j] += basis[i] * basis[j]
                m[i][n] += basis[i] * q.x
            }
        }
        for (col in 0 until n) {
            var piv = col
            for (r in col + 1 until n) if (abs(m[r][col]) > abs(m[piv][col])) piv = r
            if (abs(m[piv][col]) < 1e-9) return null
            val t = m[col]; m[col] = m[piv]; m[piv] = t
            for (r in 0 until n) if (r != col) {
                val f = m[r][col] / m[col][col]
                for (k in col..n) m[r][k] -= f * m[col][k]
            }
        }
        val out = FloatArray(3)
        for (i in 0 until n) out[i] = (m[i][n] / m[i][i]).toFloat()
        return out
    }

    companion object {
        const val MAX_Z = 35f          // m – dalej nie szukamy
        const val MARK_W = 0.15f       // m – szerokość linii
        const val SCAN_X = 4.5f        // m – zakres w bok
        const val THR = 14             // kontrast linii vs asfalt
        const val ROW_STEP = 3
        const val TRACK_GATE = 0.45f   // m – okno śledzenia wokół poprzedniej linii
        const val MIN_INLIERS = 7
        const val MIN_SPAN = 5f        // m
        const val MIN_INLIERS_TRACK = 5
        const val MIN_SPAN_TRACK = 3f
        const val HIST_MS = 500L
        const val MAX_SLOPE = 0.18f
        const val RANSAC_IT = 70
        const val KEEP = 10            // ile klatek trzymać linię bez wykrycia (przerwy w przerywanej)
        const val CONFIRM = 3          // ile klatek z rzędu żeby uznać linię
    }
}
