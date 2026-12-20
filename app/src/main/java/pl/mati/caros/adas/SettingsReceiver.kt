package pl.mati.caros.adas

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import org.json.JSONObject

/**
 * Ustawienia ADAS z CAR OS (działa też, gdy ADAS nie jest uruchomiony).
 *  - pl.mati.caros.adas.GET_SETTINGS  → odpowiedź
 *  - pl.mati.caros.adas.SET_SETTINGS  z extras (klucze jak w [KEYS_BOOL] / [KEYS_FLOAT] / [KEYS_STR]) → zapis + odpowiedź
 * Odpowiedź: broadcast pl.mati.caros.adas.SETTINGS do CAR OS z extra "json".
 */
class SettingsReceiver : BroadcastReceiver() {

    override fun onReceive(ctx: Context, i: Intent) {
        val p = if (Pipeline.isInit) Pipeline.prefs else Prefs(ctx)
        when (i.action) {
            LOCK -> { if (Pipeline.isInit && Pipeline.running) Pipeline.lockClip("przycisk") ; return }
            GET_RECORDINGS -> {
                if (Pipeline.isInit && Pipeline.running) Pipeline.sendRecordings()
                else try { ctx.sendBroadcast(Intent(Pipeline.RECORDINGS_ACTION).setPackage(TripRecorder.CAROS).putExtra("json", "{\"available\":false}")) } catch (_: Exception) {}
                return
            }
        }
        if (i.action == SET) {
            val ex = i.extras
            if (ex != null) {
                for (k in KEYS_BOOL) if (ex.containsKey(k)) setBool(p, k, ex.getBoolean(k))
                for (k in KEYS_FLOAT) if (ex.containsKey(k)) setFloat(p, k, ex.getFloat(k))
                for (k in KEYS_STR) if (ex.containsKey(k)) ex.getString(k)?.let { setStr(p, k, it) }
                if (Pipeline.isInit) {
                    if (ex.containsKey("model")) Pipeline.reloadDetector()
                    Pipeline.settingsChanged()
                }
            }
        }
        send(ctx, p)
    }

    private fun setBool(p: Prefs, k: String, v: Boolean) = when (k) {
        "fcw" -> p.fcw = v
        "ldw" -> p.ldw = v
        "smartLaneChange" -> p.smartLaneChange = v
        "headway" -> p.headway = v
        "pedestrians" -> p.pedestrians = v
        "cutIn" -> p.cutIn = v
        "stopGo" -> p.stopGo = v
        "goReminder" -> p.goReminder = v
        "greenLight" -> p.greenLight = v
        "voice" -> p.voice = v
        "gpu" -> p.gpu = v
        "lockOnCollision" -> p.lockOnCollision = v
        "lockOnBrake" -> p.lockOnBrake = v
        "phoneRecord" -> { p.phoneRecord = v; if (Pipeline.isInit) Pipeline.applyRecording(); Unit }
        "signs" -> p.signs = v
        "announceLimit" -> p.announceLimit = v
        "speeding" -> p.speeding = v
        "stopSign" -> p.stopSign = v
        "curves" -> p.curves = v
        "recStamp" -> p.recStamp = v
        "autoFov" -> p.autoFov = v
        "autoBonnet" -> p.autoBonnet = v
        "alerts" -> p.alerts = v
        "collectSigns" -> p.collectSigns = v
        "islands" -> p.islands = v
        "crosswalks" -> p.crosswalks = v
        else -> {}
    }

    private fun setFloat(p: Prefs, k: String, v: Float) = when (k) {
        "fcwTtc" -> p.fcwTtc = v.coerceIn(1.2f, 3.5f)
        "ldwMinKmh" -> p.ldwMinKmh = v.coerceIn(30f, 100f)
        "speedTol" -> p.speedTol = v.coerceIn(0f, 20f)
        "curveTol" -> p.curveTol = v.coerceIn(0f, 20f)
        "segmentMin" -> p.segmentMin = v.coerceIn(1f, 10f)
        "loopGb" -> p.loopGb = v.coerceIn(1f, 32f)
        else -> {}
    }

    private fun setStr(p: Prefs, k: String, v: String) = when (k) {
        "nightMode" -> if (v in listOf("auto", "on", "off")) p.nightMode = v else {}
        "model" -> if (v in listOf("auto", "fast", "accurate")) p.model = v else {}
        "source" -> if (v in listOf("auto", "usb", "phone")) p.source = v else {}
        else -> {}
    }

    companion object {
        const val GET = "pl.mati.caros.adas.GET_SETTINGS"
        const val SET = "pl.mati.caros.adas.SET_SETTINGS"
        const val REPLY = "pl.mati.caros.adas.SETTINGS"
        const val LOCK = "pl.mati.caros.adas.LOCK"
        const val GET_RECORDINGS = "pl.mati.caros.adas.GET_RECORDINGS"
        val KEYS_BOOL = listOf("fcw", "ldw", "smartLaneChange", "headway", "pedestrians", "cutIn", "stopGo", "goReminder", "greenLight", "voice", "gpu", "lockOnCollision", "lockOnBrake", "phoneRecord", "signs", "announceLimit", "speeding", "stopSign", "curves", "islands", "crosswalks", "recStamp", "autoFov", "autoBonnet", "collectSigns", "alerts")
        val KEYS_FLOAT = listOf("fcwTtc", "ldwMinKmh", "speedTol", "segmentMin", "loopGb", "curveTol")
        val KEYS_STR = listOf("nightMode", "model", "source")

        fun send(ctx: Context, p: Prefs) {
            val j = JSONObject()
                .put("fcw", p.fcw).put("ldw", p.ldw).put("smartLaneChange", p.smartLaneChange)
                .put("headway", p.headway).put("pedestrians", p.pedestrians).put("cutIn", p.cutIn)
                .put("stopGo", p.stopGo).put("goReminder", p.goReminder).put("greenLight", p.greenLight)
                .put("voice", p.voice).put("gpu", p.gpu)
                .put("lockOnCollision", p.lockOnCollision).put("lockOnBrake", p.lockOnBrake)
                .put("phoneRecord", p.phoneRecord).put("segmentMin", p.segmentMin.toDouble()).put("loopGb", p.loopGb.toDouble())
                .put("signs", p.signs).put("announceLimit", p.announceLimit).put("speeding", p.speeding)
                .put("speedTol", p.speedTol.toDouble()).put("stopSign", p.stopSign)
                .put("recStamp", p.recStamp).put("autoFov", p.autoFov).put("autoBonnet", p.autoBonnet).put("collectSigns", p.collectSigns).put("alerts", p.alerts).put("hfov", p.hfov.toDouble()).put("curves", p.curves).put("curveTol", p.curveTol.toDouble()).put("islands", p.islands).put("crosswalks", p.crosswalks)
                .put("fcwTtc", p.fcwTtc.toDouble()).put("ldwMinKmh", p.ldwMinKmh.toDouble())
                .put("nightMode", p.nightMode).put("model", p.model).put("source", p.source)
            try {
                ctx.sendBroadcast(Intent(REPLY).setPackage(TripRecorder.CAROS).putExtra("json", j.toString()))
            } catch (_: Exception) {}
        }
    }
}
