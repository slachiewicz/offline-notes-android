package dev.offlinenotes

import android.content.Context
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig

/** An open speech-recognition model, used from one thread at a time. */
interface Asr : AutoCloseable {
    /**
     * Transcribes [samples] (16 kHz mono) into "[hh:mm:ss] text" lines, stamped
     * from [offsetSec], the start of these samples in the recording. [context]
     * is the end of the transcript so far, for engines that take a prompt.
     * Called window after window, with no gaps between them.
     */
    fun transcribe(samples: FloatArray, offsetSec: Long, context: String): String

    /** Lines still held back after the last window, from an engine that reads across windows. */
    fun finish(): String = ""

    /** Percent done of the [transcribe] call in progress, or -1 if the engine does not say. */
    fun progress(): Int
}

/** A speech model the user can pick: what to download, and how to open it. */
sealed class SpeechModel(val id: String, val label: String, val files: List<ModelFile>) {
    fun isReady(ctx: Context) = files.all { it.isReady(ctx) }
    val sizeBytes get() = files.sumOf { it.sizeBytes }

    /** Seconds of audio per call when transcribing a whole file; cuts fall in the quietest spot. */
    abstract val windowSec: Int
    abstract fun open(ctx: Context, lang: Language, threads: Int): Asr

    /** Whether the model streams, so it can write live text during a recording. */
    open val forLive = false
    open fun liveSink(ctx: Context, lang: Language): LiveSink =
        throw UnsupportedOperationException("$label działa tylko na plikach")

    /** False for a model that only does live text. */
    open val forFiles = true

    class Whisper(val file: ModelFile) : SpeechModel(file.fileName, file.label, listOf(file)) {
        override val windowSec = 180
        override fun open(ctx: Context, lang: Language, threads: Int): Asr = WhisperAsr(file.file(ctx).path, lang, threads)
    }

    data object Parakeet : SpeechModel("parakeet-tdt-0.6b-v3", "Parakeet v3 (NVIDIA, szybki)", Models.parakeetFiles) {
        // The encoder attends over the whole window; a minute keeps its memory modest.
        override val windowSec = 60
        override fun open(ctx: Context, lang: Language, threads: Int): Asr = ParakeetAsr(ctx, threads)
    }

    /**
     * NVIDIA Nemotron 3.5 ASR Streaming: a true streaming model for live text,
     * with the language forced. Weaker than Parakeet in Polish (NVIDIA's FLEURS
     * WER 16.6% against 7.3%), so it is offered for live text only.
     */
    data object Nemotron : SpeechModel("nemotron-3.5-streaming", "Nemotron 3.5 Streaming (NVIDIA, na żywo)", Models.nemotronFiles) {
        override val windowSec = 60
        override val forFiles = false
        override val forLive = true
        override fun open(ctx: Context, lang: Language, threads: Int): Asr =
            throw UnsupportedOperationException("Nemotron działa tylko na żywo")
        override fun liveSink(ctx: Context, lang: Language): LiveSink = StreamingTranscriber(ctx, this, lang)
    }

    /**
     * Telegram's tinyasr, with one small language pack for Polish and one for
     * English, both downloaded together. It streams live text and has a separate,
     * much faster pass for files; the language is forced in both. Either can
     * leave out stretches of fast talk.
     */
    data object Tinyasr : SpeechModel(
        "tinyasr", "tinyasr (Telegram, mały i szybki)",
        listOf(Models.tinyasrPolish, Models.tinyasrEnglish, Models.tinyasrVad),
    ) {
        // It reads across windows and cuts at pauses itself; the window only bounds
        // the audio held in memory.
        override val windowSec = 60
        override val forLive = true
        override fun open(ctx: Context, lang: Language, threads: Int): Asr = TinyasrAsr(ctx, lang)
        override fun liveSink(ctx: Context, lang: Language): LiveSink = TinyasrTranscriber(ctx, lang)
    }

    companion object {
        val all: List<SpeechModel> by lazy {
            listOf(Tinyasr, Whisper(Models.whisperTurbo), Parakeet, Nemotron)
        }
        fun byId(id: String?): SpeechModel? = all.firstOrNull { it.id == id }
    }
}

private class WhisperAsr(path: String, private val lang: Language, private val threads: Int) : Asr {
    private val handle = Native.whisperOpen(path)

    override fun transcribe(samples: FloatArray, offsetSec: Long, context: String): String =
        Native.whisperChunk(
            handle, samples, lang.whisperCode, threads, context.takeLast(200).toByteArray(), offsetSec, 2,
        ).toString(Charsets.UTF_8)

    override fun progress() = Native.whisperProgress()
    override fun close() = Native.whisperClose(handle)
}

/**
 * NVIDIA Parakeet TDT 0.6B v3 through sherpa-onnx. It detects the language
 * itself (25 European ones, Polish and English among them), adds punctuation,
 * and is not autoregressive like Whisper, so a chunk costs one encoder pass.
 */
internal class ParakeetAsr(ctx: Context, threads: Int) : Asr {
    private val recognizer: OfflineRecognizer

    init {
        val f = Models.parakeetFiles.associate { it.fileName to it.file(ctx).path }
        recognizer = OfflineRecognizer(
            null, // read the files from disk, not from the APK's assets
            OfflineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
                modelConfig = OfflineModelConfig(
                    transducer = OfflineTransducerModelConfig(
                        encoder = f.getValue("encoder.int8.onnx"),
                        decoder = f.getValue("decoder.int8.onnx"),
                        joiner = f.getValue("joiner.int8.onnx"),
                    ),
                    tokens = f.getValue("tokens.txt"),
                    modelType = "nemo_transducer",
                    numThreads = threads,
                ),
                decodingMethod = "greedy_search",
            ),
        )
    }

    override fun transcribe(samples: FloatArray, offsetSec: Long, context: String): String {
        val stream = recognizer.createStream()
        try {
            stream.acceptWaveform(samples, SAMPLE_RATE)
            recognizer.decode(stream)
            val r = recognizer.getResult(stream)
            return toLines(r.text, r.tokens, r.timestamps, offsetSec)
        } finally {
            stream.release()
        }
    }

    override fun progress() = -1
    override fun close() = recognizer.release()

    companion object {
        /**
         * Splits the result into sentences, each stamped with the time of its
         * first token, so the transcript looks like Whisper's.
         */
        fun toLines(text: String, tokens: Array<String>, times: FloatArray, offsetSec: Long): String {
            if (text.isBlank()) return ""
            if (tokens.isEmpty() || times.size != tokens.size) return "[${stamp(offsetSec.toDouble())}] ${text.trim()}\n"
            val out = StringBuilder()
            val cur = StringBuilder()
            var start = -1f
            fun flush() {
                val s = cur.toString().trim()
                if (s.isNotEmpty()) out.append('[').append(stamp(offsetSec + start.toDouble())).append("] ").append(s).append('\n')
                cur.clear(); start = -1f
            }
            for (i in tokens.indices) {
                val t = tokens[i].replace('▁', ' ')
                if (cur.length > 300 && t.startsWith(' ')) flush() // no full stop for a long while
                if (start < 0 && t.isNotBlank()) start = times[i]
                cur.append(t)
                // A sentence ends at . ? ! followed by a new word ("3.5" does not end one).
                val end = t.trimEnd()
                val next = tokens.getOrNull(i + 1)?.replace('▁', ' ')
                if ((end.endsWith('.') || end.endsWith('?') || end.endsWith('!')) && (next == null || next.startsWith(' '))) flush()
            }
            flush()
            return out.toString()
        }

        private fun stamp(sec: Double): String {
            val s = sec.toLong().coerceAtLeast(0)
            return "%02d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60)
        }
    }
}
