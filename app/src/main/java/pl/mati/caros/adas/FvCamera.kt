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
 * Tylko ODCZYT obrazu – żadnych komend do kamerki (zapis na kartę, lista plików, odtwarzanie wywalały radio).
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

    /** false = nie podawaj klatek do analizy (np. podczas odtwarzania nagrań) */
    @Volatile var analyze = true
    /** surowe klatki JPEG z podglądu na żywo (nagrywanie w radiu); null = nie nagrywamy */
    @Volatile var onJpeg: ((ByteArray, Int, Int) -> Unit)? = null

    /** trzymaj kopię ostatniej klatki JPEG w pełnej rozdzielczości (do wycinania znaków) */
    @Volatile var keepJpeg = false
    private val jpegLock = Any()
    private var lastJpeg = ByteArray(0)
    private var lastJpegLen = 0

    /**
     * Wycinek z ostatniej klatki w pełnej rozdzielczości (1280×720). Prostokąt w pikselach klatki do analizy
     * (640×360 – JPEG dekodowany z inSampleSize 2), więc mnożymy ×2. null, gdy brak klatki.
     */
    fun cropFull(x0: Int, y0: Int, x1: Int, y1: Int): Bitmap? = synchronized(jpegLock) {
        if (lastJpegLen <= 0) return null
        try {
            @Suppress("DEPRECATION")
            val dec = android.graphics.BitmapRegionDecoder.newInstance(lastJpeg, 0, lastJpegLen, false) ?: return null
            try {
                val r = android.graphics.Rect(x0 * 2, y0 * 2, x1 * 2, y1 * 2)
                if (!r.intersect(0, 0, dec.width, dec.height) || r.width() < 4 || r.height() < 4) return null
                dec.decodeRegion(r, null)
            } finally { dec.recycle() }
        } catch (_: Throwable) { null }
    }
    private val io = java.util.concurrent.locks.ReentrantLock()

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
                // brak obrazu przez dłuższą chwilę (albo to zwykły pendrive pod tym samym ID)
                val now = android.os.SystemClock.elapsedRealtime()
                if (now - lastGood > 4000) {
                    onState(if (checked) "Kamera USB: brak obrazu…" else "Kamera USB nie wysyła obrazu – sprawdź kabel, odłącz i podłącz ponownie")
                    lastGood = now
                    msg = true
                }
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
                if (analyze) onJpeg?.invoke(data, start, len - start)
                if (analyze && keepJpeg) synchronized(jpegLock) {
                    val n = len - start
                    if (lastJpeg.size < n) lastJpeg = ByteArray(n + 65536)
                    System.arraycopy(data, start, lastJpeg, 0, n)
                    lastJpegLen = n
                }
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
        private const val TYPE_PREVIEW = 0xE9
        private const val MAX_FRAME = 0x96000
        private const val CHUNK = 0x10000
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
