package pl.mati.caros.adas.core

/**
 * Odsiewa fałszywych pieszych i rowerzystów zanim padnie ostrzeżenie:
 *  1) wyższy próg pewności niż dla aut,
 *  2) rozmiar w metrach (z odległości od kamery) musi pasować do człowieka / roweru,
 *  3) kształt: pieszy jest wyższy niż szerszy,
 *  4) „człowiek” leżący w ramce auta to zwykle kierowca albo źle rozpoznane auto – odrzucany,
 *  5) musi być widziany w kilku klatkach z rzędu w tym samym miejscu.
 */
class VulnerableFilter {

    private class Track(var det: Det, var hits: Int, var miss: Int)

    private val tracks = ArrayList<Track>()
    private var night = false

    fun reset() = tracks.clear()

    /** Zwraca tylko potwierdzonych pieszych / rowerzystów z tej klatki. */
    fun update(dets: List<Det>, cam: Cam, night: Boolean = false): List<Det> {
        this.night = night
        val vehicles = dets.filter { it.isVehicle && it.score >= 0.35f }
        val cand = dets.filter { it.isVulnerable && plausible(it, vehicles, cam) }

        val used = BooleanArray(cand.size)
        for (t in tracks) {
            var bi = -1
            var bv = 0.3f
            for (i in cand.indices) {
                if (used[i] || cand[i].cls != t.det.cls) continue
                val v = t.det.iou(cand[i])
                if (v > bv) { bv = v; bi = i }
            }
            if (bi >= 0) { used[bi] = true; t.det = cand[bi]; t.hits++; t.miss = 0 } else t.miss++
        }
        tracks.removeAll { it.miss > MAX_MISS }
        for (i in cand.indices) if (!used[i]) tracks += Track(cand[i], 1, 0)
        return tracks.filter { it.miss == 0 && it.hits >= CONFIRM }.map { it.det }
    }

    private fun plausible(d: Det, vehicles: List<Det>, cam: Cam): Boolean {
        val person = d.cls == 0
        val cut = d.bottom >= cam.yb - 2f              // stopy zasłonięte maską – bardzo blisko
        val minScore = when {
            cut -> 0.65f
            person -> 0.5f
            else -> 0.45f
        } + if (night) 0.1f else 0f
        if (d.score < minScore) return false
        val dy = d.bottom - cam.yh
        if (dy < 2f) return false                       // „stoi” nad horyzontem – to nie jest ktoś na drodze

        val boxH = d.bottom - d.top
        val boxW = d.width
        if (boxW < 4f || boxH < 8f) return false
        if (!cut) {
            val z = cam.heightM * cam.f / dy            // odległość z punktu styku z drogą
            val mPerPx = z / cam.f
            val hM = boxH * mPerPx
            val wM = boxW * mPerPx
            val topCut = d.top <= 2f
            if (person) {
                if (hM > 2.3f || (!topCut && hM < 0.9f)) return false
                if (wM < 0.2f || wM > 1.3f) return false
                if (!topCut && boxH / boxW < 1.2f) return false
            } else {
                if (hM < 0.6f || hM > 2.4f || wM < 0.35f || wM > 2.2f) return false
            }
        }

        // w ramce auta: kierowca / pasażer albo auto wzięte za człowieka
        val area = boxW * boxH
        for (v in vehicles) {
            val ix = (minOf(d.right, v.right) - maxOf(d.left, v.left)).coerceAtLeast(0f)
            val iy = (minOf(d.bottom, v.bottom) - maxOf(d.top, v.top)).coerceAtLeast(0f)
            if (ix * iy / area < 0.6f) continue
            // wyjątek: pieszy przed autem stoi wyraźnie bliżej (niżej w obrazie)
            if (d.bottom > v.bottom + 0.04f * cam.h) continue
            return false
        }
        return true
    }

    companion object {
        const val CONFIRM = 3
        const val MAX_MISS = 2
    }
}
