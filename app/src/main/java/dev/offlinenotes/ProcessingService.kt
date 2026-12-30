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
import android.util.Log

/**
 * Decides when a foreground service may be stopped. Android kills the app when a
 * service is stopped between startForegroundService and its startForeground, and
 * a job as short as saving a live transcript can end in that gap; the stop then
 * waits for the last pending start.
 */
internal class StopGate {
    private var pending = 0
    private var wanted = false

    /** [request] asks the system for a start; a throw means that none is pending. */
    @Synchronized
    fun start(request: () -> Unit) {
        request()
        pending++
        wanted = true
    }

    /** Called once per start, after startForeground. */
    @Synchronized
    fun started(stop: () -> Unit) {
        pending--
        if (pending == 0 && !wanted) stop()
    }

    @Synchronized
    fun stop(stop: () -> Unit) {
        wanted = false
        if (pending == 0) stop()
    }
}

/**
 * Keeps the app in the foreground, with a partial wake lock, while
 * [NoteRunner] runs a job. It does no work itself: without it Android may
 * stop the CPU when the screen goes off, or kill the process once the activity
 * is gone, and an hour of transcription would be lost.
 */
class ProcessingService : Service() {

    companion object {
        private const val CHANNEL = "processing"
        private const val MAX_MS = 6L * 60 * 60 * 1000 // Android's limit for these service types

        private val gate = StopGate()

        fun start(ctx: Context) = gate.start { ctx.startForegroundService(Intent(ctx, ProcessingService::class.java)) }
        fun stop(ctx: Context) = gate.stop { ctx.stopService(Intent(ctx, ProcessingService::class.java)) }
    }

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Transkrypcja i notatki", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, CHANNEL)
            .setContentTitle("Notatki offline pracują")
            .setContentText("Wszystko powstaje na telefonie")
            .setSmallIcon(R.drawable.ic_stat_wave)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
        // mediaProcessing (Android 15+) is the type meant for long on-device media work.
        // Service.startForeground directly, not ServiceCompat: androidx-core masks the
        // type with the Android 14 set, which turns mediaProcessing into "none" and
        // Android then kills the app (InvalidForegroundServiceTypeException).
        val types = buildList {
            if (Build.VERSION.SDK_INT >= 35) add(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING)
            add(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        }
        var started = false
        for (type in types) {
            try {
                startForeground(2, n, type)
                Log.i(TAG, "foreground service type 0x${type.toString(16)}")
                started = true
                break
            } catch (e: RuntimeException) {
                // E.g. the 6-hour daily limit of mediaProcessing is used up; try the next type.
                Log.w(TAG, "foreground service type 0x${type.toString(16)} refused", e)
            }
        }
        if (!started) Log.e(TAG, "no foreground service type accepted")
        if (wakeLock == null) {
            wakeLock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "offlinenotes:processing")
                .apply { acquire(MAX_MS) }
        }
        gate.started { stopSelf() }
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
