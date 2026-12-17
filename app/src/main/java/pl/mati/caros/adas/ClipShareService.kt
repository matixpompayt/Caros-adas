package pl.mati.caros.adas

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.RandomAccessFile
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/**
 * Wysyłanie nagrania do telefonu (CAR OS Connect) w sieci hotspotu – bez chmury.
 * Radio udostępnia wybrany plik przez HTTP (port [PORT]) pod losowym tokenem na [VALID_MS]; adres idzie do CAR OS,
 * a CAR OS wysyła go do telefonu szyfrowanym przekaźnikiem. Telefon pobiera plik prosto z radia (obsługa Range – wznawianie).
 * Usługa na pierwszym planie trzyma serwer, dopóki są aktywne nagrania do pobrania.
 */
class ClipShareService : Service() {

    private class Offer(val file: File, val until: Long) {
        @Volatile var sent = 0L
        @Volatile var done = false
    }

    private var server: ServerSocket? = null
    private val main = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Wysyłanie nagrań do telefonu", NotificationManager.IMPORTANCE_LOW))
        }
        try {
            val types = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
            ServiceCompat.startForeground(this, NOTIF_ID, notif("Czekam, aż telefon pobierze nagranie…", -1), types)
        } catch (_: Exception) {
            try { startForeground(NOTIF_ID, notif("Czekam, aż telefon pobierze nagranie…", -1)) } catch (_: Exception) {}
        }
        startServer()
        main.postDelayed(tick, 5000)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_NOT_STICKY

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        try { server?.close() } catch (_: Exception) {}
        server = null
        running = false
        super.onDestroy()
    }

    private fun notif(text: String, pct: Int): Notification = NotificationCompat.Builder(this, CHANNEL)
        .setSmallIcon(android.R.drawable.stat_sys_upload)
        .setContentTitle("Nagranie dla CAR OS Connect")
        .setContentText(text)
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .also { if (pct >= 0) it.setProgress(100, pct, false) }
        .build()

    /** co 5 s: postęp w powiadomieniu, koniec, gdy nic już nie czeka */
    private val tick = object : Runnable {
        override fun run() {
            val now = System.currentTimeMillis()
            offers.entries.removeIf { (_, o) -> now > o.until || (o.done && now - (doneAt[o] ?: now) > 60_000L) }
            if (offers.isEmpty()) { stopSelf(); return }
            val active = offers.values.firstOrNull { !it.done && it.sent > 0 }
            val text: String; val pct: Int
            if (active != null) {
                pct = (active.sent * 100 / maxOf(1L, active.file.length())).toInt().coerceIn(0, 100)
                text = "Telefon pobiera ${active.file.name} – $pct%"
            } else if (offers.values.all { it.done }) {
                pct = -1; text = "Wysłano do telefonu"
            } else {
                pct = -1; text = "Czekam, aż telefon pobierze nagranie (hotspot telefonu, radio w tej sieci)…"
            }
            try { getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notif(text, pct)) } catch (_: Exception) {}
            main.postDelayed(this, 5000)
        }
    }
    private val doneAt = ConcurrentHashMap<Offer, Long>()

    private fun startServer() {
        if (server != null) return
        val s = try { ServerSocket(PORT) } catch (_: Exception) { try { ServerSocket(0) } catch (_: Exception) { null } } ?: return
        server = s
        port = s.localPort
        running = true
        thread(name = "clip-server") {
            while (!s.isClosed) {
                val c = try { s.accept() } catch (_: Exception) { break }
                thread(name = "clip-conn") { try { serve(c) } catch (_: Exception) {} finally { try { c.close() } catch (_: Exception) {} } }
            }
        }
    }

    /** prosty HTTP/1.1: GET/HEAD /c/<token> z Range; /p/<token> – sprawdzenie, czy radio jest osiągalne */
    private fun serve(c: Socket) {
        c.soTimeout = 30_000
        val inp = BufferedInputStream(c.getInputStream())
        val lines = ArrayList<String>()
        val sb = StringBuilder()
        while (lines.size < 50) {
            val ch = try { inp.read() } catch (_: SocketTimeoutException) { return }
            if (ch < 0) return
            if (ch == '\n'.code) {
                val l = sb.toString().trimEnd('\r'); sb.setLength(0)
                if (l.isEmpty()) break
                lines += l
            } else if (sb.length < 4096) sb.append(ch.toChar())
        }
        val req = lines.firstOrNull()?.split(' ') ?: return
        if (req.size < 2) return
        val method = req[0]; val path = req[1]
        val out = c.getOutputStream()
        fun reply(code: String, body: String = "") {
            out.write("HTTP/1.1 $code\r\nContent-Type: text/plain\r\nContent-Length: ${body.toByteArray().size}\r\nConnection: close\r\n\r\n$body".toByteArray())
            out.flush()
        }
        val token = path.substringAfterLast('/')
        val o = offers[token]
        if (o == null || System.currentTimeMillis() > o.until || !o.file.exists()) { reply("404 Not Found", "Nagranie wygasło"); return }
        if (path.startsWith("/p/")) { reply("200 OK", "ok"); return }
        if (!path.startsWith("/c/") || (method != "GET" && method != "HEAD")) { reply("400 Bad Request"); return }
        val len = o.file.length()
        var start = 0L; var end = len - 1
        val range = lines.firstOrNull { it.startsWith("Range:", ignoreCase = true) }?.substringAfter(':')?.trim()
        if (range != null && range.startsWith("bytes=")) {
            val (a, b) = range.removePrefix("bytes=").split('-', limit = 2).let { it[0] to it.getOrElse(1) { "" } }
            start = a.toLongOrNull() ?: 0L
            b.toLongOrNull()?.let { end = minOf(it, len - 1) }
            if (start >= len) { reply("416 Range Not Satisfiable"); return }
        }
        val n = end - start + 1
        val head = StringBuilder()
            .append(if (range != null) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
            .append("Content-Type: video/mp4\r\n")
            .append("Content-Length: $n\r\n")
            .append("Accept-Ranges: bytes\r\n")
            .append("Content-Disposition: attachment; filename=\"${o.file.name}\"\r\n")
            .also { if (range != null) it.append("Content-Range: bytes $start-$end/$len\r\n") }
            .append("Connection: close\r\n\r\n")
        out.write(head.toString().toByteArray())
        if (method == "HEAD") { out.flush(); return }
        RandomAccessFile(o.file, "r").use { f ->
            f.seek(start)
            val buf = ByteArray(64 * 1024)
            var left = n
            while (left > 0) {
                val r = f.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                if (r < 0) break
                out.write(buf, 0, r)
                left -= r
                o.sent = start + (n - left)
            }
        }
        out.flush()
        if (end == len - 1 && o.sent >= len) { o.done = true; doneAt[o] = System.currentTimeMillis() }
    }

    companion object {
        const val PORT = 8737
        const val VALID_MS = 30 * 60_000L
        private const val CHANNEL = "clips"
        private const val NOTIF_ID = 47
        private val offers = ConcurrentHashMap<String, Offer>()
        @Volatile private var running = false
        @Volatile private var port = PORT
        private val rnd = SecureRandom()

        /** adresy IPv4 radia w sieciach lokalnych (Wi-Fi / hotspot) */
        fun localIps(): List<String> = try {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<Inet4Address>()
                .filter { it.isSiteLocalAddress }
                .map { it.hostAddress ?: "" }.filter { it.isNotEmpty() }
        } catch (_: Exception) { emptyList() }

        /**
         * Udostępnij plik i wyślij ofertę do CAR OS (→ telefon). Zwraca błąd do pokazania albo null.
         * Wywoływać poza wątkiem głównym (czeka na start usługi).
         * Wynik wysyłki z CAR OS przychodzi broadcastem pl.mati.caros.adas.CLIP_RESULT.
         */
        fun offer(ctx: Context, f: File): String? {
            if (!f.exists()) return "Plik nie istnieje"
            val ips = localIps()
            if (ips.isEmpty()) return "Radio nie jest w sieci Wi-Fi – włącz hotspot w telefonie i połącz z nim radio"
            val tokenBytes = ByteArray(16).also { rnd.nextBytes(it) }
            val token = tokenBytes.joinToString("") { "%02x".format(it) }
            val until = System.currentTimeMillis() + VALID_MS
            offers[token] = Offer(f, until)
            if (!running) {
                try { ContextCompat.startForegroundService(ctx, Intent(ctx, ClipShareService::class.java)) } catch (e: Exception) {
                    offers.remove(token); return "Nie mogę uruchomić wysyłania: ${e.message}"
                }
                // serwer startuje w onCreate – port ustalany tam (zwykle 8737)
                var w = 0
                while (!running && w < 30) { Thread.sleep(50); w++ }
            }
            val o = JSONObject()
                .put("id", token).put("name", f.name).put("size", f.length()).put("t", f.lastModified()).put("until", until)
                .put("urls", JSONArray().also { a -> ips.forEach { a.put("http://$it:$port/c/$token") } })
            return try {
                ctx.sendBroadcast(Intent("pl.mati.caros.adas.CLIP_OFFER").setPackage(Pipeline.CAROS_PACKAGE).putExtra("json", o.toString()))
                null
            } catch (e: Exception) { "Nie mogę wysłać do CAR OS: ${e.message}" }
        }

    }
}
