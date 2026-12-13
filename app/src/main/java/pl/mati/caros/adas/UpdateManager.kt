package pl.mati.caros.adas

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.core.content.FileProvider
import org.json.JSONArray
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/**
 * Aktualizacje online z GitHub Releases – jak w CAR OS.
 * Wydanie: tag v0.1-betaN, w opisie ukryty numer builda „<!-- code:123 -->” (= versionCode).
 */
object UpdateManager {

    data class Release(val code: Int, val name: String, val notes: String, val apkUrl: String, val sizeBytes: Long)

    sealed class State {
        object Idle : State()
        object Checking : State()
        object UpToDate : State()
        data class Available(val r: Release) : State()
        data class Downloading(val r: Release, val progress: Float) : State()
        data class Ready(val r: Release, val file: File) : State()
        data class Error(val message: String) : State()
    }

    @Volatile var state: State = State.Idle
        private set
    private val listeners = LinkedHashSet<(State) -> Unit>()
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var cancelled = false

    val currentVersion: String get() = BuildConfig.VERSION_NAME

    fun addListener(l: (State) -> Unit) { listeners += l; l(state) }
    fun removeListener(l: (State) -> Unit) { listeners -= l }

    private fun set(s: State) {
        state = s
        main.post { listeners.toList().forEach { it(s) } }
    }

    fun check(silent: Boolean = false) {
        if (state is State.Downloading || state is State.Checking) return
        if (!silent) set(State.Checking)
        thread(name = "update-check") {
            try {
                val r = fetchLatest()
                if (r != null && r.code > BuildConfig.VERSION_CODE) set(State.Available(r))
                else if (!silent) set(State.UpToDate)
            } catch (e: Exception) {
                if (!silent) set(State.Error(e.message ?: "Brak połączenia"))
            }
        }
    }

    fun download(ctx: Context) {
        val r = when (val s = state) {
            is State.Available -> s.r
            is State.Error -> return check()
            else -> return
        }
        cancelled = false
        val app = ctx.applicationContext
        thread(name = "update-download") {
            val dir = File(app.cacheDir, "updates").apply { mkdirs() }
            val out = File(dir, "update.apk")
            try {
                set(State.Downloading(r, 0f))
                val c = (URL(r.apkUrl).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = true
                    connectTimeout = 15_000
                    readTimeout = 30_000
                    setRequestProperty("Accept", "application/octet-stream")
                }
                try {
                    if (c.responseCode !in 200..299) throw IOException("HTTP ${c.responseCode}")
                    val total = if (c.contentLengthLong > 0) c.contentLengthLong else r.sizeBytes
                    c.inputStream.use { input ->
                        out.outputStream().use { output ->
                            val b = ByteArray(64 * 1024)
                            var done = 0L
                            var lastEmit = 0L
                            while (!cancelled) {
                                val n = input.read(b)
                                if (n < 0) break
                                output.write(b, 0, n)
                                done += n
                                val now = System.currentTimeMillis()
                                if (now - lastEmit > 150 && total > 0) {
                                    lastEmit = now
                                    set(State.Downloading(r, (done.toFloat() / total).coerceIn(0f, 1f)))
                                }
                            }
                        }
                    }
                } finally {
                    c.disconnect()
                }
                if (cancelled) { out.delete(); set(State.Available(r)); return@thread }
                set(State.Ready(r, out))
            } catch (e: Exception) {
                out.delete()
                set(State.Error("Pobieranie nie powiodło się: ${e.message}"))
            }
        }
    }

    fun cancel() { cancelled = true }

    /** Systemowy instalator. Za pierwszym razem Android poprosi o zgodę na instalację z tej aplikacji. */
    fun install(ctx: Context): Boolean {
        val s = state as? State.Ready ?: return false
        if (android.os.Build.VERSION.SDK_INT >= 26 && !ctx.packageManager.canRequestPackageInstalls()) {
            val i = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + ctx.packageName))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try { ctx.startActivity(i) } catch (_: Exception) {}
            return false
        }
        val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", s.file)
        @Suppress("DEPRECATION")
        val i = Intent(Intent.ACTION_INSTALL_PACKAGE)
            .setData(uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
        return try { ctx.startActivity(i); true } catch (_: Exception) { false }
    }

    /** najnowsze wydanie (także beta) z najwyższym numerem builda */
    private fun fetchLatest(): Release? {
        val c = URL("https://api.github.com/repos/${BuildConfig.UPDATE_REPO}/releases?per_page=20").openConnection() as HttpURLConnection
        c.connectTimeout = 10_000
        c.readTimeout = 15_000
        c.setRequestProperty("Accept", "application/vnd.github+json")
        c.setRequestProperty("User-Agent", "CarOS-ADAS")
        try {
            if (c.responseCode == 404) return null
            if (c.responseCode !in 200..299) throw IOException("Serwer aktualizacji: HTTP ${c.responseCode}")
            val arr = JSONArray(c.inputStream.bufferedReader().use { it.readText() })
            var best: Release? = null
            for (k in 0 until arr.length()) {
                val json = arr.getJSONObject(k)
                if (json.optBoolean("draft")) continue
                val body = json.optString("body")
                val code = Regex("""code:(\d+)""").find(body)?.groupValues?.get(1)?.toIntOrNull() ?: continue
                if (best != null && code <= best.code) continue
                val assets = json.optJSONArray("assets") ?: continue
                for (i in 0 until assets.length()) {
                    val a = assets.getJSONObject(i)
                    if (!a.optString("name").endsWith(".apk")) continue
                    best = Release(
                        code = code,
                        name = json.optString("tag_name").removePrefix("v"),
                        notes = body.replace(Regex("""<!--.*?-->"""), "").trim(),
                        apkUrl = a.optString("browser_download_url"),
                        sizeBytes = a.optLong("size"),
                    )
                    break
                }
            }
            return best
        } finally {
            c.disconnect()
        }
    }
}
