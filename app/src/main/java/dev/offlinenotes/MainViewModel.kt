package dev.offlinenotes

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.CancellationException

/** Audio waiting for the user to say which language the meeting was in. */
sealed interface Source {
    data object NewRecording : Source
    data class Imported(val uri: Uri) : Source
}

data class UiState(
    val askLanguageFor: Source? = null,
    val recordingLang: Language? = null,
    val fastWhisper: Boolean = false,       // small instead of turbo for files and non-live recordings
    val liveTranscription: Boolean = true,  // show text during the meeting (Whisper small)
    val accurateFinalPass: Boolean = false, // after a live recording, transcribe again with turbo
    val deleteRecording: Boolean = false,   // drop the audio once the note exists, instead of compressing it
    val downloads: Map<String, Float> = emptyMap(), // file name -> fraction
    val busy: Boolean = false,
    val stepLabel: String = "",
    val progress: Float? = null,
    val liveText: String = "",
    val result: NoteResult? = null,
    val error: String? = null,
    val modelsVersion: Int = 0, // bumped after a download so the UI re-reads file state
)

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val ctx get() = getApplication<Application>()
    private val _ui = MutableStateFlow(UiState())
    val ui: StateFlow<UiState> = _ui
    private var job: Job? = null

    fun requestLanguage(src: Source) = _ui.update {
        // One run at a time: a file shared into the app mid-recording or mid-note would
        // start a second pipeline that fights the first for the UI state and the cancel flag.
        if (it.busy || it.recordingLang != null) it.copy(error = "Poczekaj na koniec nagrania i notatki, potem spróbuj ponownie")
        else it.copy(askLanguageFor = src, error = null)
    }
    fun dismissLanguage() = _ui.update { it.copy(askLanguageFor = null) }
    fun setFastWhisper(v: Boolean) = _ui.update { it.copy(fastWhisper = v) }
    fun setLive(v: Boolean) = _ui.update { it.copy(liveTranscription = v) }
    fun setAccurateFinalPass(v: Boolean) = _ui.update { it.copy(accurateFinalPass = v) }
    fun setDeleteRecording(v: Boolean) = _ui.update { it.copy(deleteRecording = v) }

    /** Whisper model for live text during a recording, or null when live mode is off. */
    fun liveModel(): ModelFile? = if (_ui.value.liveTranscription) Models.whisperSmall else null

    /** Whisper model for transcribing a whole file, or null when the live transcript is used as is. */
    private fun fileModel(src: Source): ModelFile? {
        val u = _ui.value
        return when {
            src is Source.NewRecording && u.liveTranscription && !u.accurateFinalPass -> null
            src is Source.NewRecording && u.liveTranscription -> Models.whisperTurbo
            else -> Models.whisper(u.fastWhisper)
        }
    }
    fun clearResult() = _ui.update { it.copy(result = null, liveText = "", error = null) }

    private fun requiredModels(src: Source, lang: Language) = listOfNotNull(
        if (src is Source.NewRecording) liveModel() else null,
        fileModel(src),
        lang.llm,
    ).distinct()

    /** Called from the language dialog: the user's choice decides both models. */
    fun languageChosen(lang: Language, startRecording: () -> Unit) {
        val src = _ui.value.askLanguageFor ?: return
        _ui.update { it.copy(askLanguageFor = null) }
        val missing = requiredModels(src, lang).filterNot { it.isReady(ctx) }
        if (missing.isNotEmpty()) {
            _ui.update { it.copy(error = "Brakuje modeli: ${missing.joinToString { m -> m.label }}. Pobierz je poniżej.") }
            return
        }
        when (src) {
            Source.NewRecording -> {
                _ui.update { it.copy(recordingLang = lang) }
                startRecording()
            }
            is Source.Imported -> process(src.uri, lang, Models.whisper(_ui.value.fastWhisper))
        }
    }

    fun recordingFinished(wav: File, lang: Language, live: LiveTranscript?) {
        _ui.update { it.copy(recordingLang = null) }
        val model = fileModel(Source.NewRecording)
        if (live != null && model == null) {
            process(null, lang, null, live, recording = wav)
        } else {
            // No model chosen and no live text: the options were reset with a new view
            // model while a recording without live mode ran. Use a model that is here.
            val whisper = model ?: listOf(Models.whisperTurbo, Models.whisperSmall).firstOrNull { it.isReady(ctx) }
                ?: Models.whisperTurbo
            process(Uri.fromFile(wav), lang, whisper, recording = wav)
        }
    }

    /** Either transcribes [uri] with [whisper], or writes the note straight from [live]. */
    private fun process(
        uri: Uri?,
        lang: Language,
        whisper: ModelFile?,
        live: LiveTranscript? = null,
        recording: File? = null, // in-app WAV, compressed or deleted once the note exists
    ) {
        job = viewModelScope.launch {
            _ui.update { it.copy(busy = true, result = null, error = null, liveText = "", stepLabel = "Dekoduję audio", progress = 0f) }
            try {
                val result = withContext(Dispatchers.Default) {
                    val onStep: (Step) -> Unit = { step ->
                        _ui.update {
                            when (step) {
                                is Step.Decoding -> it.copy(progress = step.fraction)
                                is Step.Transcribing -> it.copy(
                                    stepLabel = "Transkrypcja (${lang.label})", progress = step.percent / 100f,
                                    liveText = step.transcript.takeLast(4000),
                                )
                                is Step.Writing -> it.copy(
                                    stepLabel = if (step.parts == 1) "Piszę notatkę (${lang.llm.label})"
                                    else "Piszę notatkę: część ${step.part} z ${step.parts}",
                                    progress = null, liveText = step.note,
                                )
                            }
                        }
                    }
                    val pipeline = NotePipeline(ctx)
                    val note = if (whisper == null && live != null) {
                        pipeline.fromTranscript(live.plain, live.timestamped, lang, onStep)
                    } else {
                        _ui.update { it.copy(stepLabel = "Dekoduję audio") }
                        // Cancel is only seen here and inside the native calls; without this
                        // check a cancel during decoding would be lost and Whisper would start.
                        val samples = AudioDecoder.decode(ctx, uri!!) { f ->
                            ensureActive()
                            _ui.update { it.copy(progress = f) }
                        }
                        pipeline.run(samples, lang, whisper!!, onStep)
                    }
                    note.copy(warnings = note.warnings + storeRecording(recording))
                }
                _ui.update { it.copy(result = result) }
            } catch (e: CancellationException) {
                _ui.update { it.copy(error = "Przerwano") }
            } catch (e: Exception) {
                _ui.update { it.copy(error = e.message ?: e.toString()) }
            } finally {
                _ui.update { it.copy(busy = false, progress = null, stepLabel = "") }
            }
        }
    }

    /**
     * Only after the note is saved: a failed run keeps the WAV so it can be retried.
     * Returns a warning when compression fails and the WAV is kept as is.
     */
    private fun storeRecording(wav: File?): List<String> {
        if (wav == null || !wav.exists()) return emptyList()
        if (_ui.value.deleteRecording) {
            wav.delete()
            return emptyList()
        }
        _ui.update { it.copy(stepLabel = "Kompresuję nagranie", progress = null) }
        return try {
            AudioCompressor.compress(wav)
            wav.delete()
            emptyList()
        } catch (e: Exception) {
            listOf("Nie udało się skompresować nagrania (${e.message}); zostaje plik WAV ${wav.name}")
        }
    }

    fun cancel() {
        Native.cancel() // stops Whisper or the LLM mid-run
        job?.cancel()   // stops the pipeline before its next stage
    }

    fun download(m: ModelFile) {
        if (m.fileName in _ui.value.downloads) return
        viewModelScope.launch {
            _ui.update { it.copy(downloads = it.downloads + (m.fileName to 0f), error = null) }
            try {
                Models.download(ctx, m) { f -> _ui.update { it.copy(downloads = it.downloads + (m.fileName to f)) } }
            } catch (e: Exception) {
                _ui.update { it.copy(error = "Pobieranie ${m.label}: ${e.message}") }
            } finally {
                _ui.update { it.copy(downloads = it.downloads - m.fileName, modelsVersion = it.modelsVersion + 1) }
            }
        }
    }
}
