package pl.mati.caros.adas

import android.app.AlertDialog
import android.content.ContentValues
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.VideoView
import androidx.appcompat.app.AppCompatActivity
import java.io.File
import kotlin.concurrent.thread
import kotlin.math.roundToInt

/**
 * Nagrania z pamięci radia (pętla ADAS): lista (zablokowane / wszystkie), odtwarzanie, przewijanie,
 * blokowanie, usuwanie i zapis do galerii. Kamerki nie dotyka – to tylko pliki w radiu.
 * Start z CAR OS: extra "type" (0 / 1) i opcjonalnie "name" – od razu odtwarza.
 */
class RecordingsActivity : AppCompatActivity() {

    private companion object { const val DRIVE = "com.google.android.apps.docs" }

    private val main = Handler(Looper.getMainLooper())
    private val dp by lazy { resources.displayMetrics.density }

    private lateinit var listCol: LinearLayout
    private lateinit var listInfo: TextView
    private lateinit var listPane: View
    private lateinit var player: FrameLayout
    private lateinit var videoView: VideoView
    private lateinit var title: TextView
    private lateinit var timeText: TextView
    private lateinit var playBtn: GearButton
    private lateinit var busyView: View
    private lateinit var busyText: TextView
    private val tabs = ArrayList<Pair<TextView, Int>>()

    private var type = 1
    private var playing: String? = null
    private var paused = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        Ui.accent = Prefs(this).accent
        Pipeline.init(applicationContext)
        setContentView(build())
        type = if (intent.getIntExtra("type", 1) == 0) 0 else 1
        selectTab(type)
        var name = intent.getStringExtra("name")
        // z CAR OS przychodzi sama nazwa pliku – znajdź pełną ścieżkę
        if (name != null && !name.startsWith("/")) name = Pipeline.loop?.find(name)?.absolutePath
        if (name != null) play(name) else load()
        main.post(ticker)
        androidx.core.content.ContextCompat.registerReceiver(this, clipResult, android.content.IntentFilter("pl.mati.caros.adas.CLIP_RESULT"),
            androidx.core.content.ContextCompat.RECEIVER_EXPORTED)
    }

    // ADAS pracuje dalej, gdy oglądasz nagrania (podgląd jest pod spodem) – zatrzymuje się dopiero, gdy żaden ekran ADAS nie jest widoczny
    override fun onStart() {
        super.onStart()
        Pipeline.screenStarted()
    }

    override fun onStop() {
        Pipeline.screenStopped(this)
        super.onStop()
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        try { unregisterReceiver(clipResult) } catch (_: Exception) {}
        super.onDestroy()
    }

    /** odpowiedź CAR OS: czy oferta nagrania poszła do telefonu */
    private val clipResult = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: android.content.Context, i: android.content.Intent) {
            val err = i.getStringExtra("err")
            showBusy(null)
            if (err == null) {
                AlertDialog.Builder(this@RecordingsActivity)
                    .setTitle("Wysłano do CAR OS Connect")
                    .setMessage("Otwórz CAR OS Connect na telefonie – nagranie pobierze się samo prosto z radia.\n\nTelefon musi mieć włączony hotspot, a radio być z nim połączone. Link jest ważny 30 minut.")
                    .setPositiveButton("OK", null).show()
            } else toast(err)
        }
    }

    /** wyślij nagranie do telefonu (CAR OS Connect pobiera z radia w sieci hotspotu) */
    private fun toPhone(f0: File) {
        val l = Pipeline.loop
        // z pętli → do zablokowanych, żeby nie skasowało się w trakcie pobierania
        val f = if (l != null && !l.isLocked(f0)) {
            l.lockFile(f0)
            File(f0.parentFile?.parentFile, "locked/${f0.name}").takeIf { it.exists() } ?: f0
        } else f0
        showBusy("Wysyłam do CAR OS Connect…")
        thread(name = "clip-offer") {
            val err = ClipShareService.offer(applicationContext, f)
            if (err != null) { showBusy(null); toast(err); return@thread }
            // CAR OS odpowie broadcastem; gdy nie odpowie (stary CAR OS / nie działa)
            main.postDelayed({
                if (busyView.visibility == View.VISIBLE) { showBusy(null); toast("CAR OS nie odpowiada – zaktualizuj CAR OS albo uruchom radio ponownie") }
            }, 8000)
        }
        if (type == 0) main.postDelayed({ load() }, 300)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (player.visibility == View.VISIBLE) closePlayer() else super.onBackPressed()
    }

    // ------------------------------------------------------------ widok

    private fun px(v: Int) = (v * dp).roundToInt()
    private fun round(color: Int, r: Float, border: Int? = null) = GradientDrawable().apply {
        setColor(color); cornerRadius = r * dp; if (border != null) setStroke(px(1), border)
    }

    private fun text(s: String, sp: Float, color: Int, num: Boolean = false) = TextView(this).apply {
        text = s; setTextColor(color); setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        typeface = if (num) Ui.NUM else Ui.BODY
    }

    private fun build(): View {
        val root = FrameLayout(this).apply { setBackgroundColor(Ui.BG) }

        // --- lista
        val pane = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(px(24), px(18), px(24), 0) }
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        top.addView(GearButton(this, Icons.Kind.CLOSE).apply { setOnClickListener { finish() } }, LinearLayout.LayoutParams(px(52), px(52)))
        top.addView(text("Nagrania", 28f, Ui.TEXT, num = true).apply { setPadding(px(16), 0, 0, 0) }, LinearLayout.LayoutParams(0, -2, 1f))
        for ((label, t) in listOf("Zablokowane" to 1, "Wszystkie" to 0)) {
            val tv = text(label, 16f, Ui.TEXT2).apply {
                typeface = Ui.MEDIUM; gravity = Gravity.CENTER; setPadding(px(20), 0, px(20), 0)
                setOnClickListener { selectTab(t); load() }
            }
            tabs += tv to t
            top.addView(tv, LinearLayout.LayoutParams(-2, px(44)).apply { leftMargin = px(8) })
        }
        top.addView(GearButton(this, Icons.Kind.SAVE).apply {
            setOnClickListener { Pipeline.lockClip("przycisk"); toast("Zapisuję bieżący klip…"); main.postDelayed({ if (type == 1) load() }, 2000) }
        }, LinearLayout.LayoutParams(px(52), px(52)).apply { leftMargin = px(16) })
        pane.addView(top)
        listInfo = text("", 15f, Ui.MUTED).apply { setPadding(px(6), px(12), 0, px(8)) }
        pane.addView(listInfo)
        listCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        pane.addView(ScrollView(this).apply { addView(listCol); isVerticalScrollBarEnabled = false }, LinearLayout.LayoutParams(-1, 0, 1f))
        listPane = pane
        root.addView(pane, FrameLayout.LayoutParams(-1, -1))

        // --- odtwarzacz
        player = FrameLayout(this).apply { setBackgroundColor(Color.BLACK); visibility = View.GONE }
        videoView = VideoView(this)
        player.addView(videoView, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = round(Ui.PANEL, 30f, Ui.BORDER); setPadding(px(12), 0, px(12), 0)
        }
        fun btn(k: Icons.Kind, onClick: () -> Unit) = GearButton(this, k).apply { setOnClickListener { onClick() } }.also {
            bar.addView(it, LinearLayout.LayoutParams(px(56), px(56)).apply { leftMargin = px(4); rightMargin = px(4) })
        }
        btn(Icons.Kind.CLOSE) { closePlayer() }
        btn(Icons.Kind.BACK10) { seekBy(-10) }
        playBtn = btn(Icons.Kind.PAUSE) { togglePause() }
        btn(Icons.Kind.FWD10) { seekBy(10) }
        timeText = text("0:00", 20f, Ui.TEXT, num = true).apply { setPadding(px(12), 0, px(12), 0) }
        bar.addView(timeText)
        btn(Icons.Kind.PHONE) { playing?.let { toPhone(File(it)) } }
        btn(Icons.Kind.SHARE) { playing?.let { share(File(it), drive = true) } }.setOnLongClickListener { playing?.let { share(File(it), drive = false) }; true }
        btn(Icons.Kind.DOWNLOAD) { playing?.let { saveToGallery(File(it)) } }
        btn(Icons.Kind.TRASH) { playing?.let { confirmDelete(it) } }
        player.addView(bar, FrameLayout.LayoutParams(-2, px(72), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = px(20) })
        title = text("", 16f, Ui.TEXT, num = true).apply { background = round(Ui.PANEL, 18f); setPadding(px(14), px(6), px(14), px(6)) }
        player.addView(title, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply { setMargins(px(20), px(20), 0, 0) })
        root.addView(player, FrameLayout.LayoutParams(-1, -1))

        // --- zajęte (zapis do galerii)
        val busy = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            background = round(Ui.PANEL, 26f, Ui.BORDER); setPadding(px(28), px(22), px(28), px(22)); visibility = View.GONE
        }
        busyText = text("", 18f, Ui.TEXT)
        busy.addView(busyText)
        root.addView(busy, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        busyView = busy
        return root
    }

    private fun showBusy(msg: String?) = main.post {
        if (msg == null) { busyView.visibility = View.GONE; return@post }
        busyView.visibility = View.VISIBLE
        busyText.text = msg
    }

    private fun toast(s: String) = main.post { android.widget.Toast.makeText(this, s, android.widget.Toast.LENGTH_SHORT).show() }

    private fun selectTab(t: Int) {
        type = t
        for ((tv, k) in tabs) {
            val on = k == t
            tv.background = round(if (on) Ui.alpha(Ui.accent, 0.18f) else Ui.TRACK, 22f, if (on) Ui.accent else null)
            tv.setTextColor(if (on) Ui.accent else Ui.TEXT2)
        }
    }

    // ------------------------------------------------------------ lista

    private fun load() {
        listCol.removeAllViews()
        val l = Pipeline.loop ?: run { listInfo.text = "Nagrywanie niedostępne."; return }
        val files = l.files(type)
        val free = l.freeGb()
        listInfo.text = when {
            files.isEmpty() && !Pipeline.prefs.phoneRecord -> "Nagrywanie jest wyłączone (⚙ → Nagrania)."
            files.isEmpty() && type == 1 -> "Brak zablokowanych klipów. Zapisują się same przy ostrzeżeniu o kolizji i mocnym hamowaniu albo przyciskiem ●."
            files.isEmpty() -> "Brak nagrań. ADAS nagrywa w pętli do pamięci radia, gdy działa."
            else -> "${files.size} nagrań · " + "%.1f".format(files.sumOf { it.length() } / 1e9).replace('.', ',') + " GB" +
                (if (free >= 0f) " · wolne " + "%.1f".format(free).replace('.', ',') + " GB" else "") + " · 📱 = na telefon (CAR OS Connect) · ☁ = Dysk Google"
        }
        for (f in files) listCol.addView(row(f), LinearLayout.LayoutParams(-1, px(64)).apply { bottomMargin = px(8) })
    }

    /** nazwa pliku → „14.12.2026 10:23:11” */
    private fun pretty(name: String): String {
        val base = name.substringAfterLast('/')
        val m = Regex("""(20\d\d)[_\-]?(\d\d)[_\-]?(\d\d)[_\-]?(\d\d)[_\-]?(\d\d)[_\-]?(\d\d)""").find(base) ?: return base
        val (y, mo, d, h, mi, s) = m.destructured
        return "$d.$mo.$y  $h:$mi:$s"
    }

    private fun row(f: File): View {
        val r = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = round(Ui.CARD, 20f, Ui.BORDER); setPadding(px(18), 0, px(12), 0)
            setOnClickListener { play(f.absolutePath) }
        }
        r.addView(GearButton(this, Icons.Kind.PLAY), LinearLayout.LayoutParams(px(44), px(44)))
        r.addView(text(pretty(f.name), 20f, Ui.TEXT, num = true).apply { setPadding(px(16), 0, 0, 0) }, LinearLayout.LayoutParams(-2, -2))
        r.addView(text("%.0f MB".format(f.length() / 1e6), 13f, Ui.DIM).apply { setPadding(px(16), 0, 0, 0) }, LinearLayout.LayoutParams(0, -2, 1f))
        if (Pipeline.loop?.isLocked(f) == false) {
            r.addView(GearButton(this, Icons.Kind.SAVE).apply { setOnClickListener { Pipeline.loop?.lockFile(f); toast("Zablokowano"); load() } },
                LinearLayout.LayoutParams(px(44), px(44)).apply { leftMargin = px(8) })
        }
        r.addView(GearButton(this, Icons.Kind.PHONE).apply { setOnClickListener { toPhone(f) } },
            LinearLayout.LayoutParams(px(44), px(44)).apply { leftMargin = px(8) })
        r.addView(GearButton(this, Icons.Kind.SHARE).apply {
            setOnClickListener { share(f, drive = true) }
            setOnLongClickListener { share(f, drive = false); true }
        }, LinearLayout.LayoutParams(px(44), px(44)).apply { leftMargin = px(8) })
        r.addView(GearButton(this, Icons.Kind.DOWNLOAD).apply { setOnClickListener { saveToGallery(f) } }, LinearLayout.LayoutParams(px(44), px(44)).apply { leftMargin = px(8) })
        r.addView(GearButton(this, Icons.Kind.TRASH).apply { setOnClickListener { confirmDelete(f.absolutePath) } }, LinearLayout.LayoutParams(px(44), px(44)).apply { leftMargin = px(8) })
        return r
    }

    // ------------------------------------------------------------ odtwarzanie

    private fun play(path: String) {
        val f = File(path)
        if (!f.exists()) { toast("Plik nie istnieje"); load(); return }
        playing = path
        paused = false
        title.text = pretty(f.name)
        player.visibility = View.VISIBLE
        listPane.visibility = View.GONE
        videoView.setVideoPath(path)
        videoView.setOnPreparedListener { it.isLooping = false; videoView.start() }
        videoView.setOnCompletionListener { paused = true; updatePlayIcon() }
        videoView.setOnErrorListener { _, _, _ -> toast("Nie mogę odtworzyć pliku"); true }
        updatePlayIcon()
    }

    private fun togglePause() {
        paused = !paused
        if (paused) videoView.pause() else videoView.start()
        updatePlayIcon()
    }

    private fun updatePlayIcon() {
        val parent = playBtn.parent as? LinearLayout ?: return
        val idx = parent.indexOfChild(playBtn)
        val lp = playBtn.layoutParams
        parent.removeView(playBtn)
        playBtn = GearButton(this, if (paused) Icons.Kind.PLAY else Icons.Kind.PAUSE).apply { setOnClickListener { togglePause() } }
        parent.addView(playBtn, idx, lp)
    }

    private fun seekBy(sec: Int) {
        videoView.seekTo((videoView.currentPosition + sec * 1000).coerceIn(0, maxOf(0, videoView.duration - 500)))
    }

    private val ticker = object : Runnable {
        override fun run() {
            if (player.visibility == View.VISIBLE) {
                fun mmss(ms: Int) = "%d:%02d".format(ms / 60000, ms / 1000 % 60)
                timeText.text = "${mmss(videoView.currentPosition)} / ${mmss(maxOf(0, videoView.duration))}"
            }
            main.postDelayed(this, 500)
        }
    }

    private fun closePlayer() {
        videoView.stopPlayback()
        player.visibility = View.GONE
        listPane.visibility = View.VISIBLE
        playing = null
        load()
    }

    // ------------------------------------------------------------ usuwanie / zapis

    private fun confirmDelete(path: String) {
        AlertDialog.Builder(this)
            .setTitle("Usunąć nagranie?")
            .setMessage(pretty(path))
            .setPositiveButton("Usuń") { _, _ ->
                if (player.visibility == View.VISIBLE) videoView.stopPlayback()
                toast(if (File(path).delete()) "Usunięto" else "Nie udało się usunąć")
                if (player.visibility == View.VISIBLE) closePlayer() else load()
            }
            .setNegativeButton("Anuluj", null)
            .show()
    }

    /**
     * Udostępnij nagranie: [drive] = prosto do aplikacji Dysk Google (ekran „Prześlij do Dysku” – wybierasz
     * konto i folder); gdy jej nie ma albo [drive] = false – zwykłe menu „Udostępnij” (Drive, Gmail, WhatsApp…).
     */
    private fun share(f: File, drive: Boolean) {
        if (!f.exists()) { toast("Plik nie istnieje"); return }
        val uri = try { androidx.core.content.FileProvider.getUriForFile(this, "$packageName.files", f) } catch (e: Exception) {
            toast("Nie mogę udostępnić: ${e.message}"); return
        }
        val send = android.content.Intent(android.content.Intent.ACTION_SEND)
            .setType("video/mp4")
            .putExtra(android.content.Intent.EXTRA_STREAM, uri)
            .putExtra(android.content.Intent.EXTRA_SUBJECT, "CarOS ADAS – ${pretty(f.name)}")
            .putExtra(android.content.Intent.EXTRA_TITLE, f.name)
            .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        send.clipData = android.content.ClipData.newRawUri(f.name, uri)
        if (drive) {
            try { startActivity(android.content.Intent(send).setPackage(DRIVE)); return } catch (_: android.content.ActivityNotFoundException) {
                toast("Brak aplikacji Dysk Google – wybierz, gdzie wysłać")
            } catch (_: Exception) {}
        }
        try { startActivity(android.content.Intent.createChooser(send, "Udostępnij nagranie").addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)) }
        catch (_: Exception) { toast("Nie ma aplikacji do udostępniania") }
    }

    /** kopia do galerii (Filmy/CarOS ADAS) */
    private fun saveToGallery(f: File) {
        thread(name = "save-local") {
            showBusy("Zapisuję ${f.name} w galerii…")
            val ok = try {
                if (Build.VERSION.SDK_INT >= 29) {
                    val v = ContentValues().apply {
                        put(MediaStore.Video.Media.DISPLAY_NAME, f.name)
                        put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                        put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/CarOS ADAS")
                    }
                    val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, v)
                    uri?.let { u -> contentResolver.openOutputStream(u)?.use { o -> f.inputStream().use { it.copyTo(o) } } } != null
                } else false
            } catch (_: Exception) { false }
            showBusy(null)
            toast(if (ok) "Zapisano w galerii (Filmy/CarOS ADAS)" else "Plik jest w ${f.parent}")
        }
    }
}
