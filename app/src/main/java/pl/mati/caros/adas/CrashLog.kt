package pl.mati.caros.adas

import android.content.Context
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Zapis błędów, które wywalają aplikację:
 *  - wyjątki Javy/Kotlina → files/crash.txt (pokazywane przy następnym uruchomieniu),
 *  - „okruszek” przed ryzykowną operacją natywną (np. koder wideo) – jeśli proces padnie, zanim go zdejmiemy,
 *    przy następnym starcie wiemy, co było robione.
 */
object CrashLog {
    private var installed = false
    private lateinit var app: Context

    fun install(ctx: Context) {
        if (installed) return
        installed = true
        app = ctx.applicationContext
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try {
                val sw = StringWriter()
                e.printStackTrace(PrintWriter(sw))
                val crumb = sp().getString(KEY, null)
                File(app.filesDir, FILE).writeText(
                    "ADAS ${BuildConfig.VERSION_NAME} · ${SimpleDateFormat("dd.MM.yyyy HH:mm:ss", Locale.US).format(Date())}\n" +
                        "Wątek: ${t.name}\n" + (if (crumb != null) "W trakcie: $crumb\n" else "") + "\n" + sw.toString().take(6000)
                )
            } catch (_: Throwable) {}
            prev?.uncaughtException(t, e)
        }
    }

    private fun sp() = app.getSharedPreferences("crash", Context.MODE_PRIVATE)

    /** zapisz synchronicznie, co zaraz robimy (przeżyje natywny crash) */
    fun mark(what: String) { if (installed) sp().edit().putString(KEY, what).commit() }
    /** zdejmij okruszek ([what] = tylko gdy to ten) */
    fun clear(what: String? = null) {
        if (!installed) return
        val cur = sp().getString(KEY, null) ?: return
        if (what == null || cur == what) sp().edit().remove(KEY).commit()
    }

    /** okruszek z poprzedniego uruchomienia (proces padł w trakcie) – raz */
    fun takeCrumb(): String? {
        if (!installed) return null
        val c = sp().getString(KEY, null) ?: return null
        sp().edit().remove(KEY).commit()
        return c
    }

    /** treść ostatniego błędu – raz */
    fun takeReport(): String? {
        if (!installed) return null
        val f = File(app.filesDir, FILE)
        if (!f.exists()) return null
        return try { f.readText() } catch (_: Exception) { null } finally { f.delete() }
    }

    /**
     * Systemowy log wywałek (bufor „crash” logcata – widać w nim też błędy natywne, np. z USB / kodera).
     * [onlyNew] = tylko wpisy od ostatniego sprawdzenia. Uruchamiać poza wątkiem głównym.
     */
    fun systemCrashes(onlyNew: Boolean): String? {
        if (!installed) return null
        val lines = try {
            val p = Runtime.getRuntime().exec(arrayOf("logcat", "-d", "-b", "crash", "-v", "time", "-t", "400"))
            val out = p.inputStream.bufferedReader().readLines()
            try { p.destroy() } catch (_: Exception) {}
            out.filter { it.isNotBlank() && !it.startsWith("-----") }
        } catch (_: Exception) { return null }
        if (lines.isEmpty()) return null
        val last = sp().getString("lastCrashLine", null)
        val fresh = if (onlyNew && last != null) {
            val i = lines.lastIndexOf(last)
            if (i >= 0) lines.drop(i + 1) else lines
        } else lines
        if (onlyNew) sp().edit().putString("lastCrashLine", lines.last()).apply()
        if (fresh.isEmpty()) return null
        return fresh.takeLast(150).joinToString("\n")
    }

    const val REC = "nagrywanie w radiu (koder wideo)"
    const val USB_OPEN = "łączenie z kamerką FV (USB)"
    private const val KEY = "crumb"
    private const val FILE = "crash.txt"
}
