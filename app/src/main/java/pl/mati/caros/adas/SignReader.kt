package pl.mati.caros.adas

import android.graphics.Bitmap
import android.os.SystemClock
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import pl.mati.caros.adas.core.SignFinder
import pl.mati.caros.adas.core.SpeedLimitTracker

/**
 * Odczyt liczby ze znaku ograniczenia prędkości: wycinek środka znaku → ML Kit (OCR na urządzeniu,
 * bez internetu i opłat). Jeden odczyt naraz, nie częściej niż co 150 ms.
 */
class SignReader(private val onValue: (Int) -> Unit, private val onZone: (Int?) -> Unit = {}) {

    private val rec = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    @Volatile private var busy = false
    private var last = 0L
    private var n = 0

    fun submit(nv21: ByteArray, w: Int, h: Int, c: SignFinder.Candidate) {
        val now = SystemClock.elapsedRealtime()
        if (busy || now - last < 150 || c.size < MIN_SIZE) return
        last = now
        val cx = (c.left + c.right) / 2f; val cy = (c.top + c.bottom) / 2f
        val sz = (c.right - c.left).toFloat()
        // co trzeci odczyt: szerszy wycinek wokół znaku – napis „STREFA” (B-43, strefa ograniczonej prędkości)
        if (++n % 3 == 0) {
            val bmp = crop(nv21, w, h, cx - sz * 1.5f, cy - sz * 2.1f, sz * 3f, sz * 4.2f, 240, 336)
            busy = true
            rec.process(InputImage.fromBitmap(bmp, 0))
                .addOnSuccessListener { t ->
                    val up = t.text.uppercase()
                    if (up.contains("STREF")) onZone(SpeedLimitTracker.parse(up))
                }
                .addOnCompleteListener { busy = false }
            return
        }
        // środek znaku (bez czerwonej obwódki), powiększony do SIZE x SIZE
        val cw = (c.right - c.left) * 0.74f
        val ch = (c.bottom - c.top) * 0.74f
        val bmp = crop(nv21, w, h, cx - cw / 2, cy - ch / 2, cw, ch, SIZE, SIZE)
        busy = true
        rec.process(InputImage.fromBitmap(bmp, 0))
            .addOnSuccessListener { t -> SpeedLimitTracker.parse(t.text)?.let(onValue) }
            .addOnCompleteListener { busy = false }
    }

    /** wycinek NV21 → bitmapa RGB [ow]×[oh] */
    private fun crop(nv21: ByteArray, w: Int, h: Int, x0: Float, y0: Float, cw: Float, ch: Float, ow: Int, oh: Int): Bitmap {
        val px = IntArray(ow * oh)
        val frame = w * h
        for (dy in 0 until oh) {
            val sy = (y0 + dy * ch / oh).toInt().coerceIn(0, h - 1)
            val uvRow = frame + (sy shr 1) * w
            for (dx in 0 until ow) {
                val sx = (x0 + dx * cw / ow).toInt().coerceIn(0, w - 1)
                val yy = (nv21[sy * w + sx].toInt() and 0xFF) - 16
                val uvi = uvRow + (sx and 1.inv())
                val v = (nv21[uvi].toInt() and 0xFF) - 128
                val u = (nv21[uvi + 1].toInt() and 0xFF) - 128
                val y1 = 1192 * yy.coerceAtLeast(0)
                val r = ((y1 + 1634 * v) shr 10).coerceIn(0, 255)
                val g = ((y1 - 833 * v - 400 * u) shr 10).coerceIn(0, 255)
                val b = ((y1 + 2066 * u) shr 10).coerceIn(0, 255)
                px[dy * ow + dx] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return Bitmap.createBitmap(px, ow, oh, Bitmap.Config.ARGB_8888)
    }

    fun close() { try { rec.close() } catch (_: Exception) {} }

    companion object {
        const val SIZE = 160
        const val MIN_SIZE = 22
    }
}
