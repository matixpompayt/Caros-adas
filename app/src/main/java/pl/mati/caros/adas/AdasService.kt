package pl.mati.caros.adas

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService

/**
 * ADAS w tle: kamera + detekcja + ostrzeżenia bez otwartego ekranu. Uruchamia ją CAR OS (dodatek)
 * albo ekran aplikacji. Komendy (intent na tę usługę):
 *  - [ACTION_START] (extra "from": "caros" – zostaje w tle po zamknięciu podglądu; "app" – tylko z otwartym ekranem),
 *  - [ACTION_STOP].
 */
class AdasService : LifecycleService() {

    override fun onCreate() {
        super.onCreate()
        Pipeline.init(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_STOP -> { shutdown(); return START_NOT_STICKY }
            else -> {
                val from = intent?.getStringExtra("from") ?: "caros"
                if (from == "caros") keepAlive = true
                if (!goForeground()) { shutdown(); return START_NOT_STICKY }
                running = true
                Pipeline.start(this)
            }
        }
        return START_NOT_STICKY
    }

    private fun goForeground(): Boolean {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "CAR OS ADAS", NotificationManager.IMPORTANCE_LOW))
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val open = PendingIntent.getActivity(this, 1, Intent(this, MainActivity::class.java), flags)
        val stop = PendingIntent.getService(this, 2, Intent(this, AdasService::class.java).setAction(ACTION_STOP), flags)
        val n = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle("CAR OS ADAS działa")
            .setContentText("Pilnuje odstępu, pasa i pieszych")
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(0, "Zatrzymaj", stop)
            .build()
        var types = 0
        // typy usługi tylko od Androida 11 (radio z Androidem 10 – zwykła usługa pierwszoplanowa)
        if (Build.VERSION.SDK_INT >= 30) {
            if (granted(Manifest.permission.CAMERA)) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            if (granted(Manifest.permission.ACCESS_FINE_LOCATION)) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        }
        return try {
            if (Build.VERSION.SDK_INT >= 30 && types != 0) ServiceCompat.startForeground(this, NOTIF_ID, n, types)
            else startForeground(NOTIF_ID, n)
            true
        } catch (e: Exception) {
            // np. Android 14 bez zgody na kamerę – ADAS trzeba raz otworzyć i zezwolić
            false
        }
    }

    private fun granted(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    private fun shutdown() {
        Pipeline.stop()
        running = false
        keepAlive = false
        try { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
        stopSelf()
    }

    override fun onDestroy() {
        Pipeline.stop()
        running = false
        keepAlive = false
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "pl.mati.caros.adas.START"
        const val ACTION_STOP = "pl.mati.caros.adas.STOP"
        private const val CHANNEL = "adas"
        private const val NOTIF_ID = 7
        @Volatile var running = false
            private set
        /** Uruchomiona przez CAR OS – działa dalej po zamknięciu podglądu. */
        @Volatile var keepAlive = false
            private set

        fun start(ctx: Context, from: String) {
            val i = Intent(ctx, AdasService::class.java).setAction(ACTION_START).putExtra("from", from)
            try { ContextCompat.startForegroundService(ctx, i) } catch (_: Exception) {}
        }

        fun stop(ctx: Context) {
            try { ctx.startService(Intent(ctx, AdasService::class.java).setAction(ACTION_STOP)) } catch (_: Exception) {}
        }
    }
}
