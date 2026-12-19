package pl.mati.caros.adas

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat

/**
 * Prędkość auta:
 *  1) z CAR OS (OBD) przez broadcast  pl.mati.caros.SPEED  z extra "kmh" (Float) – ma pierwszeństwo,
 *  2) z GPS radia.
 */
class SpeedSource(private val ctx: Context) {

    @Volatile private var obdKmh = 0f
    @Volatile private var obdAt = 0L
    /** kiedy wartość z CAR OS ostatnio się zmieniła – zamrożona prędkość (np. zawieszony adapter) */
    @Volatile private var obdChangedAt = 0L
    @Volatile private var gpsKmh = 0f
    @Volatile private var gpsAt = 0L
    @Volatile private var gpsBearing = 0f
    @Volatile private var bearingAt = 0L

    private val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager

    private val gps = object : LocationListener {
        override fun onLocationChanged(l: Location) {
            if (l.hasSpeed()) { gpsKmh = l.speed * 3.6f; gpsAt = SystemClock.elapsedRealtime() }
            // kierunek jazdy tylko przy ruchu (na postoju GPS kręci kierunkiem losowo)
            if (l.hasBearing() && l.hasSpeed() && l.speed > 2.5f) { gpsBearing = l.bearing; bearingAt = SystemClock.elapsedRealtime() }
        }
        @Deprecated("API < 29")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val v = i.getFloatExtra("kmh", i.getIntExtra("kmh", 0).toFloat())
            val now = SystemClock.elapsedRealtime()
            if (v != obdKmh || obdChangedAt == 0L) obdChangedAt = now
            obdKmh = v
            obdAt = now
        }
    }

    val source: String
        get() = when {
            obdOk() -> "OBD"
            fresh(gpsAt) -> if (fresh(obdAt)) "GPS (OBD stoi)" else "GPS"
            fresh(obdAt) && frozen() -> "OBD stoi"
            else -> "—"
        }

    /** kierunek jazdy z GPS (stopnie) albo null – do wykrywania skrętu na skrzyżowaniu */
    val bearing: Float?
        get() = if (fresh(bearingAt)) gpsBearing else null

    /** km/h albo null gdy brak świeżych danych */
    val kmh: Float?
        get() = when {
            obdOk() -> obdKmh
            fresh(gpsAt) -> gpsKmh
            else -> null
        }

    /**
     * Prędkość z CAR OS przychodzi, ale potrafi „zamarznąć” (na nagraniach: 0 km/h przez 12 minut jazdy,
     * potem 56 km/h przez 3 minuty). Taką odrzucamy:
     *  - stoi ≥ 15 s, a GPS w tym czasie pokazuje coś innego (różnica > 12 km/h),
     *  - albo stoi ≥ 90 s na wartości > 0 (tak równo nie da się jechać – nawet na tempomacie skacze o 1).
     */
    private fun obdOk(): Boolean = fresh(obdAt) && !frozen()

    private fun frozen(): Boolean {
        val still = SystemClock.elapsedRealtime() - obdChangedAt
        if (still >= 15_000L && fresh(gpsAt) && kotlin.math.abs(gpsKmh - obdKmh) > 12f) return true
        return still >= 90_000L && obdKmh > 0f
    }

    private fun fresh(t: Long) = t > 0 && SystemClock.elapsedRealtime() - t < 3000

    @SuppressLint("MissingPermission")
    fun start() {
        ContextCompat.registerReceiver(ctx, receiver, IntentFilter(ACTION), ContextCompat.RECEIVER_EXPORTED)
        try {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 500L, 0f, gps, Looper.getMainLooper())
        } catch (_: SecurityException) {
        } catch (_: IllegalArgumentException) {
        }
    }

    fun stop() {
        try { ctx.unregisterReceiver(receiver) } catch (_: Exception) {}
        lm.removeUpdates(gps)
    }

    companion object { const val ACTION = "pl.mati.caros.SPEED" }
}
