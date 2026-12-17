package pl.mati.caros.adas.core

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Zakręt: [dir] −1 lewo / +1 prawo, promień [radiusM], zalecana prędkość [adviseKmh], łuk zaczyna się za [distM] m (0 = już na nim). */
data class Curve(val dir: Int, val radiusM: Float, val adviseKmh: Int, val distM: Float = 0f) {
    val sharp get() = radiusM < SHARP_R
    companion object { const val SHARP_R = 120f }
}

/**
 * Zakręty z geometrii linii pasa (X = a + bZ + cZ²): krzywizna drogi κ ≈ 2c.
 * Środek pasa = średnia z obu linii – błąd horyzontu wygina lewą i prawą linię w przeciwne strony,
 * więc w średniej się znosi. Jedna linia – tylko daleko widoczna i z wyższym progiem.
 * Wygładzanie (stała ~0,6 s), potwierdzenie 0,8 s, zwolnienie po 1 s prostej.
 */
class CurveEstimator {
    private var k = 0f                 // wygładzona krzywizna [1/m], + w prawo
    private var lastT = -1L
    private var since = -1L
    private var straightSince = -1L
    private var current: Curve? = null
    private var dirHeld = 0


    fun reset() { hist.clear(); k = 0f; lastT = -1L; since = -1L; straightSince = -1L; current = null; dirHeld = 0 }

    private val hist = ArrayDeque<Pair<Long, Float>>()

    fun update(tMs: Long, lanes: LaneDetector.Result): Curve? {
        // linia dopasowana jako równoległa nie jest niezależnym pomiarem – jak jedna linia
        val l = lanes.left?.takeIf { it.zMax >= MIN_ZMAX && !it.derived }
        val r = lanes.right?.takeIf { it.zMax >= MIN_ZMAX && !it.derived }
        val single = (lanes.left ?: lanes.right)?.takeIf { it.zMax >= MIN_ZMAX }
        val raw: Float? = when {
            // obie linie: średnia, ale tylko gdy wyginają się w tę samą stronę (inaczej to błąd kalibracji / szum)
            l != null && r != null -> if (l.cAhead * r.cAhead > 0f) l.cAhead + r.cAhead else 0f
            l != null && abs(l.cAhead) * 2f > K_MIN * 1.6f -> 2f * l.cAhead
            r != null && abs(r.cAhead) * 2f > K_MIN * 1.6f -> 2f * r.cAhead
            l == null && r == null && single != null && abs(single.cAhead) * 2f > K_MIN * 1.6f -> 2f * single.cAhead
            l != null || r != null || single != null -> 0f
            else -> null
        }
        // gdzie zaczyna się łuk (z linii, które go widzą)
        val zs = listOfNotNull(l, r, single).filter { it.zArc > 0f && it.cAhead * (raw ?: 0f) > 0f }.map { it.zArc }
        val zArc = if (zs.isEmpty()) 0f else zs.average().toFloat()
        val dt = if (lastT < 0) 0L else (tMs - lastT).coerceIn(0L, 1000L)
        lastT = tMs
        if (raw == null) {
            // bez linii: krzywizna powoli wygasa, zakręt trzymamy jeszcze chwilę
            k *= exp(-dt / 1500f)
            hist.clear()
        } else {
            // mediana z ostatniej ~1 s (krótkie przekłamania odpadają), potem wygładzanie
            hist.addLast(tMs to raw.coerceIn(-K_MAX, K_MAX))
            while (hist.isNotEmpty() && tMs - hist.first().first > HIST_MS) hist.removeFirst()
            val med = hist.map { it.second }.sorted()[hist.size / 2]
            val a = 1f - exp(-dt / TAU_MS)
            k = if (dt == 0L) med else k + a * (med - k)
        }
        // histereza: zgłoszenie od R 350 m, koniec dopiero poniżej 1/500 (bez migania na granicy)
        val thr = if (current != null) K_OFF else K_MIN
        val dir = if (abs(k) >= thr) (if (k > 0) 1 else -1) else 0
        if (dir != 0) {
            straightSince = -1L
            if (dir != dirHeld) { dirHeld = dir; since = tMs }
            if (tMs - since >= CONFIRM_MS || current?.dir == dir) current = make(dir, k, zArc)
        } else {
            dirHeld = 0; since = -1L
            if (current != null) {
                if (straightSince < 0) straightSince = tMs
                if (tMs - straightSince >= RELEASE_MS) current = null
            }
        }
        return current
    }

    private fun make(dir: Int, k: Float, z: Float): Curve {
        val r = 1f / abs(k)
        return Curve(dir, r, adviseKmh(r), z)
    }

    companion object {
        const val K_MIN = 1f / 350f      // od R 350 m mówimy „zakręt”
        const val K_OFF = 1f / 500f
        const val K_MAX = 1f / 15f
        const val MIN_ZMAX = 18f
        const val TAU_MS = 250f
        const val HIST_MS = 450L
        const val CONFIRM_MS = 350L
        const val RELEASE_MS = 1000L
        /** przyspieszenie boczne do zalecanej prędkości (komfortowo) [m/s²] */
        const val A_LAT = 2.8f

        fun adviseKmh(r: Float): Int = ((sqrt(A_LAT * r) * 3.6f / 5f).roundToInt() * 5).coerceIn(15, 140)
    }
}
