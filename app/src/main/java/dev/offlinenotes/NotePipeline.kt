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

/** Progress events the UI shows while a transcript or a note is being made. */
sealed interface Step {
    data class Decoding(val fraction: Float) : Step
    data object LoadingSpeech : Step
    data class Transcribing(val percent: Int, val transcript: String) : Step
    /** The LLM for part [part] of [parts]: loading its file, then reading the prompt. */
    data class LoadingLlm(val part: Int, val parts: Int, val percent: Int) : Step
    data class ReadingPrompt(val part: Int, val parts: Int, val percent: Int) : Step
    data class Writing(val part: Int, val parts: Int, val note: String, val tokens: Int) : Step
}

/** A saved transcript of timestamped lines, and the [note] once the user has asked for one. */
data class NoteResult(
    val transcript: String,
    val file: File,
    val lang: Language,
    val note: String? = null,
    val warnings: List<String> = emptyList(),
)

/** A saved transcript as the list shows it, without holding its whole text. */
data class SavedText(val file: File, val lang: Language, val hasNote: Boolean, val preview: String)

/**
 * Audio → transcript (see [SpeechModel]), and on request transcript → note
 * (Bielik for Polish, Gemma for English). Long transcripts are split into parts
 * that fit the model's context, noted separately, then merged.
 */
class NotePipeline(private val ctx: Context) {

    private val threads = CpuInfo.threads
    private val tuning = LlmTuning.current
    private var truncated = false // a part of the note reached the token limit

    /**
     * Decodes [audio] to a temporary PCM file, transcribes it in windows of one to
     * three minutes on one open model, then saves the transcript. Memory stays flat
     * whatever the length of the meeting.
     */
    fun transcribe(audio: Uri, lang: Language, speech: SpeechModel, onStep: (Step) -> Unit): NoteResult {
        check(speech.isReady(ctx)) { "Najpierw pobierz model ${speech.label}" }

        val pcm = File(ctx.cacheDir, "decoded.pcm")
        try {
            AudioDecoder.decodeToFile(ctx, audio, pcm) { onStep(Step.Decoding(it)) }

            val windows = PcmWindows(pcm, speech.windowSec)
            val total = windows.totalSamples.coerceAtLeast(1)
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
            // (Whisper reports it; the one-minute windows of the others do not need it).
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
                    val out = asr.transcribe(samples, start / SAMPLE_RATE, plainText(stamped.toString()).takeLast(200))
                    val ms = SystemClock.elapsedRealtime() - t0
                    Log.i(TAG, "${speech.id}: %.1f s of audio in %d ms".format(samples.size / SAMPLE_RATE.toFloat(), ms))
                    Nerd.set("Mowa: ostatnie okno", "%.1f s audio w %.1f s".format(samples.size / SAMPLE_RATE.toFloat(), ms / 1000f))
                    synchronized(stamped) { appendLines(out, stamped) }
                    val done = start + samples.size
                    onStep(Step.Transcribing((100 * done / total).toInt(), synchronized(stamped) { stamped.toString() }))
                }
                val rest = asr.finish()
                synchronized(stamped) { appendLines(rest, stamped) }
            } finally {
                running.set(false)
                ticker.join()
                asr.close()
            }
            return saveTranscript(stamped.toString().trim(), lang)
        } finally {
            pcm.delete()
        }
    }

    /** Saves a finished transcript, made live or from a file, as the result of the job. */
    fun saveTranscript(timestamped: String, lang: Language): NoteResult {
        check(timestamped.isNotBlank()) { "Transkrypcja jest pusta: nagranie jest ciche albo za krótkie" }
        val dir = savedDir(ctx).apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyy-MM-dd_HHmmss", Locale.ROOT).format(Date())
        return NoteResult(timestamped, File(dir, "$stamp.md"), lang).also { write(it) }
    }

    /** Writes the note for a saved transcript, into the same file above it. */
    fun addNote(t: NoteResult, onStep: (Step) -> Unit): NoteResult {
        val lang = t.lang
        val plain = plainText(t.transcript)
        check(lang.llm.isReady(ctx)) { "Najpierw pobierz model ${lang.llm.label}" }

        // Part by part if the transcript is long.
        var budget = 14_000 // characters per part; shrinks if the model says the prompt is too long
        var notes = emptyList<String>()
        while (true) {
            val parts = splitText(plain, budget)
            truncated = false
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

        val warnings = t.warnings + unsupportedNames(note, plain, lang) + listOfNotNull(if (truncated) truncatedWarning(lang) else null)
        return t.copy(note = note.trim(), warnings = warnings).also { write(it) }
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
                        NativeListener.TRUNCATED -> {
                            truncated = true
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

    /** Replaces the file in one step: it may hold the only copy of the transcript. */
    private fun write(r: NoteResult) {
        val tmp = File(r.file.path + ".tmp")
        tmp.writeText(markdown(r))
        check(tmp.renameTo(r.file)) { "Nie udało się zapisać ${r.file.name}" }
    }

    companion object {
        /** Adds a model's "[hh:mm:ss] text" lines to the transcript. */
        fun appendLines(out: String, stamped: StringBuilder) =
            out.lineSequence().filter { it.isNotBlank() }.forEach { stamped.append(it.trim()).append('\n') }

        /** The transcript without its timestamps, as the note model reads it. */
        fun plainText(stamped: String): String =
            stamped.lineSequence().filter { it.isNotBlank() }.joinToString("\n") { it.substringAfter("] ").trim() }

        /** The saved file: the note, if there is one, above the transcript. */
        fun markdown(r: NoteResult): String = buildString {
            if (r.note != null) append(r.note).append("\n\n")
            r.warnings.forEach { append(WARNING).append(it.replace('\n', ' ')).append('\n') }
            if (isNotEmpty()) append('\n')
            append("## ").append(heading(r.lang))
            append("\n\n").append(r.transcript).append('\n')
        }

        private fun heading(lang: Language) = if (lang == Language.PL) "Transkrypcja" else "Transcript"

        /** Reads back what [markdown] wrote; null for a file without a transcript. */
        fun parse(text: String, file: File): NoteResult? {
            val lines = text.lines()
            // The last heading: transcript lines start with a time, and a note may use the same heading.
            val at = lines.indexOfLast { l -> Language.entries.any { l == "## ${heading(it)}" } }
            if (at < 0) return null
            val above = lines.take(at).dropLastWhile { it.isBlank() }
            val warnings = above.takeLastWhile { it.startsWith(WARNING) }
            return NoteResult(
                transcript = lines.drop(at + 1).joinToString("\n").trim(),
                file = file,
                lang = Language.entries.first { lines[at] == "## ${heading(it)}" },
                note = above.dropLast(warnings.size).joinToString("\n").trim().ifEmpty { null },
                warnings = warnings.map { it.removePrefix(WARNING) },
            )
        }

        private fun savedDir(ctx: Context) = File(ctx.filesDir, "notes")

        /** Saved transcripts, the newest first. Reads the files, so not for the main thread. */
        fun saved(ctx: Context): List<SavedText> =
            (savedDir(ctx).listFiles() ?: emptyArray()).filter { it.extension == "md" }.sortedByDescending { it.name }
                .mapNotNull { f ->
                    val r = runCatching { parse(f.readText(), f) }.getOrNull() ?: return@mapNotNull null
                    SavedText(f, r.lang, r.note != null, plainText(r.transcript.take(300)).replace('\n', ' ').take(120))
                }

        private const val WARNING = "> ⚠ "

        private fun truncatedWarning(lang: Language) =
            if (lang == Language.PL) "Notatka doszła do limitu długości i może być ucięta"
            else "The note reached its length limit and may be cut short"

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
