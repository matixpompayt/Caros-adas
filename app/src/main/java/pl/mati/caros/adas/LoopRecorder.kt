package pl.mati.caros.adas

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Paint
import android.graphics.Rect
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.core.content.ContextCompat
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Nagrywanie w pętli w pamięci radia / telefonu, jak rejestrator.
 * Dwa tryby:
 *  - kamera telefonu: CameraX VideoCapture ([attach]),
 *  - kamerka FV: klatki JPEG z podglądu kodowane sprzętowo do MP4 ([attachFrames] + [frameJpeg]).
 * Pliki po [Prefs.segmentMin] min w  Android/data/…/files/Movies/CarOS ADAS/loop  w pamięci wewnętrznej
 * (pamięć wewnętrzna, bez kart SD); najstarsze kasowane, gdy pętla przekroczy [Prefs.loopGb] GB
 * albo zaczyna brakować miejsca; blokada: bieżący i poprzedni plik idą do …/locked.
 */
class LoopRecorder(private val ctx: Context, private val prefs: Prefs, private val onInfo: (String) -> Unit) {

    private val main = Handler(Looper.getMainLooper())
    private var capture: VideoCapture<Recorder>? = null
    private var rec: Recording? = null
    @Volatile private var current: File? = null
    private var previous: File? = null
    /** pliki do zablokowania po zamknięciu (wątek główny) */
    private val toLock = HashSet<File>()
    @Volatile var active = false
        private set
    /** "" / "camera" (telefon) / "frames" (kamerka FV) */
    @Volatile private var mode = ""

    private val nameFmt = SimpleDateFormat("yyyy_MM_dd_HH_mm_ss", Locale.US)

    // ------------------------------------------------------------ miejsce zapisu

    private fun volumes(): List<File> = try {
        ctx.getExternalFilesDirs(Environment.DIRECTORY_MOVIES).filterNotNull()
            .filter { Environment.getExternalStorageState(it) == Environment.MEDIA_MOUNTED }
    } catch (_: Exception) { emptyList() }

    /** wolne miejsce w wybranej pamięci [GB] */
    fun freeGb(): Float = try { StatFs(base().path).availableBytes / 1e9f } catch (_: Exception) { -1f }

    private fun base(): File {
        val v = volumes()
        val root = v.firstOrNull() ?: ctx.filesDir
        return File(root, "CarOS ADAS")
    }

    private fun bases(): List<File> = listOf(base())

    val loopDir: File get() = File(base(), "loop").apply { mkdirs() }
    val lockedDir: File get() = File(base(), "locked").apply { mkdirs() }

    /** pełna ścieżka pliku po samej nazwie (z CAR OS) */
    fun find(name: String): File? = bases().flatMap { listOf(File(it, "locked/$name"), File(it, "loop/$name")) }.firstOrNull { it.exists() }

    // ------------------------------------------------------------ kamera telefonu (CameraX)

    /** kamera (ponownie) podpięta – zacznij / kontynuuj nagrywanie */
    fun attach(vc: VideoCapture<Recorder>?) {
        main.post {
            if (mode == "frames") return@post
            stopSegment(restart = false)
            capture = vc
            if (vc != null && prefs.phoneRecord) { mode = "camera"; active = true; startSegment() } else { active = false; mode = "" }
        }
    }

    /** koniec (ADAS zatrzymany / inne źródło) */
    fun detach() = main.post {
        if (mode == "frames") { stopFrames(); return@post }
        active = false
        mode = ""
        stopSegment(restart = false)
        capture = null
    }

    private val cut = Runnable { if (mode == "frames") cutFrames() else stopSegment(restart = true) }

    @SuppressLint("MissingPermission")
    private fun startSegment() {
        val vc = capture ?: return
        if (!active) return
        val f = newFile()
        current = f
        try {
            rec = vc.output.prepareRecording(ctx, FileOutputOptions.Builder(f).build())
                .start(ContextCompat.getMainExecutor(ctx)) { e ->
                    if (e is VideoRecordEvent.Finalize) segmentDone(f, ok = !e.hasError() || (f.exists() && f.length() >= 50_000))
                }
            main.postDelayed(cut, segmentMs())
        } catch (e: Exception) {
            active = false
            onInfo("Nagrywanie: ${e.message}")
        }
    }

    private var restartAfter = false

    private fun stopSegment(restart: Boolean) {
        main.removeCallbacks(cut)
        restartAfter = restart
        val r = rec ?: run { if (restart) startSegment(); return }
        rec = null
        try { r.stop() } catch (_: Exception) {}
    }

    // ------------------------------------------------------------ kamerka FV (klatki JPEG → MP4)

    private val enc = Executors.newSingleThreadExecutor { r -> Thread(r, "fv-rec") }
    private val encBusy = AtomicBoolean(false)
    private var jpeg = ByteArray(0)
    private var jpegLen = 0
    private var encoder: FrameEncoder? = null     // tylko na wątku fv-rec
    private var frameBmp: Bitmap? = null
    private var failed = false
    /** koder sprawdzony w tym uruchomieniu (50 klatek bez wywałki) */
    @Volatile private var coderOk = false

    /** kamerka FV podpięta – nagrywaj jej obraz do pamięci radia */
    fun attachFrames() = main.post {
        if (mode == "camera") stopSegment(restart = false)
        capture = null
        mode = "frames"
        active = true
        failed = false
        main.removeCallbacks(cut)
        main.postDelayed(cut, segmentMs())
    }

    /** klatka JPEG z kamerki (wątek kamerki); gdy koder zajęty – pomijamy */
    fun frameJpeg(data: ByteArray, off: Int, len: Int) {
        if (mode != "frames" || !active) return
        if (!encBusy.compareAndSet(false, true)) return
        if (jpeg.size < len) jpeg = ByteArray(len + 65536)
        System.arraycopy(data, off, jpeg, 0, len)
        jpegLen = len
        enc.execute {
            try { encodeFrame() } catch (e: Throwable) { encFail(e) } finally { encBusy.set(false) }
        }
    }

    private fun encodeFrame() {
        if (mode != "frames" || failed) return
        val o = BitmapFactory.Options().apply { inMutable = true; inBitmap = frameBmp }
        val bmp = try { BitmapFactory.decodeByteArray(jpeg, 0, jpegLen, o) } catch (_: IllegalArgumentException) {
            BitmapFactory.decodeByteArray(jpeg, 0, jpegLen, BitmapFactory.Options().apply { inMutable = true })
        } ?: return
        frameBmp = bmp
        overlay?.invoke()?.let { stamp(bmp, it) }
        var e = encoder
        if (e == null) {
            val f = newFile()
            if (!coderOk) CrashLog.mark(CrashLog.REC)
            e = FrameEncoder(f, bmp.width, bmp.height)
            encoder = e
            current = f
        }
        e.draw(bmp)
        if (!coderOk && e.frames >= 50) { coderOk = true; CrashLog.clear(CrashLog.REC) }
    }

    /** napis na nagraniu: prędkość (duża, lewy górny róg) i kalibracja ADAS (mała, lewy dolny) */
    class Stamp(val kmh: Float?, val src: String, val calib: String)

    /** dostawca napisu (Pipeline); null = bez napisu */
    @Volatile var overlay: (() -> Stamp?)? = null

    private val stampBg = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = 0x99000000.toInt() }
    private val stampBig = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt(); typeface = android.graphics.Typeface.create(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD)
    }
    private val stampSmall = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFE0E0E0.toInt() }

    private fun stamp(b: Bitmap, s: Stamp) {
        if (!b.isMutable) return
        val c = android.graphics.Canvas(b)
        val u = b.height / 720f
        stampBig.textSize = 46f * u
        stampSmall.textSize = 20f * u
        val big = s.kmh?.let { "${Math.round(it)} km/h" } ?: "— km/h"
        val sub = if (s.kmh != null) s.src else "brak prędkości"
        val w = maxOf(stampBig.measureText(big), stampSmall.measureText(sub)) + 32f * u
        val r = android.graphics.RectF(16f * u, 16f * u, 16f * u + w, 16f * u + 90f * u)
        c.drawRoundRect(r, 14f * u, 14f * u, stampBg)
        c.drawText(big, r.left + 16f * u, r.top + 52f * u, stampBig)
        c.drawText(sub, r.left + 16f * u, r.top + 78f * u, stampSmall)
        if (s.calib.isNotEmpty()) {
            val cw = stampSmall.measureText(s.calib) + 20f * u
            val cr = android.graphics.RectF(16f * u, b.height - 44f * u, 16f * u + cw, b.height - 14f * u)
            c.drawRoundRect(cr, 8f * u, 8f * u, stampBg)
            c.drawText(s.calib, cr.left + 10f * u, cr.bottom - 9f * u, stampSmall)
        }
    }

    private fun encFail(t: Throwable) {
        failed = true
        val e = encoder
        encoder = null
        e?.let { try { it.finish() } catch (_: Throwable) {} ; main.post { segmentDone(it.file, ok = it.frames > 10) } }
        main.post { active = false }
        CrashLog.clear(CrashLog.REC)
        onInfo("Nagrywanie w radiu nie działa: ${t.message ?: t.javaClass.simpleName}")
    }

    /** zacznij nowy plik (np. zmiana pamięci) */
    fun newSegment() = main.post {
        when (mode) {
            "frames" -> { main.removeCallbacks(cut); cutFrames() }
            "camera" -> stopSegment(restart = true)
        }
    }

    /** koniec pliku – zamknij bieżący, następny zacznie się z kolejną klatką */
    private fun cutFrames() {
        main.postDelayed(cut, segmentMs())
        enc.execute { closeEncoder() }
    }

    private fun closeEncoder() {
        val e = encoder ?: return
        encoder = null
        try { e.finish() } catch (_: Throwable) {}
        CrashLog.clear(CrashLog.REC)
        main.post { segmentDone(e.file, ok = e.frames > 10) }
    }

    private fun stopFrames() {
        main.removeCallbacks(cut)
        active = false
        mode = ""
        enc.execute { closeEncoder(); frameBmp = null }
    }

    // ------------------------------------------------------------ wspólne

    private fun segmentMs() = prefs.segmentMin.toLong().coerceIn(1, 10) * 60_000L

    private fun newFile(): File = File(loopDir, nameFmt.format(Date()) + ".mp4")

    /** zablokuj bieżący i poprzedni plik */
    fun lock(): Boolean {
        if (!active) return false
        main.post {
            current?.let { toLock += it }
            previous?.let { moveToLocked(it); previous = null }
        }
        return true
    }

    /** plik zamknięty (wątek główny) */
    private fun segmentDone(f: File, ok: Boolean) {
        if (!ok || !f.exists() || f.length() < 50_000) {
            f.delete()
        } else if (toLock.remove(f)) {
            moveToLocked(f)
            if (previous == f) previous = null
        } else {
            previous = f
        }
        toLock.remove(f)
        if (f == current) current = null
        trim()
        if (restartAfter && active && mode == "camera") { restartAfter = false; startSegment() }
    }

    private fun moveToLocked(f: File) {
        if (!f.exists()) return
        val dir = File(f.parentFile?.parentFile ?: base(), "locked").apply { mkdirs() }
        val dst = File(dir, f.name)
        if (!f.renameTo(dst)) try { f.copyTo(dst, true); f.delete() } catch (_: Exception) {}
    }

    /** pętla nie większa niż limit i min. 0,5 GB wolnego – kasuj najstarsze */
    private fun trim() {
        val limit = (prefs.loopGb.toDouble() * 1024 * 1024 * 1024).toLong()
        val cur = current
        val files = bases().flatMap { File(it, "loop").listFiles { x -> x.name.endsWith(".mp4") && x != cur }?.toList().orEmpty() }
            .sortedBy { it.name }
        var total = files.sumOf { it.length() }
        val stat = try { StatFs(base().path) } catch (_: Exception) { null }
        var free = stat?.availableBytes ?: Long.MAX_VALUE
        for (x in files) {
            if (total <= limit && free >= MIN_FREE) break
            val n = x.length()
            if (x.delete()) { total -= n; free += n }
        }
        if (free < MIN_FREE && active) onInfo("Mało miejsca na nagrania – zwolnij pamięć albo zmniejsz pętlę")
    }

    /** pliki do przeglądania: 1 = zablokowane, 0 = wszystkie (pętla + zablokowane) – z obu pamięci */
    fun files(type: Int): List<File> {
        val cur = current
        val dirs = if (type == 1) listOf("locked") else listOf("locked", "loop")
        return bases().flatMap { b -> dirs.flatMap { d -> File(b, d).listFiles { x -> x.name.endsWith(".mp4") && x != cur }?.toList().orEmpty() } }
            .sortedByDescending { it.name }
    }

    fun isLocked(f: File) = f.parentFile?.name == "locked"

    fun lockFile(f: File) { if (!isLocked(f)) moveToLocked(f) }

    companion object {
        private const val MIN_FREE = 500L * 1024 * 1024
    }
}

/**
 * Koder H.264 z wejściem YUV (COLOR_FormatYUV420Flexible + getInputImage – obsługiwane przez każdy koder od API 21).
 * Znaczniki czasu z zegara (zmienna liczba klatek – film odtwarza się w czasie rzeczywistym). Wszystko na jednym wątku.
 */
class FrameEncoder(val file: File, srcW: Int, srcH: Int) {
    private val w = (srcW.coerceAtMost(1920) / 16) * 16
    private val h = (srcH.coerceAtMost(1088) / 16) * 16
    private val codec: MediaCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
    private var muxer: MediaMuxer? = null
    private var track = -1
    private var muxing = false
    private val info = MediaCodec.BufferInfo()
    private val argb = IntArray(w * h)
    private val yRow = ByteArray(w)
    private var scaled: Bitmap? = null
    private var t0 = -1L
    private var lastPts = -1L
    var frames = 0
        private set

    init {
        val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_BIT_RATE, (w * h * 7).coerceIn(1_500_000, 12_000_000))   // 720p ≈ 6,5 Mb/s
            setInteger(MediaFormat.KEY_FRAME_RATE, 25)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        try {
            codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            muxer = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        } catch (e: Exception) {
            try { codec.release() } catch (_: Exception) {}
            file.delete()
            throw e
        }
    }

    fun draw(bmp: Bitmap) {
        val idx = codec.dequeueInputBuffer(20_000)
        if (idx < 0) { drain(false); return }          // koder nie nadąża – klatka pominięta
        val img = codec.getInputImage(idx)
        val now = System.nanoTime()
        if (t0 < 0) t0 = now
        val pts = (now - t0) / 1000
        if (img == null) { codec.queueInputBuffer(idx, 0, 0, pts, 0); return }
        val src = if (bmp.width == w && bmp.height == h) bmp else {
            val s = scaled ?: Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { scaled = it }
            android.graphics.Canvas(s).drawBitmap(bmp, null, Rect(0, 0, w, h), Paint(Paint.FILTER_BITMAP_FLAG))
            s
        }
        src.getPixels(argb, 0, w, 0, 0, w, h)
        val pl = img.planes
        // Y
        val yb = pl[0].buffer; val yrs = pl[0].rowStride; val yps = pl[0].pixelStride
        for (y in 0 until h) {
            var p = y * w
            if (yps == 1) {
                for (x in 0 until w) {
                    val c = argb[p++]
                    yRow[x] = (((66 * ((c shr 16) and 0xFF) + 129 * ((c shr 8) and 0xFF) + 25 * (c and 0xFF) + 128) shr 8) + 16).toByte()
                }
                yb.position(y * yrs); yb.put(yRow, 0, w)
            } else {
                for (x in 0 until w) {
                    val c = argb[p++]
                    yb.put(y * yrs + x * yps, (((66 * ((c shr 16) and 0xFF) + 129 * ((c shr 8) and 0xFF) + 25 * (c and 0xFF) + 128) shr 8) + 16).toByte())
                }
            }
        }
        // U, V (co drugi piksel, co druga linia)
        val ub = pl[1].buffer; val urs = pl[1].rowStride; val ups = pl[1].pixelStride
        val vb = pl[2].buffer; val vrs = pl[2].rowStride; val vps = pl[2].pixelStride
        for (y in 0 until h / 2) {
            var p = 2 * y * w
            for (x in 0 until w / 2) {
                val c = argb[p]; p += 2
                val r = (c shr 16) and 0xFF; val g = (c shr 8) and 0xFF; val b = c and 0xFF
                ub.put(y * urs + x * ups, (((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128).toByte())
                vb.put(y * vrs + x * vps, (((112 * r - 94 * g - 18 * b + 128) shr 8) + 128).toByte())
            }
        }
        codec.queueInputBuffer(idx, 0, w * h * 3 / 2, pts, 0)
        frames++
        drain(false)
    }

    fun finish() {
        try {
            val idx = codec.dequeueInputBuffer(100_000)
            if (idx >= 0) codec.queueInputBuffer(idx, 0, 0, (System.nanoTime() - maxOf(t0, 0L)) / 1000, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            drain(true)
        } finally {
            try { codec.stop() } catch (_: Exception) {}
            try { codec.release() } catch (_: Exception) {}
            try { if (muxing) muxer?.stop() } catch (_: Exception) {}
            try { muxer?.release() } catch (_: Exception) {}
        }
    }

    private fun drain(end: Boolean) {
        val m = muxer ?: return
        val t = System.currentTimeMillis()
        while (true) {
            val i = codec.dequeueOutputBuffer(info, if (end) 20_000L else 0L)
            when {
                i == MediaCodec.INFO_TRY_AGAIN_LATER -> { if (!end || System.currentTimeMillis() - t > 3000) return }
                i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    if (!muxing) { track = m.addTrack(codec.outputFormat); m.start(); muxing = true }
                }
                i >= 0 -> {
                    val buf = codec.getOutputBuffer(i)
                    val cfg = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                    if (buf != null && !cfg && info.size > 0 && muxing && info.presentationTimeUs > lastPts) {
                        buf.position(info.offset); buf.limit(info.offset + info.size)
                        m.writeSampleData(track, buf, info)
                        lastPts = info.presentationTimeUs
                    }
                    codec.releaseOutputBuffer(i, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
            }
        }
    }
}
