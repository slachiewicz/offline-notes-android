package dev.offlinenotes

import android.content.Context
import android.util.Log
import android.net.Uri
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.CancellationException

/** One job: audio to transcribe, a transcript made live to save, or a note to write for a saved transcript. */
data class NoteRequest(
    val lang: Language,
    val audio: Uri? = null,
    val speech: SpeechModel? = null,
    val live: LiveTranscript? = null,
    val noteFor: NoteResult? = null,
    val recording: File? = null,      // an in-app recording to compress or delete once the transcript exists
    val deleteRecording: Boolean = false,
)

/** One stage of a job, as shown in the list on screen. */
data class Phase(
    val key: String,
    val title: String,
    val active: Boolean = false,
    val done: Boolean = false,
    val progress: Float? = null, // null: running, amount unknown
    val detail: String = "",
    val startedAt: Long = 0,     // SystemClock.elapsedRealtime
    val endedAt: Long = 0,
)

data class RunState(
    val busy: Boolean = false,
    val phases: List<Phase> = emptyList(),
    val liveText: String = "",
    val result: NoteResult? = null,
    val error: String? = null,
    /** Recording being compressed in the background after its transcript, or null. */
    val compressing: File? = null,
)

/**
 * Runs note jobs outside the activity, one at a time. The job lives in its own
 * scope (not a view model), and [ProcessingService] keeps the process in the
 * foreground with a wake lock while it runs, so a note for a long meeting
 * finishes with the screen off or the activity closed.
 */
object NoteRunner {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _state = MutableStateFlow(RunState())
    val state: StateFlow<RunState> = _state
    private var job: Job? = null
    // A note job and the compression after the previous note may overlap; the
    // service stays in the foreground until both are done.
    private val active = AtomicInteger(0)

    @Synchronized // with release, so that a stop never overtakes the next start
    private fun hold(ctx: Context) {
        if (active.getAndIncrement() == 0) ProcessingService.start(ctx)
    }

    @Synchronized
    private fun release(ctx: Context) {
        if (active.decrementAndGet() == 0) ProcessingService.stop(ctx)
    }

    /** Returns false if a job is already running. */
    @Synchronized
    fun start(ctx: Context, req: NoteRequest): Boolean {
        if (_state.value.busy) return false
        val app = ctx.applicationContext
        // The transcript stays on screen while its note is written, or if that fails.
        _state.value = RunState(busy = true, phases = phasesFor(req), result = req.noteFor, compressing = _state.value.compressing)
        Nerd.reset()
        Native.resetCancel()
        hold(app)
        job = scope.launch {
            try {
                val note = make(app, req)
                // The result is shown at once; the recording is compressed after it, in the
                // background, so the user does not wait for that.
                _state.update { it.copy(result = note) }
                storeRecording(app, req, note)
            } catch (e: CancellationException) {
                _state.update { it.copy(error = "Przerwano") }
            } catch (e: Throwable) {
                // Throwable, not Exception: a missing native library (UnsatisfiedLinkError) or
                // OutOfMemoryError should end this note with a message, not kill the app.
                Log.e(TAG, "note failed", e)
                val reason = (e as? ExceptionInInitializerError)?.cause?.message ?: e.message ?: e.toString()
                _state.update { it.copy(error = reason) }
            } finally {
                try {
                    Native.llmRelease() // 1 GB or so; kept only while the job needs it
                } catch (_: Throwable) {
                    // Native failed to load at all; there is nothing to free.
                }
                _state.update { it.copy(busy = false) }
                release(app)
            }
        }
        return true
    }

    fun cancel() {
        Native.cancel() // stops tinyasr or the LLM mid-run
        job?.cancel()   // stops decoding and the stages between native calls
    }

    /** Puts a saved transcript on screen, as if its job had just ended; not while a job runs. */
    fun show(r: NoteResult) = _state.update { if (it.busy) it else RunState(result = r, compressing = it.compressing) }

    fun clear() = _state.update { if (it.busy) it else RunState(compressing = it.compressing) }

    /** The stages this request goes through; a live transcript is only saved. */
    private fun phasesFor(req: NoteRequest): List<Phase> = when {
        req.noteFor != null -> listOf(Phase("note", "Notatka (${req.lang.llm.label})"))
        req.live != null -> emptyList()
        else -> listOf(Phase("decode", "Dekodowanie nagrania"), Phase("transcribe", "Transkrypcja"))
    }

    /** Marks [key] as the running stage, and every stage before it as done. */
    private fun advance(key: String, progress: Float?, detail: String) = _state.update { s ->
        val now = SystemClock.elapsedRealtime()
        val idx = s.phases.indexOfFirst { it.key == key }
        if (idx < 0) return@update s
        s.copy(
            phases = s.phases.mapIndexed { i, p ->
                when {
                    i < idx && !p.done -> p.copy(active = false, done = true, progress = 1f, endedAt = now, startedAt = p.startedAt.takeIf { it > 0 } ?: now)
                    i == idx -> p.copy(active = true, progress = progress, detail = detail, startedAt = p.startedAt.takeIf { it > 0 } ?: now)
                    else -> p
                }
            },
        )
    }

    private suspend fun make(ctx: Context, req: NoteRequest): NoteResult = withContext(Dispatchers.Default) {
        val lang = req.lang
        // Steps come from the pipeline's thread; ensureActive turns a cancel into an
        // exception there, between native calls.
        // The step names go to the log, so a crash report shows where the pipeline died.
        var lastStep: String? = null
        val onStep: (Step) -> Unit = { step ->
            ensureActive()
            val name = when (step) {
                is Step.Decoding -> "decoding"
                is Step.LoadingSpeech -> "loading speech model"
                is Step.Transcribing -> "transcribing"
                is Step.LoadingLlm -> "loading llm ${step.part}/${step.parts}"
                is Step.ReadingPrompt -> "reading prompt ${step.part}/${step.parts}"
                is Step.Writing -> "writing ${step.part}/${step.parts}"
            }
            if (name != lastStep) {
                lastStep = name
                Log.i(TAG, "step: $name")
            }
            val llm = lang.llm.label
            fun part(p: Int, n: Int) = if (n > 1) " · część $p z $n" else ""
            when (step) {
                is Step.Decoding -> advance("decode", step.fraction, "")
                is Step.LoadingSpeech -> advance("transcribe", null, "Wczytuję model ${req.speech?.label ?: ""}")
                is Step.Transcribing -> {
                    advance("transcribe", step.percent / 100f, "${step.percent}%")
                    _state.update { it.copy(liveText = step.transcript.takeLast(4000)) }
                }
                is Step.LoadingLlm -> advance("note", step.percent / 100f, "Wczytuję model $llm${part(step.part, step.parts)}")
                is Step.ReadingPrompt -> advance("note", step.percent / 100f, "Czytam transkrypcję ${step.percent}%${part(step.part, step.parts)}")
                is Step.Writing -> {
                    advance("note", null, "Piszę: ${step.tokens} tokenów${part(step.part, step.parts)}")
                    _state.update { it.copy(liveText = step.note) }
                }
            }
        }
        Log.i(
            TAG, "job start: lang=$lang speech=${req.speech?.id} live=${req.live != null} note=${req.noteFor != null} " +
                "audio=${req.audio} llm=${lang.llm.fileName} cpu=${BuildConfig.CPU_TARGET} threads=${CpuInfo.threads}",
        )
        val pipeline = NotePipeline(ctx)
        when {
            req.noteFor != null -> pipeline.addNote(req.noteFor, onStep)
            req.live != null -> pipeline.saveTranscript(req.live.timestamped, lang)
            else -> pipeline.transcribe(req.audio ?: error("Brak nagrania"), lang, req.speech ?: error("Brak modelu mowy"), onStep)
        }
    }

    /**
     * After the transcript is saved: delete the WAV, or compress it to Opus in its own
     * job, which a cancel does not stop. A failed run never gets here,
     * so its WAV stays for a retry from the recordings list.
     */
    private fun storeRecording(ctx: Context, req: NoteRequest, note: NoteResult) {
        val wav = req.recording ?: return
        if (req.deleteRecording) {
            wav.delete()
            return
        }
        if (!wav.exists() || wav.extension != "wav") return
        hold(ctx)
        _state.update { it.copy(compressing = wav) }
        scope.launch { // the object's scope, not the job's: a cancel does not stop this
            val warning = try {
                AudioCompressor.compress(wav)
                wav.delete()
                null
            } catch (e: Exception) {
                Log.w(TAG, "compression failed", e)
                "Nie udało się skompresować nagrania (${e.message}); zostaje plik WAV ${wav.name}"
            }
            _state.update { s ->
                s.copy(
                    compressing = null,
                    result = s.result?.let { r -> if (warning != null && r.file == note.file) r.copy(warnings = r.warnings + warning) else r },
                )
            }
            release(ctx)
        }
    }
}
