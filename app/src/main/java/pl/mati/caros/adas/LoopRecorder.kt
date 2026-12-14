package pl.mati.caros.adas

import android.annotation.SuppressLint
import android.content.Context
import android.os.Environment
import android.os.Handler
import android.os.Looper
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

/**
 * Nagrywanie w pętli z kamery telefonu (CameraX VideoCapture), jak rejestrator:
 *  - pliki po [Prefs.segmentMin] min w  Android/data/…/files/Movies/CarOS ADAS/loop,
 *  - najstarsze kasowane, gdy pętla przekroczy [Prefs.loopGb] GB,
 *  - blokada: bieżący i poprzedni plik idą do …/locked (nie są kasowane).
 */
class LoopRecorder(private val ctx: Context, private val prefs: Prefs, private val onInfo: (String) -> Unit) {

    private val main = Handler(Looper.getMainLooper())
    private var capture: VideoCapture<Recorder>? = null
    private var rec: Recording? = null
    private var current: File? = null
    private var previous: File? = null
    private var lockCurrent = false
    @Volatile var active = false
        private set

    val loopDir: File get() = File(base(), "loop").apply { mkdirs() }
    val lockedDir: File get() = File(base(), "locked").apply { mkdirs() }
    private fun base() = File(ctx.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: ctx.filesDir, "CarOS ADAS")

    private val nameFmt = SimpleDateFormat("yyyy_MM_dd_HH_mm_ss", Locale.US)

    /** kamera (ponownie) podpięta – zacznij / kontynuuj nagrywanie */
    fun attach(vc: VideoCapture<Recorder>?) {
        main.post {
            stopSegment(restart = false)
            capture = vc
            if (vc != null && prefs.phoneRecord) { active = true; startSegment() } else active = false
        }
    }

    /** koniec (ADAS zatrzymany / inne źródło) */
    fun detach() = main.post {
        active = false
        stopSegment(restart = false)
        capture = null
    }

    /** zablokuj bieżący i poprzedni plik */
    fun lock(): Boolean {
        if (!active) return false
        main.post {
            lockCurrent = true
            previous?.let { moveToLocked(it); previous = null }
        }
        return true
    }

    private val cut = Runnable { stopSegment(restart = true) }

    @SuppressLint("MissingPermission")
    private fun startSegment() {
        val vc = capture ?: return
        if (!active) return
        val f = File(loopDir, nameFmt.format(Date()) + ".mp4")
        current = f
        lockCurrent = false
        try {
            rec = vc.output.prepareRecording(ctx, FileOutputOptions.Builder(f).build())
                .start(ContextCompat.getMainExecutor(ctx)) { e ->
                    if (e is VideoRecordEvent.Finalize) onFinalized(f, e)
                }
            main.postDelayed(cut, prefs.segmentMin.toLong().coerceIn(1, 10) * 60_000L)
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

    private fun onFinalized(f: File, e: VideoRecordEvent.Finalize) {
        if (e.hasError() && (!f.exists() || f.length() < 50_000)) {
            f.delete()
        } else if (lockCurrent && f == current) {
            moveToLocked(f)
            previous = null
        } else {
            previous = f
        }
        if (f == current) current = null
        trim()
        if (restartAfter && active) { restartAfter = false; startSegment() }
    }

    private fun moveToLocked(f: File) {
        if (!f.exists()) return
        val dst = File(lockedDir, f.name)
        if (!f.renameTo(dst)) try { f.copyTo(dst, true); f.delete() } catch (_: Exception) {}
    }

    /** pętla nie większa niż limit – kasuj najstarsze */
    private fun trim() {
        val limit = (prefs.loopGb.toDouble() * 1024 * 1024 * 1024).toLong()
        val files = loopDir.listFiles { x -> x.name.endsWith(".mp4") && x != current }?.sortedBy { it.name } ?: return
        var total = files.sumOf { it.length() }
        for (x in files) {
            if (total <= limit) break
            total -= x.length()
            x.delete()
        }
    }

    /** pliki do przeglądania: 1 = zablokowane, 0 = wszystkie (pętla + zablokowane) */
    fun files(type: Int): List<File> {
        val locked = lockedDir.listFiles { x -> x.name.endsWith(".mp4") }?.toList().orEmpty()
        val all = if (type == 1) locked else locked + loopDir.listFiles { x -> x.name.endsWith(".mp4") && x != current }?.toList().orEmpty()
        return all.sortedByDescending { it.name }
    }

    fun isLocked(f: File) = f.parentFile == lockedDir

    fun lockFile(f: File) { if (!isLocked(f)) moveToLocked(f) }
}
