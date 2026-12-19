package dev.offlinenotes

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import android.content.Context
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.math.sqrt

data class LiveState(
    val active: Boolean = false,
    val text: String = "",      // timestamped lines, as shown on screen
    val queued: Int = 0,        // chunks waiting for the model; grows if the phone cannot keep up
    val error: String? = null,
    /** Tentative text of the sentence still being spoken; replaced when its chunk is final. */
    val partial: String = "",
)

/** Transcript finished by [LiveSink.finish]. */
data class LiveTranscript(val plain: String, val timestamped: String)

/** Takes the microphone stream during a recording and turns it into text; see [SpeechModel.liveSink]. */
interface LiveSink {
    /** Called from the recording thread; must not block it. */
    fun feed(pcm: ShortArray, n: Int)

    /** Transcribes what is left, stops, and returns the whole transcript. */
    fun finish(): LiveTranscript
}

/**
 * Cuts the microphone stream into chunks at pauses in speech and transcribes
 * each one while the meeting goes on. Neither Whisper nor Parakeet streams, so
 * between cuts the audio of the current chunk so far is transcribed again every
 * [PARTIAL_EVERY_FRAMES] as tentative text, which the final pass replaces.
 *
 * [feed] is called from the recording thread; transcription runs on its own
 * thread so a slow chunk never drops audio (the WAV file is written regardless).
 */
class LiveTranscriber(
    ctx: Context,
    private val speech: SpeechModel,
    private val lang: Language,
    private val threads: Int = CpuInfo.threads,
) : LiveSink {
    private val app = ctx.applicationContext


    companion object {
        /** Shared by every [LiveSink], so the UI reads one place whichever model runs. */
        internal val _state = MutableStateFlow(LiveState())
        val state: StateFlow<LiveState> = _state

        private const val FRAME = SAMPLE_RATE / 10   // 100 ms
        private const val MIN_CHUNK = 3 * SAMPLE_RATE  // cut at the first pause after 3 s
        private const val MAX_CHUNK = 12 * SAMPLE_RATE // ... or unconditionally at 12 s
        private const val PAUSE_FRAMES = 4           // 400 ms of quiet counts as a pause
        private const val PARTIAL_EVERY_FRAMES = 12  // tentative text every 1.2 s of speech
        private const val MIN_PARTIAL = SAMPLE_RATE  // ... once there is at least 1 s
        private const val MIN_SPEECH_FRAMES = 5      // skip chunks with fewer voiced frames than this
    }

    private class Chunk(val samples: FloatArray, val offsetSec: Long, val cutAt: Long = SystemClock.elapsedRealtime())
    private val poison = Chunk(FloatArray(0), -1)

    private val queue = LinkedBlockingQueue<Chunk>()
    // The latest snapshot of the chunk being spoken; older ones are skipped.
    private val partial = AtomicReference<Chunk?>(null)
    private var framesSincePartial = 0
    private val plain = StringBuilder()
    private val stamped = StringBuilder()

    // Segmentation state, touched only by the recording thread.
    private var buf = FloatArray(MAX_CHUNK + FRAME)
    private var bufLen = 0
    private var bufStart = 0L       // sample index of buf[0] in the recording
    private var quietFrames = 0
    private var voicedFrames = 0
    private val levels = FrameLevels()
    private var frameAcc = 0.0
    private var frameN = 0

    // Stats for nerds, touched only by the worker thread.
    private var finals = 0
    private var partials = 0
    private var audioMs = 0L
    private var workMs = 0L

    init {
        _state.value = LiveState(active = true)
        Nerd.reset()
        Native.resetCancel() // a cancelled note job earlier must not abort these chunks
    }

    private val worker = thread(name = "live-asr") {
        val asr: Asr? = try {
            val t = SystemClock.elapsedRealtime()
            speech.open(app, lang, threads).also {
                Nerd.set("Mowa", "${speech.label}, wczytany w ${SystemClock.elapsedRealtime() - t} ms")
            }
        } catch (e: Throwable) {
            // Throwable: an unsupported CPU fails in Native's initializer with an Error.
            val reason = (e as? ExceptionInInitializerError)?.cause?.message ?: e.message
            _state.update { it.copy(error = "Nie udało się wczytać modelu: $reason") }
            null
        }
        try {
            while (true) {
                // Final chunks first; with none waiting, refresh the tentative text.
                val c = queue.poll(150, TimeUnit.MILLISECONDS)
                if (c === poison) break
                if (asr == null) continue
                if (c == null) {
                    val p = partial.getAndSet(null) ?: continue
                    partials++
                    val text = decode(asr, p).lineSequence().joinToString(" ") { it.substringAfter("] ").trim() }.trim()
                    // A final chunk cut meanwhile makes this text stale; it would flash back.
                    if (queue.isEmpty()) _state.update { it.copy(partial = text) }
                    continue
                }
                val out = decode(asr, c)
                finals++
                Nerd.set("Fragmenty", "$finals gotowych, $partials podglądów")
                Nerd.set("Opóźnienie tekstu", "%.1f s od pauzy do tekstu".format((SystemClock.elapsedRealtime() - c.cutAt) / 1000f))
                NotePipeline.appendLines(out, plain, stamped)
                _state.update { it.copy(text = stamped.toString(), queued = queue.size, partial = "") }
            }
        } finally {
            asr?.close()
        }
    }

    private fun decode(asr: Asr, c: Chunk): String {
        val t0 = SystemClock.elapsedRealtime()
        return try {
            asr.transcribe(c.samples, c.offsetSec, plain.takeLast(200).toString(), live = true)
        } catch (e: Exception) {
            _state.update { it.copy(error = e.message) }
            ""
        } finally {
            val ms = SystemClock.elapsedRealtime() - t0
            val sec = c.samples.size / SAMPLE_RATE.toFloat()
            Log.d(TAG, "live: %.1f s of audio in %d ms".format(sec, ms))
            audioMs += (sec * 1000).toLong(); workMs += ms
            Nerd.set("Ostatnie dekodowanie", "%.1f s audio w %d ms".format(sec, ms))
            Nerd.set("Mowa: tempo", "${Nerd.speed(audioMs, workMs)} (z podglądami)")
            Nerd.set("Kolejka", "${queue.size}")
        }
    }

    override fun feed(pcm: ShortArray, n: Int) {
        for (i in 0 until n) {
            val x = pcm[i] / 32768f
            if (bufLen < buf.size) buf[bufLen++] = x
            frameAcc += x * x
            if (++frameN == FRAME) endFrame()
        }
    }

    private fun endFrame() {
        val rms = sqrt(frameAcc / frameN).toFloat()
        frameAcc = 0.0; frameN = 0
        val f = levels.add(rms)
        if (f.loud) quietFrames = 0 else quietFrames++
        if (f.voiced) voicedFrames++
        if ((bufLen >= MIN_CHUNK && quietFrames >= PAUSE_FRAMES) || bufLen >= MAX_CHUNK) {
            cut()
        } else if (f.loud && ++framesSincePartial >= PARTIAL_EVERY_FRAMES && bufLen >= MIN_PARTIAL && voicedFrames >= MIN_SPEECH_FRAMES) {
            framesSincePartial = 0
            partial.set(Chunk(buf.copyOf(bufLen), bufStart / SAMPLE_RATE))
        }
    }

    private fun cut() {
        // Whisper invents text ("Dziękuję za uwagę") for near-silent input, so silent chunks are dropped.
        if (voicedFrames >= MIN_SPEECH_FRAMES) {
            queue.put(Chunk(buf.copyOf(bufLen), bufStart / SAMPLE_RATE))
            _state.update { it.copy(queued = queue.size) }
        }
        partial.set(null)
        framesSincePartial = 0
        bufStart += bufLen
        bufLen = 0
        voicedFrames = 0
        quietFrames = 0
    }

    /** Transcribes what is left and waits for the queue to drain. */
    override fun finish(): LiveTranscript {
        if (bufLen > 0) cut()
        queue.put(poison)
        worker.join()
        _state.update { it.copy(active = false, queued = 0, partial = "") }
        return LiveTranscript(plain.toString().trim(), stamped.toString().trim())
    }
}

/** One 100 ms frame, judged against the background level of the last 30 s. */
internal data class FrameLevel(
    /** Loud enough to count as talk when looking for a pause to cut at. */
    val loud: Boolean,
    /** Above the background at all; a chunk with too few of these is dropped as silence. */
    val voiced: Boolean,
)

/**
 * Background level: the 10th percentile of frame loudness over the last 30 s.
 * A running average drifts up during dense talk until speech counts as quiet;
 * a low percentile stays on the pauses between words.
 *
 * In a meeting with no real silence the percentile is the level of speech
 * itself, so most frames fall below the 2.5x pause bar. Dropping chunks on that
 * bar threw away whole sentences (a recording of 2026-12-09 lost 10-16 s), so
 * dropping uses the lower 1.5x bar: steady noise stays below it, speech does not.
 */
internal class FrameLevels {
    private val recent = FloatArray(300)
    private var n = 0
    private var pos = 0

    fun add(rms: Float): FrameLevel {
        recent[pos] = rms
        pos = (pos + 1) % recent.size
        if (n < recent.size) n++
        val floor = recent.copyOf(n).also { it.sort() }[n / 10]
        return FrameLevel(
            loud = rms > maxOf(MIN_RMS, floor * PAUSE_RATIO),
            voiced = rms > maxOf(MIN_RMS, floor * VOICED_RATIO),
        )
    }

    companion object {
        const val MIN_RMS = 0.006f    // below this a frame is silence whatever the background
        const val PAUSE_RATIO = 2.5f
        const val VOICED_RATIO = 1.5f
    }
}
