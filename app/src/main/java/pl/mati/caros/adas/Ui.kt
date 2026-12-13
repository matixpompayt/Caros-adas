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
    enum class Kind { WARN, LANE, PERSON, GAP, GO, GEAR, LIGHT, FILM, SAVE, PLAY, PAUSE, BACK10, FWD10, CLOSE, TRASH, DOWNLOAD }

    private val path = Path()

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
