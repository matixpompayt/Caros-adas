package pl.mati.caros.adas

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import androidx.core.content.ContextCompat
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.thread

/**
 * Kamerki ADAS/DVR „FVSM” (apka com.fvsm.camera, układ Huiying).
 * Nie są UVC – udają pendrive (USB Mass Storage, VID 0x0951 / PID 0x1666).
 * Obraz czyta się blokami SCSI READ(10) z protokołu Bulk-Only:
 *   LBA 0x2C0 – nagłówek 512 B (u32 nr klatki, u32 długość, u32 typ, u32 znacznik końca),
 *   LBA 0x2C1… – dane klatki; typ 0xE9 = podgląd JPEG 1280x720.
 * Klatka jest poprawna, gdy u32 na pozycji (długość − 16) = znacznik z nagłówka.
 */
class FvCamera(
    private val ctx: Context,
    private val sink: (ByteArray, Int, Int) -> Unit,   // NV21 do analizy
    private val show: (Bitmap) -> Unit,                 // podgląd
    private val onState: (String) -> Unit,              // komunikaty dla użytkownika
    private val onLost: () -> Unit,                     // kamera zniknęła / błąd
) {
    @Volatile var running = false
        private set

    /** Stan kamerki z nagłówka (bajty 0x10…). */
    data class CamState(
        val playback: Boolean,   // tryb odtwarzania
        val recording: Boolean,
        val mute: Boolean,
        val sd: Int,             // 0 = brak karty
        val locked: Boolean,     // bieżący plik zablokowany
        val backState: Int,      // stan odtwarzania
        val backPos: Int,        // pozycja odtwarzania [s]
        val videoDur: Int,       // długość odtwarzanego pliku [s]
    ) {
        val hasSd get() = sd != 0
    }

    @Volatile var state: CamState? = null
        private set
    /** false = nie podawaj klatek do analizy (np. podczas odtwarzania nagrań) */
    @Volatile var analyze = true
    /** surowe klatki JPEG z podglądu na żywo (nagrywanie w radiu); null = nie nagrywamy */
    @Volatile var onJpeg: ((ByteArray, Int, Int) -> Unit)? = null
    /** czy kamerka ma nagrywać na swoją kartę (false = nagrywa tylko radio) */
    @Volatile var camRecord = true
    private var recApplied = false
    /** true = pętla obrazu stoi (np. pobieranie pliku) */
    @Volatile private var hold = false
    /** true = czytamy tylko nagłówek ze stanem, bez obrazu (komendy listy plików) */
    @Volatile private var quiet = false
    @Volatile private var holding = false
    private val io = java.util.concurrent.locks.ReentrantLock()
    private var timeSynced = false

    private val usb = ctx.getSystemService(Context.USB_SERVICE) as UsbManager
    private var conn: UsbDeviceConnection? = null
    private var intf: UsbInterface? = null
    private var epIn: UsbEndpoint? = null
    private var epOut: UsbEndpoint? = null
    private var device: UsbDevice? = null
    private var tag = 1
    private var receiverOn = false

    private val permReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            if (i.action != ACTION_PERM) return
            val d = device ?: return
            if (usb.hasPermission(d)) open(d) else onState("Brak zgody na kamerę USB")
        }
    }

    /** true = znaleziono kamerę (otwiera się, ew. po zgodzie) */
    fun start(): Boolean {
        val d = find(usb) ?: return false
        device = d
        if (!receiverOn) {
            ContextCompat.registerReceiver(ctx, permReceiver, IntentFilter(ACTION_PERM), ContextCompat.RECEIVER_NOT_EXPORTED)
            receiverOn = true
        }
        if (usb.hasPermission(d)) open(d) else {
            onState("Zezwól na dostęp do kamery USB")
            val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            val pi = PendingIntent.getBroadcast(ctx, 0, Intent(ACTION_PERM).setPackage(ctx.packageName), flags)
            usb.requestPermission(d, pi)
        }
        return true
    }

    fun stop() {
        stopped = true
        running = false
        if (receiverOn) { try { ctx.unregisterReceiver(permReceiver) } catch (_: Exception) {}; receiverOn = false }
    }

    @Volatile private var stopped = false
    @Volatile private var opening = false

    /**
     * Otwieranie na osobnym wątku, dopiero gdy poprzednie połączenie (np. przed restartem) jest całkiem zamknięte –
     * dwa połączenia naraz do tej samej kamerki wywalają systemową obsługę USB.
     */
    private fun open(d: UsbDevice) {
        if (running || opening) return
        opening = true
        val prev = lastWorker
        lastWorker = thread(name = "fv-camera", priority = Thread.MAX_PRIORITY - 1) {
            try { if (prev != null && prev != Thread.currentThread()) prev.join(5000) } catch (_: InterruptedException) {}
            val ok = !stopped && openNow(d)
            opening = false
            if (ok) loop()
        }
    }

    private fun openNow(d: UsbDevice): Boolean {
        CrashLog.mark(CrashLog.USB_OPEN)
        val i = (0 until d.interfaceCount).map { d.getInterface(it) }
            .firstOrNull { it.interfaceClass == UsbConstants.USB_CLASS_MASS_STORAGE } ?: d.getInterface(0)
        var inE: UsbEndpoint? = null
        var outE: UsbEndpoint? = null
        for (k in 0 until i.endpointCount) {
            val e = i.getEndpoint(k)
            if (e.type != UsbConstants.USB_ENDPOINT_XFER_BULK) continue
            if (e.direction == UsbConstants.USB_DIR_IN) inE = e else outE = e
        }
        if (inE == null || outE == null) { CrashLog.clear(CrashLog.USB_OPEN); onState("Kamera USB: brak punktów końcowych"); onLost(); return false }
        val c = usb.openDevice(d) ?: run { CrashLog.clear(CrashLog.USB_OPEN); onState("Nie mogę otworzyć kamery USB"); onLost(); return false }
        // force = true – odłącza systemowy sterownik pendrive'a
        if (!c.claimInterface(i, true)) { c.close(); CrashLog.clear(CrashLog.USB_OPEN); onState("Kamera USB zajęta przez inną aplikację"); onLost(); return false }
        io.lock()
        try { conn = c; intf = i; epIn = inE; epOut = outE } finally { io.unlock() }
        running = true
        return true
    }

    private fun loop() {
        val header = ByteArray(512)
        val data = ByteArray(MAX_FRAME)
        val opts = BitmapFactory.Options().apply { inSampleSize = 2; inMutable = true }
        val bmps = arrayOfNulls<Bitmap>(3)
        var bi = 0
        var lastSeq = -1L
        var pixels = IntArray(0)
        var nv21 = ByteArray(0)
        var errors = 0
        var frames = 0
        var checked = false
        var msg = false
        var lastGood = android.os.SystemClock.elapsedRealtime()
        try {
            while (running) {
                if (hold) { holding = true; lastGood = android.os.SystemClock.elapsedRealtime(); Thread.sleep(20); continue }
                holding = false
                if (!read(LBA_HEADER, header, 512)) {
                    if (++errors > 20) throw IllegalStateException("błąd odczytu USB")
                    Thread.sleep(20); continue
                }
                errors = 0
                val h = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
                val seq = h.getInt(0).toLong() and 0xFFFFFFFFL
                val len = h.getInt(4)
                val type = h.getInt(8)
                val marker = h.getInt(12)
                state = parseState(header)
                // brak obrazu przez dłuższą chwilę (albo to zwykły pendrive pod tym samym ID)
                val now = android.os.SystemClock.elapsedRealtime()
                if (now - lastGood > 4000) {
                    onState(if (checked) "Kamera USB: brak obrazu…" else "Kamera USB nie wysyła obrazu – sprawdź kabel, odłącz i podłącz ponownie")
                    lastGood = now
                    msg = true
                }
                if (quiet) { Thread.sleep(40); continue }
                if (type != TYPE_PREVIEW || len <= 16 || len > MAX_FRAME || seq == lastSeq) { Thread.sleep(8); continue }
                val rlen = ((len + 511) / 512) * 512
                if (!read(LBA_DATA, data, rlen)) { Thread.sleep(10); continue }
                lastSeq = seq
                val tail = ByteBuffer.wrap(data, len - 16, 4).order(ByteOrder.LITTLE_ENDIAN).int
                if (tail != marker) continue
                // JPEG
                var start = 0
                while (start < 64 && !(data[start] == 0xFF.toByte() && data[start + 1] == 0xD8.toByte())) start++
                if (start >= 64) continue
                if (analyze && state?.playback != true) onJpeg?.invoke(data, start, len - start)
                bi = (bi + 1) % bmps.size
                opts.inBitmap = bmps[bi]
                val bmp = try {
                    BitmapFactory.decodeByteArray(data, start, len - start, opts)
                } catch (e: IllegalArgumentException) {
                    opts.inBitmap = null
                    BitmapFactory.decodeByteArray(data, start, len - start, opts)
                } ?: continue
                bmps[bi] = bmp
                if (!checked || msg) { checked = true; msg = false; onState(""); CrashLog.clear(CrashLog.USB_OPEN) }
                if (!timeSynced) { timeSynced = true; syncTime() }
                if (!recApplied) state?.let { st -> recApplied = true; if (st.hasSd && !st.playback && st.recording != camRecord) setRecording(camRecord) }
                lastGood = android.os.SystemClock.elapsedRealtime()
                show(bmp)
                // NV21 do analizy (co klatkę – odbiorca sam pomija, gdy zajęty)
                if (!analyze) continue
                val w = bmp.width and 1.inv()
                val hh = bmp.height and 1.inv()
                if (pixels.size != bmp.width * bmp.height) pixels = IntArray(bmp.width * bmp.height)
                if (nv21.size != w * hh * 3 / 2) nv21 = ByteArray(w * hh * 3 / 2)
                bmp.getPixels(pixels, 0, bmp.width, 0, 0, bmp.width, bmp.height)
                toNv21(pixels, bmp.width, w, hh, nv21)
                sink(nv21, w, hh)
                frames++
            }
        } catch (e: Throwable) {
            if (running) onState("Kamera USB: ${e.message}")
        } finally {
            val wasRunning = running
            running = false
            // zamykanie pod blokadą – żaden inny wątek nie może być wtedy w bulkTransfer na tym połączeniu
            io.lock()
            try {
                try { conn?.releaseInterface(intf) } catch (_: Exception) {}
                try { conn?.close() } catch (_: Exception) {}
                conn = null
            } finally { io.unlock() }
            CrashLog.clear(CrashLog.USB_OPEN)
            if (wasRunning) onLost()
        }
    }

    /** SCSI READ(10) przez Bulk-Only Transport, w kawałkach po 64 KB */
    private fun read(lba: Int, out: ByteArray, len: Int): Boolean {
        var off = 0
        while (off < len) {
            val chunk = minOf(CHUNK, len - off)
            if (!readBlocks(lba + off / 512, out, off, chunk)) return false
            off += chunk
        }
        return true
    }

    private val cbw = ByteArray(31)
    private val csw = ByteArray(13)

    private fun readBlocks(lba: Int, out: ByteArray, off: Int, len: Int): Boolean {
        io.lock()
        try { return readBlocksLocked(lba, out, off, len) } finally { io.unlock() }
    }

    private fun readBlocksLocked(lba: Int, out: ByteArray, off: Int, len: Int): Boolean {
        val c = conn ?: return false
        val blocks = len / 512
        val b = ByteBuffer.wrap(cbw).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(0, 0x43425355)            // "USBC"
        b.putInt(4, tag++)
        b.putInt(8, len)                  // długość danych
        cbw[12] = 0x80.toByte()           // kierunek: do hosta
        cbw[13] = 0                       // LUN
        cbw[14] = 10                      // długość CDB
        cbw.fill(0, 15, 31)
        cbw[15] = 0x28                    // READ(10)
        cbw[17] = (lba ushr 24).toByte(); cbw[18] = (lba ushr 16).toByte()
        cbw[19] = (lba ushr 8).toByte(); cbw[20] = lba.toByte()
        cbw[22] = (blocks ushr 8).toByte(); cbw[23] = blocks.toByte()
        if (c.bulkTransfer(epOut, cbw, 31, TIMEOUT) != 31) { recover(); return false }
        var got = 0
        while (got < len) {
            val n = c.bulkTransfer(epIn, out, off + got, len - got, TIMEOUT)
            if (n <= 0) { recover(); return false }
            got += n
        }
        val n = c.bulkTransfer(epIn, csw, 13, TIMEOUT)
        return n == 13 && csw[12].toInt() == 0
    }

    /** SCSI WRITE(10) – komenda do kamerki */
    private fun writeBlocksLocked(lba: Int, data: ByteArray, len: Int): Boolean {
        val c = conn ?: return false
        val blocks = len / 512
        val b = ByteBuffer.wrap(cbw).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(0, 0x43425355)
        b.putInt(4, tag++)
        b.putInt(8, len)
        cbw[12] = 0                       // kierunek: do urządzenia
        cbw[13] = 0
        cbw[14] = 10
        cbw.fill(0, 15, 31)
        cbw[15] = 0x2A                    // WRITE(10)
        cbw[17] = (lba ushr 24).toByte(); cbw[18] = (lba ushr 16).toByte()
        cbw[19] = (lba ushr 8).toByte(); cbw[20] = lba.toByte()
        cbw[21] = if (blocks > 16) 1 else 0
        cbw[22] = (blocks ushr 8).toByte(); cbw[23] = blocks.toByte()
        if (c.bulkTransfer(epOut, cbw, 31, TIMEOUT) != 31) { recover(); return false }
        var sent = 0
        while (sent < len) {
            val n = c.bulkTransfer(epOut, data, sent, len - sent, TIMEOUT)
            if (n <= 0) { recover(); return false }
            sent += n
        }
        val n = c.bulkTransfer(epIn, csw, 13, TIMEOUT)
        return n == 13 && csw[12].toInt() == 0
    }

    /**
     * Komenda jak w apce producenta (CmdManager.sendCommand): bufor
     * [typ, kod, wValue LE16, wIndex LE16, długość LE16, dane…] zapisany na LBA 0x780,
     * odpowiedź czytana z LBA 0x781 (dane od bajtu 8). Zwraca dane odpowiedzi albo null.
     * typ 0x42 = polecenie, 0xC2 = odczyt.
     */
    fun cmd(type: Int, code: Int, value: Int = 0, index: Int = 0, len: Int = 1, data: ByteArray? = null): ByteArray? {
        if (conn == null) return null
        val size = if (len > 512) (len and 0x1ff.inv()) + 0x200 else 512
        val buf = ByteArray(size)
        buf[0] = type.toByte(); buf[1] = code.toByte()
        buf[2] = value.toByte(); buf[3] = (value ushr 8).toByte()
        buf[4] = index.toByte(); buf[5] = (index ushr 8).toByte()
        buf[6] = len.toByte(); buf[7] = (len ushr 8).toByte()
        if (data != null && code != 0x52) System.arraycopy(data, 0, buf, 8, minOf(data.size, size - 8))
        io.lock()
        try {
            if (!writeBlocksLocked(LBA_CMD, buf, minOf(size, 0x2000))) return null
            val resp = ByteArray(size)
            if (!readBlocksLocked(LBA_CMD + 1, resp, 0, size)) return null
            return resp.copyOfRange(8, 8 + minOf(len, size - 8))
        } finally {
            io.unlock()
        }
    }

    private fun parseState(h: ByteArray): CamState {
        val s = 0x10
        fun b(i: Int) = h[s + i].toInt() and 0xFF
        val pos122 = b(18) or (b(19) shl 8)
        return CamState(
            playback = b(0) == 1, recording = b(1) == 1, mute = b(2) == 1, sd = b(3),
            locked = b(6) == 1, backState = h[s + 8].toInt(), backPos = if (pos122 > 0) pos122 else b(9),
            videoDur = b(16),
        )
    }

    // ---------------------------------------------------------------- polecenia

    fun syncTime(): Boolean {
        val c = java.util.Calendar.getInstance()
        val v = intArrayOf(c.get(java.util.Calendar.YEAR), c.get(java.util.Calendar.MONTH) + 1, c.get(java.util.Calendar.DAY_OF_MONTH),
            c.get(java.util.Calendar.HOUR_OF_DAY), c.get(java.util.Calendar.MINUTE), c.get(java.util.Calendar.SECOND))
        if (v[0] < 2020) return false
        val d = ByteArray(12)
        for (i in v.indices) { d[i * 2] = v[i].toByte(); d[i * 2 + 1] = (v[i] ushr 8).toByte() }
        return cmd(0x42, 28, 0, 0, 12, d) != null
    }

    /** zablokuj bieżący plik nagrania (nie zostanie nadpisany) */
    fun lockClip() = cmd(0x42, 72, 1) != null
    fun setRecording(on: Boolean) = cmd(0x42, if (on) 21 else 22) != null
    fun snapshot() = cmd(0x42, 20, len = 0) != null

    /**
     * Lista plików – typ: 0 = nagrania, 1 = zablokowane, 3 = zdjęcia.
     * Tylko w trybie odtwarzania (jak apka producenta: najpierw [enterPlayback]) – w trakcie nagrywania
     * kamerka potrafi się przy tym zawiesić. Na czas komend obraz stoi (czytamy tylko stan).
     */
    fun files(type: Int): List<String>? {
        if (state?.playback != true || state?.recording == true) return null
        quiet = true
        try {
            Thread.sleep(60)
            val cnt = cmd(0xC2, 5, type, 0, 4)?.let { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).int } ?: return null
            if (cnt <= 0) return emptyList()
            if (cnt > MAX_FILES) return null              // śmieci w odpowiedzi – nie pytamy dalej
            val out = ArrayList<String>()
            var start = 0
            while (start < cnt && running) {
                val n = minOf(64, cnt - start)        // 64 nazw x 64 B = 4 KB na komendę (producent: do 512)
                val raw = cmd(0xC2, 6, type, start, n * 64) ?: break
                for (k in 0 until n) {
                    val name = String(raw, k * 64, 64, Charsets.US_ASCII).trim { it <= ' ' || it == '\u0000' }
                    if (name.isNotEmpty()) out += name
                }
                start += n
                Thread.sleep(5)
            }
            return out
        } finally {
            quiet = false
        }
    }

    private fun name64(name: String): ByteArray = ByteArray(64).also { val b = name.toByteArray(); System.arraycopy(b, 0, it, 0, minOf(64, b.size)) }

    /** przejście w tryb odtwarzania (zatrzymuje nagrywanie); czeka max 6 s */
    fun enterPlayback(): Boolean {
        analyze = false
        if (state?.playback == true) return true
        if (state?.recording == true) setRecording(false)
        val t0 = android.os.SystemClock.elapsedRealtime()
        var sent = 0L
        while (android.os.SystemClock.elapsedRealtime() - t0 < 6000) {
            val st = state
            if (st != null && st.playback && !st.recording) return true
            val now = android.os.SystemClock.elapsedRealtime()
            if (now - sent > 1500) {
                sent = now
                if (st?.recording == true) setRecording(false) else cmd(0x42, 1, 1)
            }
            Thread.sleep(100)
        }
        return state?.playback == true
    }

    fun play(name: String, type: Int) = cmd(0x42, 8, type, 0, 64, name64(name)) != null
    fun pause() = cmd(0x42, 9) != null
    fun resume() = cmd(0x42, 12) != null
    fun stopPlay() = cmd(0x42, 10) != null
    fun seek(sec: Int) = cmd(0x42, 50, 0, 0, 4, byteArrayOf(sec.toByte(), (sec ushr 8).toByte(), (sec ushr 16).toByte(), (sec ushr 24).toByte())) != null
    fun delete(name: String, type: Int) = cmd(0x42, 33, type, 0, 64, name64(name)) != null

    /** powrót do podglądu na żywo i nagrywania */
    fun exitPlayback() {
        stopPlay()
        cmd(0x42, 1, 0)
        val t0 = android.os.SystemClock.elapsedRealtime()
        while (android.os.SystemClock.elapsedRealtime() - t0 < 4000 && state?.playback == true) Thread.sleep(100)
        if (camRecord && state?.recording != true) setRecording(true)
        analyze = true
    }

    /**
     * Kopiuje plik z karty kamerki (paczki po 32 KB). Podgląd stoi na czas kopiowania.
     * [progress] 0..1; zwraca true, gdy się udało.
     */
    fun download(name: String, type: Int, out: java.io.OutputStream, progress: (Float) -> Unit, cancelled: () -> Boolean): Boolean {
        hold = true
        val t0 = android.os.SystemClock.elapsedRealtime()
        while (!holding && running && android.os.SystemClock.elapsedRealtime() - t0 < 2000) Thread.sleep(10)
        try {
            if (cmd(0x42, 80, type, 0, 64, name64(name)) == null) return false
            val total = cmd(0xC2, 81, 0, 0, 4)?.let { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).int } ?: return false
            if (total <= 0) return false
            val chunk = 32768
            val count = (total + chunk - 1) / chunk
            for (i in 0 until count) {
                if (cancelled() || !running) return false
                val n = if (i == count - 1 && total % chunk != 0) total % chunk else chunk
                val d = cmd(0xC2, 82, i, 0, n) ?: return false
                out.write(d, 0, n)
                progress((i + 1).toFloat() / count)
            }
            return true
        } finally {
            cmd(0x42, 83, len = 0)
            hold = false
        }
    }

    /** po błędzie: wyczyść stan (CSW może jeszcze czekać w punkcie IN) */
    private fun recover() {
        val c = conn ?: return
        try { c.bulkTransfer(epIn, csw, 13, 50) } catch (_: Exception) {}
    }

    companion object {
        const val VID = 0x0951          // 2385
        const val PID = 0x1666          // 5734
        private const val LBA_HEADER = 0x2C0
        private const val LBA_DATA = 0x2C1
        private const val LBA_CMD = 0x780
        private const val TYPE_PREVIEW = 0xE9
        private const val MAX_FRAME = 0x96000
        private const val CHUNK = 0x10000
        private const val MAX_FILES = 5000
        /** wątek ostatniego połączenia – nowe czeka, aż się zakończy */
        @Volatile private var lastWorker: Thread? = null
        private const val TIMEOUT = 1000
        private const val ACTION_PERM = "pl.mati.caros.adas.FV_USB_PERMISSION"

        fun find(usb: UsbManager): UsbDevice? =
            usb.deviceList.values.firstOrNull { it.vendorId == VID && it.productId == PID }

        /** ARGB -> NV21 (BT.601, zakres ograniczony) */
        fun toNv21(px: IntArray, stride: Int, w: Int, h: Int, out: ByteArray) {
            val frame = w * h
            var uv = frame
            for (y in 0 until h) {
                var p = y * stride
                var o = y * w
                for (x in 0 until w) {
                    val c = px[p++]
                    val r = (c shr 16) and 0xFF; val g = (c shr 8) and 0xFF; val b = c and 0xFF
                    out[o++] = (((66 * r + 129 * g + 25 * b + 128) shr 8) + 16).toByte()
                    if (y and 1 == 0 && x and 1 == 0) {
                        out[uv++] = (((112 * r - 94 * g - 18 * b + 128) shr 8) + 128).toByte()   // V
                        out[uv++] = (((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128).toByte()  // U
                    }
                }
            }
        }
    }
}
