package dev.offlinenotes

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.CancellationException

/** Audio waiting for the user to say which language the meeting was in. */
sealed interface Source {
    data object NewRecording : Source
    data class Recorded(val uri: Uri) : Source
    data class Imported(val uri: Uri) : Source
}

data class UiState(
    val askLanguageFor: Source? = null,
    val recordingLang: Language? = null,
    val fastWhisper: Boolean = false,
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

    fun requestLanguage(src: Source) = _ui.update { it.copy(askLanguageFor = src, error = null) }
    fun dismissLanguage() = _ui.update { it.copy(askLanguageFor = null) }
    fun setFastWhisper(v: Boolean) = _ui.update { it.copy(fastWhisper = v) }
    fun clearResult() = _ui.update { it.copy(result = null, liveText = "", error = null) }

    fun requiredModels(lang: Language) = listOf(Models.whisper(_ui.value.fastWhisper), lang.llm)

    /** Called from the language dialog: the user's choice decides both models. */
    fun languageChosen(lang: Language, startRecording: () -> Unit) {
        val src = _ui.value.askLanguageFor ?: return
        _ui.update { it.copy(askLanguageFor = null) }
        val missing = requiredModels(lang).filterNot { it.isReady(ctx) }
        if (missing.isNotEmpty()) {
            _ui.update { it.copy(error = "Brakuje modeli: ${missing.joinToString { m -> m.label }}. Pobierz je poniżej.") }
            return
        }
        when (src) {
            Source.NewRecording -> {
                _ui.update { it.copy(recordingLang = lang) }
                startRecording()
            }
            is Source.Recorded -> process(src.uri, lang)
            is Source.Imported -> process(src.uri, lang)
        }
    }

    fun recordingFinished(uri: Uri) {
        val lang = _ui.value.recordingLang ?: return
        _ui.update { it.copy(recordingLang = null) }
        process(uri, lang)
    }

    private fun process(uri: Uri, lang: Language) {
        job = viewModelScope.launch {
            _ui.update { it.copy(busy = true, result = null, error = null, liveText = "", stepLabel = "Dekoduję audio", progress = 0f) }
            try {
                val result = withContext(Dispatchers.Default) {
                    val samples = AudioDecoder.decode(ctx, uri) { f ->
                        _ui.update { it.copy(progress = f) }
                    }
                    NotePipeline(ctx).run(samples, lang, _ui.value.fastWhisper) { step ->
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
