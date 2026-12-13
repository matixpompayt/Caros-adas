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
    private lateinit var surface: SurfaceView
    private lateinit var previewView: PreviewView

    private val viewer = object : Pipeline.Viewer {
        override fun onFrame(f: OverlayView.Frame) {
            overlay.frame = f
            overlay.postInvalidate()
        }

        override fun onStatus(s: String) {
            overlay.status = s
            overlay.invalidate()
        }

        override fun onSource(active: String) {
            val usb = active == "usb"
            surface.visibility = if (usb) View.VISIBLE else View.GONE
            previewView.visibility = if (active == "phone") View.VISIBLE else View.GONE
            overlay.fillCrop = !usb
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

        overlay = OverlayView(this).apply { showDebug = prefs.showDebug; status = Pipeline.status }
        root.addView(overlay, FrameLayout.LayoutParams(-1, -1))

        val dp = resources.displayMetrics.density
        Ui.accent = prefs.accent
        panel = SettingsPanel(this, prefs, { onSettingsChanged() }, { togglePanel() }).apply { visibility = View.GONE }
        root.addView(panel, FrameLayout.LayoutParams((420 * dp).toInt(), -1, Gravity.END).apply {
            val m = (16 * dp).toInt(); setMargins(m, m, m, m)
        })

        gear = GearButton(this).apply { setOnClickListener { togglePanel() } }
        root.addView(gear, FrameLayout.LayoutParams((64 * dp).toInt(), (64 * dp).toInt(), Gravity.BOTTOM or Gravity.END).apply {
            val m = (24 * dp).toInt(); setMargins(m, m, m, m)
        })
        updateFeatures()
        return root
    }

    private fun togglePanel() {
        val show = panel.visibility != View.VISIBLE
        panel.visibility = if (show) View.VISIBLE else View.GONE
        overlay.calibration = show
        gear.visibility = if (show) View.GONE else View.VISIBLE
        overlay.calibCam = prefs.cam(Pipeline.FRAME_W, Pipeline.FRAME_H)
        overlay.invalidate()
    }

    private fun onSettingsChanged() {
        overlay.showDebug = prefs.showDebug
        overlay.calibCam = prefs.cam(Pipeline.FRAME_W, Pipeline.FRAME_H)
        updateFeatures()
        Pipeline.settingsChanged()
        overlay.invalidate()
    }

    private fun updateFeatures() {
        overlay.features = listOf("Kolizja" to prefs.fcw, "Pas" to prefs.ldw, "Odstęp" to prefs.headway, "Piesi" to prefs.pedestrians)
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
        ContextCompat.registerReceiver(this, themeReceiver, IntentFilter(THEME_ACTION), ContextCompat.RECEIVER_EXPORTED)
        Pipeline.attachViewer(viewer, previewView)
        if (surface.holder.surface?.isValid == true) Pipeline.setUsbSurface(surface.holder.surface)
        Pipeline.lastFrame?.let { overlay.frame = it }
        if (hasPerm(Manifest.permission.CAMERA) && !Pipeline.running) AdasService.start(this, if (AdasService.keepAlive) "caros" else "app")
    }

    override fun onStop() {
        try { unregisterReceiver(themeReceiver) } catch (_: Exception) {}
        Pipeline.detachViewer(viewer)
        // otwarty samodzielnie – bez ekranu nie pracuje; uruchomiony przez CAR OS – zostaje w tle
        if (!AdasService.keepAlive) AdasService.stop(this)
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
