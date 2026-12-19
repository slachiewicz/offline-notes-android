package dev.offlinenotes

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/** Progress events the UI shows while a note is being made. */
sealed interface Step {
    data class Decoding(val fraction: Float) : Step
    data object LoadingSpeech : Step
    data class Transcribing(val percent: Int, val transcript: String) : Step
    /** The LLM for part [part] of [parts]: loading its file, then reading the prompt. */
    data class LoadingLlm(val part: Int, val parts: Int, val percent: Int) : Step
    data class ReadingPrompt(val part: Int, val parts: Int, val percent: Int) : Step
    data class Writing(val part: Int, val parts: Int, val note: String, val tokens: Int) : Step
}

data class NoteResult(val note: String, val transcript: String, val warnings: List<String>, val file: File)

/**
 * Audio → transcript (Whisper or Parakeet, see [SpeechModel]) → note (Bielik for
 * Polish, Gemma for English). Long transcripts are split into parts that fit
 * the model's context, noted separately, then merged.
 */
class NotePipeline(private val ctx: Context) {

    private val threads = CpuInfo.threads
    private val tuning = LlmTuning.current

    /**
     * Decodes [audio] to a temporary PCM file, transcribes it in windows of one to
     * three minutes on one open model, then writes the note. Memory stays flat
     * whatever the length of the meeting.
     */
    fun run(audio: Uri, lang: Language, speech: SpeechModel, onStep: (Step) -> Unit): NoteResult {
        check(speech.isReady(ctx) && lang.llm.isReady(ctx)) { "Najpierw pobierz modele dla języka: ${lang.label}" }

        val pcm = File(ctx.cacheDir, "decoded.pcm")
        try {
            AudioDecoder.decodeToFile(ctx, audio, pcm) { onStep(Step.Decoding(it)) }

            val windows = PcmWindows(pcm, speech.windowSec)
            val total = windows.totalSamples.coerceAtLeast(1)
            val plain = StringBuilder()
            val stamped = StringBuilder()
            onStep(Step.LoadingSpeech)
            val tLoad = SystemClock.elapsedRealtime()
            val asr = speech.open(ctx, lang, threads)
            Nerd.set("Mowa", "${speech.label}, wczytany w ${SystemClock.elapsedRealtime() - tLoad} ms")
            Nerd.set("Audio", "%.1f s".format(total / SAMPLE_RATE.toFloat()))
            val tStart = SystemClock.elapsedRealtime()
            onStep(Step.Transcribing(0, ""))
            // A window is up to 3 minutes, so between windows the bar would stand
            // still; this thread moves it with the model's own progress meanwhile
            // (Whisper reports it; Parakeet's one-minute windows do not need it).
            val window = AtomicReference(0L to 0L) // start, length in samples
            val running = AtomicBoolean(true)
            val ticker = thread(name = "asr-progress") {
                while (running.get()) {
                    try {
                        Thread.sleep(500)
                        val (start, len) = window.get()
                        val done = start + len * asr.progress().coerceIn(0, 100) / 100
                        Nerd.set("Mowa: tempo", Nerd.speed(done * 1000 / SAMPLE_RATE, SystemClock.elapsedRealtime() - tStart))
                        onStep(Step.Transcribing((100 * done / total).toInt(), synchronized(stamped) { stamped.toString() }))
                    } catch (_: Throwable) {
                        // Cancelled, or the job ended; the next loop check stops the thread.
                    }
                }
            }
            try {
                windows.forEach { samples, start ->
                    window.set(start to samples.size.toLong())
                    val t0 = SystemClock.elapsedRealtime()
                    val out = asr.transcribe(samples, start / SAMPLE_RATE, plain.takeLast(200).toString(), live = false)
                    val ms = SystemClock.elapsedRealtime() - t0
                    Log.i(TAG, "${speech.id}: %.1f s of audio in %d ms".format(samples.size / SAMPLE_RATE.toFloat(), ms))
                    Nerd.set("Mowa: ostatnie okno", "%.1f s audio w %.1f s".format(samples.size / SAMPLE_RATE.toFloat(), ms / 1000f))
                    synchronized(stamped) { appendLines(out, plain, stamped) }
                    val done = start + samples.size
                    onStep(Step.Transcribing((100 * done / total).toInt(), synchronized(stamped) { stamped.toString() }))
                }
            } finally {
                running.set(false)
                ticker.join()
                asr.close()
            }
            return fromTranscript(plain.toString().trim(), stamped.toString().trim(), lang, onStep)
        } finally {
            pcm.delete()
        }
    }

    /** Writes the note from a transcript that already exists (live mode). */
    fun fromTranscript(plain: String, timestamped: String, lang: Language, onStep: (Step) -> Unit): NoteResult {
        check(plain.isNotBlank()) { "Transkrypcja jest pusta: nagranie jest ciche albo za krótkie" }
        check(lang.llm.isReady(ctx)) { "Najpierw pobierz model ${lang.llm.label}" }

        // 2. Note, part by part if needed.
        var budget = 14_000 // characters per part; shrinks if the model says the prompt is too long
        var notes = emptyList<String>()
        while (true) {
            val parts = splitText(plain, budget)
            try {
                notes = parts.mapIndexed { i, part ->
                    normalizeHeadings(generate(lang, lang.notePrompt(part), i + 1, parts.size, onStep), lang)
                }
                break
            } catch (e: IllegalArgumentException) {
                if (e.message?.startsWith("PROMPT_TOO_LONG") != true || budget < 2_000) throw e
                budget = budget * 2 / 3
            }
        }
        // Merge a few part notes at a time: the notes of a long meeting do not fit
        // one prompt together. Two notes always fit (each is at most 1024 tokens).
        val total = notes.size
        while (notes.size > 1) {
            val groups = mutableListOf<MutableList<String>>()
            for (n in notes) {
                val g = groups.lastOrNull()
                if (g != null && (g.size < 2 || g.sumOf { it.length } + n.length <= MERGE_CHARS)) g.add(n)
                else groups.add(mutableListOf(n))
            }
            notes = groups.map { g ->
                if (g.size == 1) g[0]
                else normalizeHeadings(generate(lang, lang.mergePrompt(g), total, total, onStep), lang)
            }
        }
        val note = notes[0]

        val warnings = unsupportedNames(note, plain, lang)
        return NoteResult(note.trim(), timestamped, warnings, save(note, timestamped, warnings, lang))
    }

    private fun generate(lang: Language, prompt: String, part: Int, parts: Int, onStep: (Step) -> Unit): String {
        val sb = StringBuilder()
        var tokens = 0
        onStep(Step.LoadingLlm(part, parts, 0))
        val t0 = SystemClock.elapsedRealtime()
        var tFirst = 0L
        var tLoaded = 0L
        var promptTokens = 0
        val suffix = if (parts > 1) " ($part/$parts)" else ""
        Nerd.set("LLM", lang.llm.file(ctx).name)
        val out = Native.generate(
            lang.llm.file(ctx).path,
            lang.system.toByteArray(), prompt.toByteArray(),
            lang.nCtx, 1024, threads, tuning.batch, tuning.ubatch, tuning.threadsBatch, tuning.flashAttn,
            object : NativeListener {
                override fun onStage(stage: Int, percent: Int) {
                    when (stage) {
                        NativeListener.PROMPT_TOKENS -> {
                            promptTokens = percent
                            tLoaded = SystemClock.elapsedRealtime()
                            Nerd.set("LLM: wczytanie$suffix", "${tLoaded - t0} ms")
                            Nerd.set("LLM: prompt$suffix", "$percent tokenów")
                            return
                        }
                        NativeListener.CONTEXT -> {
                            Nerd.set("LLM: kontekst", "$percent tokenów")
                            return
                        }
                    }
                    if (stage == NativeListener.READING && tLoaded > 0) {
                        Nerd.set(
                            "LLM: czytanie promptu",
                            Nerd.perSecond(promptTokens * percent / 100, SystemClock.elapsedRealtime() - tLoaded, "tok"),
                        )
                    }
                    onStep(
                        if (stage == NativeListener.LOADING) Step.LoadingLlm(part, parts, percent)
                        else Step.ReadingPrompt(part, parts, percent),
                    )
                }
                override fun onText(bytes: ByteArray) {
                    val now = SystemClock.elapsedRealtime()
                    if (tokens == 0) {
                        tFirst = now
                        Nerd.set("LLM: do 1. tokenu$suffix", "${now - t0} ms")
                    }
                    tokens++ // one callback per token, or fewer when a character spans tokens
                    Nerd.set("LLM: pisanie", "${Nerd.perSecond(tokens - 1, now - tFirst, "tok")}, $tokens tok.")
                    sb.append(String(bytes, Charsets.UTF_8))
                    onStep(Step.Writing(part, parts, sb.toString(), tokens))
                }
            },
        ).toString(Charsets.UTF_8)
        val tEnd = SystemClock.elapsedRealtime()
        Log.i(
            TAG, "llm: prompt ${prompt.length} chars, until first token %d ms, %d tokens in %d ms".format(
                (if (tFirst > 0) tFirst else tEnd) - t0, tokens, if (tFirst > 0) tEnd - tFirst else 0,
            ),
        )
        return out
    }

    private fun save(note: String, transcript: String, warnings: List<String>, lang: Language): File {
        val dir = File(ctx.filesDir, "notes").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyy-MM-dd_HHmmss", Locale.ROOT).format(Date())
        val f = File(dir, "$stamp.md")
        val heading = if (lang == Language.PL) "Transkrypcja" else "Transcript"
        f.writeText(buildString {
            append(note.trim()).append("\n\n")
            if (warnings.isNotEmpty()) warnings.forEach { append("> ⚠ ").append(it).append('\n') }
            append("\n## ").append(heading).append("\n\n").append(transcript).append('\n')
        })
        return f
    }

    companion object {
        /** Splits Whisper's "[hh:mm:ss] text" lines into the plain and the timestamped transcript. */
        fun appendLines(out: String, plain: StringBuilder, stamped: StringBuilder) {
            out.lineSequence().filter { it.isNotBlank() }.forEach { line ->
                stamped.append(line.trim()).append('\n')
                plain.append(line.substringAfter("] ").trim()).append('\n')
            }
        }

        private const val MERGE_CHARS = 9_000 // part notes merged in one prompt

        /** Splits on line boundaries into parts of at most [max] characters. */
        fun splitText(text: String, max: Int): List<String> {
            if (text.length <= max) return listOf(text)
            val parts = mutableListOf<String>()
            val cur = StringBuilder()
            for (line in text.lineSequence()) {
                if (cur.length + line.length + 1 > max && cur.isNotEmpty()) {
                    parts.add(cur.toString()); cur.clear()
                }
                if (line.length > max) line.chunked(max).forEach { parts.add(it) } else cur.append(line).append('\n')
            }
            if (cur.isNotBlank()) parts.add(cur.toString())
            return parts
        }

        private val placeholders = setOf(
            "mówca", "nieustalony", "nieustalona", "wszyscy", "zespół", "brak", "speaker", "unknown", "everyone",
            "team", "kto", "who", "nobody", "none",
        )

        /**
         * A 1.5B model misspells its own headings ("## Zadnienia"), and the name
         * check below looks for the exact one. Any heading line whose text is close
         * to an expected heading (same first three letters, or at most two edits
         * away) becomes that heading.
         */
        fun normalizeHeadings(note: String, lang: Language): String =
            note.lines().joinToString("\n") { line ->
                val m = Regex("^\\s*#{1,4}\\s*\\**([^*#]+?)\\**\\s*:?\\s*$").find(line) ?: return@joinToString line
                val text = m.groupValues[1].trim().lowercase()
                val hit = lang.headings.firstOrNull { h ->
                    val e = h.lowercase()
                    (text.length >= 3 && text.take(3) == e.take(3)) || editDistance(text, e) <= 2
                }
                if (hit != null) "## $hit" else line
            }

        private fun editDistance(a: String, b: String): Int {
            var prev = IntArray(b.length + 1) { it }
            for (i in 1..a.length) {
                val cur = IntArray(b.length + 1)
                cur[0] = i
                for (j in 1..b.length) {
                    cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
                }
                prev = cur
            }
            return prev[b.length]
        }

        /**
         * The failure the original Bielik experiment hit: the model assigned a task
         * to "pan Marek", who never spoke. Every capitalised word in the Who column
         * must occur in the transcript; the first four letters are compared so
         * Polish case endings (Marek, Marka, Markowi) still match.
         */
        fun unsupportedNames(note: String, transcript: String, lang: Language): List<String> {
            val t = transcript.lowercase()
            // Without the expected heading, check every table row in the note rather than none.
            val section = note.substringAfter(if (lang == Language.PL) "## Zadania" else "## Action items", note)
            // The header row needs no special case: "Kto" and "Who" are placeholders.
            val rows = section.lineSequence().filter { it.trimStart().startsWith("|") && !it.contains("---") }
            val bad = rows.mapNotNull { it.trimStart().split('|').getOrNull(1)?.trim() }
                .flatMap { cell -> Regex("\\p{Lu}\\p{Ll}+").findAll(cell).map { it.value } }
                .filter { it.lowercase() !in placeholders && it.lowercase().take(4) !in t }
                .distinct()
                .toList()
            if (bad.isEmpty()) return emptyList()
            return listOf(
                if (lang == Language.PL) "Tych osób nie ma w transkrypcji, sprawdź zadania: ${bad.joinToString()}"
                else "These names are not in the transcript, check the action items: ${bad.joinToString()}",
            )
        }
    }
}
