package dev.offlinenotes

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.IBinder
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread
import kotlin.math.abs

data class RecState(
    val recording: Boolean = false,
    val seconds: Int = 0,
    val level: Float = 0f,
    val file: File? = null,
    val finishing: Boolean = false,     // stopped, live transcription still catching up
    val live: LiveTranscript? = null,   // set when live mode was on
)

/**
 * Records 16 kHz mono WAV in a microphone foreground service, so a long
 * meeting keeps recording with the screen off.
 */
class RecordingService : Service() {

    companion object {
        private const val ACTION_START = "start"
        private const val ACTION_STOP = "stop"
        private const val CHANNEL = "recording"
        private const val EXTRA_LANG = "lang"
        private const val EXTRA_LIVE_MODEL = "liveModel"

        private val _state = MutableStateFlow(RecState())
        val state: StateFlow<RecState> = _state

        /** [liveModel] non-null turns on live transcription with that Whisper model. */
        fun start(ctx: Context, lang: Language, liveModel: File?) = ctx.startForegroundService(
            Intent(ctx, RecordingService::class.java).setAction(ACTION_START)
                .putExtra(EXTRA_LANG, lang.name)
                .putExtra(EXTRA_LIVE_MODEL, liveModel?.path),
        )
        fun stop(ctx: Context) = ctx.startService(Intent(ctx, RecordingService::class.java).setAction(ACTION_STOP))
    }

    @Volatile private var running = false
    private var worker: Thread? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> if (!running) begin(
                Language.valueOf(intent.getStringExtra(EXTRA_LANG) ?: Language.PL.name),
                intent.getStringExtra(EXTRA_LIVE_MODEL),
            )
            ACTION_STOP -> finish()
        }
        return START_NOT_STICKY
    }

    @SuppressLint("MissingPermission") // checked by the UI before starting
    private fun begin(lang: Language, liveModel: String?) {
        check(checkSelfPermission(Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED)
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Nagrywanie", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val n = Notification.Builder(this, CHANNEL)
            .setContentTitle("Nagrywam spotkanie")
            .setContentText("Nagranie zostaje na telefonie")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
        ServiceCompat.startForeground(this, 1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)

        val dir = File(filesDir, "recordings").apply { mkdirs() }
        val file = File(dir, SimpleDateFormat("yyyy-MM-dd_HHmmss", Locale.ROOT).format(Date()) + ".wav")
        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION, SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, SAMPLE_RATE),
        )

        val live = liveModel?.let { LiveTranscriber(it, lang) }

        running = true
        _state.value = RecState(recording = true, file = file)
        worker = thread(name = "recorder") {
            val buf = ShortArray(SAMPLE_RATE / 10)
            var samples = 0L
            WavWriter(file).use { wav ->
                rec.startRecording()
                while (running) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n <= 0) continue
                    wav.write(buf, n)
                    live?.feed(buf, n)
                    samples += n
                    var peak = 0
                    for (i in 0 until n) peak = maxOf(peak, abs(buf[i].toInt()))
                    _state.value = RecState(true, (samples / SAMPLE_RATE).toInt(), peak / 32768f, file)
                }
                rec.stop()
                rec.release()
            }
            val seconds = (samples / SAMPLE_RATE).toInt()
            _state.value = RecState(recording = false, seconds = seconds, file = file, finishing = live != null)
            // Draining the live queue can take a while if the phone fell behind; it
            // happens here, off the main thread, and the service stops afterwards.
            val transcript = live?.finish()
            _state.value = RecState(recording = false, seconds = seconds, file = file, live = transcript)
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun finish() {
        running = false // the recorder thread finishes up and stops the service
        worker = null
    }

    override fun onDestroy() {
        running = false
        super.onDestroy()
    }
}
