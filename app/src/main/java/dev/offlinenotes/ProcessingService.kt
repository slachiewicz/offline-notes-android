package dev.offlinenotes

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.ServiceCompat

/**
 * Keeps the app in the foreground, with a partial wake lock, while
 * [NoteRunner] makes a note. It does no work itself: without it Android may
 * stop the CPU when the screen goes off, or kill the process once the activity
 * is gone, and an hour of transcription would be lost.
 */
class ProcessingService : Service() {

    companion object {
        private const val CHANNEL = "processing"
        private const val MAX_MS = 6L * 60 * 60 * 1000 // Android's limit for these service types

        fun start(ctx: Context) = ctx.startForegroundService(Intent(ctx, ProcessingService::class.java))
        fun stop(ctx: Context) = ctx.stopService(Intent(ctx, ProcessingService::class.java))
    }

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Tworzenie notatki", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, CHANNEL)
            .setContentTitle("Tworzę notatkę")
            .setContentText("Transkrypcja i notatka powstają na telefonie")
            .setSmallIcon(android.R.drawable.ic_menu_edit)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
        // mediaProcessing (Android 15+) is the type meant for long on-device media work.
        val type = if (Build.VERSION.SDK_INT >= 35) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
        } else {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        }
        ServiceCompat.startForeground(this, 2, n, type)
        if (wakeLock == null) {
            wakeLock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "offlinenotes:processing")
                .apply { acquire(MAX_MS) }
        }
        return START_NOT_STICKY
    }

    // Android 15 stops these service types after 6 hours; end the job rather than crash.
    override fun onTimeout(startId: Int, fgsType: Int) {
        NoteRunner.cancel()
        stopSelf()
    }

    override fun onDestroy() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        super.onDestroy()
    }
}
