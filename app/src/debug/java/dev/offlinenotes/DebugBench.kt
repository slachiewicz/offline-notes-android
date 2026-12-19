package dev.offlinenotes

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import java.io.File
import kotlin.concurrent.thread

/**
 * Times the note model's prompt reading and writing under several [LlmTuning]
 * variants, on the transcript of a saved note, and logs one "bench" line per
 * run. Debug builds only. Start it with the app open:
 *
 *     adb shell am broadcast -n dev.offlinenotes/.DebugBench -a dev.offlinenotes.BENCH_LLM \
 *       --es note 2026-12-19_132221.md --es lang PL \
 *       --es variants "512:512:6:-1;512:512:8:-1;512:512:6:0" --ei rounds 2
 *
 * Variants run in turn within each round, so a phone warming up during the run
 * slows every variant alike.
 */
class DebugBench : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val app = ctx.applicationContext
        val lang = Language.valueOf(intent.getStringExtra("lang") ?: "PL")
        val note = File(File(app.filesDir, "notes"), intent.getStringExtra("note") ?: return)
        val variants = (intent.getStringExtra("variants") ?: "512:512:${CpuInfo.threads}:-1")
            .split(';').filter { it.isNotBlank() }.map(LlmTuning::parse)
        val rounds = intent.getIntExtra("rounds", 2)
        val chars = intent.getIntExtra("chars", 14_000) // the largest part NotePipeline sends
        val maxTokens = intent.getIntExtra("tokens", 48)
        thread(name = "llm-bench") {
            if (NoteRunner.state.value.busy) {
                Log.w(TAG, "bench: a note is running, not starting")
                return@thread
            }
            val transcript = note.readText().substringAfter("## Transkrypcja").substringAfter("## Transcript")
                .lineSequence().map { it.substringAfter("] ").trim() }.filter { it.isNotEmpty() }
                .joinToString("\n").take(chars)
            // --es model <file in files/models> benchmarks another GGUF than the language's own.
            val path = intent.getStringExtra("model")?.let { File(File(app.filesDir, "models"), it).path } ?: lang.llm.file(app).path
            Native.resetCancel()
            Log.i(TAG, "bench: ${File(path).name}, ${transcript.length} chars, preload ${Native.llmPreload(path)} ms, ${variants.size} variants x $rounds")
            try {
                repeat(rounds) { round ->
                    variants.forEach { v ->
                        val out = run(path, lang, transcript, maxTokens, v, round)
                        // --ez save true keeps each answer, to compare models by what they write.
                        if (out != null && intent.getBooleanExtra("save", false)) {
                            val dir = File(app.filesDir, "bench").apply { mkdirs() }
                            File(dir, "${File(path).nameWithoutExtension}_${v.threadsBatch}_r$round.md").writeText(out)
                        }
                    }
                }
            } finally {
                Native.llmRelease()
                Log.i(TAG, "bench: done")
            }
        }
    }

    private fun run(path: String, lang: Language, transcript: String, maxTokens: Int, t: LlmTuning, round: Int): String? {
        val t0 = SystemClock.elapsedRealtime()
        var first = 0L
        var n = 0
        var promptTokens = 0
        val out = try {
            Native.generate(
                path, lang.system.toByteArray(), lang.notePrompt(transcript).toByteArray(),
                lang.nCtx, maxTokens, CpuInfo.threads, t.batch, t.ubatch, t.threadsBatch, t.flashAttn,
                object : NativeListener {
                    override fun onStage(stage: Int, percent: Int) {
                        if (stage == NativeListener.PROMPT_TOKENS) promptTokens = percent
                    }
                    override fun onText(bytes: ByteArray) {
                        if (n++ == 0) first = SystemClock.elapsedRealtime()
                    }
                },
            ).toString(Charsets.UTF_8)
        } catch (e: Throwable) {
            Log.w(TAG, "bench [$t] round $round failed", e)
            return null
        }
        val end = SystemClock.elapsedRealtime()
        Log.i(
            TAG, "bench [$t] round $round: prompt $promptTokens tok, first token %d ms, %d tok in %d ms".format(
                first - t0, n - 1, end - first,
            ),
        )
        return NotePipeline.normalizeHeadings(out, lang)
    }
}
