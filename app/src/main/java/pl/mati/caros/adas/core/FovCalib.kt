package pl.mati.caros.adas.core

import kotlin.math.atan
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Automatyczny kąt widzenia kamery z ruchu kresek linii przerywanej i prędkości z auta (OBD/GPS).
 * Wzdłuż wykrytej linii (6–20 m) bierzemy profil jasności na ziemi; między kolejnymi klatkami kreski przesuwają się
 * o v·dt. Gdy kąt w ustawieniach jest zły, odległości są przeskalowane i przesunięcie „w metrach kalibracji”
 * wychodzi inne niż z prędkościomierza: stosunek r = przesunięcie / (v·dt) = f_ustawione / f_prawdziwe.
 * Mediana z kilkuset par → nowy kąt. Sprawdzone na nagraniach z kamerki FV (wynik zgodny między nagraniami ±2°).
 */
class FovCalib {

    private val ratios = ArrayDeque<Float>()
    private var prev: FloatArray? = null
    private var prevT = -1L
    private var prevSig = -1L
    private val prof = FloatArray(N)
    private var rangeZ0 = -1f

    var samples = 0
        private set

    fun reset() { ratios.clear(); prev = null; prevT = -1L; samples = 0 }

    /**
     * Zwraca nowy kąt (°), gdy zebrało się dość pomiarów i obecny różni się o ≥ 4 %; null = jeszcze nie / bez zmian.
     * Po zastosowaniu nowego kąta wywołaj [reset] (pomiary dotyczyły starego).
     */
    fun update(y: ByteArray, w: Int, h: Int, cam: Cam, lanes: LaneDetector.Result, tMs: Long, kmh: Float?): Float? {
        // ta sama klatka drugi raz (kamera powtarza) – pomijamy
        var sig = 0L
        var k = 0
        while (k < w * h) { sig += y[k].toInt() and 0xFF; k += 97 }
        if (sig == prevSig) return null
        prevSig = sig

        // zakres pomiaru: od końca maski + 1 m, 14 m (w jednostkach bieżącej kalibracji)
        val zb = cam.heightM * cam.f / (cam.yb - cam.yh)
        val z0 = maxOf(Z0, zb + 1f)
        if (z0 != rangeZ0) { rangeZ0 = z0; prev = null }
        // linia o największej zmienności jasności wzdłuż = przerywana
        var best: FloatArray? = null
        var bestVar = 0f
        for (ln in listOf(lanes.left, lanes.right)) {
            if (ln == null || ln.zMax < z0 + SPAN - 3f || ln.zMin > z0 + 2f) continue
            var ok = true
            for (i in 0 until N) {
                val z = z0 + i * DZ
                val im = cam.toImage(ln.xAt(z), z)
                val x = im.x.roundToInt(); val yy = im.y.roundToInt()
                if (x < 2 || x >= w - 2 || yy < 1 || yy >= h - 1) { ok = false; break }
                var m = 0
                for (dx in -2..2) m = maxOf(m, y[yy * w + x + dx].toInt() and 0xFF)
                prof[i] = m.toFloat()
            }
            if (!ok) continue
            val mean = prof.average().toFloat()
            var v = 0f
            for (p in prof) v += (p - mean) * (p - mean)
            v /= N
            if (v > bestVar) { bestVar = v; best = prof.copyOf() }
        }
        val p0 = prev; val t0 = prevT
        prev = if (best != null && bestVar > MIN_VAR) best else null
        prevT = tMs
        val cur = prev ?: return null
        if (p0 == null || kmh == null || kmh < MIN_KMH) return null
        val dt = (tMs - t0) / 1000f
        if (dt < 0.03f || dt > 0.25f) return null

        // przesunięcie: cur(z) ≈ p0(z + s); szukamy s w krokach DZ
        var bs = 0; var bc = -2f
        for (sh in 0..MAX_SHIFT) {
            val c = corr(cur, p0, sh)
            if (c > bc) { bc = c; bs = sh }
        }
        if (bc < 0.8f || bs < 2 || bs >= MAX_SHIFT) return null
        val r = (bs * DZ / dt) / (kmh / 3.6f)
        if (r < 0.2f || r > 5f) return null
        ratios.addLast(r)
        while (ratios.size > KEEP) ratios.removeFirst()
        samples = ratios.size
        if (ratios.size < NEED) return null

        val s = ratios.sorted()
        val med = s[s.size / 2]
        val iqr = s[s.size * 3 / 4] - s[s.size / 4]
        if (iqr / med > 0.45f) return null                 // za duży rozrzut – czekamy dalej
        if (kotlin.math.abs(med - 1f) < 0.04f) return null // kąt już dobry
        val fTrue = cam.f / med
        val hfov = Math.toDegrees(2.0 * atan((w / 2f / fTrue).toDouble())).toFloat()
        return hfov.coerceIn(35f, 150f)
    }

    private fun corr(a: FloatArray, b: FloatArray, sh: Int): Float {
        var sa = 0.0; var sb = 0.0; var n = 0
        for (k in 0 until N - MAX_SHIFT) { val j = k + sh; sa += a[k]; sb += b[j]; n++ }
        val ma = sa / n; val mb = sb / n
        var num = 0.0; var da = 0.0; var db = 0.0
        for (k in 0 until N - MAX_SHIFT) { val j = k + sh; val x = a[k] - ma; val yv = b[j] - mb; num += x * yv; da += x * x; db += yv * yv }
        return if (da <= 0 || db <= 0) -1f else (num / sqrt(da * db)).toFloat()
    }

    companion object {
        const val Z0 = 6f
        const val SPAN = 14f
        const val DZ = 0.05f
        val N = (SPAN / DZ).toInt()
        /** do 4 m przesunięcia między klatkami (w metrach kalibracji) */
        const val MAX_SHIFT = 80
        const val MIN_VAR = 400f
        const val MIN_KMH = 30f
        const val NEED = 250
        const val KEEP = 600
    }
}
