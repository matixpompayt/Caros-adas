package pl.mati.caros.adas

import android.content.Context
import android.graphics.Bitmap
import android.os.Environment
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Zbieranie zdjęć mijanych znaków ostrzegawczych (trójkąty A-…) do nauki rozpoznawania piktogramów
 * („Uwaga piesi”, „Uwaga dzieci”…). Każdy znak raz – jego największe ujęcie; z kamerki FV wycięte
 * z pełnej klatki 1280×720. Folder: Android/data/…/files/Movies/znaki (udostępniany jak nagrania).
 */
object SignCollector {
    private const val MAX_FILES = 2000
    private val fmt = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)

    fun dir(ctx: Context): File = File(ctx.getExternalFilesDir(Environment.DIRECTORY_MOVIES), "znaki").apply { mkdirs() }

    fun count(ctx: Context): Int = dir(ctx).listFiles { f -> f.name.endsWith(".jpg") }?.size ?: 0

    /** zapis w tle; [full] – czy wycinek z pełnej rozdzielczości */
    fun save(ctx: Context, bmp: Bitmap, widthPx: Int, full: Boolean) {
        kotlin.concurrent.thread(name = "sign-save") {
            try {
                val d = dir(ctx)
                val f = File(d, "znak_${fmt.format(Date())}_${widthPx}px${if (full) "" else "_maly"}.jpg")
                f.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 92, it) }
                val all = d.listFiles { x -> x.name.endsWith(".jpg") }?.sortedBy { it.lastModified() } ?: return@thread
                if (all.size > MAX_FILES) all.take(all.size - MAX_FILES).forEach { it.delete() }
            } catch (_: Throwable) {}
        }
    }

    /** wszystkie zdjęcia w jednym pliku ZIP (do wysłania) */
    fun zip(ctx: Context): File? {
        val files = dir(ctx).listFiles { f -> f.name.endsWith(".jpg") }?.sortedBy { it.name } ?: return null
        if (files.isEmpty()) return null
        val out = File(ctx.getExternalFilesDir(Environment.DIRECTORY_MOVIES), "znaki_${fmt.format(Date())}.zip")
        java.util.zip.ZipOutputStream(out.outputStream().buffered()).use { z ->
            for (f in files) { z.putNextEntry(java.util.zip.ZipEntry(f.name)); f.inputStream().use { it.copyTo(z) }; z.closeEntry() }
        }
        return out
    }

    fun clear(ctx: Context) { dir(ctx).listFiles()?.forEach { it.delete() } }
}
