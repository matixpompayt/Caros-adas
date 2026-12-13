package pl.mati.caros.adas

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Bundle
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import android.hardware.usb.UsbDevice
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.ImageProxy
import androidx.camera.view.PreviewView
import com.herohan.uvcapp.CameraException
import com.herohan.uvcapp.CameraHelper
import com.herohan.uvcapp.ICameraHelper
import com.serenegiant.usb.IFrameCallback
import com.serenegiant.usb.UVCCamera
import pl.mati.caros.adas.core.AdasConfig
import pl.mati.caros.adas.core.AdasEngine
import pl.mati.caros.adas.core.Cam
import pl.mati.caros.adas.core.LaneDetector
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : AppCompatActivity() {

    private lateinit var prefs: Prefs
    private lateinit var root: FrameLayout
    private lateinit var camContainer: FrameLayout
    private lateinit var overlay: OverlayView
    private lateinit var panel: SettingsPanel
    private lateinit var gear: GearButton
    private lateinit var surface: SurfaceView
    private lateinit var previewView: PreviewView
    private lateinit var phone: PhoneCamera
    private var camHelper: ICameraHelper? = null
    /** aktywne źródło: "usb", "phone" albo "" */
    @Volatile private var active = ""
    private var startedSource = ""
    @Volatile private var frameW = FRAME_W
    @Volatile private var frameH = FRAME_H

    private lateinit var speed: SpeedSource
    private lateinit var alerts: AlertPlayer
    private var detector: Detector? = null
    private val lanes = LaneDetector()
    private val engine = AdasEngine()

    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "adas").apply { priority = Thread.MAX_PRIORITY - 1 } }
    private val busy = AtomicBoolean(false)
    private var buf = ByteArray(0)
    @Volatile private var cfgDirty = true
    private var fpsT = 0L
    private var fpsN = 0
    private var fps = 0f

    // ------------------------------------------------------------ UI

    private fun buildUi(): View {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        prefs = Prefs(this)
        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        camContainer = FrameLayout(this)
        root.addView(camContainer, FrameLayout.LayoutParams(-1, -1))
        surface = SurfaceView(this)
        surface.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(h: SurfaceHolder) { camHelper?.addSurface(h.surface, false) }
            override fun surfaceChanged(h: SurfaceHolder, format: Int, width: Int, height: Int) {}
            override fun surfaceDestroyed(h: SurfaceHolder) { camHelper?.removeSurface(h.surface) }
        })
        camContainer.addView(surface, FrameLayout.LayoutParams(-1, -1))
        previewView = PreviewView(this).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            visibility = View.GONE
        }
        camContainer.addView(previewView, FrameLayout.LayoutParams(-1, -1))
        phone = PhoneCamera(this, previewView) { onPhoneFrame(it) }

        overlay = OverlayView(this).apply { showDebug = prefs.showDebug; status = "Szukam kamery…" }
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
        overlay.calibCam = prefs.cam(FRAME_W, FRAME_H)
        overlay.invalidate()
    }

    private fun onSettingsChanged() {
        cfgDirty = true
        overlay.showDebug = prefs.showDebug
        overlay.calibCam = prefs.cam(FRAME_W, FRAME_H)
        alerts.voice = prefs.voice
        updateFeatures()
        if (prefs.source != startedSource && hasPerm(Manifest.permission.CAMERA)) { stopCamera(); startCamera() }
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

    private fun initData() {
        speed = SpeedSource(this)
        alerts = AlertPlayer(this).apply { voice = prefs.voice }
        worker.execute {
            val d = Detector(this)
            detector = d
            d.error?.let { e -> runOnUiThread { overlay.status = e; overlay.invalidate() } }
        }
        askPermissions()
        UpdateManager.addListener(updateListener)
        if (prefs.autoUpdate) UpdateManager.check(silent = true)
    }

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
        initData()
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
        if (hasPerm(Manifest.permission.ACCESS_FINE_LOCATION)) speed.start()
        ContextCompat.registerReceiver(this, themeReceiver, IntentFilter(THEME_ACTION), ContextCompat.RECEIVER_EXPORTED)
        if (hasPerm(Manifest.permission.CAMERA)) startCamera()
    }

    override fun onStop() {
        speed.stop()
        try { unregisterReceiver(themeReceiver) } catch (_: Exception) {}
        stopCamera()
        super.onStop()
    }

    override fun onDestroy() {
        super.onDestroy()
        alerts.release()
        panel.release()
        UpdateManager.removeListener(updateListener)
        worker.execute { detector?.close() }
        worker.shutdown()
    }

    private fun hasPerm(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    private fun askPermissions() {
        val need = arrayOf(Manifest.permission.CAMERA, Manifest.permission.ACCESS_FINE_LOCATION).filterNot { hasPerm(it) }
        if (need.isNotEmpty()) ActivityCompat.requestPermissions(this, need.toTypedArray(), REQ_PERM)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_PERM) return
        if (hasPerm(Manifest.permission.ACCESS_FINE_LOCATION)) speed.start()
        // Android 9/10: kamera UVC nie otworzy się bez uprawnienia CAMERA – po jego nadaniu startujemy od nowa
        if (hasPerm(Manifest.permission.CAMERA)) startCamera()
    }

    // ------------------------------------------------------------ kamera

    private fun startCamera() {
        if (startedSource.isNotEmpty()) return
        val src = prefs.source
        startedSource = src
        if (src != "phone") {
            camHelper = CameraHelper().apply { setStateCallback(stateCallback) }
            val dev = camHelper?.deviceList?.firstOrNull()
            if (dev != null) { camHelper?.selectDevice(dev); return }
        }
        if (src == "usb") setStatus("Podłącz kamerę USB…") else usePhone()
    }

    private fun stopCamera() {
        phone.stop()
        camHelper?.release()
        camHelper = null
        active = ""
        startedSource = ""
    }

    private fun usePhone() {
        if (phone.running) return
        active = "phone"
        engine.reset(); lanes.reset()
        surface.visibility = View.GONE
        previewView.visibility = View.VISIBLE
        overlay.fillCrop = true
        setStatus(detector?.error ?: "")
        phone.start { e -> runOnUiThread { setStatus("Kamera telefonu: $e") } }
    }

    private fun useUsbView() {
        phone.stop()
        active = "usb"
        engine.reset(); lanes.reset()
        previewView.visibility = View.GONE
        surface.visibility = View.VISIBLE
        overlay.fillCrop = false
    }

    private fun setStatus(s: String) {
        overlay.status = s
        overlay.invalidate()
    }

    /** klatka z telefonu (CameraX) – ten sam tor analizy co USB */
    private fun onPhoneFrame(img: ImageProxy) {
        try {
            if (active != "phone") return
            if (!busy.compareAndSet(false, true)) return
            try {
                val w = img.width and 1.inv(); val h = img.height and 1.inv()
                val need = w * h * 3 / 2
                if (buf.size != need) buf = ByteArray(need)
                PhoneCamera.toNv21(img, buf)
                worker.execute { process(buf, w, h) }
            } catch (e: Throwable) {
                busy.set(false)
            }
        } finally {
            img.close()
        }
    }

    private val stateCallback = object : ICameraHelper.StateCallback {
        override fun onAttach(device: UsbDevice) { camHelper?.selectDevice(device) }

        override fun onDeviceOpen(device: UsbDevice, isFirstOpen: Boolean) { camHelper?.openCamera() }

        override fun onCameraOpen(device: UsbDevice) {
            val h = camHelper ?: return
            runOnUiThread { useUsbView() }
            h.startPreview()
            h.previewSize?.let { frameW = it.width; frameH = it.height }
            h.addSurface(surface.holder.surface, false)
            h.setFrameCallback(frameCallback, UVCCamera.PIXEL_FORMAT_NV21)
            engine.reset(); lanes.reset()
            runOnUiThread { setStatus(detector?.error ?: "") }
        }

        override fun onCameraClose(device: UsbDevice) {
            camHelper?.removeSurface(surface.holder.surface)
            runOnUiThread { if (active == "usb") { overlay.frame = null; setStatus("Kamera USB odłączona") } }
        }

        override fun onDeviceClose(device: UsbDevice) {}
        override fun onDetach(device: UsbDevice) {
            runOnUiThread {
                if (active != "usb") return@runOnUiThread
                active = ""; overlay.frame = null
                if (prefs.source == "auto") usePhone() else setStatus("Podłącz kamerę USB…")
            }
        }
        override fun onCancel(device: UsbDevice) {
            runOnUiThread { if (prefs.source == "auto") usePhone() else setStatus("Brak zgody na kamerę USB") }
        }
        override fun onError(device: UsbDevice?, e: CameraException?) {
            runOnUiThread {
                overlay.frame = null
                if (prefs.source == "auto") usePhone() else setStatus("Błąd kamery USB: ${e?.message ?: "?"}")
            }
        }
    }

    private val frameCallback = IFrameCallback { frame ->
        if (active != "usb") return@IFrameCallback
        val w = frameW; val h = frameH
        val need = w * h * 3 / 2
        if (frame.remaining() < need) return@IFrameCallback
        if (!busy.compareAndSet(false, true)) return@IFrameCallback    // poprzednia klatka jeszcze liczona – pomijamy
        if (buf.size != need) buf = ByteArray(need)
        frame.get(buf, 0, need)
        worker.execute { process(buf, w, h) }
    }

    private var cam: Cam? = null
    private var cfg = AdasConfig()

    private fun process(nv21: ByteArray, w: Int, h: Int) {
        try {
            val t0 = SystemClock.elapsedRealtime()
            if (cfgDirty || cam == null || cam!!.w != w || cam!!.h != h) {
                cam = prefs.cam(w, h); cfg = prefs.config(); cfgDirty = false
            }
            val c = cam!!
            val dets = detector?.detect(nv21, w, h) ?: emptyList()
            val ln = lanes.process(nv21, w, h, c)
            val kmh = speed.kmh
            val st = engine.update(t0, kmh, ln, dets, c, cfg)
            if (st.fired.isNotEmpty()) alerts.play(st.fired)

            fpsN++
            if (t0 - fpsT >= 1000) { fps = fpsN * 1000f / (t0 - fpsT).coerceAtLeast(1); fpsN = 0; fpsT = t0 }
            overlay.frame = OverlayView.Frame(c, ln, dets, st, kmh, speed.source, fps, SystemClock.elapsedRealtime() - t0)
            overlay.postInvalidate()
        } catch (e: Throwable) {
            overlay.status = "Błąd analizy: ${e.message}"
            overlay.postInvalidate()
        } finally {
            busy.set(false)
        }
    }

    companion object {
        const val FRAME_W = 640
        const val FRAME_H = 480
        private const val REQ_PERM = 11
        const val THEME_ACTION = "pl.mati.caros.THEME"
    }
}
