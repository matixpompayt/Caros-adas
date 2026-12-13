package pl.mati.caros.adas

import android.content.Context
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.gpu.CompatibilityList
import org.tensorflow.lite.gpu.GpuDelegate
import pl.mati.caros.adas.core.Det
import java.io.Closeable
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import kotlin.math.abs

/**
 * Detektor obiektów TFLite z post-processingiem SSD (wyjścia: ramki, klasy, wyniki, liczba).
 *  - „fast”: SSD MobileNet v1 COCO (300x300, uint8) – szybki, słabszy na daleko,
 *  - „accurate”: EfficientDet-Lite0 (320x320) – dokładniejszy, najlepiej na GPU,
 *  - „auto”: EfficientDet na GPU, jeśli GPU działa; inaczej SSD na CPU.
 * Kolejność wyjść „klasy / wyniki” rozpoznawana sama, więc pasuje też do innych modeli SSD.
 * Tworzyć i używać na jednym wątku (wymóg delegata GPU).
 */
class Detector(ctx: Context, model: String = "auto", wantGpu: Boolean = true, threads: Int = 4) : Closeable {

    var error: String? = null
        private set
    /** np. „EfficientDet · GPU” – do trybu diagnostycznego */
    var info: String = "—"
        private set

    private var interp: Interpreter? = null
    private var gpu: GpuDelegate? = null
    private var inSize = 300
    private var quant = true
    private var maxDet = 10
    private var input: ByteBuffer? = null
    private var boxesIdx = 0
    private var countIdx = 3
    private var pairIdx = intArrayOf(1, 2)
    /** która z dwóch tablic [1,N] to klasy (0/1 w [pairIdx]); -1 = jeszcze nie wiadomo */
    private var classesSlot = -1
    private lateinit var boxes: Array<Array<FloatArray>>
    private lateinit var pairA: Array<FloatArray>
    private lateinit var pairB: Array<FloatArray>
    private val count = FloatArray(1)

    init {
        val gpuOk = wantGpu && try { CompatibilityList().isDelegateSupportedOnThisDevice } catch (_: Throwable) { false }
        val order = when (model) {
            "fast" -> listOf(FAST to false)
            "accurate" -> listOf(ACC_GPU to true, ACC_CPU to false, FAST to false)
            else -> listOf(ACC_GPU to true, FAST to false)
        }.filter { (_, g) -> !g || gpuOk }.ifEmpty { listOf(FAST to false) }
        val errors = ArrayList<String>()
        for ((file, useGpu) in order) {
            val buf = try { load(ctx, file) } catch (e: Exception) { errors += "$file: brak"; continue }
            try {
                open(buf, useGpu, threads)
                info = (if (file == FAST) "SSD MobileNet" else "EfficientDet-Lite0") + if (useGpu) " · GPU" else " · CPU"
                break
            } catch (e: Throwable) {
                errors += "$file${if (useGpu) " GPU" else ""}: ${e.message}"
                close()
            }
        }
        if (interp == null) error = "Brak modelu detekcji (${errors.joinToString("; ")})"
    }

    private fun load(ctx: Context, file: String): MappedByteBuffer {
        val fd = ctx.assets.openFd(file)
        return FileInputStream(fd.fileDescriptor).channel.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
    }

    private fun open(buf: MappedByteBuffer, useGpu: Boolean, threads: Int) {
        val opts = Interpreter.Options().setNumThreads(threads)
        if (useGpu) {
            val g = GpuDelegate(CompatibilityList().bestOptionsForThisDevice)
            gpu = g
            opts.addDelegate(g)
        }
        val i = Interpreter(buf, opts)
        interp = i
        val t = i.getInputTensor(0)
        inSize = t.shape()[1]
        quant = t.dataType() == DataType.UINT8
        input = ByteBuffer.allocateDirect(inSize * inSize * 3 * (if (quant) 1 else 4)).order(ByteOrder.nativeOrder())

        // wyjścia po kształcie: [1,N,4] ramki, [1] liczba, dwa [1,N] – klasy i wyniki
        val pairs = ArrayList<Int>()
        for (k in 0 until i.outputTensorCount) {
            val s = i.getOutputTensor(k).shape()
            when {
                s.size == 3 && s[2] == 4 -> { boxesIdx = k; maxDet = s[1] }
                s.size == 1 || (s.size == 2 && s[1] == 1) -> countIdx = k
                else -> pairs += k
            }
        }
        if (pairs.size != 2) throw IllegalStateException("nieobsługiwane wyjścia modelu")
        pairIdx = pairs.toIntArray()
        boxes = Array(1) { Array(maxDet) { FloatArray(4) } }
        pairA = Array(1) { FloatArray(maxDet) }
        pairB = Array(1) { FloatArray(maxDet) }
    }

    val ready get() = interp != null

    /** nv21: klatka w*h, wynik w pikselach tej klatki */
    fun detect(nv21: ByteArray, w: Int, h: Int, minScore: Float = 0.3f): List<Det> {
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
        val outputs = hashMapOf<Int, Any>(boxesIdx to boxes, pairIdx[0] to pairA, pairIdx[1] to pairB, countIdx to count)
        it.runForMultipleInputsOutputs(arrayOf<Any>(buf), outputs)
        val n = count[0].toInt().coerceIn(0, maxDet)
        if (n == 0) return emptyList()
        if (classesSlot < 0) classesSlot = guessClasses(n)
        val classes = if (classesSlot == 0) pairA[0] else pairB[0]
        val scores = if (classesSlot == 0) pairB[0] else pairA[0]
        val out = ArrayList<Det>()
        for (k in 0 until n) {
            val s = scores[k]
            if (s < minScore) continue
            val bx = boxes[0][k] // ymin, xmin, ymax, xmax (0..1)
            out += Det(
                cls = classes[k].toInt(),
                score = s,
                left = bx[1].coerceIn(0f, 1f) * w,
                top = bx[0].coerceIn(0f, 1f) * h,
                right = bx[3].coerceIn(0f, 1f) * w,
                bottom = bx[2].coerceIn(0f, 1f) * h,
            )
        }
        return out
    }

    /** klasy to liczby całkowite, wyniki – ułamki 0..1 malejąco */
    private fun guessClasses(n: Int): Int {
        fun frac(a: FloatArray) = (0 until n).sumOf { k -> abs(a[k] - Math.round(a[k])).toDouble() }
        val fa = frac(pairA[0]); val fb = frac(pairB[0])
        return if (fa < fb) 0 else 1
    }

    override fun close() {
        try { interp?.close() } catch (_: Throwable) {}
        try { gpu?.close() } catch (_: Throwable) {}
        interp = null
        gpu = null
    }

    companion object {
        const val FAST = "detect.tflite"
        const val ACC_CPU = "efficientdet_lite0_int8.tflite"
        const val ACC_GPU = "efficientdet_lite0_fp16.tflite"
        val LABELS = mapOf(0 to "osoba", 1 to "rower", 2 to "auto", 3 to "motocykl", 5 to "autobus", 7 to "ciężarówka", 9 to "światła")
    }
}
