package pl.mati.caros.adas

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.usb.UsbDevice
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Surface
import androidx.camera.core.ImageProxy
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.herohan.uvcapp.CameraException
import com.herohan.uvcapp.CameraHelper
import com.herohan.uvcapp.ICameraHelper
import com.serenegiant.usb.IFrameCallback
import com.serenegiant.usb.UVCCamera
import pl.mati.caros.adas.core.AdasConfig
import pl.mati.caros.adas.core.AdasEngine
import pl.mati.caros.adas.core.AdasState
import pl.mati.caros.adas.core.Cam
import pl.mati.caros.adas.core.LaneDetector
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Cały tor ADAS: kamera (USB albo telefon) → detekcja → pas → silnik ostrzeżeń → dźwięk + stan dla CAR OS.
 * Działa w usłudze w tle ([AdasService]); ekran aplikacji tylko się podpina jako podgląd ([Viewer]).
 */
object Pipeline {
    const val FRAME_W = 640
    const val FRAME_H = 480
    const val STATE_ACTION = "pl.mati.caros.adas.STATE"
    const val CAROS_PACKAGE = "pl.mati.carlauncher"


    /** Podgląd (MainActivity): klatki do nakładki, status, które źródło obrazu działa. */
    interface Viewer {
        fun onFrame(f: OverlayView.Frame)
        fun onStatus(s: String)
        fun onSource(active: String)
        /** klatka filmu w trybie testowym */
        fun onVideoFrame(b: android.graphics.Bitmap) {}
        /** autokalibracja: postęp 0..1 i podpowiedź; done = zakończona (horyzont zapisany) */
        fun onCalib(progress: Float, hint: String, done: Boolean) {}
    }

    private lateinit var app: Context
    lateinit var prefs: Prefs
        private set
    private val main = Handler(Looper.getMainLooper())
    private var inited = false

    private lateinit var speed: SpeedSource
    private lateinit var alerts: AlertPlayer
    private var detector: Detector? = null
    private val lanes = LaneDetector()
    private val calib = pl.mati.caros.adas.core.AutoCalib()
    @Volatile private var calibHorizon = -1f
    private var video: VideoSource? = null
    /** film do trybu testowego (null = kamera) */
    @Volatile var videoUri: android.net.Uri? = null
        private set
    val videoPaused get() = video?.paused == true
    val detectorInfo get() = detector?.info ?: "—"
    val calibRunning get() = calib.running || bonnet.running
    private val bonnet = pl.mati.caros.adas.core.BonnetCalib()
    private var trips: TripRecorder? = null
    private val engine = AdasEngine()
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "adas").apply { priority = Thread.MAX_PRIORITY - 1 } }
    private val busy = AtomicBoolean(false)
    private var buf = ByteArray(0)
    @Volatile private var cfgDirty = true
    private var fpsT = 0L
    private var fpsN = 0
    private var fps = 0f

    private var owner: LifecycleOwner? = null
    private var camHelper: ICameraHelper? = null
    private var fv: FvCamera? = null
    private var usbReceiverOn = false

    /** podłączenie kamerki FVSM (pendrive-kamera) w trakcie pracy */
    private val usbReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: Context, i: android.content.Intent) {
            @Suppress("DEPRECATION")
            val d = i.getParcelableExtra<UsbDevice>(android.hardware.usb.UsbManager.EXTRA_DEVICE) ?: return
            if (d.vendorId != FvCamera.VID || d.productId != FvCamera.PID) return
            if (i.action == android.hardware.usb.UsbManager.ACTION_USB_DEVICE_ATTACHED) {
                if (running && videoUri == null && prefs.source != "phone" && active != "fv") { stopCamera(); startCamera() }
            }
        }
    }
    private var phone: PhoneCamera? = null
    /** aktywne źródło: "usb" (UVC), "fv" (kamerka FVSM), "phone", "video" albo "" */
    @Volatile var active = ""
        private set
    private var startedSource = ""
    @Volatile private var frameW = FRAME_W
    @Volatile private var frameH = FRAME_H
    @Volatile var running = false
        private set

    @Volatile var viewer: Viewer? = null
        private set
    private var usbSurface: Surface? = null
    private var previewView: PreviewView? = null

    @Volatile var status = "Szukam kamery…"
        private set
    @Volatile var lastFrame: OverlayView.Frame? = null
        private set

    fun init(ctx: Context) {
        if (inited) return
        inited = true
        app = ctx.applicationContext
        prefs = Prefs(app)
        trips = TripRecorder(app)
        Ui.accent = prefs.accent
        speed = SpeedSource(app)
        alerts = AlertPlayer(app).apply { voice = prefs.voice }
        reloadDetector()
    }

    /** (ponowne) wczytanie modelu – na wątku analizy, bo GPU wymaga jednego wątku */
    fun reloadDetector() {
        val model = prefs.model
        val gpu = prefs.gpu
        worker.execute {
            detector?.close()
            detector = null
            val d = Detector(app, model, gpu)
            detector = d
            d.error?.let { setStatus(it) }
        }
    }

    private fun hasPerm(p: String) = ContextCompat.checkSelfPermission(app, p) == PackageManager.PERMISSION_GRANTED

    // ------------------------------------------------------------ start / stop

    /** Start kamery i analizy; [o] – właściciel cyklu życia dla kamery telefonu (usługa). */
    fun start(o: LifecycleOwner) {
        owner = o
        if (running) return
        running = true
        if (hasPerm(Manifest.permission.ACCESS_FINE_LOCATION)) speed.start()
        if (!hasPerm(Manifest.permission.CAMERA)) {
            setStatus("Brak zgody na kamerę – otwórz CAR OS ADAS i zezwól")
            running = false
            speed.stop()
            broadcast(null, force = true)
            return
        }
        if (!usbReceiverOn) {
            val f = android.content.IntentFilter(android.hardware.usb.UsbManager.ACTION_USB_DEVICE_ATTACHED)
            ContextCompat.registerReceiver(app, usbReceiver, f, ContextCompat.RECEIVER_EXPORTED)
            usbReceiverOn = true
        }
        startCamera()
        broadcast(null, force = true)
        worker.execute { trips?.send() }
    }

    fun stop() {
        if (!running) return
        running = false
        speed.stop()
        worker.execute { trips?.finish() }
        if (usbReceiverOn) { try { app.unregisterReceiver(usbReceiver) } catch (_: Exception) {}; usbReceiverOn = false }
        stopCamera()
        lastFrame = null
        setStatus("Zatrzymany")
        broadcast(null, force = true)
    }

    /** Zmiana ustawień w panelu (kalibracja, funkcje, źródło obrazu). */
    // ------------------------------------------------------------ noc

    /** jest noc (do nakładki i CAR OS) */
    @Volatile var night = false
        private set
    private var lumaAvg = -1f
    private var nightCandidateSince = -1L

    /** średnia jasność (górne 2/3 kadru, co 8. piksel) z histerezą i opóźnieniem ~3 s */
    private fun nightFrom(nv21: ByteArray, w: Int, h: Int): Boolean {
        when (prefs.nightMode) {
            "on" -> return true
            "off" -> return false
        }
        var sum = 0L; var n = 0
        val yEnd = h * 2 / 3
        var y = 0
        while (y < yEnd) { var x = 0; val row = y * w; while (x < w) { sum += nv21[row + x].toInt() and 0xFF; n++; x += 8 }; y += 8 }
        val m = if (n > 0) sum.toFloat() / n else 128f
        lumaAvg = if (lumaAvg < 0) m else lumaAvg * 0.95f + m * 0.05f
        val want = if (night) lumaAvg < 62f else lumaAvg < 45f
        val now = SystemClock.elapsedRealtime()
        if (want == night) { nightCandidateSince = -1L; return night }
        if (nightCandidateSince < 0) nightCandidateSince = now
        return if (now - nightCandidateSince > 3000) { nightCandidateSince = -1L; want } else night
    }

    val isInit get() = ::prefs.isInitialized

    fun settingsChanged() {
        cfgDirty = true
        alerts.voice = prefs.voice
        if (running && videoUri == null && prefs.source != startedSource && hasPerm(Manifest.permission.CAMERA)) { stopCamera(); startCamera() }
    }

    // ------------------------------------------------------------ podgląd

    fun attachViewer(v: Viewer, pv: PreviewView) {
        viewer = v
        previewView = pv
        v.onStatus(status)
        v.onSource(active)
        if (active == "phone") phone?.setPreview(pv)
    }

    fun detachViewer(v: Viewer) {
        if (viewer !== v) return
        viewer = null
        phone?.setPreview(null)
        previewView = null
        setUsbSurface(null)
    }

    /** Powierzchnia SurfaceView z ekranu – obraz z kamery USB (null = ekran zamknięty). */
    fun setUsbSurface(s: Surface?) {
        val h = camHelper
        usbSurface?.let { old -> if (old !== s) try { h?.removeSurface(old) } catch (_: Exception) {} }
        usbSurface = s
        if (s != null && active == "usb") try { h?.addSurface(s, false) } catch (_: Exception) {}
    }

    // ------------------------------------------------------------ tryb testowy z filmu

    /** Start testu z filmu (zastępuje kamerę, aż do [stopVideo]). */
    fun startVideo(ctx: Context, uri: android.net.Uri) {
        videoUri = uri
        if (running) { stopCamera(); startCamera() } else AdasService.start(ctx, "app")
    }

    fun stopVideo() {
        if (videoUri == null) return
        videoUri = null
        if (running) { stopCamera(); startCamera() }
    }

    fun toggleVideoPause() { video?.let { it.paused = !it.paused } }

    private fun startVideoSource(uri: android.net.Uri) {
        startedSource = "video"
        setActive("video")
        engine.reset(); lanes.reset()
        setStatus("Test z filmu")
        val v = VideoSource(app, uri,
            sink = { data, w, h -> onVideoFrame(data, w, h) },
            show = { b -> viewer?.onVideoFrame(b) },
            onError = { e -> setStatus("Film: $e") })
        video = v
        v.start()
    }

    private fun onVideoFrame(data: ByteArray, w: Int, h: Int) {
        if (active != "video") return
        val need = w * h * 3 / 2
        if (!busy.compareAndSet(false, true)) return
        if (buf.size != need) buf = ByteArray(need)
        System.arraycopy(data, 0, buf, 0, need)
        worker.execute { process(buf, w, h) }
    }

    // ------------------------------------------------------------ autokalibracja

    fun startAutoCalib() {
        calibHorizon = prefs.horizon
        calib.start(calibHorizon)
        bonnet.start()
        cfgDirty = true
        main.post { viewer?.onCalib(0f, calib.hint, false) }
    }

    fun cancelAutoCalib() {
        calib.cancel()
        bonnet.cancel()
        calibHorizon = -1f
        cfgDirty = true
        main.post { viewer?.onCalib(0f, "", true) }
    }

    // ------------------------------------------------------------ kamera

    private fun startCamera() {
        if (startedSource.isNotEmpty()) return
        videoUri?.let { startVideoSource(it); return }
        val src = prefs.source
        startedSource = src
        if (src != "phone") {
            // kamerka FVSM (udaje pendrive) – ma pierwszeństwo przed UVC
            if (startFv()) return
            camHelper = CameraHelper().apply { setStateCallback(stateCallback) }
            val dev = camHelper?.deviceList?.firstOrNull()
            if (dev != null) { camHelper?.selectDevice(dev); return }
        }
        if (src == "usb") setStatus("Podłącz kamerę USB…") else usePhone()
    }

    private fun startFv(): Boolean {
        val usb = app.getSystemService(Context.USB_SERVICE) as android.hardware.usb.UsbManager
        if (FvCamera.find(usb) == null) return false
        setActive("fv")
        engine.reset(); lanes.reset()
        setStatus("Kamera USB (FV)…")
        val c = FvCamera(app,
            sink = { data, w, h -> onFvFrame(data, w, h) },
            show = { b -> viewer?.onVideoFrame(b) },
            onState = { s -> setStatus(s.ifEmpty { detector?.error ?: "" }) },
            onLost = {
                main.post {
                    if (active != "fv") return@post
                    fv = null
                    setActive(""); lastFrame = null
                    if (prefs.source == "auto") usePhone() else setStatus("Podłącz kamerę USB…")
                }
            })
        fv = c
        return c.start()
    }

    private fun onFvFrame(data: ByteArray, w: Int, h: Int) {
        if (active != "fv") return
        val need = w * h * 3 / 2
        if (!busy.compareAndSet(false, true)) return
        if (buf.size != need) buf = ByteArray(need)
        System.arraycopy(data, 0, buf, 0, need)
        worker.execute { process(buf, w, h) }
    }

    private fun stopCamera() {
        fv?.stop()
        fv = null
        video?.stop()
        video = null
        phone?.stop()
        phone = null
        try { camHelper?.release() } catch (_: Exception) {}
        camHelper = null
        setActive("")
        startedSource = ""
    }

    private fun usePhone() {
        val o = owner ?: return
        if (phone?.running == true) return
        setActive("phone")
        engine.reset(); lanes.reset()
        setStatus(detector?.error ?: "")
        val p = PhoneCamera(o, app) { onPhoneFrame(it) }
        phone = p
        p.setPreview(previewView)
        p.start { e -> setStatus("Kamera telefonu: $e") }
    }

    private fun setActive(a: String) {
        active = a
        main.post { viewer?.onSource(a) }
    }

    private fun setStatus(s: String) {
        status = s
        main.post { viewer?.onStatus(s) }
    }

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
            phone?.stop(); phone = null
            setActive("usb")
            h.startPreview()
            h.previewSize?.let { frameW = it.width; frameH = it.height }
            usbSurface?.let { try { h.addSurface(it, false) } catch (_: Exception) {} }
            h.setFrameCallback(frameCallback, UVCCamera.PIXEL_FORMAT_NV21)
            engine.reset(); lanes.reset()
            setStatus(detector?.error ?: "")
        }

        override fun onCameraClose(device: UsbDevice) {
            usbSurface?.let { try { camHelper?.removeSurface(it) } catch (_: Exception) {} }
            if (active == "usb") { lastFrame = null; setStatus("Kamera USB odłączona") }
        }

        override fun onDeviceClose(device: UsbDevice) {}
        override fun onDetach(device: UsbDevice) {
            main.post {
                if (active != "usb") return@post
                setActive(""); lastFrame = null
                if (prefs.source == "auto") usePhone() else setStatus("Podłącz kamerę USB…")
                broadcast(null, force = true)
            }
        }
        override fun onCancel(device: UsbDevice) {
            main.post { if (prefs.source == "auto") usePhone() else setStatus("Brak zgody na kamerę USB") }
        }
        override fun onError(device: UsbDevice?, e: CameraException?) {
            main.post {
                lastFrame = null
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

    // ------------------------------------------------------------ analiza

    private var cam: Cam? = null
    private var cfg = AdasConfig()

    private fun process(nv21: ByteArray, w: Int, h: Int) {
        try {
            if (!running) return
            val t0 = SystemClock.elapsedRealtime()
            if (cfgDirty || cam == null || cam!!.w != w || cam!!.h != h) {
                cam = prefs.cam(w, h, calibHorizon.takeIf { it > 0f }); cfg = prefs.config(); cfgDirty = false
            }
            val c = cam!!
            night = nightFrom(nv21, w, h)
            if (cfg.night != night) cfg = cfg.copy(night = night)
            var raw = detector?.detect(nv21, w, h) ?: emptyList()
            // noc: słabe wykrycie auta przyjmujemy tylko, gdy widać jego czerwone tylne światła
            if (night) raw = raw.filter { d -> !d.isVehicle || d.score >= 0.6f || pl.mati.caros.adas.core.TailLights.hasRed(nv21, w, h, d) }
            // kolor sygnalizatorów
            val dets = if (cfg.greenLight) raw.map { d -> if (d.isTrafficLight) d.copy(color = pl.mati.caros.adas.core.TrafficLight.classify(nv21, w, h, d)) else d } else raw
            val ln = lanes.process(nv21, w, h, c)
            val kmh = if (active == "video") prefs.testSpeed.takeIf { it >= 0f } else speed.kmh

            if (calib.running || bonnet.running) {
                // najpierw maska (z ruchu obrazu), równolegle horyzont (z linii pasa)
                bonnet.feed(nv21, w, h, kmh)?.let { prefs.bonnet = it; cfgDirty = true }
                val nh = calib.feed(ln, kmh)
                if (nh != null) { calibHorizon = nh; cfgDirty = true }
                if (!calib.running && calibHorizon > 0f) {
                    calib.result?.let { prefs.horizon = it }
                    calibHorizon = -1f
                    cfgDirty = true
                }
                val done = !calib.running && !bonnet.running
                val p = if (done) 1f else bonnet.progress * 0.3f + calib.progress * 0.7f
                val hint = if (bonnet.running) "Jedź – szukam krawędzi maski" else calib.hint
                main.post { viewer?.onCalib(p, hint, done) }
            }
            val st = engine.update(t0, kmh, ln, dets, c, cfg)
            if (st.fired.isNotEmpty()) alerts.play(st.fired)
            if (active != "video") trips?.update(t0, kmh, st)

            fpsN++
            if (t0 - fpsT >= 1000) { fps = fpsN * 1000f / (t0 - fpsT).coerceAtLeast(1); fpsN = 0; fpsT = t0 }
            val src = if (active == "video") "TEST" else speed.source
            val f = OverlayView.Frame(c, ln, dets, st, kmh, src, fps, SystemClock.elapsedRealtime() - t0)
            lastFrame = f
            viewer?.onFrame(f)
            broadcast(f, force = st.fired.isNotEmpty())
        } catch (e: Throwable) {
            setStatus("Błąd analizy: ${e.message}")
        } finally {
            busy.set(false)
        }
    }

    // ------------------------------------------------------------ stan dla CAR OS

    private var lastSent = 0L
    private var lastActiveKey = ""

    /**
     * Stan do CAR OS (broadcast [STATE_ACTION] do pakietu CAR OS), ok. 5 razy na sekundę
     * i od razu, gdy zmieni się zestaw ostrzeżeń.
     */
    private fun broadcast(f: OverlayView.Frame?, force: Boolean) {
        val now = SystemClock.elapsedRealtime()
        val st: AdasState? = f?.state
        val key = st?.active?.joinToString(",") { it.name } ?: ""
        if (!force && key == lastActiveKey && now - lastSent < 200) return
        lastSent = now
        lastActiveKey = key
        val i = Intent(STATE_ACTION).setPackage(CAROS_PACKAGE)
            .putExtra("running", running)
            .putExtra("source", active)
            .putExtra("status", status)
            .putExtra("active", key)
            .putExtra("fired", st?.fired?.joinToString(",") { it.name } ?: "")
            .putExtra("leadM", st?.lead?.distM ?: -1f)
            .putExtra("ttc", st?.lead?.ttcS ?: -1f)
            .putExtra("headway", st?.lead?.headwayS ?: -1f)
            .putExtra("laneL", f?.lanes?.left != null)
            .putExtra("laneR", f?.lanes?.right != null)
            .putExtra("gapL", st?.leftGapM ?: -99f)
            .putExtra("gapR", st?.rightGapM ?: -99f)
            .putExtra("fps", f?.fps ?: 0f)
            .putExtra("speedSrc", f?.speedSrc ?: "")
            .putExtra("version", BuildConfig.VERSION_NAME)
            .putExtra("light", st?.light?.color ?: 0)
            .putExtra("test", active == "video")
            .putExtra("night", night)
        try { app.sendBroadcast(i) } catch (_: Exception) {}
    }

}
