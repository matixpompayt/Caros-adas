package pl.mati.caros.adas.core

import kotlin.math.abs

/**
 * Automatyczne ustawienie horyzontu z linii pasa.
 * Linie pasa na ziemi są równoległe; przy złym horyzoncie po przeliczeniu na ziemię zbiegają się
 * (horyzont za wysoko) albo rozchodzą (za nisko). Przesuwamy horyzont, aż będą równoległe
 * przez dłuższą chwilę na prostej.
 */
class AutoCalib {

    var running = false
        private set
    /** 0..1 */
    var progress = 0f
        private set
    /** wynik po zakończeniu (ułamek wysokości obrazu) */
    var result: Float? = null
        private set
    var hint = ""
        private set

    private var horizon = 0.48f
    private var good = 0
    private val last = ArrayDeque<Float>()

    fun start(currentHorizon: Float) {
        horizon = currentHorizon
        running = true
        progress = 0f
        result = null
        good = 0
        last.clear()
        hint = "Jedź prosto środkiem pasa"
    }

    fun cancel() { running = false; hint = "" }

    /**
     * Jedna klatka. Zwraca nowy horyzont do zastosowania od razu (albo null – bez zmian).
     * [speedKmh] null = nieznana (np. test z filmu) – wtedy nie blokujemy.
     */
    fun feed(lanes: LaneDetector.Result, speedKmh: Float?): Float? {
        if (!running) return null
        val l = lanes.left
        val r = lanes.right
        if (speedKmh != null && speedKmh < 30f) { hint = "Rusz – kalibracja od 30 km/h"; return null }
        if (l == null || r == null) { hint = "Szukam obu linii pasa…"; return null }
        if (abs(l.c) > 0.0012f || abs(r.c) > 0.0012f) { hint = "Zakręt – czekam na prostą"; return null }
        val width = r.a - l.a
        if (width < 2.4f || width > 4.6f) { hint = "Jedź środkiem pasa"; return null }

        // >0: linie rozchodzą się z odległością -> horyzont za nisko w obrazie (za duże y) -> w górę
        val d = r.b - l.b
        val step = (-d * 0.12f).coerceIn(-0.004f, 0.004f)
        horizon = (horizon + step).coerceIn(0.2f, 0.8f)

        if (abs(d) < 0.015f) good++ else good = (good - 2).coerceAtLeast(0)
        last.addLast(horizon)
        while (last.size > 40) last.removeFirst()
        progress = (good / NEED.toFloat()).coerceAtMost(1f)
        hint = "Jedź prosto środkiem pasa"
        if (good >= NEED) {
            result = last.average().toFloat()
            running = false
            hint = ""
            return result
        }
        return horizon
    }

    companion object { const val NEED = 60 }
}
