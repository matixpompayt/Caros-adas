package pl.mati.caros.adas

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import kotlin.math.roundToInt
import kotlin.reflect.KMutableProperty0

/** Panel ustawień + kalibracji w stylu CAR OS (wysuwany z prawej). */
@SuppressLint("UseSwitchCompatOrMaterialCode", "SetTextI18n")
class SettingsPanel(
    ctx: Context,
    private val p: Prefs,
    private val onChange: () -> Unit,
    private val onClose: () -> Unit,
) : ScrollView(ctx) {

    private val dp = resources.displayMetrics.density
    private val col = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(px(20), px(18), px(20), px(24))
    }
    private val tinted = ArrayList<View>()
    private val choices = ArrayList<() -> Unit>()
    private val syncs = ArrayList<() -> Unit>()

    /** akcje ustawiane przez ekran */
    var onPickVideo: () -> Unit = {}
    var onAutoCalib: () -> Unit = {}
    var onModelChange: () -> Unit = {}
    var onOpenRecordings: () -> Unit = {}
    var onShowLog: () -> Unit = {}
    var onSendSigns: () -> Unit = {}
    private val calibStatus = TextView(ctx).apply { setTextColor(Ui.MUTED); setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f); visibility = View.GONE }
    private val calibBtn = button(ctx, primary = false)
    private val detInfo = TextView(ctx).apply { setTextColor(Ui.DIM); setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f) }

    private val updStatus = TextView(ctx).apply { setTextColor(Ui.MUTED); setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f); typeface = Ui.BODY }
    private val updBar = android.widget.ProgressBar(ctx, null, android.R.attr.progressBarStyleHorizontal).apply { max = 1000; visibility = View.GONE }
    private val updMain = button(ctx, primary = true)
    private val updSecond = button(ctx, primary = false).apply { visibility = View.GONE }
    private val updListener: (UpdateManager.State) -> Unit = { renderUpdate(it) }

    init {
        isVerticalScrollBarEnabled = false
        background = round(Ui.PANEL, 26f, Ui.BORDER)
        addView(col)

        val top = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        top.addView(TextView(ctx).apply {
            text = "ADAS"; typeface = Ui.NUM; setTextColor(Ui.TEXT); setTextSize(TypedValue.COMPLEX_UNIT_SP, 30f)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        top.addView(TextView(ctx).apply {
            text = "Gotowe"; typeface = Ui.MEDIUM; gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setPadding(px(20), 0, px(20), 0)
            setOnClickListener { onClose() }
            tinted += this
        }, LinearLayout.LayoutParams(-2, px(44)))
        col.addView(top)

        section("Obraz z kamery", "Auto: kamera USB, gdy jest podłączona – inaczej tylna kamera telefonu.") {
            choice(it, listOf("auto" to "Auto", "usb" to "Kamera USB", "phone" to "Telefon"), { p.source }, { v -> p.source = v })
            it.addView(button(context, primary = false).apply {
                text = "Test z filmu…"; setOnClickListener { onPickVideo() }
                tinted += this
            }, LinearLayout.LayoutParams(-1, px(48)).apply { topMargin = px(10); bottomMargin = px(4) })
        }
        section("Kalibracja kamery", "Automatycznie: jedź prosto środkiem pasa (od 30 km/h) – maska i horyzont ustawią się same. Ręcznie: prowadnice (pas 3,5 m i 5/10/20/30 m) mają się pokryć z drogą.") {
            calibBtn.text = "Automatyczna kalibracja"
            calibBtn.setOnClickListener { onAutoCalib() }
            tinted += calibBtn
            it.addView(calibBtn, LinearLayout.LayoutParams(-1, px(48)).apply { topMargin = px(10) })
            it.addView(calibStatus, LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(6) })
            slider(it, "Horyzont", p::horizon, 0.25f, 0.75f, 0.005f) { v -> "${(v * 100).roundToInt()}%" }
            slider(it, "Początek maski", p::bonnet, 0.55f, 1.0f, 0.005f) { v -> "${(v * 100).roundToInt()}%" }
            slider(it, "Kąt widzenia (poziomo)", p::hfov, 50f, 160f, 1f) { v -> "${v.roundToInt()}°" }
            toggle(it, "Kąt widzenia automatycznie (z kresek i prędkości)", p::autoFov)
            toggle(it, "Krawędź maski automatycznie (w dzień, od 30 km/h)", p::autoBonnet)
            slider(it, "Wysokość kamery", p::camHeight, 0.8f, 2.2f, 0.01f) { v -> "${(v * 100).roundToInt()} cm" }
            slider(it, "Przesunięcie kamery (+ w prawo)", p::camOffset, -0.6f, 0.6f, 0.01f) { v -> "${(v * 100).roundToInt()} cm" }
        }
        section("Ostrzeżenia", null) {
            toggle(it, "Ostrzeżenia włączone (dźwięk, głos, komunikaty) – wyłączone: kamera dalej nagrywa", p::alerts)
            toggle(it, "Ostrzeganie przed kolizją", p::fcw)
            slider(it, "Czułość – czas do zderzenia", p::fcwTtc, 1.2f, 3.5f, 0.1f) { v -> String.format("%.1f s", v).replace('.', ',') }
            toggle(it, "Pilnowanie pasa", p::ldw)
            toggle(it, "Cisza przy celowej zmianie pasa", p::smartLaneChange)
            slider(it, "Pilnowanie pasa od", p::ldwMinKmh, 30f, 100f, 5f) { v -> "${v.roundToInt()} km/h" }
            toggle(it, "Ostrzeżenie o odstępie", p::headway)
            toggle(it, "Piesi i rowerzyści", p::pedestrians)
            toggle(it, "Ktoś wjeżdża przed ciebie", p::cutIn)
            toggle(it, "Auto przed tobą ruszyło", p::stopGo)
            toggle(it, "Przypomnij „Ruszaj”, gdy dalej stoisz", p::goReminder)
            toggle(it, "Zielone światło – ruszaj", p::greenLight)
        }
        section("Znaki", "Kamera czyta ograniczenia prędkości, teren zabudowany, autostradę/ekspresową, strefy i koniec ograniczenia. Znak z liczbą obowiązuje do skrzyżowania (skręt).") {
            toggle(it, "Rozpoznawanie znaków (ograniczenia, teren zabudowany)", p::signs)
            toggle(it, "Mów nowe ograniczenie", p::announceLimit)
            toggle(it, "Zbieraj zdjęcia znaków ostrzegawczych (do nauki „Uwaga piesi”)", p::collectSigns)
            it.addView(button(context, primary = false).apply {
                text = "Wyślij zebrane znaki…"; setOnClickListener { onSendSigns() }
            }, LinearLayout.LayoutParams(-1, px(48)).apply { topMargin = px(8) })
            toggle(it, "Ostrzegaj przy przekroczeniu", p::speeding)
            slider(it, "Tolerancja", p::speedTol, 0f, 20f, 5f) { v -> "+${v.roundToInt()} km/h" }
            toggle(it, "Znak STOP", p::stopSign)
        }
        section("Droga", "Zakręty z kształtu linii pasa (promień i bezpieczna prędkość), wysepki (kreskowanie i znak C-9/C-10), ronda (C-12) i przejścia dla pieszych (zebra i znak D-6). Niebieskie znaki kamera rozpoznaje dopiero z bliska.") {
            toggle(it, "Zakręty – ostrzegaj, gdy za szybko", p::curves)
            slider(it, "Tolerancja na zakręcie", p::curveTol, 0f, 20f, 5f) { v -> "+${v.roundToInt()} km/h" }
            toggle(it, "Wysepki i ronda", p::islands)
            toggle(it, "Przejścia dla pieszych", p::crosswalks)
        }
        section("Nagrania", "ADAS nagrywa obraz z kamery w pętli do pamięci radia – najstarsze pliki kasują się same. Klip blokowany przed nadpisaniem przy zdarzeniach albo przyciskiem ●.") {
            toggle(it, "Nagrywaj w pętli do pamięci radia", p::phoneRecord) { Pipeline.applyRecording() }
            toggle(it, "Prędkość na nagraniu (i kalibracja ADAS)", p::recStamp)
            slider(it, "Długość pliku", p::segmentMin, 1f, 10f, 1f) { v -> "${v.roundToInt()} min" }
            slider(it, "Miejsce na pętlę w radiu", p::loopGb, 1f, 32f, 1f) { v -> "${v.roundToInt()} GB" }
            toggle(it, "Zapisz klip przy ostrzeżeniu o kolizji", p::lockOnCollision)
            toggle(it, "Zapisz klip przy mocnym hamowaniu / uderzeniu", p::lockOnBrake)
            it.addView(button(context, primary = false).apply {
                text = "Nagrania…"; setOnClickListener { onOpenRecordings() }
                tinted += this
            }, LinearLayout.LayoutParams(-1, px(48)).apply { topMargin = px(10); bottomMargin = px(4) })
        }
        section("Tryb nocny", "Po zmroku wyższe progi pewności, a słabo wykryte auto liczy się tylko, gdy widać jego czerwone światła.") {
            choice(it, listOf("auto" to "Auto", "on" to "Zawsze", "off" to "Wyłączony"), { p.nightMode }, { v -> p.nightMode = v })
        }
        section("Wykrywanie", "Dokładny (EfficientDet) lepiej widzi daleko i światła, ale potrzebuje GPU. Auto wybiera sam.") {
            choice(it, listOf("auto" to "Auto", "fast" to "Szybki", "accurate" to "Dokładny"), { p.model }, { v -> p.model = v; onModelChange() })
            toggle(it, "Używaj GPU", p::gpu) { onModelChange() }
            it.addView(detInfo, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = px(4) })
        }
        section("Inne", null) {
            toggle(it, "Komunikaty głosowe", p::voice)
            toggle(it, "Tryb diagnostyczny", p::showDebug)
        }
        section("Aktualizacje", null) { card ->
            card.addView(TextView(context).apply {
                text = "CAR OS ADAS ${UpdateManager.currentVersion}"; typeface = Ui.NUM; setTextColor(Ui.TEXT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f); setPadding(0, px(6), 0, 0)
            })
            card.addView(updStatus, LinearLayout.LayoutParams(-1, -2))
            card.addView(updBar, LinearLayout.LayoutParams(-1, px(6)).apply { topMargin = px(8) })
            val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            row.addView(updMain, LinearLayout.LayoutParams(0, px(48), 1f))
            row.addView(updSecond, LinearLayout.LayoutParams(-2, px(48)).apply { leftMargin = px(10) })
            card.addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(10) })
            toggle(card, "Sprawdzaj automatycznie", p::autoUpdate)
            card.addView(button(context, primary = false).apply {
                text = "Log błędów…"; setOnClickListener { onShowLog() }
            }, LinearLayout.LayoutParams(-1, px(48)).apply { topMargin = px(10) })
        }
        UpdateManager.addListener(updListener)
        applyAccent()
    }

    fun release() { UpdateManager.removeListener(updListener) }

    /** odśwież suwaki po zmianie z zewnątrz (np. autokalibracja) */
    fun refreshValues() { syncs.forEach { it() } }

    fun setDetectorInfo(s: String) { detInfo.text = "Teraz: $s" }

    /** postęp autokalibracji; null = nie działa */
    fun setCalib(progress: Float?, hint: String, result: String? = null) {
        if (progress == null) {
            calibBtn.text = "Automatyczna kalibracja"
            calibStatus.visibility = if (result != null) View.VISIBLE else View.GONE
            calibStatus.text = result ?: ""
            calibStatus.setTextColor(Ui.accent)
        } else {
            calibBtn.text = "Przerwij kalibrację"
            calibStatus.visibility = View.VISIBLE
            calibStatus.setTextColor(Ui.MUTED)
            calibStatus.text = "${(progress * 100).roundToInt()}% · $hint"
        }
    }

    private fun renderUpdate(s: UpdateManager.State) {
        val ctx = context
        updBar.visibility = View.GONE
        updSecond.visibility = View.GONE
        updMain.isEnabled = true
        when (s) {
            is UpdateManager.State.Idle -> { updStatus.text = "Kanał: GitHub Releases"; updMain.text = "Sprawdź aktualizacje"; updMain.setOnClickListener { UpdateManager.check() } }
            is UpdateManager.State.Checking -> { updStatus.text = "Sprawdzam…"; updMain.text = "Sprawdzam…"; updMain.isEnabled = false }
            is UpdateManager.State.UpToDate -> { updStatus.text = "Masz najnowszą wersję"; updMain.text = "Sprawdź ponownie"; updMain.setOnClickListener { UpdateManager.check() } }
            is UpdateManager.State.Error -> { updStatus.text = s.message; updMain.text = "Spróbuj ponownie"; updMain.setOnClickListener { UpdateManager.check() } }
            is UpdateManager.State.Available -> {
                val mb = if (s.r.sizeBytes > 0) String.format(" · %.1f MB", s.r.sizeBytes / 1048576f).replace('.', ',') else ""
                updStatus.text = "Dostępna ${s.r.name}$mb" + (if (s.r.notes.isNotBlank()) "\n" + s.r.notes.take(300) else "")
                updMain.text = "Pobierz i zainstaluj"; updMain.setOnClickListener { UpdateManager.download(ctx) }
            }
            is UpdateManager.State.Downloading -> {
                updStatus.text = "Pobieranie ${s.r.name}… ${(s.progress * 100).roundToInt()}%"
                updBar.visibility = View.VISIBLE; updBar.progress = (s.progress * 1000).roundToInt()
                updMain.text = "Pobieranie…"; updMain.isEnabled = false
                updSecond.visibility = View.VISIBLE; updSecond.text = "Anuluj"; updSecond.setOnClickListener { UpdateManager.cancel() }
            }
            is UpdateManager.State.Ready -> {
                updStatus.text = "Pobrano ${s.r.name} – gotowa do instalacji"
                updMain.text = "Zainstaluj"; updMain.setOnClickListener { UpdateManager.install(ctx) }
            }
        }
    }

    /** po zmianie akcentu z CAR OS */
    fun applyAccent() {
        val a = Ui.accent
        updBar.progressTintList = ColorStateList.valueOf(a)
        updBar.progressBackgroundTintList = ColorStateList.valueOf(Ui.TRACK)
        updMain.background = round(a, 24f, null); updMain.setTextColor(Ui.BG)
        updSecond.background = round(Ui.alpha(a, 0.16f), 24f, null); updSecond.setTextColor(a)
        choices.forEach { it() }
        val acc = ColorStateList.valueOf(a)
        for (v in tinted) when (v) {
            is SeekBar -> { v.progressTintList = acc; v.thumbTintList = acc; v.progressBackgroundTintList = ColorStateList.valueOf(Ui.TRACK) }
            is Switch -> {
                val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
                v.thumbTintList = ColorStateList(states, intArrayOf(a, Ui.MUTED))
                v.trackTintList = ColorStateList(states, intArrayOf(Ui.alpha(a, 0.45f), Ui.TRACK))
            }
            is TextView -> { v.setTextColor(a); v.background = round(Ui.alpha(a, 0.16f), 22f, null) }
        }
    }

    private fun section(title: String, hint: String?, body: (LinearLayout) -> Unit) {
        col.addView(TextView(context).apply {
            text = title; typeface = Ui.MEDIUM; setTextColor(Ui.MUTED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(px(6), px(22), 0, px(8))
        })
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = round(Ui.CARD, 22f, Ui.BORDER)
            setPadding(px(18), px(10), px(18), px(12))
        }
        if (hint != null) card.addView(TextView(context).apply {
            text = hint; typeface = Ui.BODY; setTextColor(Ui.DIM); setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, px(4), 0, px(4))
        })
        body(card)
        col.addView(card)
    }

    private fun slider(
        parent: LinearLayout, label: String, prop: KMutableProperty0<Float>,
        min: Float, max: Float, step: Float, fmt: (Float) -> String,
    ) {
        val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.BOTTOM }
        row.addView(TextView(context).apply {
            text = label; typeface = Ui.BODY; setTextColor(Ui.TEXT2); setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        val value = TextView(context).apply { typeface = Ui.NUM; setTextColor(Ui.TEXT); setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f) }
        row.addView(value)
        value.text = fmt(prop.get())
        val steps = ((max - min) / step).roundToInt()
        val sb = SeekBar(context).apply {
            this.max = steps
            progress = ((prop.get() - min) / step).roundToInt().coerceIn(0, steps)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, pr: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    val v = min + pr * step
                    prop.set(v); value.text = fmt(v); onChange()
                }
                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) {}
            })
        }
        tinted += sb
        syncs += {
            sb.progress = ((prop.get() - min) / step).roundToInt().coerceIn(0, steps)
            value.text = fmt(prop.get())
        }
        parent.addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(12) })
        parent.addView(sb, LinearLayout.LayoutParams(-1, px(40)))
    }

    private fun toggle(parent: LinearLayout, label: String, prop: KMutableProperty0<Boolean>, extra: (() -> Unit)? = null) {
        val sw = Switch(context).apply {
            text = label; typeface = Ui.BODY; setTextColor(Ui.TEXT); setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            gravity = Gravity.CENTER_VERTICAL
            isChecked = prop.get()
            setOnCheckedChangeListener { _, c -> prop.set(c); onChange(); extra?.invoke() }
        }
        tinted += sw
        parent.addView(sw, LinearLayout.LayoutParams(-1, px(56)))
    }

    private fun label(parent: LinearLayout, s: String) {
        parent.addView(TextView(context).apply {
            text = s; typeface = Ui.BODY; setTextColor(Ui.TEXT2); setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setPadding(0, px(12), 0, 0)
        })
    }

    private fun choice(parent: LinearLayout, opts: List<Pair<String, String>>, get: () -> String, put: (String) -> Unit) {
        val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, px(10), 0, px(4)) }
        val views = opts.map { (key, label) ->
            TextView(context).apply {
                text = label; typeface = Ui.MEDIUM; gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setOnClickListener { put(key); choices.forEach { it() }; onChange() }
            }.also { row.addView(it, LinearLayout.LayoutParams(0, px(44), 1f).apply { if (key != opts.first().first) leftMargin = px(8) }) } to key
        }
        choices += {
            val cur = get()
            for ((v, key) in views) {
                val on = key == cur
                v.background = round(if (on) Ui.alpha(Ui.accent, 0.18f) else Ui.TRACK, 22f, if (on) Ui.accent else null)
                v.setTextColor(if (on) Ui.accent else Ui.TEXT2)
            }
        }
        parent.addView(row, LinearLayout.LayoutParams(-1, -2))
    }

    private fun button(ctx: Context, primary: Boolean) = TextView(ctx).apply {
        typeface = Ui.MEDIUM; gravity = Gravity.CENTER
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        setPadding(px(20), 0, px(20), 0)
        if (!primary) setTextColor(Ui.accent)
    }

    private fun round(color: Int, r: Float, border: Int?) = GradientDrawable().apply {
        setColor(color); cornerRadius = r * dp
        if (border != null) setStroke(px(1), border)
    }

    private fun px(v: Int) = (v * dp).roundToInt()
}
