package pl.mati.caros.adas

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Aktualizacje online z GitHub Releases – jak w CAR OS.
 * Wersje: 1.0-beta1, 1.0-beta2 … 1.0 (stabilna jest „nowsza” od każdej bety tej samej wersji).
 */
object Updater {

    data class Release(val name: String, val notes: String, val apkUrl: String, val sizeBytes: Long)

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
    /** wywoływany na wątku głównym */
    var listener: ((State) -> Unit)? = null

    val currentVersion: String get() = BuildConfig.VERSION_NAME

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var worker: Thread? = null
    @Volatile private var cancelled = false

    private fun set(s: State) {
        state = s
        main.post { listener?.invoke(s) }
    }

    fun check(silent: Boolean = false) {
        if (state is State.Downloading || worker?.isAlive == true) return
        if (!silent) set(State.Checking)
        worker = Thread {
            try {
                val r = fetchLatest()
                if (r != null && versionKey(r.name) > versionKey(currentVersion)) set(State.Available(r))
                else set(if (silent) State.Idle else State.UpToDate)
            } catch (e: Exception) {
                set(if (silent) State.Idle else State.Error(e.message ?: "Brak połączenia"))
            }
        }.apply { isDaemon = true; start() }
    }

    fun download(ctx: Context) {
        val r = (state as? State.Available)?.r ?: return
        cancelled = false
        worker = Thread {
            val dir = File(ctx.cacheDir, "updates").apply { mkdirs() }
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
                            val buf = ByteArray(64 * 1024)
                            var done = 0L
                            var lastEmit = 0L
                            while (!cancelled) {
                                val n = input.read(buf)
                                if (n < 0) break
                                output.write(buf, 0, n)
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
                if (cancelled) { out.delete(); set(State.Available(r)); return@Thread }
                set(State.Ready(r, out))
            } catch (e: Exception) {
                out.delete()
                set(State.Error("Pobieranie nie powiodło się: ${e.message}"))
            }
        }.apply { isDaemon = true; start() }
    }

    fun cancel() { cancelled = true }

    /** Systemowy instalator. Za pierwszym razem trzeba zezwolić na instalację z tej aplikacji. */
    fun install(ctx: Context): Boolean {
        val s = state as? State.Ready ?: return false
        if (!ctx.packageManager.canRequestPackageInstalls()) {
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

    private fun fetchLatest(): Release? {
        val c = URL("https://api.github.com/repos/${BuildConfig.UPDATE_REPO}/releases/latest").openConnection() as HttpURLConnection
        c.connectTimeout = 10_000
        c.readTimeout = 15_000
        c.setRequestProperty("Accept", "application/vnd.github+json")
        c.setRequestProperty("User-Agent", "CarOS-ADAS")
        try {
            if (c.responseCode == 404) return null
            if (c.responseCode !in 200..299) throw IOException("Serwer aktualizacji: HTTP ${c.responseCode}")
            val json = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
            val name = json.optString("tag_name").removePrefix("v")
            val assets = json.optJSONArray("assets") ?: return null
            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                if (a.optString("name").endsWith(".apk")) {
                    return Release(name, json.optString("body").trim(), a.optString("browser_download_url"), a.optLong("size"))
                }
            }
            return null
        } finally {
            c.disconnect()
        }
    }

    /** „1.0-beta3” -> porównywalna liczba; brak bety = wersja stabilna (wyżej niż jej bety) */
    fun versionKey(v: String): Long {
        val m = Regex("""(\d+)\.(\d+)(?:\.(\d+))?(?:-beta\.?(\d+))?""").find(v) ?: return 0
        val (a, b, c, beta) = m.destructured
        return a.toLong() * 100_000_000L + b.toLong() * 100_000L + (c.toLongOrNull() ?: 0L) * 1_000L +
            (beta.toLongOrNull() ?: 999L)
    }
}
