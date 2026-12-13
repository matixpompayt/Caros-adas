package pl.mati.caros.adas

import android.content.Context
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import pl.mati.caros.adas.core.Det
import java.io.Closeable
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

/**
 * Detektor obiektów TFLite (SSD MobileNet v1 COCO, kwantyzowany 300x300).
 * Działa też z innymi modelami SSD z post-processingiem TFLite (wyjścia: boxes, classes, scores, count),
 * także float – rozmiar i typ wejścia czytane z modelu.
 */
class Detector(ctx: Context, threads: Int = 4) : Closeable {

    var error: String? = null
        private set

    private val interp: Interpreter?
    private val inSize: Int
    private val quant: Boolean
    private val input: ByteBuffer?
    private val maxDet: Int
    private val boxes: Array<Array<FloatArray>>
    private val classes: Array<FloatArray>
    private val scores: Array<FloatArray>
    private val count = FloatArray(1)

    init {
        var i: Interpreter? = null
        var size = 300
        var q = true
        var n = 10
        try {
            val fd = ctx.assets.openFd(MODEL)
            val buf = FileInputStream(fd.fileDescriptor).channel
                .map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
            i = Interpreter(buf, Interpreter.Options().setNumThreads(threads))
            val t = i.getInputTensor(0)
            size = t.shape()[1]
            q = t.dataType() == DataType.UINT8
            n = i.getOutputTensor(0).shape()[1]
        } catch (e: Exception) {
            error = "Brak modelu ($MODEL): ${e.message}"
            i = null
        }
        interp = i
        inSize = size
        quant = q
        maxDet = n
        input = if (i != null) ByteBuffer.allocateDirect(size * size * 3 * (if (q) 1 else 4)).order(ByteOrder.nativeOrder()) else null
        boxes = Array(1) { Array(n) { FloatArray(4) } }
        classes = Array(1) { FloatArray(n) }
        scores = Array(1) { FloatArray(n) }
    }

    val ready get() = interp != null

    /** nv21: klatka w*h, wynik w pikselach tej klatki */
    fun detect(nv21: ByteArray, w: Int, h: Int, minScore: Float = 0.35f): List<Det> {
        val it = interp ?: return emptyList()
        val buf = input!!
        buf.rewind()
        val frame = w * h
        for (dy in 0 until inSize) {
            val sy = dy * h / inSize
            val yRow = sy * w
            val uvRow = frame + (sy shr 1) * w
            for (dx in 0 until inSize) {
                val sx = dx * w / inSize
                val yy = (nv21[yRow + sx].toInt() and 0xFF) - 16
                val uvi = uvRow + (sx and 1.inv())
                val v = (nv21[uvi].toInt() and 0xFF) - 128
                val u = (nv21[uvi + 1].toInt() and 0xFF) - 128
                val y1 = 1192 * yy.coerceAtLeast(0)
                val r = ((y1 + 1634 * v) shr 10).coerceIn(0, 255)
                val g = ((y1 - 833 * v - 400 * u) shr 10).coerceIn(0, 255)
                val b = ((y1 + 2066 * u) shr 10).coerceIn(0, 255)
                if (quant) {
                    buf.put(r.toByte()); buf.put(g.toByte()); buf.put(b.toByte())
                } else {
                    buf.putFloat((r - 127.5f) / 127.5f); buf.putFloat((g - 127.5f) / 127.5f); buf.putFloat((b - 127.5f) / 127.5f)
                }
            }
        }
        buf.rewind()
        val outputs = hashMapOf<Int, Any>(0 to boxes, 1 to classes, 2 to scores, 3 to count)
        it.runForMultipleInputsOutputs(arrayOf<Any>(buf), outputs)
        val out = ArrayList<Det>()
        val n = count[0].toInt().coerceIn(0, maxDet)
        for (k in 0 until n) {
            val s = scores[0][k]
            if (s < minScore) continue
            val bx = boxes[0][k] // ymin, xmin, ymax, xmax (0..1)
            out += Det(
                cls = classes[0][k].toInt(),
                score = s,
                left = bx[1].coerceIn(0f, 1f) * w,
                top = bx[0].coerceIn(0f, 1f) * h,
                right = bx[3].coerceIn(0f, 1f) * w,
                bottom = bx[2].coerceIn(0f, 1f) * h,
            )
        }
        return out
    }

    override fun close() { interp?.close() }

    companion object {
        const val MODEL = "detect.tflite"
        val LABELS = mapOf(0 to "osoba", 1 to "rower", 2 to "auto", 3 to "motocykl", 5 to "autobus", 7 to "ciężarówka")
    }
}
