package pl.mati.caros.adas

import android.content.Context
import android.content.Intent
import org.json.JSONArray
import org.json.JSONObject
import pl.mati.caros.adas.core.AdasState
import pl.mati.caros.adas.core.Alert
import pl.mati.caros.adas.core.TripStats

/**
 * Zapis jazd (ostatnie 30) i wysyłka do CAR OS:
 * broadcast  pl.mati.caros.adas.TRIPS  z extra "json" = {"trips":[ {...}, ... ]} (najnowsza pierwsza,
 * trwająca jazda ma "current": true). Wysyłane co ~10 s w czasie jazdy i po jej końcu.
 */
class TripRecorder(private val ctx: Context) {

    private val sp = ctx.getSharedPreferences("trips", Context.MODE_PRIVATE)
    private val stats = TripStats()
    private var lastSent = 0L

    /** wątek analizy */
    fun update(tMs: Long, kmh: Float?, st: AdasState) {
        val ended = stats.update(tMs, System.currentTimeMillis(), kmh, st)
        if (ended) { save(); send(); return }
        if (stats.active && tMs - lastSent > 10_000) { lastSent = tMs; send() }
    }

    /** ADAS się zatrzymuje – zamknij bieżącą jazdę */
    fun finish() {
        if (!stats.active) return
        stats.end()
        save()
        send()
    }

    private fun save() {
        if (stats.km < 0.3) return
        val arr = history()
        val out = JSONArray().put(toJson(false))
        for (i in 0 until minOf(arr.length(), MAX - 1)) out.put(arr.getJSONObject(i))
        sp.edit().putString("history", out.toString()).apply()
    }

    private fun history(): JSONArray = try { JSONArray(sp.getString("history", "[]")) } catch (_: Exception) { JSONArray() }

    fun json(): String {
        val arr = JSONArray()
        if (stats.active && stats.km >= 0.05) arr.put(toJson(true))
        val h = history()
        for (i in 0 until h.length()) arr.put(h.getJSONObject(i))
        return JSONObject().put("trips", arr).toString()
    }

    fun send() {
        try {
            ctx.sendBroadcast(Intent(ACTION).setPackage(CAROS).putExtra("json", json()))
        } catch (_: Exception) {}
    }

    private fun toJson(current: Boolean) = JSONObject().apply {
        put("start", stats.startWall)
        put("durS", stats.durationMs / 1000)
        put("km", Math.round(stats.km * 10) / 10.0)
        put("score", stats.score)
        put("fcw", stats.count(Alert.FCW))
        put("ldw", stats.count(Alert.LDW_LEFT) + stats.count(Alert.LDW_RIGHT))
        put("headway", stats.count(Alert.HEADWAY))
        put("ped", stats.count(Alert.PEDESTRIAN))
        put("green", stats.count(Alert.GREEN_LIGHT))
        put("moved", stats.count(Alert.LEAD_MOVED))
        put("avgHw", stats.avgHeadway.let { if (it.isNaN()) -1.0 else Math.round(it * 10) / 10.0 })
        put("minHw", stats.minHeadway.let { if (it.isNaN()) -1.0 else Math.round(it * 10) / 10.0 })
        put("lanePct", stats.lanePct.let { if (it.isNaN()) -1 else Math.round(it) })
        put("current", current)
    }

    companion object {
        const val ACTION = "pl.mati.caros.adas.TRIPS"
        const val CAROS = "pl.mati.carlauncher"
        private const val MAX = 30
    }
}
