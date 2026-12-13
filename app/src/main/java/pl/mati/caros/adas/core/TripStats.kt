package pl.mati.caros.adas.core

import kotlin.math.roundToInt

/** Statystyki jednej jazdy: dystans, czas, ostrzeżenia, odstęp, trzymanie pasa i ocena 0–100. */
class TripStats {

    var active = false
        private set
    var startWall = 0L
        private set
    var durationMs = 0L
        private set
    var distanceM = 0.0
        private set
    val counts = IntArray(Alert.values().size)

    private var hwSum = 0.0
    private var hwTime = 0L
    var minHeadway = Float.NaN
        private set
    private var laneTime = 0L
    private var laneOk = 0L
    private var lastT = -1L
    private var stillSince = -1L

    val km get() = distanceM / 1000.0
    fun count(a: Alert) = counts[a.ordinal]
    /** średni odstęp czasowy za autem (s) przy > 50 km/h, NaN gdy brak danych */
    val avgHeadway: Float get() = if (hwTime > 5000) (hwSum / hwTime).toFloat() else Float.NaN
    /** % czasu na środku pasa (> 25 cm od linii) przy > 50 km/h, NaN gdy brak danych */
    val lanePct: Float get() = if (laneTime > 10_000) laneOk * 100f / laneTime else Float.NaN

    /** Ocena 0–100: minus za FCW, za mały odstęp, zjazdy z pasa – w przeliczeniu na 10 km. */
    val score: Int
        get() {
            val norm = maxOf(km / 10.0, 1.0)
            var pen = (count(Alert.FCW) * 8 + count(Alert.HEADWAY) * 3 +
                (count(Alert.LDW_LEFT) + count(Alert.LDW_RIGHT)) * 2) / norm
            val hw = avgHeadway
            if (!hw.isNaN() && hw < 1.0f) pen += 10.0
            return (100 - pen).coerceIn(0.0, 100.0).roundToInt()
        }

    private fun reset(wall: Long) {
        active = true; startWall = wall; durationMs = 0L; distanceM = 0.0; counts.fill(0)
        hwSum = 0.0; hwTime = 0L; minHeadway = Float.NaN; laneTime = 0L; laneOk = 0L; stillSince = -1L
    }

    /** Jedna klatka. Zwraca true, gdy jazda właśnie się zakończyła (długi postój). */
    fun update(tMs: Long, wallMs: Long, kmh: Float?, st: AdasState): Boolean {
        val dt = if (lastT < 0) 0L else (tMs - lastT).coerceIn(0L, 1000L)
        lastT = tMs
        if (kmh == null) return false
        if (!active) {
            if (kmh > 5f) reset(wallMs) else return false
        }
        durationMs += dt
        distanceM += kmh / 3.6 * dt / 1000.0
        for (a in st.fired) counts[a.ordinal]++
        if (kmh > 50f) {
            st.lead?.headwayS?.let { hw ->
                hwSum += hw * dt; hwTime += dt
                if (minHeadway.isNaN() || hw < minHeadway) minHeadway = hw
            }
            val l = st.leftGapM; val r = st.rightGapM
            if (l != null && r != null) {
                laneTime += dt
                if (l > 0.25f && r > 0.25f) laneOk += dt
            }
        }
        if (kmh < 2f) {
            if (stillSince < 0) stillSince = tMs
            if (tMs - stillSince > END_STILL_MS) {
                durationMs -= (tMs - stillSince)      // końcowy postój nie wlicza się do jazdy
                active = false
                return true
            }
        } else stillSince = -1L
        return false
    }

    /** Zakończ jazdę ręcznie (np. ADAS zatrzymany). */
    fun end() { active = false; lastT = -1L }

    companion object { const val END_STILL_MS = 5 * 60_000L }
}
