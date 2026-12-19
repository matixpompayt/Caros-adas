package pl.mati.caros.adas

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.SystemClock
import android.view.View
import pl.mati.caros.adas.core.BlueSign
import pl.mati.caros.adas.core.Curve
import pl.mati.caros.adas.core.MarkType
import pl.mati.caros.adas.core.AdasState
import pl.mati.caros.adas.core.Alert
import pl.mati.caros.adas.core.Cam
import pl.mati.caros.adas.core.Det
import pl.mati.caros.adas.core.LaneDetector
import pl.mati.caros.adas.core.LaneLine
import pl.mati.caros.adas.core.TrafficLight
import java.util.Locale
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

/** Nakładka na obraz kamery w stylu CAR OS. */
class OverlayView(ctx: Context) : View(ctx) {

    class Frame(
        val cam: Cam,
        val lanes: LaneDetector.Result,
        val dets: List<Det>,
        val state: AdasState,
        val speedKmh: Float?,
        val speedSrc: String,
        val fps: Float,
        val procMs: Long,
        val limit: Int? = null,
        /** jesteśmy w obszarze zabudowanym (po D-42) */
        val town: Boolean = false,
        /** skąd limit, gdy nie ze znaku ani z terenu zabudowanego: „autostrada”, „strefa”… */
        val limitNote: String? = null,
    )

    @Volatile var frame: Frame? = null
    var calibration = false
    var calibCam: Cam? = null
    var showDebug = false
    var status = ""
    /** chipy funkcji w karcie prędkości: nazwa -> włączona */
    var features: List<Pair<String, Boolean>> = emptyList()
    /** true: obraz wypełnia ekran z przycięciem (podgląd telefonu), false: rozciągnięty (USB) */
    var fillCrop = false
    /** komunikat w prawym górnym rogu (np. dostępna aktualizacja) */
    var notice = ""
    private var ox = 0f
    private var oy = 0f

    private val dp = resources.displayMetrics.density
    private val sp = resources.displayMetrics.scaledDensity
    private val pl = Locale("pl", "PL")

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val icon = Paint(Paint.ANTI_ALIAS_FLAG)
    private val tx = Paint(Paint.ANTI_ALIAS_FLAG)
    private val dash = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; pathEffect = DashPathEffect(floatArrayOf(16f, 12f), 0f) }
    private val path = Path()
    private val rect = RectF()

    override fun onDraw(c: Canvas) {
        val f = frame
        val cam = f?.cam ?: calibCam
        if (cam != null) {
            var sx = width / cam.w.toFloat()
            var sy = height / cam.h.toFloat()
            if (fillCrop) { val k = maxOf(sx, sy); sx = k; sy = k }
            ox = (width - cam.w * sx) / 2f
            oy = (height - cam.h * sy) / 2f
            if (f != null) drawScene(c, f, sx, sy)
            if (calibration) drawCalibration(c, cam, sx, sy)
        }
        drawSpeedCard(c, f)
        if (status.isNotEmpty()) pill(c, status, 24 * dp, 24 * dp, Ui.MUTED, 15f)
        if (notice.isNotEmpty()) {
            tx.typeface = Ui.NUM; tx.textSize = 15 * sp
            pill(c, notice, width - 24 * dp - tx.measureText(notice) - 24 * dp, 24 * dp, Ui.accent, 15f)
        }
        limitNow = f?.limit
        f?.limit?.let { drawLimit(c, it, f.speedKmh, f.town, f.limitNote) }
        f?.state?.curve?.let { drawCurve(c, it, f.speedKmh, f.limit != null, f.limit != null && (f.town || f.limitNote != null)) }
        f?.state?.let { drawAlert(c, it) }
        if (f != null && f.state.active.isNotEmpty()) postInvalidateOnAnimation()
    }

    // ------------------------------------------------------------ pasy i obiekty

    private fun drawScene(c: Canvas, f: Frame, sx: Float, sy: Float) {
        val cam = f.cam
        val st = f.state
        val l = f.lanes.left
        val r = f.lanes.right
        val ldwL = Alert.LDW_LEFT in st.active
        val ldwR = Alert.LDW_RIGHT in st.active

        if (l != null && r != null) {
            path.reset()
            val zs = zRange(l, r)
            zs.forEachIndexed { i, z -> val p = cam.toImage(l.xAt(z), z); if (i == 0) path.moveTo((ox + p.x * sx), (oy + p.y * sy)) else path.lineTo((ox + p.x * sx), (oy + p.y * sy)) }
            zs.reversed().forEach { z -> val p = cam.toImage(r.xAt(z), z); path.lineTo((ox + p.x * sx), (oy + p.y * sy)) }
            path.close()
            fill.color = Ui.alpha(if (ldwL || ldwR) Ui.AMBER else Ui.accent, 0.2f)
            c.drawPath(path, fill)
        }
        l?.let { laneLine(c, cam, it, sx, sy, ldwL) }
        r?.let { laneLine(c, cam, it, sx, sy, ldwR) }

        if (showDebug) {
            fill.color = Ui.alpha(Ui.accent, 0.8f)
            for (p in f.lanes.points) {
                if (p.y < 1f) continue
                val q = cam.toImage(p.x, p.y)
                c.drawCircle((ox + q.x * sx), (oy + q.y * sy), 2.5f * dp, fill)
            }
        }

        // oznakowanie na jezdni (zebra, kreskowanie) – obrys na ziemi
        for (m in st.marks) {
            val len = if (m.type == MarkType.CROSSWALK) 4f else 6f
            val x0 = m.x - m.width / 2f; val x1 = m.x + m.width / 2f
            val z0 = maxOf(m.z, 3f); val z1 = m.z + len
            path.reset()
            val pts = listOf(cam.toImage(x0, z0), cam.toImage(x1, z0), cam.toImage(x1, z1), cam.toImage(x0, z1))
            pts.forEachIndexed { i, p -> if (i == 0) path.moveTo(ox + p.x * sx, oy + p.y * sy) else path.lineTo(ox + p.x * sx, oy + p.y * sy) }
            path.close()
            val col = if (m.type == MarkType.CROSSWALK) Ui.TEXT else Ui.AMBER
            fill.color = Ui.alpha(col, 0.18f); c.drawPath(path, fill)
            stroke.color = col; stroke.strokeWidth = 2.5f * dp; c.drawPath(path, stroke)
            val lp = cam.toImage(m.x, z1)
            pill(c, if (m.type == MarkType.CROSSWALK) "Przejście · ${m.z.roundToInt()} m" else "Powierzchnia wyłączona",
                ox + lp.x * sx, oy + lp.y * sy - 34 * dp, col, 13f, centered = true)
        }
        // niebieski znak
        st.sign?.let { s ->
            rect.set(ox + s.left * sx, oy + s.top * sy, ox + s.right * sx, oy + s.bottom * sy)
            brackets(c, rect, Ui.accent, 3f * dp)
            pill(c, s.sign.label, rect.centerX(), rect.bottom + 8 * dp, Ui.TEXT, 13f, centered = true, accentDot = Ui.accent)
        }

        val lead = st.lead
        for (d in f.dets) {
            val isLead = lead != null && d === lead.det
            // niepotwierdzeni piesi (pewnie fałszywi) – tylko w trybie diagnostycznym
            if (d.isVulnerable && st.vulnerable.none { it === d } && !showDebug) continue
            val col = when {
                isLead && Alert.FCW in st.active -> Ui.DANGER
                isLead && Alert.HEADWAY in st.active -> Ui.AMBER
                isLead -> Ui.accent
                d.isVulnerable -> when {
                    st.vulnerable.none { it === d } -> Ui.alpha(Ui.TEXT2, 0.35f)
                    Alert.PEDESTRIAN in st.active -> Ui.DANGER
                    else -> Ui.TEXT2
                }
                d.isTrafficLight -> when (d.color) {
                    TrafficLight.RED -> Ui.DANGER
                    TrafficLight.YELLOW -> Ui.AMBER
                    TrafficLight.GREEN -> Ui.GREEN
                    else -> Ui.alpha(Ui.TEXT2, 0.55f)
                }
                else -> Ui.alpha(Ui.TEXT2, 0.55f)
            }
            rect.set((ox + d.left * sx), (oy + d.top * sy), (ox + d.right * sx), (oy + d.bottom * sy))
            brackets(c, rect, col, if (isLead) 4f * dp else 2.5f * dp)
            if (isLead) {
                val dist = "${lead!!.distM.roundToInt()} m"
                val ttc = lead.ttcS?.takeIf { it < 6f }?.let { String.format(pl, " · %.1f s", it) } ?: ""
                pill(c, dist + ttc, rect.centerX(), rect.bottom + 10 * dp, Ui.TEXT, 17f, centered = true, accentDot = col)
            } else if (showDebug) {
                pill(c, "${Detector.LABELS[d.cls] ?: d.cls} ${(d.score * 100).roundToInt()}%", rect.left, rect.top - 30 * dp, Ui.TEXT2, 12f)
            }
        }
    }

    private fun zRange(a: LaneLine, b: LaneLine): List<Float> {
        val z0 = maxOf(minOf(a.zMin, b.zMin), 2f)
        val z1 = minOf(maxOf(a.zMax, b.zMax), 30f)
        return (0..12).map { z0 + (z1 - z0) * it / 12f }
    }

    private fun laneLine(c: Canvas, cam: Cam, l: LaneLine, sx: Float, sy: Float, warn: Boolean) {
        path.reset()
        val z0 = maxOf(l.zMin, 2f)
        val z1 = minOf(l.zMax, 30f)
        for (i in 0..12) {
            val z = z0 + (z1 - z0) * i / 12f
            val p = cam.toImage(l.xAt(z), z)
            if (i == 0) path.moveTo((ox + p.x * sx), (oy + p.y * sy)) else path.lineTo((ox + p.x * sx), (oy + p.y * sy))
        }
        stroke.color = if (warn) Ui.AMBER else Ui.accent
        stroke.strokeWidth = (if (warn) 7f else 5f) * dp
        c.drawPath(path, stroke)
    }

    /** narożniki zamiast pełnej ramki – lżej wygląda na obrazie */
    private fun brackets(c: Canvas, r: RectF, color: Int, w: Float) {
        stroke.color = color
        stroke.strokeWidth = w
        val k = minOf(r.width(), r.height()) * 0.22f
        path.reset()
        path.moveTo(r.left, r.top + k); path.lineTo(r.left, r.top); path.lineTo(r.left + k, r.top)
        path.moveTo(r.right - k, r.top); path.lineTo(r.right, r.top); path.lineTo(r.right, r.top + k)
        path.moveTo(r.right, r.bottom - k); path.lineTo(r.right, r.bottom); path.lineTo(r.right - k, r.bottom)
        path.moveTo(r.left + k, r.bottom); path.lineTo(r.left, r.bottom); path.lineTo(r.left, r.bottom - k)
        c.drawPath(path, stroke)
    }

    // ------------------------------------------------------------ kalibracja

    private fun drawCalibration(c: Canvas, cam: Cam, sx: Float, sy: Float) {
        dash.strokeWidth = 2.5f * dp
        dash.color = Ui.accent
        c.drawLine(0f, (oy + cam.yh * sy), width.toFloat(), (oy + cam.yh * sy), dash)
        pill(c, "Horyzont", 24 * dp, (oy + cam.yh * sy) - 40 * dp, Ui.accent, 14f)
        dash.color = Ui.ORANGE
        c.drawLine(0f, (oy + cam.yb * sy), width.toFloat(), (oy + cam.yb * sy), dash)
        pill(c, "Maska", 24 * dp, (oy + cam.yb * sy) - 40 * dp, Ui.ORANGE, 14f)
        dash.color = Ui.alpha(Ui.TEXT, 0.75f)
        for (x in floatArrayOf(-1.75f, 1.75f)) {
            val a = cam.toImage(x, 3f); val b = cam.toImage(x, 40f)
            c.drawLine((ox + a.x * sx), (oy + a.y * sy), (ox + b.x * sx), (oy + b.y * sy), dash)
        }
        for (z in floatArrayOf(5f, 10f, 20f, 30f)) {
            val a = cam.toImage(-1.75f, z); val b = cam.toImage(1.75f, z)
            c.drawLine((ox + a.x * sx), (oy + a.y * sy), (ox + b.x * sx), (oy + b.y * sy), dash)
            pill(c, "${z.toInt()} m", (ox + b.x * sx) + 10 * dp, (oy + b.y * sy) - 14 * dp, Ui.TEXT2, 13f)
        }
    }

    // ------------------------------------------------------------ karta prędkości (lewy dół)

    private fun drawSpeedCard(c: Canvas, f: Frame?) {
        val pad = 18 * dp
        val num = f?.speedKmh?.roundToInt()?.toString() ?: "—"
        tx.typeface = Ui.NUM; tx.textSize = 64 * sp
        val numW = tx.measureText(num)
        tx.typeface = Ui.MEDIUM; tx.textSize = 14 * sp
        val chips = if (Pipeline.night) features + ("Noc" to true) else features
        val chipsW = chips.sumOf { (tx.measureText(it.first) + 22 * dp + 8 * dp).toDouble() }.toFloat()
        val w = maxOf(numW + 90 * dp, chipsW) + pad * 2
        val h = 136 * dp + (if (showDebug && f != null) 20 * dp else 0f)
        val left = 24 * dp
        val bottom = height - 24 * dp
        rect.set(left, bottom - h, left + w, bottom)
        fill.color = Ui.PANEL
        c.drawRoundRect(rect, 26 * dp, 26 * dp, fill)
        stroke.color = Ui.BORDER; stroke.strokeWidth = 1 * dp
        c.drawRoundRect(rect, 26 * dp, 26 * dp, stroke)

        val base = rect.top + pad + 52 * sp
        tx.typeface = Ui.NUM; tx.textSize = 64 * sp; tx.color = Ui.TEXT; tx.textAlign = Paint.Align.LEFT
        c.drawText(num, rect.left + pad, base, tx)
        tx.typeface = Ui.MEDIUM; tx.textSize = 18 * sp; tx.color = Ui.MUTED
        c.drawText("km/h", rect.left + pad + numW + 10 * dp, base - 26 * sp, tx)
        tx.textSize = 14 * sp; tx.color = if (f?.speedSrc == "—" || f == null) Ui.DIM else Ui.accent
        c.drawText(f?.speedSrc ?: "—", rect.left + pad + numW + 10 * dp, base, tx)

        var x = rect.left + pad
        val cy = rect.bottom - pad - 14 * dp
        tx.typeface = Ui.MEDIUM; tx.textSize = 14 * sp
        for ((name, on) in chips) {
            val cw = tx.measureText(name) + 22 * dp
            rect.set(x, cy - 14 * dp, x + cw, cy + 14 * dp)
            fill.color = if (on) Ui.alpha(Ui.accent, 0.16f) else Ui.TRACK
            c.drawRoundRect(rect, 14 * dp, 14 * dp, fill)
            tx.color = if (on) Ui.accent else Ui.DIM
            tx.textAlign = Paint.Align.CENTER
            c.drawText(name, rect.centerX(), cy + 5 * sp, tx)
            x += cw + 8 * dp
        }
        tx.textAlign = Paint.Align.LEFT
        if (showDebug && f != null) {
            tx.textSize = 12 * sp; tx.color = Ui.DIM
            c.drawText(String.format(pl, "%.1f fps · %d ms", f.fps, f.procMs), left + pad, cy - 24 * dp, tx)
        }
    }

    // ------------------------------------------------------------ karta ostrzeżenia (u góry, jak fotoradar w CAR OS)

    private fun drawAlert(c: Canvas, st: AdasState) {
        val a = st.active.maxByOrNull { it.priority } ?: return
        val danger = a == Alert.FCW || a == Alert.PEDESTRIAN || a == Alert.CUT_IN
        val amber = a == Alert.LDW_LEFT || a == Alert.LDW_RIGHT || a == Alert.HEADWAY || a == Alert.SPEEDING || a == Alert.STOP_SIGN ||
            a == Alert.CURVE_LEFT || a == Alert.CURVE_RIGHT
        val pulse = if (danger) (0.5f + 0.5f * sin(SystemClock.uptimeMillis() * PI / 420.0).toFloat()) else 1f
        val fg = when { danger -> android.graphics.Color.WHITE; amber -> Ui.AMBER_FG; else -> Ui.TEXT }
        val kind = when (a) {
            Alert.FCW, Alert.CUT_IN, Alert.SPEEDING, Alert.STOP_SIGN -> Icons.Kind.WARN
            Alert.PEDESTRIAN -> Icons.Kind.PERSON
            Alert.LDW_LEFT, Alert.LDW_RIGHT -> Icons.Kind.LANE
            Alert.HEADWAY -> Icons.Kind.GAP
            Alert.LEAD_MOVED -> Icons.Kind.GO
            Alert.GREEN_LIGHT -> Icons.Kind.LIGHT
            Alert.CURVE_LEFT -> Icons.Kind.CURVE_L
            Alert.CURVE_RIGHT -> Icons.Kind.CURVE_R
            Alert.ISLAND -> Icons.Kind.ISLAND
            Alert.ROUNDABOUT -> Icons.Kind.ROUNDABOUT
            Alert.CROSSWALK -> Icons.Kind.CROSSWALK
        }
        val title = when (a) {
            Alert.FCW -> "Uwaga – kolizja!"
            Alert.CUT_IN -> "Ktoś wjeżdża przed ciebie"
            Alert.SPEEDING -> "Za szybko"
            Alert.STOP_SIGN -> "Znak STOP"
            Alert.PEDESTRIAN -> "Pieszy na drodze"
            Alert.LDW_LEFT, Alert.LDW_RIGHT -> "Zjeżdżasz z pasa"
            Alert.HEADWAY -> "Za blisko"
            Alert.LEAD_MOVED -> "Auto przed tobą ruszyło"
            Alert.GREEN_LIGHT -> "Zielone światło"
            Alert.CURVE_LEFT -> "Zakręt w lewo"
            Alert.CURVE_RIGHT -> "Zakręt w prawo"
            Alert.ISLAND -> when (st.sign?.sign) { BlueSign.KEEP_LEFT -> "Wysepka – omiń z lewej"; BlueSign.KEEP_RIGHT -> "Wysepka – omiń z prawej"; else -> "Wysepka przed tobą" }
            Alert.ROUNDABOUT -> "Rondo"
            Alert.CROSSWALK -> "Przejście dla pieszych"
        }
        val value = when (a) {
            Alert.FCW -> "Hamuj" + (st.lead?.let { " · ${it.distM.roundToInt()} m" } ?: "")
            Alert.PEDESTRIAN, Alert.CUT_IN -> "Zwolnij"
            Alert.SPEEDING -> "Ograniczenie ${limitNow ?: "?"}"
            Alert.STOP_SIGN -> "Zatrzymaj się"
            Alert.LDW_LEFT -> "← lewa linia"
            Alert.LDW_RIGHT -> "prawa linia →"
            Alert.HEADWAY -> st.lead?.headwayS?.let { String.format(pl, "%.1f s odstępu", it) } ?: "Zachowaj odstęp"
            Alert.LEAD_MOVED, Alert.GREEN_LIGHT -> "Ruszaj"
            Alert.CURVE_LEFT, Alert.CURVE_RIGHT -> st.curve?.let { "Zwolnij do ${it.adviseKmh}" } ?: "Zwolnij"
            Alert.ISLAND -> "Uwaga"
            Alert.ROUNDABOUT -> "Ustąp pierwszeństwa"
            Alert.CROSSWALK -> st.marks.firstOrNull { it.type == MarkType.CROSSWALK }?.let { "${it.z.roundToInt()} m" } ?: "Uważaj na pieszych"
        }

        tx.typeface = Ui.MEDIUM; tx.textSize = 20 * sp
        val tw = tx.measureText(title)
        tx.typeface = Ui.NUM; tx.textSize = 34 * sp
        val vw = tx.measureText(value)
        val iconD = 54 * dp
        val w = 14 * dp + iconD + 16 * dp + maxOf(tw, vw) + 22 * dp
        val h = 86 * dp
        val left = (width - w) / 2
        val top = 20 * dp
        rect.set(left, top, left + w, top + h)
        when {
            danger -> { fill.color = Ui.alpha(Ui.DANGER, 0.55f + 0.45f * pulse); c.drawRoundRect(rect, 26 * dp, 26 * dp, fill) }
            amber -> { fill.color = Ui.AMBER; c.drawRoundRect(rect, 26 * dp, 26 * dp, fill) }
            else -> {
                fill.color = Ui.PANEL; c.drawRoundRect(rect, 26 * dp, 26 * dp, fill)
                stroke.color = Ui.alpha(Ui.accent, 0.7f); stroke.strokeWidth = 2 * dp
                c.drawRoundRect(rect, 26 * dp, 26 * dp, stroke)
            }
        }
        val icx = left + 14 * dp + iconD / 2
        val icy = top + h / 2
        val iconCol = if (danger || amber) fg else Ui.accent
        fill.color = Ui.alpha(iconCol, if (danger || amber) 0.14f else 0.18f)
        c.drawCircle(icx, icy, iconD / 2, fill)
        Icons.draw(c, kind, icx, icy, 32 * dp, iconCol, icon)

        val tl = left + 14 * dp + iconD + 16 * dp
        tx.textAlign = Paint.Align.LEFT
        tx.typeface = Ui.MEDIUM; tx.textSize = 20 * sp; tx.color = if (danger || amber) fg else Ui.TEXT2
        c.drawText(title, tl, top + 34 * dp, tx)
        tx.typeface = Ui.NUM; tx.textSize = 34 * sp; tx.color = fg
        c.drawText(value, tl, top + 72 * dp, tx)
    }

    private var limitNow: Int? = null

    /** znak ograniczenia w prawym górnym rogu (czerwony, gdy jedziesz szybciej) */
    private fun drawLimit(c: Canvas, v: Int, kmh: Float?, town: Boolean, note: String? = null) {
        val r = 38 * dp
        val cx = width - 24 * dp - r
        val cy = (if (notice.isNotEmpty()) 76 else 24) * dp + r
        val over = kmh != null && kmh > v + 3
        fill.color = android.graphics.Color.WHITE
        c.drawCircle(cx, cy, r, fill)
        stroke.color = android.graphics.Color.rgb(214, 32, 38); stroke.strokeWidth = r * 0.2f
        c.drawCircle(cx, cy, r * 0.88f, stroke)
        if (over) { stroke.color = Ui.AMBER; stroke.strokeWidth = 3 * dp; c.drawCircle(cx, cy, r + 4 * dp, stroke) }
        tx.typeface = Ui.NUM; tx.textAlign = Paint.Align.CENTER; tx.color = android.graphics.Color.BLACK
        tx.textSize = (if (v >= 100) 28 else 34) * sp
        c.drawText("$v", cx, cy + tx.textSize * 0.36f, tx)
        if (!town && note != null) {
            tx.typeface = Ui.BODY; tx.textSize = 12 * sp; tx.color = Ui.TEXT
            c.drawText(note, cx, cy + r + 18 * dp, tx)
        }
        if (town) {
            // mała tablica D-42 pod znakiem: biały prostokąt z sylwetką
            val bw = r * 1.3f; val bh = bw / 1.6f
            val l = cx - bw / 2; val t = cy + r + 8 * dp
            fill.color = android.graphics.Color.WHITE
            c.drawRoundRect(l, t, l + bw, t + bh, 3 * dp, 3 * dp, fill)
            stroke.color = android.graphics.Color.BLACK; stroke.strokeWidth = 1.5f * dp
            c.drawRoundRect(l + 2 * dp, t + 2 * dp, l + bw - 2 * dp, t + bh - 2 * dp, 2 * dp, 2 * dp, stroke)
            fill.color = android.graphics.Color.BLACK
            val base = t + bh * 0.78f; val u = bw / 20f
            val sky = floatArrayOf(4f, 0.25f, 5f, 0.35f, 6f, 0.75f, 7f, 0.35f, 9f, 0.3f, 11f, 0.42f, 13f, 0.3f, 15f, 0.5f, 16f, 0.3f)
            var x = l + 3 * u
            var k = 0
            while (k < sky.size) {
                val nx = l + sky[k] * u
                c.drawRect(x, base - bh * sky[k + 1], nx, base, fill)
                x = nx; k += 2
            }
        }
        tx.textAlign = Paint.Align.LEFT
    }

    /** karta zakrętu pod znakiem ograniczenia: kierunek, promień, zalecana prędkość */
    private fun drawCurve(c: Canvas, cv: Curve, kmh: Float?, belowLimit: Boolean, belowTown: Boolean = false) {
        val w = 150 * dp; val h = 64 * dp
        val right = width - 24 * dp
        val top = (if (notice.isNotEmpty()) 76 else 24) * dp + (if (belowLimit) 76 * dp + 12 * dp else 0f) + (if (belowTown) 42 * dp else 0f)
        rect.set(right - w, top, right, top + h)
        val fast = kmh != null && kmh > cv.adviseKmh + 5
        fill.color = Ui.PANEL; c.drawRoundRect(rect, 20 * dp, 20 * dp, fill)
        stroke.color = if (fast) Ui.AMBER else Ui.alpha(Ui.accent, 0.6f); stroke.strokeWidth = 2 * dp
        c.drawRoundRect(rect, 20 * dp, 20 * dp, stroke)
        Icons.draw(c, if (cv.dir < 0) Icons.Kind.CURVE_L else Icons.Kind.CURVE_R, rect.left + 32 * dp, rect.centerY(), 34 * dp, if (fast) Ui.AMBER else Ui.accent, icon)
        tx.textAlign = Paint.Align.LEFT
        tx.typeface = Ui.NUM; tx.textSize = 22 * sp; tx.color = if (fast) Ui.AMBER else Ui.TEXT
        c.drawText("${cv.adviseKmh} km/h", rect.left + 60 * dp, rect.top + 30 * dp, tx)
        tx.typeface = Ui.BODY; tx.textSize = 13 * sp; tx.color = Ui.TEXT2
        c.drawText(if (cv.sharp) "ostry · R ${cv.radiusM.roundToInt()} m" else "R ${cv.radiusM.roundToInt()} m", rect.left + 60 * dp, rect.top + 50 * dp, tx)
    }

    // ------------------------------------------------------------ drobne

    private fun pill(c: Canvas, s: String, x: Float, y: Float, color: Int, size: Float, centered: Boolean = false, accentDot: Int? = null) {
        tx.typeface = Ui.NUM; tx.textSize = size * sp; tx.textAlign = Paint.Align.LEFT
        val tw = tx.measureText(s)
        val dotW = if (accentDot != null) 16 * dp else 0f
        val w = tw + dotW + 24 * dp
        val h = size * sp + 14 * dp
        val l = if (centered) x - w / 2 else x
        rect.set(l, y, l + w, y + h)
        fill.color = Ui.PANEL
        c.drawRoundRect(rect, h / 2, h / 2, fill)
        if (accentDot != null) { fill.color = accentDot; c.drawCircle(l + 12 * dp + 4 * dp, y + h / 2, 4.5f * dp, fill) }
        tx.color = color
        c.drawText(s, l + 12 * dp + dotW, y + h / 2 + size * sp * 0.36f, tx)
    }
}

/** Okrągły przycisk ⚙ jak w CAR OS. */
class GearButton(ctx: Context, private val kind: Icons.Kind = Icons.Kind.GEAR) : View(ctx) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ip = Paint(Paint.ANTI_ALIAS_FLAG)
    var active = false
        set(v) { field = v; invalidate() }

    override fun onDraw(c: Canvas) {
        val r = minOf(width, height) / 2f
        p.style = Paint.Style.FILL
        p.color = if (active) Ui.alpha(Ui.accent, 0.22f) else Ui.PANEL
        c.drawCircle(width / 2f, height / 2f, r - 1, p)
        p.style = Paint.Style.STROKE; p.strokeWidth = resources.displayMetrics.density
        p.color = if (active) Ui.accent else Ui.BORDER
        c.drawCircle(width / 2f, height / 2f, r - 1, p)
        Icons.draw(c, kind, width / 2f, height / 2f, r * 1.05f, if (active) Ui.accent else Ui.TEXT2, ip)
    }
}
