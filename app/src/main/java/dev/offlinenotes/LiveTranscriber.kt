package dev.offlinenotes

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread
import kotlin.math.sqrt

data class LiveState(
    val active: Boolean = false,
    val text: String = "",      // timestamped lines, as shown on screen
    val queued: Int = 0,        // chunks waiting for Whisper; grows if the phone cannot keep up
    val error: String? = null,
)

/** Transcript finished by [LiveTranscriber.finish]. */
data class LiveTranscript(val plain: String, val timestamped: String)

/**
 * Cuts the microphone stream into chunks at pauses in speech and transcribes
 * each one while the meeting goes on. Whisper is not a streaming model, so text
 * arrives a sentence or two at a time, a few seconds after it was spoken.
 *
 * [feed] is called from the recording thread; transcription runs on its own
 * thread so a slow chunk never drops audio (the WAV file is written regardless).
 */
class LiveTranscriber(modelPath: String, private val lang: Language, private val threads: Int = 4) {

    companion object {
        private val _state = MutableStateFlow(LiveState())
        val state: StateFlow<LiveState> = _state

        private const val FRAME = SAMPLE_RATE / 10   // 100 ms
        private const val MIN_CHUNK = 5 * SAMPLE_RATE  // cut at the first pause after 5 s
        private const val MAX_CHUNK = 20 * SAMPLE_RATE // ... or unconditionally at 20 s
        private const val PAUSE_FRAMES = 5           // 500 ms of quiet counts as a pause
        private const val MIN_SPEECH_FRAMES = 5      // skip chunks with less speech than this
    }

    private class Chunk(val samples: FloatArray, val offsetSec: Long)
    private val poison = Chunk(FloatArray(0), -1)

    private val queue = LinkedBlockingQueue<Chunk>()
    private val plain = StringBuilder()
    private val stamped = StringBuilder()

    // Segmentation state, touched only by the recording thread.
    private var buf = FloatArray(MAX_CHUNK + FRAME)
    private var bufLen = 0
    private var bufStart = 0L       // sample index of buf[0] in the recording
    private var quietFrames = 0
    private var speechFrames = 0
    // Background level: the 10th percentile of frame loudness over the last 30 s.
    // A running average drifts up during dense talk until speech counts as quiet;
    // a low percentile stays on the pauses between words.
    private val recentRms = FloatArray(300)
    private var recentN = 0
    private var recentPos = 0
    private var frameAcc = 0.0
    private var frameN = 0

    init {
        _state.value = LiveState(active = true)
        Native.resetCancel() // a cancelled note job earlier must not abort these chunks
    }

    private val worker = thread(name = "live-whisper") {
        val handle = try {
            Native.whisperOpen(modelPath)
        } catch (e: Exception) {
            _state.update { it.copy(error = "Nie udało się wczytać modelu: ${e.message}") }
            0L
        }
        try {
            while (true) {
                val c = queue.take()
                if (c === poison) break
                if (handle == 0L) continue
                val prompt = plain.takeLast(200).toString().toByteArray()
                val out = try {
                    Native.whisperChunk(handle, c.samples, lang.whisperCode, threads, prompt, c.offsetSec, 1)
                        .toString(Charsets.UTF_8)
                } catch (e: Exception) {
                    _state.update { it.copy(error = e.message) }
                    ""
                }
                NotePipeline.appendLines(out, plain, stamped)
                _state.update { it.copy(text = stamped.toString(), queued = queue.size) }
            }
        } finally {
            if (handle != 0L) Native.whisperClose(handle)
        }
    }

    fun feed(pcm: ShortArray, n: Int) {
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
        recentRms[recentPos] = rms
        recentPos = (recentPos + 1) % recentRms.size
        if (recentN < recentRms.size) recentN++
        val sorted = recentRms.copyOf(recentN).also { it.sort() }
        val noiseFloor = sorted[recentN / 10]
        val speech = rms > maxOf(0.006f, noiseFloor * 2.5f)
        if (speech) {
            speechFrames++; quietFrames = 0
        } else {
            quietFrames++
        }
        if ((bufLen >= MIN_CHUNK && quietFrames >= PAUSE_FRAMES) || bufLen >= MAX_CHUNK) cut()
    }

    private fun cut() {
        // Whisper invents text ("Dziękuję za uwagę") for near-silent input, so silent chunks are dropped.
        if (speechFrames >= MIN_SPEECH_FRAMES) {
            queue.put(Chunk(buf.copyOf(bufLen), bufStart / SAMPLE_RATE))
            _state.update { it.copy(queued = queue.size) }
        }
        bufStart += bufLen
        bufLen = 0
        speechFrames = 0
        quietFrames = 0
    }

    /** Transcribes what is left and waits for the queue to drain. */
    fun finish(): LiveTranscript {
        if (bufLen > 0) cut()
        queue.put(poison)
        worker.join()
        _state.update { it.copy(active = false, queued = 0) }
        return LiveTranscript(plain.toString().trim(), stamped.toString().trim())
    }
}
