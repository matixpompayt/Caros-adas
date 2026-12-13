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
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.jiangdg.ausbc.MultiCameraClient
import com.jiangdg.ausbc.base.CameraActivity
import com.jiangdg.ausbc.callback.ICameraStateCallBack
import com.jiangdg.ausbc.callback.IPreviewDataCallBack
import com.jiangdg.ausbc.camera.bean.CameraRequest
import com.jiangdg.ausbc.render.env.RotateType
import com.jiangdg.ausbc.widget.AspectRatioTextureView
import com.jiangdg.ausbc.widget.IAspectRatio
import pl.mati.caros.adas.core.AdasConfig
import pl.mati.caros.adas.core.AdasEngine
import pl.mati.caros.adas.core.Cam
import pl.mati.caros.adas.core.LaneDetector
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : CameraActivity() {

    private lateinit var prefs: Prefs
    private lateinit var root: FrameLayout
    private lateinit var camContainer: FrameLayout
    private lateinit var overlay: OverlayView
    private lateinit var panel: SettingsPanel
    private lateinit var gear: GearButton
    private var textureView: AspectRatioTextureView? = null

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

    override fun getRootView(layoutInflater: LayoutInflater): View {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        prefs = Prefs(this)
        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        camContainer = FrameLayout(this)
        root.addView(camContainer, FrameLayout.LayoutParams(-1, -1))

        overlay = OverlayView(this).apply { showDebug = prefs.showDebug; status = "Podłącz kamerę USB…" }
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

    override fun getCameraView(): IAspectRatio {
        return textureView ?: AspectRatioTextureView(this).also { textureView = it }
    }

    override fun getCameraViewContainer(): ViewGroup = camContainer

    override fun getCameraRequest(): CameraRequest = CameraRequest.Builder()
        .setPreviewWidth(FRAME_W)
        .setPreviewHeight(FRAME_H)
        .setRenderMode(CameraRequest.RenderMode.OPENGL)
        .setDefaultRotateType(RotateType.ANGLE_0)
        .setAudioSource(CameraRequest.AudioSource.NONE)
        .setAspectRatioShow(false)
        .setCaptureRawImage(false)
        .setRawPreviewData(false)
        .create()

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

    override fun initData() {
        speed = SpeedSource(this)
        alerts = AlertPlayer(this).apply { voice = prefs.voice }
        worker.execute {
            val d = Detector(this)
            detector = d
            d.error?.let { e -> runOnUiThread { overlay.status = e; overlay.invalidate() } }
        }
        askPermissions()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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
    }

    override fun onStop() {
        speed.stop()
        try { unregisterReceiver(themeReceiver) } catch (_: Exception) {}
        super.onStop()
    }

    override fun clear() {
        super.clear()
        alerts.release()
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
        if (permissions.contains(Manifest.permission.CAMERA) && hasPerm(Manifest.permission.CAMERA) && !isCameraOpened()) recreate()
    }

    // ------------------------------------------------------------ kamera

    override fun onCameraState(self: MultiCameraClient.ICamera, code: ICameraStateCallBack.State, msg: String?) {
        when (code) {
            ICameraStateCallBack.State.OPENED -> {
                overlay.status = detector?.error ?: ""
                engine.reset(); lanes.reset()
                self.addPreviewDataCallBack(frameCallback)
            }
            ICameraStateCallBack.State.CLOSED -> { overlay.status = "Kamera odłączona"; overlay.frame = null }
            ICameraStateCallBack.State.ERROR -> { overlay.status = "Błąd kamery: ${msg ?: "?"}"; overlay.frame = null }
        }
        overlay.invalidate()
    }

    private val frameCallback = object : IPreviewDataCallBack {
        override fun onPreviewData(data: ByteArray?, width: Int, height: Int, format: IPreviewDataCallBack.DataFormat) {
            if (data == null || format != IPreviewDataCallBack.DataFormat.NV21) return
            val need = width * height * 3 / 2
            if (data.size < need) return
            if (!busy.compareAndSet(false, true)) return       // poprzednia klatka jeszcze liczona – pomijamy
            if (buf.size != need) buf = ByteArray(need)
            System.arraycopy(data, 0, buf, 0, need)
            worker.execute { process(buf, width, height) }
        }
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
