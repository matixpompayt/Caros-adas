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
import pl.mati.caros.adas.core.Alert
import pl.mati.caros.adas.core.AdasEngine
import pl.mati.caros.adas.core.AdasState
import pl.mati.caros.adas.core.Cam
import pl.mati.caros.adas.core.LaneDetector
import pl.mati.caros.adas.core.SignFinder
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
    const val RECORDINGS_ACTION = "pl.mati.caros.adas.RECORDINGS"


    /** Podgląd (MainActivity): klatki do nakładki, status, które źródło obrazu działa. */
    interface Viewer {
        fun onFrame(f: OverlayView.Frame)
        fun onStatus(s: String)
        fun onSource(active: String)
        /** krótki komunikat (np. „Klip zapisany”) */
        fun onNotice(s: String) {}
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
    private val curves = pl.mati.caros.adas.core.CurveEstimator()
    private val roadMarks = pl.mati.caros.adas.core.RoadMarks()
    private val blueSigns = pl.mati.caros.adas.core.BlueSigns()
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
    private val fovCalib = pl.mati.caros.adas.core.FovCalib()
    /** sprawdzanie maski w tle (w dzień, od 30 km/h) – co 5 min; zmiana dopiero gdy dwa pomiary się zgadzają */
    private val bonnetAuto = pl.mati.caros.adas.core.BonnetCalib()
    private var bonnetAutoNext = 0L
    private var bonnetAutoLast: Float? = null
    private var trips: TripRecorder? = null
    /** nagrywanie w pętli z kamery telefonu */
    var loop: LoopRecorder? = null
        private set
    private val limits = pl.mati.caros.adas.core.SpeedLimitTracker()
    /** obowiązujący limit: teren (D-42/D-43) + znak B-33 do skrzyżowania (dostęp z dwóch wątków – synchronized) */
    private val limitLogic = pl.mati.caros.adas.core.LimitLogic()
    private val areaSigns = pl.mati.caros.adas.core.AreaSigns()
    private val endSigns = pl.mati.caros.adas.core.EndSigns()
    /** znaki ostrzegawcze – na razie zbieranie zdjęć (SignCollector) */
    private val warnSigns = pl.mati.caros.adas.core.WarnSigns()
    private var warnCrop: android.graphics.Bitmap? = null
    private var warnCropFull = false
    private var warnFrame = 0
    private val roadKind = pl.mati.caros.adas.core.RoadKind()
    private var lastBlueLimit: pl.mati.caros.adas.core.BlueSign? = null
    private var lastBlueAt = 0L
    private var areaFrame = 0
    private var signReader: SignReader? = null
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
    /** ile ekranów ADAS jest widocznych (podgląd + nagrania) – przy 0 ADAS uruchomiony samodzielnie się zatrzymuje */
    private var screens = 0

    fun screenStarted() { screens++ }

    /** ekran zniknął; gdy żaden ekran ADAS nie jest widoczny, a nie uruchomił go CAR OS – stop */
    fun screenStopped(ctx: Context) {
        screens = maxOf(0, screens - 1)
        if (screens == 0 && running && !AdasService.keepAlive) AdasService.stop(ctx)
    }

    /** opis wywałki z poprzedniego uruchomienia (pokazywany raz w MainActivity) */
    @Volatile var startupReport: String? = null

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
        CrashLog.install(app)
        prefs = Prefs(app)
        // poprzednie uruchomienie padło – co robiło i dlaczego
        val crumb = CrashLog.takeCrumb()
        val report = CrashLog.takeReport()
        if (crumb == CrashLog.REC) prefs.phoneRecord = false
        if (crumb != null || report != null) {
            startupReport = buildString {
                if (crumb == CrashLog.REC) append("ADAS padł przy nagrywaniu obrazu do radia. Wyłączyłem nagrywanie (⚙ → Nagrania).\n\n")
                else if (crumb != null) append("ADAS padł w trakcie: $crumb\n\n")
                if (report != null) append(report)
            }.trim()
        }
        trips = TripRecorder(app)
        loop = LoopRecorder(app, prefs) { s -> setNotice(s) }.also { l ->
            // napis na nagraniu: prędkość (OBD z CAR OS / GPS) i bieżąca kalibracja – do analizy nagrań
            l.overlay = {
                if (!prefs.recStamp) null else LoopRecorder.Stamp(
                    speed.kmh, speed.source,
                    "ADAS ${BuildConfig.VERSION_NAME} · kąt %.1f°${if (prefs.autoFov) " (auto)" else ""} · horyzont %.3f%s · maska %.3f · wys. %.2f m · przes. %.2f m".format(
                        java.util.Locale.US, prefs.hfov, calibHorizon.takeIf { it > 0f } ?: prefs.horizon,
                        if (calibHorizon > 0f) " (auto)" else "", prefs.bonnet, prefs.camHeight, prefs.camOffset),
                )
            }
        }
        signReader = SignReader({ v ->
            val now = SystemClock.elapsedRealtime()
            if (limits.add(now, v)) {
                val changed = synchronized(limitLogic) { limitLogic.onSign(now, v) }
                if (changed && prefs.announceLimit) alerts.say("Ograniczenie $v")
            }
        }, { v ->
            // B-43 „STREFA” – liczba z napisu albo ostatnio odczytana ze znaku (zwykle 30)
            val kmh = v ?: limits.limit ?: 30
            val changed = synchronized(limitLogic) { if (limitLogic.zone == kmh) false else limitLogic.onZone(kmh) }
            if (changed && prefs.announceLimit) alerts.say("Strefa $kmh")
        })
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
        startSensors()
        broadcast(null, force = true)
        worker.execute { trips?.send() }
    }

    fun stop() {
        if (!running) return
        running = false
        speed.stop()
        stopSensors()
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

    /** ponowne uruchomienie kamery (np. włączenie / wyłączenie nagrywania z telefonu) */
    /** ponowne uruchomienie kamery telefonu (np. nagrywanie wł./wył.) – kamerki FV nie ruszamy */
    fun restartCamera() {
        main.post { if (running && videoUri == null && active != "fv" && hasPerm(Manifest.permission.CAMERA)) { stopCamera(); startCamera() } }
    }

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
        engine.reset(); lanes.reset(); curves.reset(); roadMarks.reset(); blueSigns.reset(); fovCalib.reset()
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
        engine.reset(); lanes.reset(); curves.reset(); roadMarks.reset(); blueSigns.reset(); fovCalib.reset()
        setStatus("Kamera USB (FV)…")
        val c = FvCamera(app,
            sink = { data, w, h -> onFvFrame(data, w, h) },
            show = { b -> viewer?.onVideoFrame(b) },
            onState = { s -> setStatus(s.ifEmpty { detector?.error ?: "" }) },
            onLost = {
                main.post {
                    if (active != "fv") return@post
                    fv = null
                    loop?.detach()
                    setActive(""); lastFrame = null
                    if (prefs.source == "auto") usePhone() else setStatus("Podłącz kamerę USB…")
                }
            })
        fv = c
        if (prefs.phoneRecord) {
            loop?.attachFrames()
            c.onJpeg = { d, off, len -> loop?.frameJpeg(d, off, len) }
        }
        return c.start()
    }

    /** nagrywanie wł./wył. – kamerka FV na żywo (bez ponownego łączenia), kamera telefonu – restart */
    fun applyRecording() {
        if (!inited) return
        main.post {
            val c = fv
            if (c == null) { restartCamera(); return@post }
            if (!prefs.phoneRecord) { c.onJpeg = null; loop?.detach() }
            else if (c.onJpeg == null) { loop?.attachFrames(); c.onJpeg = { d, off, len -> loop?.frameJpeg(d, off, len) } }
        }
    }

    /** wycinek NV21 → bitmapa (gdy nie ma pełnej klatki, np. kamera telefonu) */
    private fun cropNv21(nv21: ByteArray, w: Int, h: Int, x0: Int, y0: Int, x1: Int, y1: Int): android.graphics.Bitmap? {
        val cw = x1 - x0; val ch = y1 - y0
        if (cw < 4 || ch < 4) return null
        val px = IntArray(cw * ch)
        val frame = w * h
        for (y in 0 until ch) for (x in 0 until cw) {
            val sx = x0 + x; val sy = y0 + y
            val yy = (nv21[sy * w + sx].toInt() and 0xFF) - 16
            val uvi = frame + (sy shr 1) * w + (sx and 1.inv())
            val v = (nv21[uvi].toInt() and 0xFF) - 128; val u = (nv21[uvi + 1].toInt() and 0xFF) - 128
            val c = 1192 * yy.coerceAtLeast(0)
            val r = ((c + 1634 * v) shr 10).coerceIn(0, 255); val g = ((c - 833 * v - 400 * u) shr 10).coerceIn(0, 255); val bl = ((c + 2066 * u) shr 10).coerceIn(0, 255)
            px[y * cw + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or bl
        }
        return android.graphics.Bitmap.createBitmap(px, cw, ch, android.graphics.Bitmap.Config.ARGB_8888)
    }

    /** kamerka FV, gdy działa */
    val fvCamera: FvCamera? get() = fv?.takeIf { it.running }
    @Volatile var lastLockAt = 0L
        private set
    private var lastLockTry = 0L

    /** Zablokuj bieżący (i poprzedni) plik pętli w radiu. [reason] do komunikatu. */
    fun lockClip(reason: String) {
        val now = SystemClock.elapsedRealtime()
        val l = loop
        if (l == null || !l.active) { setNotice("Nagrywanie nie działa – włącz je w ustawieniach (⚙ → Nagrania)"); return }
        if (now - lastLockTry < 15_000) return          // jeden klip na zdarzenie
        lastLockTry = now
        l.lock()
        lastLockAt = System.currentTimeMillis()
        setNotice("Klip zapisany ($reason)")
        broadcast(lastFrame, force = true)
    }

    private fun setNotice(s: String) { main.post { viewer?.onNotice(s) } }

    /** lista nagrań do CAR OS: broadcast pl.mati.caros.adas.RECORDINGS (json) – pliki w radiu */
    fun sendRecordings() {
        val l = loop
        kotlin.concurrent.thread(name = "rec-list") {
            val j = org.json.JSONObject().put("available", l != null).put("source", "phone")
            if (l != null) {
                j.put("sd", true).put("recording", l.active)
                j.put("locked", org.json.JSONArray(l.files(1).take(20).map { it.name }))
                j.put("normal", org.json.JSONArray(l.files(0).take(10).map { it.name }))
            }
            try { app.sendBroadcast(android.content.Intent(RECORDINGS_ACTION).setPackage(CAROS_PACKAGE).putExtra("json", j.toString())) } catch (_: Exception) {}
        }
    }

    // mocne hamowanie / uderzenie: akcelerometr (telefon) albo spadek prędkości (OBD / GPS)
    private var sensors: android.hardware.SensorManager? = null
    private var gLow = FloatArray(3)
    private var gInit = false
    private var shockHits = 0
    private var lastKmh = -1f
    private var lastKmhT = 0L

    private val accel = object : android.hardware.SensorEventListener {
        override fun onSensorChanged(e: android.hardware.SensorEvent) {
            val v = e.values
            if (!gInit) { gLow = v.copyOf(3); gInit = true; return }
            for (i in 0..2) gLow[i] = gLow[i] * 0.9f + v[i] * 0.1f   // grawitacja
            val dx = v[0] - gLow[0]; val dy = v[1] - gLow[1]; val dz = v[2] - gLow[2]
            val a = kotlin.math.sqrt(dx * dx + dy * dy + dz * dz)
            if (a > 6f) { if (++shockHits >= 2 && prefs.lockOnBrake) { shockHits = 0; lockClip("mocne hamowanie") } } else shockHits = 0
        }
        override fun onAccuracyChanged(s: android.hardware.Sensor?, a: Int) {}
    }

    private fun startSensors() {
        val sm = app.getSystemService(Context.SENSOR_SERVICE) as? android.hardware.SensorManager ?: return
        val acc = sm.getDefaultSensor(android.hardware.Sensor.TYPE_ACCELEROMETER) ?: return
        sensors = sm
        gInit = false
        sm.registerListener(accel, acc, android.hardware.SensorManager.SENSOR_DELAY_GAME)
    }

    private fun stopSensors() { sensors?.unregisterListener(accel); sensors = null }

    /** spadek prędkości > 6 m/s² (ok. 22 km/h na sekundę) */
    private fun checkBraking(t: Long, kmh: Float?) {
        if (kmh == null) { lastKmh = -1f; return }
        if (lastKmh >= 0f) {
            val dt = (t - lastKmhT) / 1000f
            if (dt >= 0.3f) {
                val dec = (lastKmh - kmh) / 3.6f / dt
                if (dec > 6f && lastKmh > 20f && prefs.lockOnBrake) lockClip("mocne hamowanie")
                lastKmh = kmh; lastKmhT = t
            }
        } else { lastKmh = kmh; lastKmhT = t }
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
        if (fv != null) loop?.detach()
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
        engine.reset(); lanes.reset(); curves.reset(); roadMarks.reset(); blueSigns.reset(); fovCalib.reset()
        setStatus(detector?.error ?: "")
        val p = PhoneCamera(o, app, { onPhoneFrame(it) }, loop)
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
            engine.reset(); lanes.reset(); curves.reset(); roadMarks.reset(); blueSigns.reset(); fovCalib.reset()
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
            val kmhNow = if (active == "video") prefs.testSpeed.takeIf { it >= 0f } else speed.kmh
            val ln = lanes.process(nv21, w, h, c, kmhNow, t0)
            val kmh = if (active == "video") prefs.testSpeed.takeIf { it >= 0f } else speed.kmh

            // kąt widzenia sam z ruchu kresek i prędkości z auta (tylko prawdziwa jazda, nie test z filmu)
            if (prefs.autoFov && active != "video" && !calib.running) {
                fovCalib.update(nv21, w, h, c, ln, t0, speed.kmh)?.let { nh ->
                    val v = Math.round(nh * 2f) / 2f
                    prefs.hfov = v
                    fovCalib.reset()
                    cfgDirty = true
                    setNotice("Kąt kamery ustawiony automatycznie: ${Math.round(v)}°")
                }
            }

            if (prefs.autoBonnet && active != "video" && !calib.running && !bonnet.running && !night) {
                val v = speed.kmh
                if (!bonnetAuto.running && t0 >= bonnetAutoNext && v != null && v >= 30f) bonnetAuto.start()
                if (bonnetAuto.running && v != null) {
                    bonnetAuto.feed(nv21, w, h, v)
                    if (!bonnetAuto.running) {
                        bonnetAutoNext = t0 + 5 * 60_000L
                        val r = bonnetAuto.result?.takeIf { it < 0.99f }
                        val last = bonnetAutoLast
                        if (r != null && last != null && kotlin.math.abs(r - last) < 0.01f && kotlin.math.abs(r - prefs.bonnet) > 0.012f) {
                            val nb = Math.round((r + last) / 2f * 1000f) / 1000f
                            prefs.bonnet = nb
                            cfgDirty = true
                            setNotice("Krawędź maski poprawiona automatycznie: %.3f".format(java.util.Locale.US, nb))
                        }
                        bonnetAutoLast = r
                    }
                }
            } else if (bonnetAuto.running) bonnetAuto.cancel()

            if (calib.running || bonnet.running) {
                // najpierw maska (z ruchu obrazu), równolegle horyzont (z linii pasa)
                val wasB = bonnet.running
                bonnet.feed(nv21, w, h, kmh)?.let { prefs.bonnet = it; cfgDirty = true }
                if (wasB && !bonnet.running && bonnet.result == null)
                    setNotice(if (bonnet.tooDark) "Za ciemno na znalezienie maski – zostaje %.3f. Powtórz kalibrację w dzień.".format(java.util.Locale.US, prefs.bonnet)
                              else "Nie znalazłem pewnie krawędzi maski – zostaje %.3f".format(java.util.Locale.US, prefs.bonnet))
                val wasC = calib.running
                val nh = calib.feed(ln, c, kmh, t0)
                if (nh != null && calib.running) { calibHorizon = nh; cfgDirty = true }
                if (wasC && !calib.running) {
                    val r = calib.result
                    if (r != null) {
                        prefs.horizon = r
                        setNotice("Horyzont ustawiony: %.3f".format(java.util.Locale.US, r))
                    } else setNotice("Kalibracja horyzontu: za mało prostej drogi z liniami – bez zmian")
                    calibHorizon = -1f
                    cfgDirty = true
                }
                val done = !calib.running && !bonnet.running
                val p = if (done) 1f else bonnet.progress * 0.3f + calib.progress * 0.7f
                val hint = if (bonnet.running) "Jedź – szukam krawędzi maski" else calib.hint
                main.post { viewer?.onCalib(p, hint, done) }
            }
            // znaki ograniczenia prędkości (OCR asynchronicznie, wynik do trackera)
            if (prefs.signs && active != "") {
                SignFinder.find(nv21, w, h).firstOrNull()?.let { cand -> signReader?.submit(nv21, w, h, cand) }
            }
            // tablice obszaru zabudowanego: co 3. klatkę, a gdy widać kandydata – każdą (decydują ujęcia z bliska)
            if (prefs.signs && active != "") {
                // koniec ograniczenia / koniec zakazów (B-34, B-42) – na zmianę z tablicami terenu
                if (endSigns.tracking || areaFrame % 3 == 1) {
                    endSigns.process(nv21, w, h, t0, c.yh.toInt())?.let {
                        val changed = synchronized(limitLogic) { limitLogic.onEnd() }
                        if (changed && prefs.announceLimit) {
                            val now = synchronized(limitLogic) { limitLogic.current() }
                            alerts.say("Koniec ograniczenia" + if (now != null) ", $now" else "")
                        }
                    }
                }
                if (areaSigns.tracking || areaFrame++ % 3 == 0) {
                    areaSigns.process(nv21, w, h, t0, c.yh.toInt())?.let { a ->
                        val changed = synchronized(limitLogic) { limitLogic.onArea(t0, a.sign) }
                        if (prefs.announceLimit) {
                            val now = synchronized(limitLogic) { limitLogic.current() }
                            alerts.say(when (a.sign) {
                                pl.mati.caros.adas.core.AreaSign.TOWN -> "Teren zabudowany" + if (changed && now != null) ", $now" else ""
                                pl.mati.caros.adas.core.AreaSign.TOWN_END -> "Koniec terenu zabudowanego" + if (changed && now != null) ", $now" else ""
                            })
                        }
                    }
                }
            }
            // zdjęcia znaków ostrzegawczych do nauki (tylko prawdziwa jazda)
            val fvc = fv
            fvc?.keepJpeg = prefs.collectSigns
            if (prefs.collectSigns && (active == "fv" || active == "camera") && (warnSigns.tracking || warnFrame++ % 2 == 0)) {
                when (val e = warnSigns.process(nv21, w, h, t0)) {
                    is pl.mati.caros.adas.core.WarnSigns.Event.Best -> {
                        val b = e.hit; val m = b.width / 2
                        val x0 = (b.left - m).coerceAtLeast(0); val y0 = (b.top - m).coerceAtLeast(0)
                        val x1 = (b.right + m).coerceAtMost(w); val y1 = (b.bottom + m).coerceAtMost(h)
                        val full = if (active == "fv") fvc?.cropFull(x0, y0, x1, y1) else null
                        warnCrop?.recycle()
                        warnCrop = full ?: cropNv21(nv21, w, h, x0, y0, x1, y1)
                        warnCropFull = full != null
                    }
                    is pl.mati.caros.adas.core.WarnSigns.Event.Done -> {
                        warnCrop?.let { SignCollector.save(app, it, e.hit.width * (if (warnCropFull) 2 else 1), warnCropFull) }
                        warnCrop = null
                    }
                    null -> {}
                }
            }
            // droga dwujezdniowa z ruchu aut (tylko prawdziwa jazda)
            if (prefs.signs && active != "video" && active != "") {
                if (roadKind.update(t0, dets, c, kmh)) synchronized(limitLogic) { limitLogic.onDual(roadKind.dual) }
            }
            val limit = if (prefs.signs) synchronized(limitLogic) {
                limitLogic.tick(t0, kmh, if (active == "video") null else speed.bearing)
                limitLogic.current()
            } else null
            val area = if (prefs.signs) synchronized(limitLogic) { limitLogic.area } else null
            val limitNote = if (prefs.signs) synchronized(limitLogic) { limitLogic.source() }?.takeIf { it != "znak" && it != "teren zabudowany" } else null
            // droga: zakręty z linii pasa, oznakowanie poziome, niebieskie znaki
            val curve = if (cfg.curves) curves.update(t0, ln) else null
            val road = cfg.islands || cfg.crosswalks
            val marks = if (road) roadMarks.process(nv21, w, h, c, t0, kmh, listOfNotNull(ln.left, ln.right)) else emptyList()
            val blue = if (road || prefs.signs) blueSigns.process(nv21, w, h) else null
            // autostrada / ekspresowa / strefa zamieszkania – do limitu, raz na znak
            if (prefs.signs && blue != null && blue.sign.forLimit && (blue.sign != lastBlueLimit || t0 - lastBlueAt > 30_000L)) {
                lastBlueLimit = blue.sign; lastBlueAt = t0
                val changed = synchronized(limitLogic) { limitLogic.onBlue(blue.sign) }
                if (changed && prefs.announceLimit) {
                    val now = synchronized(limitLogic) { limitLogic.current() }
                    alerts.say(blue.sign.label + if (now != null) ", $now" else "")
                }
            }
            val sign = if (road && blue?.sign?.forLimit == false) blue else null
            val stRaw = engine.update(t0, kmh, ln, dets, c, cfg, limit, curve, marks, sign)
            // ostrzeżenia wyłączone (kafelek w CAR OS): bez dźwięku i bez komunikatów na ekranie,
            // ale wykrywanie, blokowanie nagrań przy kolizji i statystyki jazdy działają dalej
            alerts.muted = !prefs.alerts
            val st = if (prefs.alerts) stRaw else pl.mati.caros.adas.core.AdasState(stRaw.lead, stRaw.vulnerable, stRaw.light,
                emptySet(), emptySet(), stRaw.leftGapM, stRaw.rightGapM, stRaw.curve, stRaw.marks, stRaw.sign)
            if (st.fired.isNotEmpty()) alerts.play(st.fired)
            if (active != "video") {
                if (prefs.lockOnCollision && (Alert.FCW in stRaw.fired || Alert.CUT_IN in stRaw.fired)) lockClip("ostrzeżenie o kolizji")
                checkBraking(t0, kmh)
            }
            if (active != "video") trips?.update(t0, kmh, stRaw)

            fpsN++
            if (t0 - fpsT >= 1000) { fps = fpsN * 1000f / (t0 - fpsT).coerceAtLeast(1); fpsN = 0; fpsT = t0 }
            val src = if (active == "video") "TEST" else speed.source
            val f = OverlayView.Frame(c, ln, dets, st, kmh, src, fps, SystemClock.elapsedRealtime() - t0, limit,
                town = area == pl.mati.caros.adas.core.LimitLogic.Area.TOWN, limitNote = limitNote)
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
            .putExtra("limit", f?.limit ?: 0)
            .putExtra("town", f?.town == true)
            .putExtra("camRec", loop?.active == true)
            .putExtra("camSd", true)
            .putExtra("lockedAt", lastLockAt)
            // zakręt: promień ze znakiem (− lewo, + prawo), 0 = prosto; zalecana prędkość
            .putExtra("curveR", st?.curve?.let { it.radiusM * it.dir } ?: 0f)
            .putExtra("curveKmh", st?.curve?.adviseKmh ?: 0)
            .putExtra("road", listOfNotNull(
                st?.marks?.firstOrNull { it.type == pl.mati.caros.adas.core.MarkType.CROSSWALK }?.let { "crosswalk" },
                st?.marks?.firstOrNull { it.type == pl.mati.caros.adas.core.MarkType.HATCH }?.let { "hatch" },
                st?.sign?.sign?.name?.lowercase(),
            ).joinToString(","))
        try { app.sendBroadcast(i) } catch (_: Exception) {}
    }

}
