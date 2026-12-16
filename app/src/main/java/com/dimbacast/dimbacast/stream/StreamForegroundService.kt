package com.dimbacast.dimbacast.stream
import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.dimbacast.dimbacast.MainActivity
import com.dimbacast.dimbacast.R

class StreamForegroundService : Service() {

    companion object {
        private const val CHANNEL_ID = "stream_live"
        private const val NOTIF_ID = 1001
        private const val ACTION_STOP = "com.dimbacast.dimbacast.STOP_STREAM"
        private const val WAKE_TIMEOUT_MS = 4 * 60 * 60 * 1000L // longest expected match

        /** Set by MainActivity so the notification's Stop button ends the stream cleanly. */
        @Volatile var onStopRequested: (() -> Unit)? = null

        /**
         * Starts the streaming service. A camera/microphone foreground service may only start when those
         * runtime permissions are granted (Android 14+ throws a SecurityException otherwise), so this
         * checks first and never lets a failure crash the app. Returns whether it was started.
         */
        fun start(ctx: Context): Boolean {
            val granted = listOf(android.Manifest.permission.CAMERA, android.Manifest.permission.RECORD_AUDIO)
                .all { ContextCompat.checkSelfPermission(ctx, it) == android.content.pm.PackageManager.PERMISSION_GRANTED }
            if (!granted) return false
            return try {
                ContextCompat.startForegroundService(ctx, Intent(ctx, StreamForegroundService::class.java))
                true
            } catch (_: Exception) { false }
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, StreamForegroundService::class.java))
        }
    }

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            onStopRequested?.invoke()
            stopSelf()
            return START_NOT_STICKY
        }
        createChannel()
        val type = if (Build.VERSION.SDK_INT >= 30)
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        else 0
        try {
            ServiceCompat.startForeground(this, NOTIF_ID, buildNotification(), type)
        } catch (_: Exception) {
            // Missing permission or the system refused a background start: stop quietly instead of crashing.
            stopSelf()
            return START_NOT_STICKY
        }

        if (wakeLock == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "dimbacast:stream")
                .apply { acquire(WAKE_TIMEOUT_MS) }
        }
        return START_NOT_STICKY // never restart a camera service in the background
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, StreamForegroundService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("DimbaCast is streaming")
            .setContentText("Camera and microphone are in use")
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(0, "Stop", stop)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Live streaming", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        onStopRequested?.invoke()   // user swiped the app away: stop the stream and release the camera
        stopSelf()
    }

    override fun onDestroy() {
        wakeLock?.takeIf { it.isHeld }?.release()
        wakeLock = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}