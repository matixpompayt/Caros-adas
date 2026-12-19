package pl.mati.caros.adas

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.result.contract.ActivityResultContracts
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.roundToInt
import androidx.camera.view.PreviewView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

/**
 * Ekran ADAS: podgląd kamery z nakładką i ustawienia. Sama analiza działa w usłudze w tle ([AdasService] +
 * [Pipeline]) – ten ekran tylko się do niej podpina. Otwarty samodzielnie uruchamia ADAS na czas, gdy jest widoczny;
 * uruchomiony przez CAR OS ADAS zostaje w tle po zamknięciu ekranu.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var prefs: Prefs
    private lateinit var root: FrameLayout
    private lateinit var camContainer: FrameLayout
    private lateinit var overlay: OverlayView
    private lateinit var panel: SettingsPanel
    private lateinit var gear: GearButton
    private var sideButtons: List<View> = emptyList()
    private lateinit var surface: SurfaceView
    private lateinit var previewView: PreviewView
    private lateinit var videoView: ImageView
    private lateinit var testBar: LinearLayout
    private lateinit var testSpeedText: TextView
    private lateinit var testPause: TextView
    private var calibResult: String? = null

    private val pickVideo = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
            if (panel.visibility == View.VISIBLE) togglePanel()
            Pipeline.startVideo(this, uri)
        }
    }

    private val viewer = object : Pipeline.Viewer {
        override fun onFrame(f: OverlayView.Frame) {
            overlay.frame = f
            overlay.postInvalidate()
        }

        override fun onStatus(s: String) {
            overlay.status = s
            overlay.invalidate()
        }

        override fun onNotice(s: String) {
            overlay.notice = s
            overlay.invalidate()
            overlay.postDelayed({ if (overlay.notice == s) { overlay.notice = ""; overlay.invalidate() } }, 4000)
        }

        override fun onVideoFrame(b: android.graphics.Bitmap) {
            runOnUiThread { videoView.setImageBitmap(b) }
        }

        override fun onCalib(progress: Float, hint: String, done: Boolean) {
            if (done) {
                calibResult = if (progress >= 1f) "Ustawione: maska ${(prefs.bonnet * 100).roundToInt()}% · horyzont ${(prefs.horizon * 100).roundToInt()}%" else null
                panel.setCalib(null, "", calibResult)
                panel.refreshValues()
                overlay.calibCam = prefs.cam(Pipeline.FRAME_W, Pipeline.FRAME_H)
                overlay.notice = calibResult ?: ""
                overlay.postDelayed({ if (overlay.notice == calibResult) { overlay.notice = ""; overlay.invalidate() } }, 5000)
            } else {
                panel.setCalib(progress, hint)
                overlay.notice = "Kalibracja ${(progress * 100).roundToInt()}% · $hint"
            }
            overlay.invalidate()
        }

        override fun onSource(active: String) {
            val usb = active == "usb"
            val vid = active == "video" || active == "fv"   // obraz rysowany jako bitmapa
            surface.visibility = if (usb) View.VISIBLE else View.GONE
            previewView.visibility = if (active == "phone") View.VISIBLE else View.GONE
            videoView.visibility = if (vid) View.VISIBLE else View.GONE
            testBar.visibility = if (active == "video") View.VISIBLE else View.GONE
            if (!vid) videoView.setImageDrawable(null)
            overlay.fillCrop = active == "phone"
            if (active.isEmpty()) overlay.frame = null
            overlay.invalidate()
        }
    }

    // ------------------------------------------------------------ UI

    private fun buildUi(): View {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        Pipeline.init(this)
        prefs = Pipeline.prefs
        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        camContainer = FrameLayout(this)
        root.addView(camContainer, FrameLayout.LayoutParams(-1, -1))
        surface = SurfaceView(this)
        surface.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(h: SurfaceHolder) { Pipeline.setUsbSurface(h.surface) }
            override fun surfaceChanged(h: SurfaceHolder, format: Int, width: Int, height: Int) {}
            override fun surfaceDestroyed(h: SurfaceHolder) { Pipeline.setUsbSurface(null) }
        })
        camContainer.addView(surface, FrameLayout.LayoutParams(-1, -1))
        previewView = PreviewView(this).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            visibility = View.GONE
        }
        camContainer.addView(previewView, FrameLayout.LayoutParams(-1, -1))
        videoView = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_XY; visibility = View.GONE }
        camContainer.addView(videoView, FrameLayout.LayoutParams(-1, -1))

        overlay = OverlayView(this).apply { showDebug = prefs.showDebug; status = Pipeline.status }
        root.addView(overlay, FrameLayout.LayoutParams(-1, -1))

        val dp = resources.displayMetrics.density
        Ui.accent = prefs.accent
        panel = SettingsPanel(this, prefs, { onSettingsChanged() }, { togglePanel() }).apply {
            visibility = View.GONE
            onPickVideo = { pickVideo.launch(arrayOf("video/*")) }
            onOpenRecordings = { startActivity(Intent(this@MainActivity, RecordingsActivity::class.java)) }
            onShowLog = { showSystemLog() }
            onSendSigns = { sendSigns() }
            onAutoCalib = {
                if (Pipeline.calibRunning) Pipeline.cancelAutoCalib() else { Pipeline.startAutoCalib(); togglePanel() }
            }
            onModelChange = {
                Pipeline.reloadDetector()
                setDetectorInfo("wczytuję…")
                postDelayed({ setDetectorInfo(Pipeline.detectorInfo) }, 2500)
            }
            setDetectorInfo(Pipeline.detectorInfo)
        }
        root.addView(panel, FrameLayout.LayoutParams((420 * dp).toInt(), -1, Gravity.END).apply {
            val m = (16 * dp).toInt(); setMargins(m, m, m, m)
        })

        // nagrania z karty kamerki + „zapisz klip”
        val films = GearButton(this, Icons.Kind.FILM).apply { setOnClickListener { startActivity(Intent(this@MainActivity, RecordingsActivity::class.java)) } }
        root.addView(films, FrameLayout.LayoutParams((64 * dp).toInt(), (64 * dp).toInt(), Gravity.BOTTOM or Gravity.END).apply {
            val m = (24 * dp).toInt(); setMargins(m, m, m, m + (2 * 76 * dp).toInt())
        })
        val save = GearButton(this, Icons.Kind.SAVE).apply { setOnClickListener { Pipeline.lockClip("przycisk") } }
        root.addView(save, FrameLayout.LayoutParams((64 * dp).toInt(), (64 * dp).toInt(), Gravity.BOTTOM or Gravity.END).apply {
            val m = (24 * dp).toInt(); setMargins(m, m, m, m + (76 * dp).toInt())
        })
        sideButtons = listOf(films, save)
        gear = GearButton(this).apply { setOnClickListener { togglePanel() } }
        root.addView(gear, FrameLayout.LayoutParams((64 * dp).toInt(), (64 * dp).toInt(), Gravity.BOTTOM or Gravity.END).apply {
            val m = (24 * dp).toInt(); setMargins(m, m, m, m)
        })
        testBar = buildTestBar(dp)
        root.addView(testBar, FrameLayout.LayoutParams(-2, (60 * dp).toInt(), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = (24 * dp).toInt()
        })
        updateFeatures()
        return root
    }

    /** pasek trybu testowego: pauza, prędkość symulowana, koniec */
    private fun buildTestBar(dp: Float): LinearLayout {
        fun btn(t: String, accent: Boolean = false) = TextView(this).apply {
            text = t; typeface = Ui.MEDIUM; gravity = Gravity.CENTER; textSize = 16f
            setTextColor(if (accent) Ui.accent else Ui.TEXT)
            setPadding((16 * dp).toInt(), 0, (16 * dp).toInt(), 0)
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            background = android.graphics.drawable.GradientDrawable().apply { setColor(Ui.PANEL); cornerRadius = 30 * dp; setStroke((1 * dp).toInt(), Ui.BORDER) }
            setPadding((8 * dp).toInt(), 0, (8 * dp).toInt(), 0)
        }
        bar.addView(btn("TEST", accent = true).apply { typeface = Ui.NUM })
        testPause = btn("Pauza").apply { setOnClickListener { Pipeline.toggleVideoPause(); text = if (Pipeline.videoPaused) "Dalej" else "Pauza" } }
        bar.addView(testPause, LinearLayout.LayoutParams(-2, -1))
        bar.addView(btn("−").apply { textSize = 24f; setOnClickListener { changeTestSpeed(-10f) } }, LinearLayout.LayoutParams(-2, -1))
        testSpeedText = btn("").apply { typeface = Ui.NUM; textSize = 20f }
        bar.addView(testSpeedText, LinearLayout.LayoutParams(-2, -1))
        bar.addView(btn("+").apply { textSize = 24f; setOnClickListener { changeTestSpeed(10f) } }, LinearLayout.LayoutParams(-2, -1))
        bar.addView(btn("Zakończ", accent = true).apply { setOnClickListener { Pipeline.stopVideo(); testPause.text = "Pauza" } }, LinearLayout.LayoutParams(-2, -1))
        changeTestSpeed(0f)
        return bar
    }

    private fun changeTestSpeed(d: Float) {
        prefs.testSpeed = (prefs.testSpeed + d).coerceIn(0f, 150f)
        testSpeedText.text = "${prefs.testSpeed.roundToInt()} km/h"
    }

    private fun togglePanel() {
        val show = panel.visibility != View.VISIBLE
        panel.visibility = if (show) View.VISIBLE else View.GONE
        overlay.calibration = show
        gear.visibility = if (show) View.GONE else View.VISIBLE
        sideButtons.forEach { it.visibility = gear.visibility }
        overlay.calibCam = prefs.cam(Pipeline.FRAME_W, Pipeline.FRAME_H)
        overlay.invalidate()
    }

    private fun onSettingsChanged() {
        overlay.showDebug = prefs.showDebug
        overlay.calibCam = prefs.cam(Pipeline.FRAME_W, Pipeline.FRAME_H)
        updateFeatures()
        Pipeline.settingsChanged()
        notifyCarOs()
        overlay.invalidate()
    }

    private fun notifyCarOs() = SettingsReceiver.send(this, prefs)

    private fun updateFeatures() {
        overlay.features = listOf("Kolizja" to prefs.fcw, "Pas" to prefs.ldw, "Odstęp" to prefs.headway, "Piesi" to prefs.pedestrians, "Wjazd" to prefs.cutIn, "Światła" to prefs.greenLight)
    }

    /** akcent z CAR OS: sendBroadcast(Intent("pl.mati.caros.THEME").putExtra("accent", argb)) */
    private val themeReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            if (!i.hasExtra("accent")) return
            val a = i.getIntExtra("accent", Ui.DEFAULT_ACCENT) or 0xFF000000.toInt()
            if (a == Ui.accent) return
            Ui.accent = a; prefs.accent = a
            panel.applyAccent(); gear.invalidate(); overlay.invalidate()
        }
    }

    // ------------------------------------------------------------ cykl życia

    private val updateListener: (UpdateManager.State) -> Unit = { s ->
        overlay.notice = when (s) {
            is UpdateManager.State.Available -> "Aktualizacja ${s.r.name} – ⚙"
            is UpdateManager.State.Ready -> "Aktualizacja ${s.r.name} gotowa – ⚙"
            else -> ""
        }
        overlay.invalidate()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildUi())
        askPermissions()
        UpdateManager.addListener(updateListener)
        if (prefs.autoUpdate) UpdateManager.check(silent = true)
        hideSystemBars()
        val report = Pipeline.startupReport
        Pipeline.startupReport = null
        // nowe wpisy w systemowym logu wywałek (też natywne – tych nie łapie CrashLog)
        kotlin.concurrent.thread(name = "crash-log") {
            val sys = CrashLog.systemCrashes(onlyNew = true)
            val all = listOfNotNull(report, sys?.let { "Log systemu:\n$it" }).joinToString("\n\n")
            if (all.isNotBlank()) runOnUiThread { if (!isFinishing) showCrashReport(all) }
        }
    }

    /** zebrane zdjęcia znaków → ZIP → Dysk Google / udostępnij */
    private fun sendSigns() {
        kotlin.concurrent.thread(name = "signs-zip") {
            val n = SignCollector.count(this)
            if (n == 0) { runOnUiThread { android.widget.Toast.makeText(this, "Brak zebranych znaków – jeździj z kamerką FV i włączonym zbieraniem", android.widget.Toast.LENGTH_LONG).show() }; return@thread }
            val z = try { SignCollector.zip(this) } catch (e: Exception) { null }
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                if (z == null) { android.widget.Toast.makeText(this, "Nie udało się spakować zdjęć", android.widget.Toast.LENGTH_LONG).show(); return@runOnUiThread }
                android.app.AlertDialog.Builder(this)
                    .setTitle("Zebrane znaki: $n")
                    .setMessage("Spakowane do ${z.name} (${z.length() / 1024} KB). Wyślij na Dysk Google albo gdziekolwiek – potem możesz wyczyścić folder.")
                    .setPositiveButton("Wyślij") { _, _ ->
                        val uri = try { androidx.core.content.FileProvider.getUriForFile(this, "$packageName.files", z) } catch (e: Exception) { null }
                        if (uri == null) { android.widget.Toast.makeText(this, "Nie mogę udostępnić pliku", android.widget.Toast.LENGTH_LONG).show(); return@setPositiveButton }
                        val send = Intent(Intent.ACTION_SEND).setType("application/zip")
                            .putExtra(Intent.EXTRA_STREAM, uri).putExtra(Intent.EXTRA_SUBJECT, "CarOS ADAS – znaki")
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        send.clipData = android.content.ClipData.newRawUri(z.name, uri)
                        try { startActivity(Intent.createChooser(send, "Wyślij znaki").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) } catch (_: Exception) {}
                    }
                    .setNeutralButton("Wyczyść folder") { _, _ -> SignCollector.clear(this); z.delete() }
                    .setNegativeButton("Zamknij", null)
                    .show()
            }
        }
    }

    /** cały systemowy log wywałek – z ustawień */
    private fun showSystemLog() {
        kotlin.concurrent.thread(name = "crash-log") {
            val sys = CrashLog.systemCrashes(onlyNew = false) ?: "Brak wpisów – ADAS się nie wywalał (albo radio było restartowane)."
            runOnUiThread { if (!isFinishing) showCrashReport(sys) }
        }
    }

    /** raport z poprzedniej wywałki – do skopiowania i wysłania */
    private fun showCrashReport(r: String) {
        val tv = TextView(this).apply {
            text = r; setTextIsSelectable(true); typeface = android.graphics.Typeface.MONOSPACE
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f); setPadding(40, 20, 40, 20)
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("Błędy ADAS")
            .setView(android.widget.ScrollView(this).apply { addView(tv) })
            .setPositiveButton("Kopiuj") { _, _ ->
                val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("ADAS błąd", r))
                android.widget.Toast.makeText(this, "Skopiowano – wklej to w czacie", android.widget.Toast.LENGTH_LONG).show()
            }
            .setNegativeButton("Zamknij", null)
            .show()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    @Suppress("DEPRECATION")
    private fun hideSystemBars() {
        window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_FULLSCREEN
            or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN)
    }

    override fun onStart() {
        super.onStart()
        Pipeline.screenStarted()
        ContextCompat.registerReceiver(this, themeReceiver, IntentFilter(THEME_ACTION), ContextCompat.RECEIVER_EXPORTED)
        Pipeline.attachViewer(viewer, previewView)
        if (surface.holder.surface?.isValid == true) Pipeline.setUsbSurface(surface.holder.surface)
        Pipeline.lastFrame?.let { overlay.frame = it }
        if (hasPerm(Manifest.permission.CAMERA) && !Pipeline.running) AdasService.start(this, if (AdasService.keepAlive) "caros" else "app")
    }

    override fun onStop() {
        try { unregisterReceiver(themeReceiver) } catch (_: Exception) {}
        Pipeline.detachViewer(viewer)
        // otwarty samodzielnie – bez ekranu nie pracuje (ekran nagrań też się liczy); uruchomiony przez CAR OS – zostaje w tle
        Pipeline.screenStopped(this)
        super.onStop()
    }

    override fun onDestroy() {
        super.onDestroy()
        panel.release()
        UpdateManager.removeListener(updateListener)
    }

    private fun hasPerm(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    private fun askPermissions() {
        val want = mutableListOf(Manifest.permission.CAMERA, Manifest.permission.ACCESS_FINE_LOCATION)
        if (android.os.Build.VERSION.SDK_INT >= 33) want += Manifest.permission.POST_NOTIFICATIONS
        val need = want.filterNot { hasPerm(it) }
        if (need.isNotEmpty()) ActivityCompat.requestPermissions(this, need.toTypedArray(), REQ_PERM)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_PERM) return
        // Android 9/10: kamera UVC nie otworzy się bez uprawnienia CAMERA – po jego nadaniu startujemy od nowa
        if (hasPerm(Manifest.permission.CAMERA)) AdasService.start(this, if (AdasService.keepAlive) "caros" else "app")
    }

    companion object {
        private const val REQ_PERM = 11
        const val THEME_ACTION = "pl.mati.caros.THEME"
    }
}
