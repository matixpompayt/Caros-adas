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
class SignReader(private val onValue: (Int) -> Unit) {

    private val rec = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    @Volatile private var busy = false
    private var last = 0L
    private val px = IntArray(SIZE * SIZE)

    fun submit(nv21: ByteArray, w: Int, h: Int, c: SignFinder.Candidate) {
        val now = SystemClock.elapsedRealtime()
        if (busy || now - last < 150 || c.size < MIN_SIZE) return
        last = now
        // środek znaku (bez czerwonej obwódki), powiększony do SIZE x SIZE
        val cw = (c.right - c.left) * 0.74f
        val ch = (c.bottom - c.top) * 0.74f
        val x0 = (c.left + c.right) / 2f - cw / 2
        val y0 = (c.top + c.bottom) / 2f - ch / 2
        val frame = w * h
        for (dy in 0 until SIZE) {
            val sy = (y0 + dy * ch / SIZE).toInt().coerceIn(0, h - 1)
            val uvRow = frame + (sy shr 1) * w
            for (dx in 0 until SIZE) {
                val sx = (x0 + dx * cw / SIZE).toInt().coerceIn(0, w - 1)
                val yy = (nv21[sy * w + sx].toInt() and 0xFF) - 16
                val uvi = uvRow + (sx and 1.inv())
                val v = (nv21[uvi].toInt() and 0xFF) - 128
                val u = (nv21[uvi + 1].toInt() and 0xFF) - 128
                val y1 = 1192 * yy.coerceAtLeast(0)
                val r = ((y1 + 1634 * v) shr 10).coerceIn(0, 255)
                val g = ((y1 - 833 * v - 400 * u) shr 10).coerceIn(0, 255)
                val b = ((y1 + 2066 * u) shr 10).coerceIn(0, 255)
                px[dy * SIZE + dx] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        val bmp = Bitmap.createBitmap(px, SIZE, SIZE, Bitmap.Config.ARGB_8888)
        busy = true
        rec.process(InputImage.fromBitmap(bmp, 0))
            .addOnSuccessListener { t -> SpeedLimitTracker.parse(t.text)?.let(onValue) }
            .addOnCompleteListener { busy = false }
    }

    fun close() { try { rec.close() } catch (_: Exception) {} }

    companion object {
        const val SIZE = 160
        const val MIN_SIZE = 22
    }
}
