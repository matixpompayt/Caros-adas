package pl.mati.caros.adas.core

import kotlin.math.tan

/**
 * Model kamery „pinhole” patrzącej poziomo do przodu, zamontowanej na wysokości [heightM].
 * Układ na ziemi: X = w bok (m, + w prawo, względem środka auta), Z = do przodu (m).
 */
class Cam(
    val w: Int,
    val h: Int,
    hfovDeg: Float,
    horizonFrac: Float,
    bonnetFrac: Float,
    val heightM: Float,
    val offsetM: Float,          // kamera przesunięta w prawo od środka auta (+)
) {
    val f: Float = (w / 2f) / tan(Math.toRadians(hfovDeg / 2.0).toFloat())
    val cx: Float = w / 2f
    val yh: Float = horizonFrac * h
    val yb: Float = (bonnetFrac * h).coerceIn(yh + 10f, h.toFloat())

    /** piksel -> ziemia; null gdy nad horyzontem */
    fun toGround(x: Float, y: Float): Pt? {
        val dy = y - yh
        if (dy < 1f) return null
        val z = heightM * f / dy
        val xCam = (x - cx) * heightM / dy
        return Pt(xCam + offsetM, z)
    }

    /** ziemia -> piksel */
    fun toImage(xCar: Float, z: Float): Pt {
        val xCam = xCar - offsetM
        return Pt(cx + xCam * f / z, yh + heightM * f / z)
    }
}

data class Pt(val x: Float, val y: Float)

/** Wykrycie z sieci: współrzędne w pikselach klatki */
data class Det(
    val cls: Int,          // COCO: 0 person, 1 bicycle, 2 car, 3 motorcycle, 5 bus, 7 truck, 9 traffic light
    val score: Float,
    val left: Float, val top: Float, val right: Float, val bottom: Float,
    val color: Int = 0,    // sygnalizator: TrafficLight.RED / YELLOW / GREEN
) {
    val width get() = right - left
    val cxPx get() = (left + right) / 2f
    val isVehicle get() = cls == 2 || cls == 3 || cls == 5 || cls == 7
    val isVulnerable get() = cls == 0 || cls == 1
    val isTrafficLight get() = cls == 9
    fun iou(o: Det): Float {
        val ix = (minOf(right, o.right) - maxOf(left, o.left)).coerceAtLeast(0f)
        val iy = (minOf(bottom, o.bottom) - maxOf(top, o.top)).coerceAtLeast(0f)
        val inter = ix * iy
        val uni = (right - left) * (bottom - top) + (o.right - o.left) * (o.bottom - o.top) - inter
        return if (uni <= 0f) 0f else inter / uni
    }
}

/** Linia pasa na ziemi: X = a + b*Z (+ c*Z²) */
/**
 * [derived] = dopasowana jako równoległa do drugiej linii (kształt nie jest niezależnym pomiarem).
 * [cAhead] / [zArc] = łuk przed nami: od [zArc] m linia ma krzywiznę 2·[cAhead] (model „prosta, potem łuk”).
 */
data class LaneLine(
    val a: Float, val b: Float, val c: Float, val zMin: Float, val zMax: Float,
    val derived: Boolean = false, val cAhead: Float = c, val zArc: Float = 0f,
) {
    fun xAt(z: Float) = a + b * z + c * z * z
}
