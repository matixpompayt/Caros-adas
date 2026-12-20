package pl.mati.caros.adas

import android.content.Context
import pl.mati.caros.adas.core.AdasConfig
import pl.mati.caros.adas.core.Cam
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty

class Prefs(ctx: Context) {
    private val sp = ctx.getSharedPreferences("adas", Context.MODE_PRIVATE)

    private fun f(key: String, def: Float) = object : ReadWriteProperty<Any, Float> {
        override fun getValue(thisRef: Any, property: KProperty<*>) = sp.getFloat(key, def)
        override fun setValue(thisRef: Any, property: KProperty<*>, value: Float) { sp.edit().putFloat(key, value).apply() }
    }

    private fun b(key: String, def: Boolean) = object : ReadWriteProperty<Any, Boolean> {
        override fun getValue(thisRef: Any, property: KProperty<*>) = sp.getBoolean(key, def)
        override fun setValue(thisRef: Any, property: KProperty<*>, value: Boolean) { sp.edit().putBoolean(key, value).apply() }
    }

    // kalibracja
    var horizon by f("horizon", 0.48f)      // linia horyzontu (ułamek wysokości obrazu)
    var bonnet by f("bonnet", 0.92f)        // gdzie zaczyna się maska
    var hfov by f("hfov", 100f)             // poziomy kąt widzenia kamery [°]
    /** kąt widzenia liczony sam z ruchu kresek i prędkości z auta */
    var autoFov by b("autoFov", true)
    var autoBonnet by b("autoBonnet", true)
    /** ostrzeżenia (dźwięk, głos, komunikaty) – wyłączane kafelkiem w CAR OS; nagrywanie działa dalej */
    var alerts by b("alerts", true)
    /** zapisuj zdjęcia mijanych znaków ostrzegawczych (do nauki rozpoznawania) */
    var collectSigns by b("collectSigns", true)
    var camHeight by f("camHeight", 1.35f)  // wysokość kamery nad drogą [m]
    var camOffset by f("camOffset", 0f)     // przesunięcie kamery w prawo od środka auta [m]

    // funkcje
    var fcw by b("fcw", true)
    var fcwTtc by f("fcwTtc", 2.2f)
    var ldw by b("ldw", true)
    var ldwMinKmh by f("ldwMinKmh", 60f)
    var headway by b("headway", true)
    var pedestrians by b("ped", true)
    var stopGo by b("stopGo", true)
    var voice by b("voice", true)
    var showDebug by b("debug", false)
    var autoUpdate by b("autoUpdate", true)
    var greenLight by b("greenLight", true)
    var smartLaneChange by b("smartLaneChange", true)
    var cutIn by b("cutIn", true)
    /** rozpoznawanie znaków ograniczenia prędkości z kamery */
    var signs by b("signs", true)
    var announceLimit by b("announceLimit", true)
    var speeding by b("speeding", true)
    var speedTol by f("speedTol", 10f)
    var stopSign by b("stopSign", true)
    var curves by b("curves", true)
    /** na nagraniu w radiu: prędkość i kalibracja ADAS */
    var recStamp by b("recStamp", true)
    var curveTol by f("curveTol", 10f)
    var islands by b("islands", true)
    var crosswalks by b("crosswalks", true)
    /** blokuj klip na karcie kamerki przy ostrzeżeniu o kolizji / wjeżdżaniu */
    var lockOnCollision by b("lockOnCollision", true)
    /** blokuj klip przy mocnym hamowaniu / uderzeniu */
    var lockOnBrake by b("lockOnBrake", true)
    /** nagrywanie w pętli z kamery telefonu */
    var phoneRecord by b("phoneRecord", true)
    var segmentMin by f("segmentMin", 3f)
    var loopGb by f("loopGb", 4f)
    var goReminder by b("goReminder", true)

    /** tryb nocny: "auto" (z jasności obrazu), "on", "off" */
    var nightMode: String
        get() = sp.getString("nightMode", "auto") ?: "auto"
        set(v) { sp.edit().putString("nightMode", v).apply() }
    var gpu by b("gpu", true)
    /** prędkość w teście z filmu [km/h] */
    var testSpeed by f("testSpeed", 80f)

    /** model detekcji: "auto", "fast" (SSD), "accurate" (EfficientDet) */
    var model: String
        get() = sp.getString("model", "auto") ?: "auto"
        set(v) { sp.edit().putString("model", v).apply() }

    /** źródło obrazu: "auto" (USB gdy podłączona, inaczej telefon), "usb", "phone" */
    var source: String
        get() = sp.getString("source", "auto") ?: "auto"
        set(v) { sp.edit().putString("source", v).apply() }

    var accent: Int
        get() = sp.getInt("accent", Ui.DEFAULT_ACCENT)
        set(v) { sp.edit().putInt("accent", v).apply() }

    fun cam(w: Int, h: Int, horizonOverride: Float? = null) = Cam(w, h, hfov, horizonOverride ?: horizon, bonnet, camHeight, camOffset)

    fun config() = AdasConfig(
        fcw = fcw, fcwTtc = fcwTtc, ldw = ldw, ldwMinKmh = ldwMinKmh,
        headway = headway, pedestrians = pedestrians, stopGo = stopGo, greenLight = greenLight, smartLaneChange = smartLaneChange,
        cutIn = cutIn, goReminder = goReminder,
        speeding = speeding && signs, speedTol = speedTol.toInt(), stopSign = stopSign,
        curves = curves, curveTol = curveTol.toInt(), islands = islands, crosswalks = crosswalks,
    )
}
