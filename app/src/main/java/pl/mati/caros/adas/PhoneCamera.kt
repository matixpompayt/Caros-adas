package pl.mati.caros.adas

import android.content.Context
import android.util.Size
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import java.util.concurrent.Executors

/**
 * Tylna kamera telefonu (CameraX): klatki YUV do analizy (~640x480, 4:3) – działa też w tle (w usłudze),
 * a podgląd ([setPreview]) dochodzi tylko, gdy ekran ADAS jest otwarty.
 */
class PhoneCamera(
    private val owner: LifecycleOwner,
    private val ctx: Context,
    private val onFrame: (ImageProxy) -> Unit,   // odbiorca MUSI zamknąć ImageProxy
    private val loop: LoopRecorder? = null,      // nagrywanie w pętli (null = bez nagrywania)
) {
    private var video: androidx.camera.video.VideoCapture<androidx.camera.video.Recorder>? = null
    private var provider: ProcessCameraProvider? = null
    private val exec = Executors.newSingleThreadExecutor { r -> Thread(r, "phone-cam") }
    private var view: PreviewView? = null
    private var onError: (String) -> Unit = {}
    var running = false
        private set

    fun start(onError: (String) -> Unit) {
        if (running) return
        running = true
        this.onError = onError
        val future = ProcessCameraProvider.getInstance(ctx)
        future.addListener({
            if (!running) return@addListener
            try {
                provider = future.get()
                bind()
            } catch (e: Exception) {
                running = false
                onError(e.message ?: e.javaClass.simpleName)
            }
        }, ContextCompat.getMainExecutor(ctx))
    }

    /** Podgląd na ekranie (null = tylko analiza w tle). */
    fun setPreview(v: PreviewView?) {
        if (view === v) return
        view = v
        if (running && provider != null) try { bind() } catch (e: Exception) { onError(e.message ?: e.javaClass.simpleName) }
    }

    private fun bind() {
        val p = provider ?: return
        val ratio = AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY
        val analysis = ImageAnalysis.Builder()
            .setResolutionSelector(
                ResolutionSelector.Builder()
                    .setAspectRatioStrategy(ratio)
                    .setResolutionStrategy(ResolutionStrategy(Size(640, 480), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER))
                    .build()
            )
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
            .build()
        analysis.setAnalyzer(exec) { img -> onFrame(img) }
        p.unbindAll()
        val v = view
        val preview = v?.let {
            Preview.Builder()
                .setResolutionSelector(ResolutionSelector.Builder().setAspectRatioStrategy(ratio).build())
                .build().also { pr -> pr.setSurfaceProvider(it.surfaceProvider) }
        }
        val base = listOfNotNull<androidx.camera.core.UseCase>(preview, analysis)
        // nagrywanie: VideoCapture razem z analizą (i podglądem); gdy telefon nie da rady – bez nagrywania
        if (loop != null) {
            val vc = video ?: androidx.camera.video.VideoCapture.withOutput(
                androidx.camera.video.Recorder.Builder()
                    .setQualitySelector(
                        androidx.camera.video.QualitySelector.from(
                            androidx.camera.video.Quality.HD,
                            androidx.camera.video.FallbackStrategy.lowerQualityOrHigherThan(androidx.camera.video.Quality.SD),
                        )
                    ).build()
            ).also { video = it }
            try {
                p.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, *(base + vc).toTypedArray())
                loop.attach(vc)
                return
            } catch (e: Exception) {
                p.unbindAll()
                video = null
                loop.attach(null)
                onError("Nagrywanie niedostępne na tym telefonie (${e.message})")
            }
        }
        p.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, *base.toTypedArray())
    }

    fun stop() {
        running = false
        loop?.detach()
        try { provider?.unbindAll() } catch (_: Exception) {}
    }

    companion object {
        /** YUV_420_888 -> NV21 (Y, potem VU naprzemiennie); obrót o 180° gdy telefon odwrócony */
        fun toNv21(img: ImageProxy, out: ByteArray) {
            val w = img.width
            val h = img.height
            val yP = img.planes[0]; val uP = img.planes[1]; val vP = img.planes[2]
            val yB = yP.buffer; val uB = uP.buffer; val vB = vP.buffer
            val yRow = yP.rowStride
            var o = 0
            if (yP.pixelStride == 1 && yRow == w) {
                yB.position(0); yB.get(out, 0, w * h); o = w * h
            } else {
                for (r in 0 until h) {
                    yB.position(r * yRow)
                    yB.get(out, o, w)
                    o += w
                }
            }
            val uvRow = vP.rowStride
            val uvPix = vP.pixelStride
            val uRow = uP.rowStride
            val uPix = uP.pixelStride
            for (r in 0 until h / 2) {
                for (c in 0 until w / 2) {
                    out[o++] = vB.get(r * uvRow + c * uvPix)
                    out[o++] = uB.get(r * uRow + c * uPix)
                }
            }
            if (img.imageInfo.rotationDegrees == 180) rotate180(out, w, h)
        }

        private fun rotate180(d: ByteArray, w: Int, h: Int) {
            var i = 0; var j = w * h - 1
            while (i < j) { val t = d[i]; d[i] = d[j]; d[j] = t; i++; j-- }
            val base = w * h
            var a = 0; var b = w * h / 2 - 2
            while (a < b) {
                val v = d[base + a]; val u = d[base + a + 1]
                d[base + a] = d[base + b]; d[base + a + 1] = d[base + b + 1]
                d[base + b] = v; d[base + b + 1] = u
                a += 2; b -= 2
            }
        }
    }
}
