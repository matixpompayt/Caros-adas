package pl.mati.caros.adas.core

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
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

    /**
     * [leftFresh]/[rightFresh] – ile kolejnych klatek linia była dopasowana samodzielnie (bez kształtu
     * pożyczonego od drugiej linii i bez przerw); po wygładzeniu dopiero po kilku takich klatkach kształt
     * linii jest naprawdę zmierzony.
     */
    class Result(val left: LaneLine?, val right: LaneLine?, val points: List<Pt>, val leftFresh: Int = 0, val rightFresh: Int = 0)

    private var left: LaneLine? = null
    private var right: LaneLine? = null
    private var leftMiss = 99
    private var rightMiss = 99
    private var leftHits = 0
    private var leftFresh = 0
    private var rightFresh = 0
    private var rightHits = 0
    private val rnd = Random(7)

    /** punkty z poprzednich klatek – linie przerywane mają w jednej klatce mało punktów */
    private val history = ArrayDeque<Pair<Long, List<Pt>>>()

    fun reset() {
        left = null; right = null; leftMiss = 99; rightMiss = 99; leftHits = 0; rightHits = 0
        leftFresh = 0; rightFresh = 0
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
                    if (alongRoad(yPlane, w, h, cam, bestX, y, wm)) cam.toGround(bestX.toFloat(), y.toFloat())?.let { pts.add(it) }
                    runStart = -1
                }
                x++
            }
            if (runStart >= 0 && alongRoad(yPlane, w, h, cam, bestX, y, wm)) cam.toGround(bestX.toFloat(), y.toFloat())?.let { pts.add(it) }
            y -= if (dy < FAR_DY) 1 else ROW_STEP     // daleko każdy wiersz (jeden wiersz = kilka metrów drogi)
        }

        // akumulacja: bieżące + przesunięte punkty z poprzednich klatek
        val fitPts: List<Pt>
        if (tMs >= 0 && speedKmh != null && HIST_MS > 0) {
            while (history.isNotEmpty() && (tMs - history.first().first > HIST_MS || history.first().first > tMs)) history.removeFirst()
            val v = (speedKmh ?: 0f) / 3.6f
            // krzywizna drogi (z linii): auto jedzie po łuku – stare punkty przesuwamy i obracamy
            val ks = listOfNotNull(left?.c, right?.c)
            val kappa = if (ks.isEmpty()) 0f else 2f * ks.average().toFloat()
            val acc = ArrayList<Pt>(pts.size * 3)
            acc.addAll(pts)
            for ((t, old) in history) {
                val ds = v * (tMs - t) / 1000f
                val th = kappa * ds
                val cs = cos(th); val sn = sin(th)
                val lat = kappa * ds * ds / 2f
                for (p in old) {
                    val qx = p.x - lat; val qz = p.y - ds
                    val z = qx * sn + qz * cs
                    if (z > 1.5f) acc += Pt(qx * cs - qz * sn, z)
                }
            }
            history.addLast(tMs to pts)
            fitPts = acc
        } else fitPts = pts

        // okno śledzenia rośnie z odległością (łuk zakrętu ucieka dalej od poprzedniego dopasowania)
        val lPts = fitPts.filter { p -> left?.let { abs(p.x - it.xAt(p.y)) < gate(p.y) } ?: (p.x in -2.6f..-0.4f && p.y < INIT_Z) }
        val rPts = fitPts.filter { p -> right?.let { abs(p.x - it.xAt(p.y)) < gate(p.y) } ?: (p.x in 0.4f..2.6f && p.y < INIT_Z) }
        var nl = fit(lPts, left != null)
        var nr = fit(rPts, right != null)
        // linie pasa są równoległe: gdy się nie zgadzają co do łuku, słabsza (prawie prosta – na ostrym zakręcie
        // zewnętrzna linia ucieka z kadru) dostaje kształt mocniejszej, dopasowujemy tylko jej przesunięcie w bok
        if (nl != null && nr != null && abs(nl.c - nr.c) > C_DISAGREE) {
            val lStrong = abs(nl.c) > abs(nr.c)
            val strong = if (lStrong) nl else nr
            if (strong.zMax - strong.zMin >= 10f) {
                val par = parallel(strong, fitPts, if (lStrong) 1 else -1)
                if (lStrong) nr = par else nl = par
            }
        }
        if (nl != null && nr != null) {
            val lw = nr.a - nl.a
            if (lw < 2.3f || lw > 4.9f) { nl = null; nr = null }
        }

        leftFresh = if (nl != null && !nl.derived) leftFresh + 1 else 0
        rightFresh = if (nr != null && !nr.derived) rightFresh + 1 else 0
        left = smooth(left, nl)
        right = smooth(right, nr)
        if (nl != null) { leftHits++; leftMiss = 0 } else leftMiss++
        if (nr != null) { rightHits++; rightMiss = 0 } else rightMiss++
        if (leftMiss >= KEEP) { left = null; leftHits = 0 }
        if (rightMiss >= KEEP) { right = null; rightHits = 0 }
        // zmiana pasa: linia przeszła na drugą stronę środka auta – zamienia stronę, po starej stronie szukamy nowej
        val l0 = left; val r0 = right
        if (l0 != null && l0.a > 0f) {
            right = l0; rightHits = leftHits; rightMiss = 0; rightFresh = 0
            left = null; leftHits = 0; leftMiss = 0; leftFresh = 0
        } else if (r0 != null && r0.a < 0f) {
            left = r0; leftHits = rightHits; leftMiss = 0; leftFresh = 0
            right = null; rightHits = 0; rightMiss = 0; rightFresh = 0
        }

        return Result(
            if (leftHits >= CONFIRM) left else null,
            if (rightHits >= CONFIRM) right else null,
            pts, leftFresh, rightFresh,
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
            cur.zMin, cur.zMax, cur.derived,
            prev.cAhead + (cur.cAhead - prev.cAhead) * k, cur.zArc,
        )
    }

    private fun tol(z: Float) = 0.08f + 0.006f * z

    /**
     * Czy jasny pasek biegnie wzdłuż drogi (w stronę punktu zbiegu na horyzoncie), a nie pionowo w obrazie.
     * Odbicia latarni i świateł na mokrym asfalcie to pionowe smugi – farba linii jest skośna (zbiega do horyzontu).
     * Blisko środka obrazu oba kierunki są te same – wtedy nie rozstrzygamy (odrzuci to warunek na |a| linii).
     */
    private fun alongRoad(yp: ByteArray, w: Int, h: Int, cam: Cam, x: Int, y: Int, wm: Int): Boolean {
        val dy = y - cam.yh
        val k = (dy * 0.12f).roundToInt().coerceIn(2, 8)
        val vpx = cam.cx
        var road = 0; var vert = 0; var n = 0
        for (s in intArrayOf(-k, k)) {
            val y2 = y + s
            if (y2 <= cam.yh + 1 || y2 >= h) continue
            val xr = (x + (x - vpx) * s / dy).roundToInt()
            if (kotlin.math.abs(xr - x) < wm) return true          // kierunki nie do odróżnienia
            road += lum(yp, w, xr, y2, wm); vert += lum(yp, w, x, y2, wm); n++
        }
        if (n == 0) return true
        return road >= vert - 12 * n
    }

    private fun lum(yp: ByteArray, w: Int, x: Int, y: Int, wm: Int): Int {
        val h2 = maxOf(1, wm / 2)
        var s = 0; var c = 0
        for (xx in (x - h2).coerceAtLeast(0)..(x + h2).coerceAtMost(w - 1)) { s += yp[y * w + xx].toInt() and 0xFF; c++ }
        return if (c == 0) 0 else s / c
    }

    /** linia równoległa do [s] po stronie [side] (+1 prawo / −1 lewo), w odległości 2,3–4,9 m; null gdy za mało punktów */
    private fun parallel(s: LaneLine, p: List<Pt>, side: Int): LaneLine? {
        val hist = IntArray(27)                       // 2,3 … 4,9 m co 0,1 m
        val off = ArrayList<Pair<Pt, Float>>()
        for (q in p) {
            val d = (q.x - s.xAt(q.y)) * side
            if (d < 2.25f || d > 4.95f) continue
            off += q to d
            hist[((d - 2.3f) * 10f).roundToInt().coerceIn(0, 26)]++
        }
        var bi = 0; var bc = -1
        for (i in 0 until 27) { val c = hist[i] + (if (i > 0) hist[i - 1] else 0) + (if (i < 26) hist[i + 1] else 0); if (c > bc) { bc = c; bi = i } }
        val d0 = 2.3f + bi * 0.1f
        val inl = off.filter { abs(it.second - d0) < tol(it.first.y) }
        if (inl.size < MIN_INLIERS_TRACK) return null
        val zMin = inl.minOf { it.first.y }; val zMax = inl.maxOf { it.first.y }
        if (zMax - zMin < MIN_SPAN_TRACK) return null
        val d = inl.map { it.second }.average().toFloat() * side
        return LaneLine(s.a + d, s.b, s.c, zMin, zMax, derived = true, cAhead = s.cAhead, zArc = s.zArc)
    }
    private fun gate(z: Float) = (TRACK_GATE + 0.045f * z).coerceAtMost(1.4f)

    private fun fit(p: List<Pt>, tracking: Boolean): LaneLine? {
        // śledzona linia: wystarczy mniej punktów (przerwa między kreskami)
        val minIn = if (tracking) MIN_INLIERS_TRACK else MIN_INLIERS
        val minSpan = if (tracking) MIN_SPAN_TRACK else MIN_SPAN
        if (p.size < minIn) return null
        var bestIn: List<Pt> = emptyList()
        var bestQuad = false
        repeat(RANSAC_IT) { iter ->
            // na zmianę: prosta z 2 punktów i łuk (parabola) z 3 punktów – zakręty
            val p1 = p[rnd.nextInt(p.size)]
            val p2 = p[rnd.nextInt(p.size)]
            var a: Float; var b: Float; var c = 0f
            if (iter % 2 == 1 && p.size >= 10) {
                val p3 = p[rnd.nextInt(p.size)]
                val s = listOf(p1, p2, p3).sortedBy { q -> q.y }
                if (s[1].y - s[0].y < 3f || s[2].y - s[1].y < 3f || s[2].y - s[0].y < 10f) return@repeat
                // przez 3 punkty: X = a + bZ + cZ²
                val (z0, z1, z2) = Triple(s[0].y, s[1].y, s[2].y)
                val d01 = (s[1].x - s[0].x) / (z1 - z0)
                val d12 = (s[2].x - s[1].x) / (z2 - z1)
                c = (d12 - d01) / (z2 - z0)
                b = d01 - c * (z0 + z1)
                a = s[0].x - b * z0 - c * z0 * z0
                if (abs(c) > C_MAX) return@repeat
            } else {
                val dz = p2.y - p1.y
                if (abs(dz) < 2f) return@repeat
                b = (p2.x - p1.x) / dz
                a = p1.x - b * p1.y
            }
            if (abs(b) > MAX_SLOPE) return@repeat
            val inl = p.filter { q -> abs(q.x - (a + b * q.y + c * q.y * q.y)) < tol(q.y) }
            // łuk musi wyraźnie wygrać z prostą (nie dopasowuj szumu)
            if (inl.size > bestIn.size + (if (c != 0f) 1 else 0)) { bestIn = inl; bestQuad = c != 0f }
        }
        if (bestIn.size < minIn) return null
        val zMin = bestIn.minOf { it.y }
        val zMax = bestIn.maxOf { it.y }
        if (zMax - zMin < minSpan) return null
        // łuk: gdy wygrała parabola (krótsza, przerywana linia też) albo linia jest długa
        val quad = (bestQuad && zMax - zMin > 8f && bestIn.size >= 8) || (zMax - zMin > 12f && bestIn.size >= 12)
        val coef = leastSquares(bestIn, quad) ?: return null
        val c = coef[2].coerceIn(-C_MAX, C_MAX)
        if (abs(coef[1]) > MAX_SLOPE) return null
        // nowa linia nie może przechodzić pod autem (|a| < 0,6 m) – to smugi odbić prosto przed kamerą, nie farba
        if (!tracking && abs(coef[0]) < MIN_A_NEW) return null
        val (cA, zA) = if (zMax - zMin > 12f && bestIn.size >= 12) arcAhead(bestIn, c) else (c to 0f)
        return LaneLine(coef[0], coef[1], c, zMin, zMax, cAhead = cA, zArc = zA)
    }

    /**
     * Model „prosta, od z0 łuk”: X = a + bZ + c·max(0, Z − z0)². Szuka z0 (0…20 m) z najmniejszym błędem –
     * dzięki temu widać ostrość łuku zanim do niego wjedziemy (zwykła parabola uśrednia prostą z łukiem).
     * Zwraca (c łuku, z0); z0 = 0, gdy łuk nie pasuje wyraźnie lepiej.
     */
    private fun arcAhead(p: List<Pt>, cQuad: Float): Pair<Float, Float> {
        var best = cQuad to 0f
        var bestErr = sse(p, 0f)?.second ?: return best
        val base = bestErr
        var z0 = 4f
        while (z0 <= 20f) {
            if (p.count { it.y > z0 + 2f } >= 6 && p.maxOf { it.y } - z0 >= 8f) {
                val r = sse(p, z0)
                if (r != null && r.second < bestErr) { bestErr = r.second; best = r.first.coerceIn(-C_MAX, C_MAX) to z0 }
            }
            z0 += 4f
        }
        // musi być wyraźnie lepiej niż zwykła parabola
        return if (best.second > 0f && bestErr < base * 0.8f) best else (cQuad to 0f)
    }

    /** dopasowanie X = a + bZ + c·max(0, Z−z0)² → (c, suma kwadratów błędów) */
    private fun sse(p: List<Pt>, z0: Float): Pair<Float, Float>? {
        val m = Array(3) { DoubleArray(4) }
        for (q in p) {
            val dz = maxOf(0f, q.y - z0).toDouble()
            val bs = doubleArrayOf(1.0, q.y.toDouble(), dz * dz)
            for (i in 0 until 3) { for (j in 0 until 3) m[i][j] += bs[i] * bs[j]; m[i][3] += bs[i] * q.x }
        }
        for (col in 0 until 3) {
            var piv = col
            for (r in col + 1 until 3) if (abs(m[r][col]) > abs(m[piv][col])) piv = r
            if (abs(m[piv][col]) < 1e-9) return null
            val t = m[col]; m[col] = m[piv]; m[piv] = t
            for (r in 0 until 3) if (r != col) { val f = m[r][col] / m[col][col]; for (k in col..3) m[r][k] -= f * m[col][k] }
        }
        val a = m[0][3] / m[0][0]; val b = m[1][3] / m[1][1]; val c = m[2][3] / m[2][2]
        var e = 0.0
        for (q in p) { val dz = maxOf(0f, q.y - z0); val d = q.x - (a + b * q.y + c * dz * dz); e += d * d }
        return c.toFloat() to e.toFloat()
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
        const val MAX_Z = 40f          // m – dalej nie szukamy
        const val MARK_W = 0.15f       // m – szerokość linii
        const val SCAN_X = 6.5f        // m – zakres w bok (na zakręcie linia ucieka daleko w bok)
        const val THR = 14             // kontrast linii vs asfalt
        const val ROW_STEP = 3
        const val FAR_DY = 36f         // px pod horyzontem – wyżej (dalej) skanujemy co wiersz
        const val TRACK_GATE = 0.45f   // m – okno śledzenia wokół poprzedniej linii (blisko)
        const val INIT_Z = 22f         // m – nowa linia: tylko bliskie punkty
        const val MIN_INLIERS = 7
        const val MIN_SPAN = 5f        // m
        const val MIN_INLIERS_TRACK = 5
        const val MIN_SPAN_TRACK = 3f
        /** punkty z poprzednich klatek: na prawdziwym nagraniu (zła kalibracja kąta, mokra droga) bardziej szkodziły niż pomagały – wyłączone */
        const val HIST_MS = 0L
        const val MAX_SLOPE = 0.18f
        /** maks. krzywizna linii: c = 1/(2R) → R ≈ 40 m */
        const val C_MAX = 0.0125f
        /** różnica c między liniami, od której uznajemy, że się nie zgadzają (~R 400 m) */
        const val C_DISAGREE = 0.0012f
        const val MIN_A_NEW = 0.6f
        const val RANSAC_IT = 90
        const val KEEP = 10            // ile klatek trzymać linię bez wykrycia (przerwy w przerywanej)
        const val CONFIRM = 3          // ile klatek z rzędu żeby uznać linię
    }
}
