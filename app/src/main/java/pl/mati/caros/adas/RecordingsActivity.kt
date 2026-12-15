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
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import java.io.File
import java.io.OutputStream
import kotlin.concurrent.thread
import kotlin.math.roundToInt

/**
 * Nagrania z karty w kamerce FV: lista (zablokowane / wszystkie / zdjęcia), odtwarzanie strumieniem
 * z kamerki, przewijanie, usuwanie i kopiowanie do pamięci radia (Pobrane/CarOS ADAS).
 * Na czas odtwarzania kamerka nie nagrywa, a ADAS nie analizuje obrazu.
 * Start z CAR OS: extra "type" (0 / 1 / 3) i opcjonalnie "name" – od razu odtwarza.
 */
class RecordingsActivity : AppCompatActivity() {

    private val main = Handler(Looper.getMainLooper())
    private val dp by lazy { resources.displayMetrics.density }

    private lateinit var listCol: LinearLayout
    private lateinit var listInfo: TextView
    private lateinit var listPane: View
    private lateinit var player: FrameLayout
    private lateinit var video: ImageView
    private lateinit var title: TextView
    private lateinit var timeText: TextView
    private lateinit var playBtn: GearButton
    private lateinit var pauseBtn: GearButton
    private lateinit var progress: ProgressBar
    private lateinit var busyText: TextView
    private val tabs = ArrayList<Pair<TextView, Int>>()

    private var type = 1
    /** "fv" = karta w kamerce, "phone" = nagrania z kamery telefonu (pamięć telefonu) */
    private var src = "fv"
    private lateinit var videoView: android.widget.VideoView
    private val srcTabs = ArrayList<Pair<TextView, String>>()
    private var photoTab: TextView? = null
    private var playing: String? = null
    private var paused = false
    @Volatile private var inPlayback = false
    @Volatile private var listBusy = false
    @Volatile private var cancelDownload = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        Ui.accent = Prefs(this).accent
        Pipeline.init(applicationContext)
        setContentView(build())
        type = intent.getIntExtra("type", 1)
        src = intent.getStringExtra("src") ?: if (Pipeline.recordingsLocal) "phone" else "fv"
        selectSrc(src)
        selectTab(type)
        var name = intent.getStringExtra("name")
        // z CAR OS przychodzi sama nazwa pliku z telefonu – znajdź pełną ścieżkę
        if (src == "phone" && name != null && !name.startsWith("/")) {
            name = Pipeline.loop?.find(name)?.absolutePath
        }
        if (name != null) play(name) else load()
        main.post(ticker)
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        leavePlayback()
        super.onDestroy()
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
        for ((label, sv) in listOf("Karta w kamerce" to "fv", "Radio" to "phone")) {
            val tv = text(label, 16f, Ui.TEXT2).apply {
                typeface = Ui.MEDIUM; gravity = Gravity.CENTER; setPadding(px(18), 0, px(18), 0)
                setOnClickListener { if (sv == "phone") leavePlayback(); selectSrc(sv); load() }
            }
            srcTabs += tv to sv
            top.addView(tv, LinearLayout.LayoutParams(-2, px(44)).apply { leftMargin = px(8) })
        }
        top.addView(View(this), LinearLayout.LayoutParams(px(20), 1))
        for ((label, t) in listOf("Zablokowane" to 1, "Wszystkie" to 0, "Zdjęcia" to 3)) {
            val tv = text(label, 16f, Ui.TEXT2).apply {
                typeface = Ui.MEDIUM; gravity = Gravity.CENTER; setPadding(px(20), 0, px(20), 0)
                setOnClickListener { selectTab(t); load() }
            }
            tabs += tv to t
            if (t == 3) photoTab = tv
            top.addView(tv, LinearLayout.LayoutParams(-2, px(44)).apply { leftMargin = px(8) })
        }
        top.addView(GearButton(this, Icons.Kind.SAVE).apply {
            setOnClickListener { Pipeline.lockClip("przycisk"); toast("Zapisuję bieżący klip…"); main.postDelayed({ if (type == 1) load() }, 3000) }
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
        video = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        player.addView(video, FrameLayout.LayoutParams(-1, -1))
        videoView = android.widget.VideoView(this).apply { visibility = View.GONE }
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
        playBtn = btn(Icons.Kind.PLAY) { togglePause() }
        pauseBtn = playBtn
        btn(Icons.Kind.FWD10) { seekBy(10) }
        timeText = text("0:00", 20f, Ui.TEXT, num = true).apply { setPadding(px(12), 0, px(12), 0) }
        bar.addView(timeText)
        btn(Icons.Kind.DOWNLOAD) { playing?.let { download(it) } }
        btn(Icons.Kind.TRASH) { playing?.let { confirmDelete(it) } }
        player.addView(bar, FrameLayout.LayoutParams(-2, px(72), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = px(20) })
        title = text("", 16f, Ui.TEXT, num = true).apply { background = round(Ui.PANEL, 18f); setPadding(px(14), px(6), px(14), px(6)) }
        player.addView(title, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply { setMargins(px(20), px(20), 0, 0) })
        root.addView(player, FrameLayout.LayoutParams(-1, -1))

        // --- zajęte (pobieranie / przełączanie)
        val busy = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            background = round(Ui.PANEL, 26f, Ui.BORDER); setPadding(px(28), px(22), px(28), px(22)); visibility = View.GONE
        }
        busyText = text("", 18f, Ui.TEXT)
        busy.addView(busyText)
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000; progressTintList = android.content.res.ColorStateList.valueOf(Ui.accent)
        }
        busy.addView(progress, LinearLayout.LayoutParams(px(360), px(10)).apply { topMargin = px(14) })
        busy.addView(text("Anuluj", 16f, Ui.accent).apply {
            typeface = Ui.MEDIUM; setPadding(0, px(14), 0, 0); setOnClickListener { cancelDownload = true }
        })
        root.addView(busy, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        busyView = busy
        return root
    }

    private var busyView: View? = null

    private fun showBusy(msg: String?, p: Float? = null) = main.post {
        val v = busyView ?: return@post
        if (msg == null) { v.visibility = View.GONE; return@post }
        v.visibility = View.VISIBLE
        busyText.text = msg
        progress.visibility = if (p != null) View.VISIBLE else View.GONE
        if (p != null) progress.progress = (p * 1000).roundToInt()
    }

    private fun toast(s: String) = main.post { android.widget.Toast.makeText(this, s, android.widget.Toast.LENGTH_SHORT).show() }

    private fun selectSrc(v: String) {
        src = v
        for ((tv, k) in srcTabs) {
            val on = k == v
            tv.background = round(if (on) Ui.alpha(Ui.accent, 0.18f) else Ui.TRACK, 22f, if (on) Ui.accent else null)
            tv.setTextColor(if (on) Ui.accent else Ui.TEXT2)
        }
        photoTab?.visibility = if (v == "fv") View.VISIBLE else View.GONE
        if (v == "phone" && type == 3) selectTab(1)
    }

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
        if (src == "phone") { loadPhone(); return }
        val cam = Pipeline.fvCamera
        if (cam == null) {
            listInfo.text = "Kamerka FV nie jest podłączona albo ADAS nie działa. Uruchom ADAS z kamerką USB i spróbuj ponownie."
            return
        }
        if (cam.state?.hasSd == false) { listInfo.text = "Kamerka nie widzi karty pamięci (włóż kartę microSD i podłącz kamerkę ponownie). Możesz też nagrywać do radia: ⚙ → Nagrania → Kamerka FV nagrywa na: Radio."; return }
        listInfo.text = if (inPlayback) "Wczytuję…" else "Przełączam kamerkę na przeglądanie (nagrywanie stoi, dopóki tu jesteś)…"
        val t = type
        if (listBusy) return
        listBusy = true
        thread(name = "fv-files") {
            // jak apka producenta: najpierw tryb odtwarzania (nagrywanie i podgląd stoją), dopiero potem lista
            inPlayback = true          // nawet gdy się nie udało – przy wyjściu kamerka wraca do nagrywania
            val ok = try { cam.enterPlayback() } catch (_: Exception) { false }
            val files = if (!ok) null else try { cam.files(t)?.sortedDescending() } catch (_: Exception) { null }
            listBusy = false
            if (files != null) Pipeline.fvLists[t] = files
            main.post {
                if (t != type || src != "fv") { if (src == "fv") load(); return@post }
                listInfo.text = when {
                    files == null && !ok -> "Kamerka nie przeszła w tryb przeglądania. Wyjdź i spróbuj ponownie."
                    files == null -> "Nie udało się wczytać listy z kamerki. Spróbuj ponownie."
                    files.isEmpty() && t == 1 -> "Brak zablokowanych klipów. Zapisują się same przy ostrzeżeniu o kolizji i mocnym hamowaniu albo przyciskiem ●."
                    files.isEmpty() -> "Brak plików."
                    else -> "${files.size} " + when (t) { 3 -> "zdjęć"; else -> "nagrań" } + " · dotknij, żeby odtworzyć"
                }
                for (f in files.orEmpty()) listCol.addView(row(f), LinearLayout.LayoutParams(-1, px(64)).apply { bottomMargin = px(8) })
            }
        }
    }

    private fun loadPhone() {
        val l = Pipeline.loop ?: run { listInfo.text = "Nagrywanie w radiu niedostępne."; return }
        val files = l.files(type)
        val prefs = Pipeline.prefs
        val fvOnCard = Pipeline.fvCamera != null && prefs.fvRecordTo == "camera"
        val free = l.freeGb()
        listInfo.text = when {
            files.isEmpty() && fvOnCard -> "Kamerka FV nagrywa teraz na swoją kartę. Nagrywanie w radiu włączysz w ⚙ → Nagrania."
            files.isEmpty() && Pipeline.fvCamera == null && !prefs.phoneRecord -> "Nagrywanie z kamery telefonu jest wyłączone (⚙ → Nagrania)."
            files.isEmpty() && type == 1 -> "Brak zablokowanych klipów. Zapisują się same przy ostrzeżeniu o kolizji i mocnym hamowaniu albo przyciskiem ●."
            files.isEmpty() -> "Brak nagrań. ADAS nagrywa w radiu, gdy działa (⚙ → Nagrania)."
            else -> "${files.size} nagrań · " + "%.1f".format(files.sumOf { it.length() } / 1e9).replace('.', ',') + " GB" +
                (if (free >= 0f) " · wolne " + "%.1f".format(free).replace('.', ',') + " GB" else "") + " · dotknij, żeby odtworzyć"
        }
        for (f in files) listCol.addView(row(f.absolutePath), LinearLayout.LayoutParams(-1, px(64)).apply { bottomMargin = px(8) })
    }

    /** nazwa pliku → „14.12.2026 10:23:11” (gdy w nazwie jest data), inaczej sama nazwa */
    private fun pretty(name: String): String {
        val base = name.substringAfterLast('/')
        val m = Regex("""(20\d\d)[_\-]?(\d\d)[_\-]?(\d\d)[_\-]?(\d\d)[_\-]?(\d\d)[_\-]?(\d\d)""").find(base) ?: return base
        val (y, mo, d, h, mi, s) = m.destructured
        return "$d.$mo.$y  $h:$mi:$s"
    }

    private fun row(name: String): View {
        val r = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = round(Ui.CARD, 20f, Ui.BORDER); setPadding(px(18), 0, px(12), 0)
            setOnClickListener { play(name) }
        }
        val ic = GearButton(this, if (type == 3) Icons.Kind.SAVE else Icons.Kind.PLAY)
        r.addView(ic, LinearLayout.LayoutParams(px(44), px(44)))
        r.addView(text(pretty(name), 20f, Ui.TEXT, num = true).apply { setPadding(px(16), 0, 0, 0) }, LinearLayout.LayoutParams(-2, -2))
        r.addView(text(name.substringAfterLast('/'), 13f, Ui.DIM).apply { setPadding(px(16), 0, 0, 0) }, LinearLayout.LayoutParams(0, -2, 1f))
        if (src == "phone" && Pipeline.loop?.isLocked(File(name)) == false) {
            r.addView(GearButton(this, Icons.Kind.SAVE).apply { setOnClickListener { Pipeline.loop?.lockFile(File(name)); toast("Zablokowano"); load() } },
                LinearLayout.LayoutParams(px(44), px(44)).apply { leftMargin = px(8) })
        }
        r.addView(GearButton(this, Icons.Kind.DOWNLOAD).apply { setOnClickListener { download(name) } }, LinearLayout.LayoutParams(px(44), px(44)).apply { leftMargin = px(8) })
        r.addView(GearButton(this, Icons.Kind.TRASH).apply { setOnClickListener { confirmDelete(name) } }, LinearLayout.LayoutParams(px(44), px(44)).apply { leftMargin = px(8) })
        return r
    }

    // ------------------------------------------------------------ odtwarzanie

    private fun play(name: String) {
        if (src == "phone") { playLocal(name); return }
        val cam = Pipeline.fvCamera ?: run { toast("Kamerka FV niepodłączona"); return }
        videoView.visibility = View.GONE; video.visibility = View.VISIBLE
        playing = name
        paused = false
        title.text = pretty(name)
        video.setImageDrawable(null)
        player.visibility = View.VISIBLE
        listPane.visibility = View.GONE
        Pipeline.playbackSink = { b -> main.post { if (player.visibility == View.VISIBLE) video.setImageBitmap(b) } }
        showBusy("Przełączam kamerkę na odtwarzanie…")
        val t = type
        thread(name = "fv-play") {
            val ok = cam.enterPlayback() && cam.play(name, t)
            inPlayback = true
            showBusy(null)
            if (!ok) toast("Kamerka nie chce odtworzyć pliku")
            main.post { updatePlayIcon() }
        }
    }

    private fun playLocal(path: String) {
        val f = File(path)
        if (!f.exists()) { toast("Plik nie istnieje"); load(); return }
        playing = path
        paused = false
        title.text = pretty(f.name)
        video.visibility = View.GONE
        videoView.visibility = View.VISIBLE
        player.visibility = View.VISIBLE
        listPane.visibility = View.GONE
        videoView.setVideoPath(path)
        videoView.setOnPreparedListener { it.isLooping = false; videoView.start() }
        videoView.setOnCompletionListener { paused = true; updatePlayIcon() }
        updatePlayIcon()
    }

    private fun togglePause() {
        if (src == "phone") {
            paused = !paused
            if (paused) videoView.pause() else videoView.start()
            updatePlayIcon(); return
        }
        val cam = Pipeline.fvCamera ?: return
        paused = !paused
        updatePlayIcon()
        thread { if (paused) cam.pause() else cam.resume() }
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
        if (src == "phone") {
            videoView.seekTo((videoView.currentPosition + sec * 1000).coerceIn(0, maxOf(0, videoView.duration - 500)))
            return
        }
        val cam = Pipeline.fvCamera ?: return
        val pos = (cam.state?.backPos ?: 0) + sec
        val dur = cam.state?.videoDur ?: 0
        thread { cam.seek(pos.coerceIn(0, if (dur > 0) dur else Int.MAX_VALUE)) }
    }

    private val ticker = object : Runnable {
        override fun run() {
            if (player.visibility == View.VISIBLE && src == "phone") {
                fun mmss(ms: Int) = "%d:%02d".format(ms / 60000, ms / 1000 % 60)
                timeText.text = "${mmss(videoView.currentPosition)} / ${mmss(maxOf(0, videoView.duration))}"
            }
            val st = Pipeline.fvCamera?.state
            if (player.visibility == View.VISIBLE && src == "fv" && st != null) {
                fun mmss(s: Int) = "%d:%02d".format(s / 60, s % 60)
                timeText.text = if (st.videoDur > 0) "${mmss(st.backPos)} / ${mmss(st.videoDur)}" else mmss(st.backPos)
            }
            main.postDelayed(this, 500)
        }
    }

    private fun closePlayer() {
        player.visibility = View.GONE
        listPane.visibility = View.VISIBLE
        playing = null
        if (src == "phone") { videoView.stopPlayback(); videoView.visibility = View.GONE; load(); return }
        thread { Pipeline.fvCamera?.stopPlay() }
        load()
    }

    /** wyjście z ekranu – kamerka wraca do podglądu i nagrywania */
    private fun leavePlayback() {
        Pipeline.playbackSink = null
        if (!inPlayback) return
        inPlayback = false
        val cam = Pipeline.fvCamera ?: return
        thread(name = "fv-exit") { cam.exitPlayback() }
    }

    // ------------------------------------------------------------ usuwanie / kopiowanie

    private fun confirmDelete(name: String) {
        AlertDialog.Builder(this)
            .setTitle("Usunąć nagranie?")
            .setMessage(pretty(name))
            .setPositiveButton("Usuń") { _, _ ->
                if (src == "phone") {
                    if (player.visibility == View.VISIBLE) videoView.stopPlayback()
                    toast(if (File(name).delete()) "Usunięto" else "Nie udało się usunąć")
                    if (player.visibility == View.VISIBLE) closePlayer() else load()
                    return@setPositiveButton
                }
                val cam = Pipeline.fvCamera ?: return@setPositiveButton
                val t = type
                thread {
                    cam.stopPlay()
                    val ok = cam.delete(name, t)
                    toast(if (ok) "Usunięto" else "Nie udało się usunąć")
                    main.post { if (player.visibility == View.VISIBLE) closePlayer() else load() }
                }
            }
            .setNegativeButton("Anuluj", null)
            .show()
    }

    private fun download(name: String) {
        if (src == "phone") { saveLocal(File(name)); return }
        val cam = Pipeline.fvCamera ?: run { toast("Kamerka FV niepodłączona"); return }
        val file = name.substringAfterLast('/')
        cancelDownload = false
        val t = type
        thread(name = "fv-download") {
            cam.stopPlay()
            showBusy("Kopiuję $file…", 0f)
            var where = ""
            val ok = try {
                openOut(file)?.let { (out, w) ->
                    where = w
                    out.use { o -> cam.download(name, t, o, { p -> showBusy("Kopiuję $file… ${(p * 100).roundToInt()}%", p) }, { cancelDownload }) }
                } ?: false
            } catch (_: Exception) { false }
            showBusy(null)
            toast(when { cancelDownload -> "Anulowano"; ok -> "Zapisano w $where"; else -> "Kopiowanie nie powiodło się" })
            if (playing != null) main.post { playing?.let { play(it) } }
        }
    }

    /** nagranie z telefonu → galeria (Filmy/CarOS ADAS) */
    private fun saveLocal(f: File) {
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

    /** Pobrane/CarOS ADAS (MediaStore na Android 10+) */
    private fun openOut(file: String): Pair<OutputStream, String>? {
        if (Build.VERSION.SDK_INT >= 29) {
            val v = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, file)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/CarOS ADAS")
            }
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v) ?: return null
            val o = contentResolver.openOutputStream(uri) ?: return null
            return o to "Pobrane/CarOS ADAS"
        }
        val dir = File(getExternalFilesDir(Environment.DIRECTORY_MOVIES), "CarOS ADAS").apply { mkdirs() }
        return File(dir, file).outputStream() to dir.absolutePath
    }
}
