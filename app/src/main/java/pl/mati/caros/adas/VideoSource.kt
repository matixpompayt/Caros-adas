package pl.mati.caros.adas

import android.content.Context
import android.graphics.Bitmap
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.SystemClock
import kotlin.concurrent.thread

/**
 * Tryb testowy: odtwarza film (z telefonu / radia) w czasie rzeczywistym, w pętli, i podaje klatki
 * do tej samej analizy co kamera. Klatki zmniejszane do szerokości ≤640 px (NV21) + bitmapa do podglądu.
 */
class VideoSource(
    private val ctx: Context,
    private val uri: Uri,
    private val sink: (ByteArray, Int, Int) -> Unit,      // NV21 – odbiorca kopiuje, jeśli potrzebuje
    private val show: (Bitmap) -> Unit,
    private val onError: (String) -> Unit,
) {
    @Volatile var running = false
        private set
    @Volatile var paused = false

    private var nv21 = ByteArray(0)
    private var argb = IntArray(0)
    private val bmps = arrayOfNulls<Bitmap>(2)
    private var bmpIdx = 0

    fun start() {
        if (running) return
        running = true
        thread(name = "adas-video") {
            try {
                while (running) playOnce()
            } catch (e: Throwable) {
                if (running) onError(e.message ?: e.javaClass.simpleName)
            }
            running = false
        }
    }

    fun stop() { running = false }

    private fun playOnce() {
        val ex = MediaExtractor()
        ex.setDataSource(ctx, uri, null)
        var track = -1
        var fmt: MediaFormat? = null
        for (i in 0 until ex.trackCount) {
            val f = ex.getTrackFormat(i)
            if (f.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true) { track = i; fmt = f; break }
        }
        if (track < 0 || fmt == null) { ex.release(); throw IllegalStateException("W pliku nie ma obrazu wideo") }
        ex.selectTrack(track)
        val rotation = if (fmt.containsKey(MediaFormat.KEY_ROTATION)) fmt.getInteger(MediaFormat.KEY_ROTATION) else 0
        val codec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!)
        fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
        codec.configure(fmt, null, null, 0)
        codec.start()
        val info = MediaCodec.BufferInfo()
        var inputDone = false
        var firstPts = -1L
        var startAt = 0L
        try {
            while (running) {
                if (!inputDone) {
                    val ii = codec.dequeueInputBuffer(5_000)
                    if (ii >= 0) {
                        val b = codec.getInputBuffer(ii)!!
                        val n = ex.readSampleData(b, 0)
                        if (n < 0) {
                            codec.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(ii, 0, n, ex.sampleTime, 0)
                            ex.advance()
                        }
                    }
                }
                val oi = codec.dequeueOutputBuffer(info, 5_000)
                if (oi >= 0) {
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) { codec.releaseOutputBuffer(oi, false); break }
                    // tempo jak w nagraniu
                    if (firstPts < 0) { firstPts = info.presentationTimeUs; startAt = SystemClock.elapsedRealtime() }
                    while (paused && running) { Thread.sleep(50); startAt += 50 }
                    val due = startAt + (info.presentationTimeUs - firstPts) / 1000
                    val wait = due - SystemClock.elapsedRealtime()
                    if (wait > 0) Thread.sleep(wait.coerceAtMost(200))
                    val img = codec.getOutputImage(oi)
                    if (img != null) {
                        handle(img, rotation)
                        img.close()
                    }
                    codec.releaseOutputBuffer(oi, false)
                }
            }
        } finally {
            try { codec.stop() } catch (_: Exception) {}
            codec.release()
            ex.release()
        }
    }

    private fun handle(img: Image, rotation: Int) {
        val crop = img.cropRect
        val sw = crop.width()
        val sh = crop.height()
        val rot = ((rotation % 360) + 360) % 360
        val dispW = if (rot == 90 || rot == 270) sh else sw
        val dispH = if (rot == 90 || rot == 270) sw else sh
        val tw = minOf(640, dispW) and 1.inv()
        val th = (dispH.toLong() * tw / dispW).toInt() and 1.inv()
        val need = tw * th * 3 / 2
        if (nv21.size != need) { nv21 = ByteArray(need); argb = IntArray(tw * th); bmps.fill(null) }

        val yP = img.planes[0]; val uP = img.planes[1]; val vP = img.planes[2]
        val yB = yP.buffer; val uB = uP.buffer; val vB = vP.buffer
        val yRow = yP.rowStride; val yPix = yP.pixelStride
        val uRow = uP.rowStride; val uPix = uP.pixelStride
        val vRow = vP.rowStride; val vPix = vP.pixelStride
        val ox = crop.left; val oy = crop.top
        val frame = tw * th

        for (dy in 0 until th) {
            for (dx in 0 until tw) {
                // punkt w obrazie wyświetlanym (pełna rozdzielczość) -> punkt w źródle
                val fx = dx * dispW / tw
                val fy = dy * dispH / th
                val sx: Int; val sy: Int
                when (rot) {
                    90 -> { sx = fy; sy = sh - 1 - fx }
                    180 -> { sx = sw - 1 - fx; sy = sh - 1 - fy }
                    270 -> { sx = sw - 1 - fy; sy = fx }
                    else -> { sx = fx; sy = fy }
                }
                val px = sx + ox; val py = sy + oy
                val yv = yB.get(py * yRow + px * yPix).toInt() and 0xFF
                nv21[dy * tw + dx] = yv.toByte()
                val cx = px shr 1; val cy = py shr 1
                val v = vB.get(cy * vRow + cx * vPix).toInt() and 0xFF
                val u = uB.get(cy * uRow + cx * uPix).toInt() and 0xFF
                if (dy and 1 == 0 && dx and 1 == 0) {
                    val o = frame + (dy shr 1) * tw + dx
                    nv21[o] = v.toByte(); nv21[o + 1] = u.toByte()
                }
                val y1 = 1192 * (yv - 16).coerceAtLeast(0)
                val vv = v - 128; val uu = u - 128
                val r = ((y1 + 1634 * vv) shr 10).coerceIn(0, 255)
                val g = ((y1 - 833 * vv - 400 * uu) shr 10).coerceIn(0, 255)
                val b = ((y1 + 2066 * uu) shr 10).coerceIn(0, 255)
                argb[dy * tw + dx] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        bmpIdx = 1 - bmpIdx
        val bmp = bmps[bmpIdx] ?: Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888).also { bmps[bmpIdx] = it }
        bmp.setPixels(argb, 0, tw, 0, 0, tw, th)
        show(bmp)
        sink(nv21, tw, th)
    }
}
