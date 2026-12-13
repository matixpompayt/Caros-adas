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
    @Volatile private var gpsKmh = 0f
    @Volatile private var gpsAt = 0L

    private val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager

    private val gps = object : LocationListener {
        override fun onLocationChanged(l: Location) {
            if (l.hasSpeed()) { gpsKmh = l.speed * 3.6f; gpsAt = SystemClock.elapsedRealtime() }
        }
        @Deprecated("API < 29")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            obdKmh = i.getFloatExtra("kmh", i.getIntExtra("kmh", 0).toFloat())
            obdAt = SystemClock.elapsedRealtime()
        }
    }

    val source: String
        get() = when {
            fresh(obdAt) -> "OBD"
            fresh(gpsAt) -> "GPS"
            else -> "—"
        }

    /** km/h albo null gdy brak świeżych danych */
    val kmh: Float?
        get() = when {
            fresh(obdAt) -> obdKmh
            fresh(gpsAt) -> gpsKmh
            else -> null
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
