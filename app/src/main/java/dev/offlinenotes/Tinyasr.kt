package dev.offlinenotes

import android.content.Context
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread

/** A word from tinyasr, with its punctuation; [start] is in seconds. [join]: written without a space before it. */
internal data class TinyWord(val text: String, val start: Float, val join: Boolean) {
    companion object {
        fun parse(a: JSONArray): List<TinyWord> = List(a.length()) { i ->
            val w = a.getJSONObject(i)
            TinyWord(w.getString("text"), w.getDouble("start").toFloat(), w.optBoolean("join"))
        }

        /** One "[hh:mm:ss] text" line per sentence, like the other models. */
        fun lines(words: List<TinyWord>, offsetSec: Long): String {
            val tokens = words.map { if (it.join) it.text else " ${it.text}" }
            return ParakeetAsr.toLines(
                tokens.joinToString(""), tokens.toTypedArray(), FloatArray(words.size) { words[it].start }, offsetSec,
            )
        }
    }
}

/** The transcript of a live tinyasr session, built from its events. */
internal class TinyLiveText {
    val plain = StringBuilder()
    val stamped = StringBuilder()

    /** Words that may still change; each "partial" event replaces them. */
    var partial = ""
        private set

    fun apply(events: String) {
        val a = JSONArray(events)
        for (i in 0 until a.length()) {
            val e = a.getJSONObject(i)
            when (e.getString("type")) {
                "commit" -> {
                    NotePipeline.appendLines(TinyWord.lines(TinyWord.parse(e.getJSONArray("words")), 0), plain, stamped)
                    partial = ""
                }
                "partial" -> partial = (TinyWord.parse(e.getJSONArray("open")) + TinyWord.parse(e.getJSONArray("tail")))
                    .joinToString("") { if (it.join) it.text else " ${it.text}" }.trim()
            }
        }
    }
}

private fun openTinyasr(ctx: Context, lang: Language): Long {
    val pack = when (lang) {
        Language.PL -> Models.tinyasrPolish
        Language.EN -> Models.tinyasrEnglish
    }
    return Native.tinyasrOpen(pack.file(ctx).path, Models.tinyasrVad.file(ctx).path, CpuInfo.primeThreads)
}

/** tinyasr on finished audio, with full context. */
internal class TinyasrAsr(ctx: Context, private val lang: Language) : Asr {
    private val handle = openTinyasr(ctx, lang)

    override fun transcribe(samples: FloatArray, offsetSec: Long, context: String, live: Boolean): String {
        val json = Native.tinyasrFile(handle, samples, lang.whisperCode).toString(Charsets.UTF_8)
        return TinyWord.lines(TinyWord.parse(JSONArray(json)), offsetSec)
    }

    override fun progress() = Native.tinyasrProgress()
    override fun close() = Native.tinyasrClose(handle)
}

/**
 * Live text from tinyasr. Audio goes in as it is recorded; tentative words come
 * back at once, and at a pause the model reads the sentence again with full
 * context and makes it final.
 */
internal class TinyasrTranscriber(ctx: Context, private val lang: Language) : LiveSink {
    private val app = ctx.applicationContext
    private val poison = FloatArray(0)
    private val queue = LinkedBlockingQueue<FloatArray>()
    private val text = TinyLiveText()
    private var ended = false // the worker took the poison

    init {
        Native.resetCancel() // a cancelled note job earlier must not abort this recording's model loads
        LiveTranscriber._state.value = LiveState(active = true)
        Nerd.reset()
    }

    override fun feed(pcm: ShortArray, n: Int) {
        queue.put(FloatArray(n) { pcm[it] / 32768f })
    }

    private val worker = thread(name = "live-tinyasr") {
        var model = 0L
        var session = 0L
        try {
            val t = SystemClock.elapsedRealtime()
            model = openTinyasr(app, lang)
            session = Native.tinyasrLiveOpen(model, lang.whisperCode)
            Nerd.set("Mowa", "${SpeechModel.Tinyasr.label}, wczytany w ${SystemClock.elapsedRealtime() - t} ms")
            run(session)
        } catch (e: Throwable) {
            // Throwable: an unsupported CPU fails in Native's initializer with an Error.
            Log.w(TAG, "tinyasr live failed", e)
            val reason = (e as? ExceptionInInitializerError)?.cause?.message ?: e.message
            LiveTranscriber._state.update { it.copy(error = "Transkrypcja na żywo nie działa: $reason") }
            // The recording goes on; drop its audio here so the queue does not grow.
            while (!ended) ended = queue.take() === poison
        } finally {
            if (session != 0L) Native.tinyasrLiveClose(session)
            if (model != 0L) Native.tinyasrClose(model)
        }
    }

    private fun run(session: Long) {
        var fed = 0L
        var workMs = 0L
        while (true) {
            val chunk = queue.take()
            val last = chunk === poison
            ended = last
            val t0 = SystemClock.elapsedRealtime()
            val events = if (last) Native.tinyasrLiveFinish(session) else Native.tinyasrLivePush(session, chunk)
            workMs += SystemClock.elapsedRealtime() - t0
            fed += chunk.size
            text.apply(events.toString(Charsets.UTF_8))
            LiveTranscriber._state.update {
                it.copy(text = text.stamped.toString(), partial = text.partial, queued = queue.size)
            }
            if (last) return
            if (fed % (SAMPLE_RATE * 2) < chunk.size) { // about every 2 s
                Nerd.set("Mowa: tempo", Nerd.speed(fed * 1000 / SAMPLE_RATE, workMs))
                Nerd.set("Kolejka", "${queue.size} × 0.1 s")
            }
        }
    }

    override fun finish(): LiveTranscript {
        queue.put(poison)
        worker.join()
        LiveTranscriber._state.update { it.copy(active = false, queued = 0, partial = "") }
        return LiveTranscript(text.plain.toString().trim(), text.stamped.toString().trim())
    }
}
