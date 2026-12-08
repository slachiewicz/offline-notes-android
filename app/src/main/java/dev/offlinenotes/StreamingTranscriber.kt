package dev.offlinenotes

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.k2fsa.sherpa.onnx.EndpointConfig
import com.k2fsa.sherpa.onnx.EndpointRule
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import kotlinx.coroutines.flow.update
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Live text from a true streaming model (NVIDIA Nemotron 3.5 ASR Streaming
 * through sherpa-onnx). Audio goes in as it is recorded and text comes out
 * every 0.56 s; there is no cutting at pauses and no re-transcribing, unlike
 * [LiveTranscriber]. A line is closed when the model sees the end of an
 * utterance (a pause after speech, or 20 s without one).
 */
class StreamingTranscriber(
    ctx: Context,
    private val model: SpeechModel,
    private val lang: Language,
    private val threads: Int = CpuInfo.threads,
) : LiveSink {
    private val app = ctx.applicationContext
    private val poison = FloatArray(0)
    private val queue = LinkedBlockingQueue<FloatArray>()
    private val plain = StringBuilder()
    private val stamped = StringBuilder()

    init {
        LiveTranscriber._state.value = LiveState(active = true)
        Nerd.reset()
    }

    override fun feed(pcm: ShortArray, n: Int) {
        queue.put(FloatArray(n) { pcm[it] / 32768f })
    }

    private val worker = thread(name = "live-streaming") {
        val recognizer = try {
            val t = SystemClock.elapsedRealtime()
            open().also { Nerd.set("Mowa", "${model.label}, wczytany w ${SystemClock.elapsedRealtime() - t} ms") }
        } catch (e: Throwable) {
            Log.w(TAG, "streaming model failed to load", e)
            LiveTranscriber._state.update { it.copy(error = "Nie udało się wczytać modelu: ${e.message}") }
            null
        }
        val stream = recognizer?.createStream()
        // Forces the language the user picked; "auto" would let it guess per stream.
        stream?.setOption("language", lang.whisperCode)

        var fed = 0L          // samples given to the model
        var segStart = 0L     // sample where the current line began
        var workMs = 0L
        var lines = 0
        try {
            while (true) {
                val chunk = queue.poll(200, TimeUnit.MILLISECONDS) ?: continue
                if (recognizer == null || stream == null) {
                    if (chunk === poison) break else continue
                }
                val t0 = SystemClock.elapsedRealtime()
                if (chunk === poison) {
                    // Padding lets the encoder finish its last chunk of real audio.
                    stream.acceptWaveform(FloatArray(SAMPLE_RATE * 6 / 10), SAMPLE_RATE)
                    stream.inputFinished()
                } else {
                    stream.acceptWaveform(chunk, SAMPLE_RATE)
                    fed += chunk.size
                }
                while (recognizer.isReady(stream)) recognizer.decode(stream)
                workMs += SystemClock.elapsedRealtime() - t0

                val text = clean(recognizer.getResult(stream).text)
                val end = chunk === poison || recognizer.isEndpoint(stream)
                if (end) {
                    if (text.isNotEmpty()) {
                        plain.append(text).append('\n')
                        stamped.append('[').append(stamp(segStart / SAMPLE_RATE)).append("] ").append(text).append('\n')
                        lines++
                    }
                    recognizer.reset(stream)
                    segStart = fed
                }
                LiveTranscriber._state.update {
                    it.copy(text = stamped.toString(), partial = if (end) "" else text, queued = queue.size)
                }
                if (chunk !== poison && fed % (SAMPLE_RATE * 2) < chunk.size) { // about every 2 s
                    Nerd.set("Mowa: tempo", Nerd.speed(fed * 1000 / SAMPLE_RATE, workMs))
                    Nerd.set("Linie", "$lines gotowych")
                    Nerd.set("Kolejka", "${queue.size} × 0.1 s")
                }
                if (chunk === poison) break
            }
        } finally {
            stream?.release()
            recognizer?.release()
        }
    }

    private fun open(): OnlineRecognizer {
        val f = model.files.associate { it.fileName to it.file(app).path }
        return OnlineRecognizer(
            null, // files on disk, not in the APK
            OnlineRecognizerConfig(
                modelConfig = OnlineModelConfig(
                    transducer = OnlineTransducerModelConfig(
                        encoder = f.getValue("encoder.int8.onnx"),
                        decoder = f.getValue("decoder.int8.onnx"),
                        joiner = f.getValue("joiner.int8.onnx"),
                    ),
                    tokens = f.getValue("tokens.txt"),
                    numThreads = threads,
                ),
                enableEndpoint = true,
                // A line ends after 0.8 s of quiet following speech (sherpa's default is
                // 1.4 s), or after 20 s of talk without such a pause.
                endpointConfig = EndpointConfig(
                    rule1 = EndpointRule(false, 2.4f, 0.0f),
                    rule2 = EndpointRule(true, 0.8f, 0.0f),
                    rule3 = EndpointRule(false, 0.0f, 20.0f),
                ),
                decodingMethod = "greedy_search",
            ),
        )
    }

    override fun finish(): LiveTranscript {
        queue.put(poison)
        worker.join()
        LiveTranscriber._state.update { it.copy(active = false, queued = 0, partial = "") }
        return LiveTranscript(plain.toString().trim(), stamped.toString().trim())
    }

    companion object {
        /** The multilingual model may end its text with a language tag such as "<pl-PL>". */
        fun clean(text: String): String = text.replace(Regex("<[a-zA-Z]{2,3}(-[a-zA-Z]{2,4})?>"), "").trim()

        private fun stamp(sec: Long) = "%02d:%02d:%02d".format(sec / 3600, sec / 60 % 60, sec % 60)
    }
}
