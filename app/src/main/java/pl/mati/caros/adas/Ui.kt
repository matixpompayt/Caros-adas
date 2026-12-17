package pl.mati.caros.adas

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface

/** Wygląd jak CAR OS (motyw „Ciemny”): te same kolory, akcent i cyfry condensed. */
object Ui {
    val BG = Color.parseColor("#0A0C0F")
    val PANEL = Color.parseColor("#E612161B")      // panel nad obrazem kamery (lekko przezroczysty)
    val CARD = Color.parseColor("#14181E")
    val RAISED = Color.parseColor("#1A1F26")
    val BORDER = Color.parseColor("#1E232B")
    val TEXT = Color.parseColor("#EEF1F4")
    val TEXT2 = Color.parseColor("#C3C9D0")
    val MUTED = Color.parseColor("#9AA3AE")
    val DIM = Color.parseColor("#6B7480")
    val TRACK = Color.parseColor("#262C35")
    val GREEN = Color.parseColor("#7CF06B")
    val ORANGE = Color.parseColor("#FFB03A")
    val AMBER = Color.parseColor("#FFB020")
    val AMBER_FG = Color.parseColor("#1A1205")
    val DANGER = Color.parseColor("#E0262B")

    const val DEFAULT_ACCENT = 0xFF2FD3F0.toInt()
    /** akcent z CAR OS (broadcast pl.mati.caros.THEME) albo domyślny turkus */
    @Volatile var accent = DEFAULT_ACCENT

    val NUM: Typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
    val BODY: Typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    val MEDIUM: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)

    fun alpha(c: Int, a: Float) = Color.argb((Color.alpha(c) * a).toInt().coerceIn(0, 255), Color.red(c), Color.green(c), Color.blue(c))
}

/** Proste ikony rysowane ścieżkami (zaokrąglone linie jak Material Rounded). */
object Icons {
    enum class Kind { WARN, LANE, PERSON, GAP, GO, GEAR, LIGHT, FILM, SAVE, PLAY, PAUSE, BACK10, FWD10, CLOSE, TRASH, DOWNLOAD, SHARE, PHONE, CURVE_L, CURVE_R, ISLAND, ROUNDABOUT, CROSSWALK }

    private val path = Path()
    private val rect0 = android.graphics.RectF()

    fun draw(c: Canvas, kind: Kind, cx: Float, cy: Float, s: Float, color: Int, p: Paint) {
        p.color = color
        p.style = Paint.Style.STROKE
        p.strokeWidth = s * 0.11f
        p.strokeCap = Paint.Cap.ROUND
        p.strokeJoin = Paint.Join.ROUND
        val h = s / 2
        when (kind) {
            Kind.WARN -> {
                path.reset()
                path.moveTo(cx, cy - h * 0.85f); path.lineTo(cx + h * 0.92f, cy + h * 0.75f); path.lineTo(cx - h * 0.92f, cy + h * 0.75f); path.close()
                c.drawPath(path, p)
                c.drawLine(cx, cy - h * 0.25f, cx, cy + h * 0.2f, p)
                p.style = Paint.Style.FILL; c.drawCircle(cx, cy + h * 0.48f, s * 0.065f, p)
            }
            Kind.LANE -> {
                c.drawLine(cx - h * 0.55f, cy - h * 0.8f, cx - h * 0.85f, cy + h * 0.8f, p)
                c.drawLine(cx + h * 0.55f, cy - h * 0.8f, cx + h * 0.85f, cy + h * 0.8f, p)
                c.drawLine(cx, cy - h * 0.8f, cx, cy - h * 0.45f, p)
                c.drawLine(cx, cy - h * 0.1f, cx, cy + h * 0.25f, p)
                c.drawLine(cx, cy + h * 0.6f, cx, cy + h * 0.8f, p)
            }
            Kind.PERSON -> {
                c.drawCircle(cx, cy - h * 0.62f, s * 0.11f, p)
                c.drawLine(cx, cy - h * 0.35f, cx - h * 0.05f, cy + h * 0.2f, p)
                c.drawLine(cx - h * 0.05f, cy + h * 0.2f, cx - h * 0.42f, cy + h * 0.85f, p)
                c.drawLine(cx - h * 0.05f, cy + h * 0.2f, cx + h * 0.35f, cy + h * 0.85f, p)
                c.drawLine(cx - h * 0.5f, cy - h * 0.05f, cx + h * 0.45f, cy - h * 0.15f, p)
            }
            Kind.GAP -> {
                c.drawLine(cx - h * 0.8f, cy - h * 0.55f, cx + h * 0.8f, cy - h * 0.55f, p)
                c.drawLine(cx - h * 0.8f, cy + h * 0.55f, cx + h * 0.8f, cy + h * 0.55f, p)
                c.drawLine(cx, cy - h * 0.3f, cx, cy + h * 0.3f, p)
                c.drawLine(cx - h * 0.18f, cy - h * 0.12f, cx, cy - h * 0.3f, p); c.drawLine(cx + h * 0.18f, cy - h * 0.12f, cx, cy - h * 0.3f, p)
                c.drawLine(cx - h * 0.18f, cy + h * 0.12f, cx, cy + h * 0.3f, p); c.drawLine(cx + h * 0.18f, cy + h * 0.12f, cx, cy + h * 0.3f, p)
            }
            Kind.GO -> {
                c.drawLine(cx, cy + h * 0.8f, cx, cy - h * 0.75f, p)
                c.drawLine(cx - h * 0.55f, cy - h * 0.2f, cx, cy - h * 0.75f, p)
                c.drawLine(cx + h * 0.55f, cy - h * 0.2f, cx, cy - h * 0.75f, p)
            }
            Kind.LIGHT -> {
                c.drawRoundRect(cx - h * 0.42f, cy - h * 0.9f, cx + h * 0.42f, cy + h * 0.9f, h * 0.3f, h * 0.3f, p)
                c.drawCircle(cx, cy - h * 0.5f, h * 0.18f, p)
                c.drawCircle(cx, cy, h * 0.18f, p)
                p.style = Paint.Style.FILL
                c.drawCircle(cx, cy + h * 0.5f, h * 0.2f, p)
                p.style = Paint.Style.STROKE
            }
            Kind.FILM -> {
                c.drawRoundRect(cx - h * 0.85f, cy - h * 0.55f, cx + h * 0.35f, cy + h * 0.55f, h * 0.15f, h * 0.15f, p)
                path.reset(); path.moveTo(cx + h * 0.35f, cy - h * 0.15f); path.lineTo(cx + h * 0.85f, cy - h * 0.45f)
                path.lineTo(cx + h * 0.85f, cy + h * 0.45f); path.lineTo(cx + h * 0.35f, cy + h * 0.15f); c.drawPath(path, p)
            }
            Kind.SAVE -> {
                c.drawCircle(cx, cy, h * 0.75f, p)
                p.style = Paint.Style.FILL; c.drawCircle(cx, cy, h * 0.35f, p); p.style = Paint.Style.STROKE
            }
            Kind.PLAY -> {
                p.style = Paint.Style.FILL
                path.reset(); path.moveTo(cx - h * 0.4f, cy - h * 0.6f); path.lineTo(cx + h * 0.6f, cy); path.lineTo(cx - h * 0.4f, cy + h * 0.6f); path.close()
                c.drawPath(path, p); p.style = Paint.Style.STROKE
            }
            Kind.PAUSE -> {
                c.drawLine(cx - h * 0.3f, cy - h * 0.55f, cx - h * 0.3f, cy + h * 0.55f, p)
                c.drawLine(cx + h * 0.3f, cy - h * 0.55f, cx + h * 0.3f, cy + h * 0.55f, p)
            }
            Kind.BACK10, Kind.FWD10 -> {
                val d = if (kind == Kind.BACK10) -1f else 1f
                c.drawLine(cx - d * h * 0.1f, cy - h * 0.5f, cx + d * h * 0.4f, cy, p); c.drawLine(cx + d * h * 0.4f, cy, cx - d * h * 0.1f, cy + h * 0.5f, p)
                c.drawLine(cx - d * h * 0.6f, cy - h * 0.5f, cx - d * h * 0.1f, cy, p); c.drawLine(cx - d * h * 0.1f, cy, cx - d * h * 0.6f, cy + h * 0.5f, p)
            }
            Kind.CLOSE -> {
                c.drawLine(cx - h * 0.5f, cy - h * 0.5f, cx + h * 0.5f, cy + h * 0.5f, p)
                c.drawLine(cx + h * 0.5f, cy - h * 0.5f, cx - h * 0.5f, cy + h * 0.5f, p)
            }
            Kind.TRASH -> {
                c.drawLine(cx - h * 0.7f, cy - h * 0.5f, cx + h * 0.7f, cy - h * 0.5f, p)
                c.drawLine(cx - h * 0.2f, cy - h * 0.75f, cx + h * 0.2f, cy - h * 0.75f, p)
                path.reset(); path.moveTo(cx - h * 0.5f, cy - h * 0.5f); path.lineTo(cx - h * 0.4f, cy + h * 0.75f)
                path.lineTo(cx + h * 0.4f, cy + h * 0.75f); path.lineTo(cx + h * 0.5f, cy - h * 0.5f); c.drawPath(path, p)
            }
            Kind.DOWNLOAD -> {
                c.drawLine(cx, cy - h * 0.75f, cx, cy + h * 0.25f, p)
                c.drawLine(cx - h * 0.4f, cy - h * 0.15f, cx, cy + h * 0.25f, p); c.drawLine(cx + h * 0.4f, cy - h * 0.15f, cx, cy + h * 0.25f, p)
                c.drawLine(cx - h * 0.7f, cy + h * 0.7f, cx + h * 0.7f, cy + h * 0.7f, p)
            }
            Kind.PHONE -> {
                // telefon ze strzałką w dół (pobierz na telefon)
                rect0.set(cx - h * 0.42f, cy - h * 0.85f, cx + h * 0.42f, cy + h * 0.85f)
                c.drawRoundRect(rect0, h * 0.14f, h * 0.14f, p)
                c.drawLine(cx, cy - h * 0.45f, cx, cy + h * 0.3f, p)
                c.drawLine(cx - h * 0.2f, cy + h * 0.08f, cx, cy + h * 0.3f, p)
                c.drawLine(cx + h * 0.2f, cy + h * 0.08f, cx, cy + h * 0.3f, p)
                c.drawLine(cx - h * 0.12f, cy + h * 0.62f, cx + h * 0.12f, cy + h * 0.62f, p)
            }
            Kind.SHARE -> {
                // chmurka ze strzałką w górę (wyślij na dysk)
                path.reset()
                path.moveTo(cx - h * 0.45f, cy + h * 0.55f)
                path.quadTo(cx - h * 0.95f, cy + h * 0.5f, cx - h * 0.8f, cy + h * 0.05f)
                path.quadTo(cx - h * 0.7f, cy - h * 0.3f, cx - h * 0.35f, cy - h * 0.25f)
                path.quadTo(cx - h * 0.15f, cy - h * 0.8f, cx + h * 0.35f, cy - h * 0.55f)
                path.quadTo(cx + h * 0.6f, cy - h * 0.4f, cx + h * 0.55f, cy - h * 0.1f)
                path.quadTo(cx + h * 0.95f, cy, cx + h * 0.85f, cy + h * 0.35f)
                path.quadTo(cx + h * 0.75f, cy + h * 0.58f, cx + h * 0.45f, cy + h * 0.55f)
                c.drawPath(path, p)
                c.drawLine(cx, cy + h * 0.7f, cx, cy - h * 0.1f, p)
                c.drawLine(cx - h * 0.25f, cy + h * 0.15f, cx, cy - h * 0.1f, p)
                c.drawLine(cx + h * 0.25f, cy + h * 0.15f, cx, cy - h * 0.1f, p)
            }
            Kind.CURVE_L, Kind.CURVE_R -> {
                // droga wyginająca się w bok + grot
                val d = if (kind == Kind.CURVE_R) 1f else -1f
                path.reset()
                path.moveTo(cx - d * h * 0.35f, cy + h * 0.85f)
                path.lineTo(cx - d * h * 0.35f, cy + h * 0.05f)
                path.quadTo(cx - d * h * 0.35f, cy - h * 0.55f, cx + d * h * 0.45f, cy - h * 0.55f)
                c.drawPath(path, p)
                c.drawLine(cx + d * h * 0.45f, cy - h * 0.55f, cx + d * h * 0.12f, cy - h * 0.85f, p)
                c.drawLine(cx + d * h * 0.45f, cy - h * 0.55f, cx + d * h * 0.12f, cy - h * 0.25f, p)
            }
            Kind.ISLAND -> {
                // wysepka (kropla) i strzałka omijania z prawej
                path.reset()
                path.moveTo(cx - h * 0.35f, cy - h * 0.85f)
                path.quadTo(cx - h * 0.05f, cy - h * 0.1f, cx - h * 0.35f, cy + h * 0.6f)
                path.quadTo(cx - h * 0.65f, cy - h * 0.1f, cx - h * 0.35f, cy - h * 0.85f)
                c.drawPath(path, p)
                c.drawLine(cx + h * 0.45f, cy + h * 0.85f, cx + h * 0.45f, cy - h * 0.6f, p)
                c.drawLine(cx + h * 0.2f, cy - h * 0.35f, cx + h * 0.45f, cy - h * 0.6f, p)
                c.drawLine(cx + h * 0.7f, cy - h * 0.35f, cx + h * 0.45f, cy - h * 0.6f, p)
            }
            Kind.ROUNDABOUT -> {
                for (k in 0 until 3) {
                    val a0 = -90f + k * 120f + 15f
                    rect0.set(cx - h * 0.6f, cy - h * 0.6f, cx + h * 0.6f, cy + h * 0.6f)
                    c.drawArc(rect0, a0, 80f, false, p)
                    val a = Math.toRadians((a0 + 80f).toDouble())
                    val ex = cx + (Math.cos(a) * h * 0.6f).toFloat(); val ey = cy + (Math.sin(a) * h * 0.6f).toFloat()
                    val t = Math.toRadians((a0 + 80f + 90f).toDouble())
                    val tx = Math.cos(t).toFloat(); val ty = Math.sin(t).toFloat()
                    c.drawLine(ex, ey, ex - tx * h * 0.3f + ty * h * 0.18f, ey - ty * h * 0.3f - tx * h * 0.18f, p)
                }
            }
            Kind.CROSSWALK -> {
                p.style = Paint.Style.FILL
                for (k in 0 until 4) {
                    val x0 = cx - h * 0.85f + k * h * 0.47f
                    c.drawRoundRect(x0, cy - h * 0.25f, x0 + h * 0.28f, cy + h * 0.85f, h * 0.06f, h * 0.06f, p)
                }
                p.style = Paint.Style.STROKE
                c.drawCircle(cx, cy - h * 0.7f, s * 0.08f, p)
            }
            Kind.GEAR -> {
                c.drawCircle(cx, cy, h * 0.32f, p)
                for (k in 0 until 8) {
                    val a = Math.PI * k / 4
                    val ca = Math.cos(a).toFloat(); val sa = Math.sin(a).toFloat()
                    c.drawLine(cx + ca * h * 0.58f, cy + sa * h * 0.58f, cx + ca * h * 0.85f, cy + sa * h * 0.85f, p)
                }
                c.drawCircle(cx, cy, h * 0.6f, p)
            }
        }
        p.style = Paint.Style.FILL
    }
}
