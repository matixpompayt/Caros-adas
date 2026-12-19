package pl.mati.caros.adas.core

import kotlin.math.abs

/**
 * Czy jedziemy drogą dwujezdniową (poza miastem 100 km/h zamiast 90) – z ruchu innych aut:
 *
 *  - auto „z naprzeciwka”: po lewej stronie, w pasie tuż obok (X od −5,5 do −1,3 m), zbliża się do nas
 *    szybciej niż o naszą prędkość + 30 km/h (stojące / jadące w tę samą stronę tak się nie zbliżają),
 *  - auto „obok w tę samą stronę”: po lewej w pasie obok (X od −6 do −2 m), prędkość względna < 25 km/h,
 *    widziane ≥ 1,5 s (na zwykłej drodze to tylko chwila wyprzedzania).
 *
 * Dwujezdniowa, gdy przy ≥ 60 km/h przez ostatnie [SPAN_M] m nie było nikogo z naprzeciwka w pasie obok,
 * a co najmniej dwa razy było auto obok jadące w tę samą stronę. Pierwsze auto z naprzeciwka w pasie
 * obok od razu to odwołuje. Pusta droga – bez zmian (nie zgadujemy).
 */
class RoadKind {

    private class Tr(var det: Det, val hist: ArrayDeque<Triple<Long, Float, Float>>, var miss: Int, var sameSince: Long = -1L, var counted: Boolean = false)

    private val tracks = ArrayList<Tr>()
    private var odo = 0.0
    private var lastT = -1L
    private var lastOncomingOdo = -1e9
    private val sameOdo = ArrayDeque<Double>()

    var dual = false
        private set

    fun reset() { tracks.clear(); sameOdo.clear(); dual = false; lastOncomingOdo = -1e9; lastT = -1L }

    /** true, gdy zmieniła się ocena [dual] */
    fun update(tMs: Long, dets: List<Det>, cam: Cam, kmh: Float?): Boolean {
        if (lastT >= 0 && kmh != null) odo += kmh / 3.6 * ((tMs - lastT).coerceIn(0L, 2000L) / 1000.0)
        lastT = tMs
        val v = (kmh ?: return false) / 3.6f
        val cands = dets.filter { it.isVehicle && it.score >= 0.4f }
        val used = BooleanArray(cands.size)
        for (t in tracks) {
            var bi = -1; var bv = 0.25f
            for (i in cands.indices) { if (used[i]) continue; val x = t.det.iou(cands[i]); if (x > bv) { bv = x; bi = i } }
            if (bi >= 0) {
                used[bi] = true; t.det = cands[bi]; t.miss = 0
                ground(cands[bi], cam)?.let { t.hist.addLast(Triple(tMs, it.x, it.y)) }
            } else t.miss++
            while (t.hist.isNotEmpty() && tMs - t.hist.first().first > 1200) t.hist.removeFirst()
        }
        tracks.removeAll { it.miss > 4 }
        for (i in cands.indices) if (!used[i]) {
            val g = ground(cands[i], cam) ?: continue
            tracks += Tr(cands[i], ArrayDeque<Triple<Long, Float, Float>>().apply { addLast(Triple(tMs, g.x, g.y)) }, 0)
        }
        for (t in tracks) {
            if (t.hist.size < 4 || t.hist.last().first - t.hist.first().first < 400) continue
            val (_, x, z) = t.hist.last()
            val dz = slopeZ(t.hist)                // m/s; ujemne = zbliża się
            val closing = -dz
            if (x in -5.5f..-1.3f && z in 8f..70f && closing > v + 8.3f) lastOncomingOdo = odo
            if (x in -6f..-2f && z in 4f..50f && abs(dz) < 7f) {
                if (t.sameSince < 0) t.sameSince = tMs
                if (!t.counted && tMs - t.sameSince >= 1500L) { t.counted = true; sameOdo.addLast(odo) }
            } else t.sameSince = -1L
        }
        while (sameOdo.isNotEmpty() && odo - sameOdo.first() > SPAN_M) sameOdo.removeFirst()
        val before = dual
        dual = when {
            odo - lastOncomingOdo < SPAN_M -> false
            v * 3.6f >= 60f && sameOdo.size >= 2 -> true
            else -> dual
        }
        return dual != before
    }

    private fun ground(d: Det, cam: Cam): Pt? {
        if (d.bottom >= cam.yb - 2) return null
        val g = cam.toGround(d.cxPx, d.bottom) ?: return null
        return g
    }

    private fun slopeZ(h: ArrayDeque<Triple<Long, Float, Float>>): Float {
        val t0 = h.first().first
        var st = 0.0; var sz = 0.0; var stt = 0.0; var stz = 0.0
        for ((t, _, z) in h) { val a = (t - t0) / 1000.0; st += a; sz += z; stt += a * a; stz += a * z }
        val n = h.size
        val den = n * stt - st * st
        return if (den <= 1e-9) 0f else ((n * stz - st * sz) / den).toFloat()
    }

    companion object {
        const val SPAN_M = 2000.0
    }
}
