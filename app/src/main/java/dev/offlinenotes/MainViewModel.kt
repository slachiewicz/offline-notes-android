package dev.offlinenotes

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File

/** Audio waiting for the user to say which language the meeting was in. */
sealed interface Source {
    data object NewRecording : Source
    data class Imported(val uri: Uri) : Source
    /** A recording kept in the app, e.g. one whose note failed; made again from the list. */
    data class Existing(val file: File) : Source
}

data class UiState(
    val askLanguageFor: Source? = null,
    val fastWhisper: Boolean = false,       // small instead of turbo for files and non-live recordings
    val liveTranscription: Boolean = true,  // show text during the meeting (Whisper small)
    val accurateFinalPass: Boolean = false, // after a live recording, transcribe again with turbo
    val deleteRecording: Boolean = false,   // drop the audio once the note exists, instead of compressing it
    val downloads: Map<String, Float> = emptyMap(), // file name -> fraction
    val error: String? = null,
    val modelsVersion: Int = 0,     // bumped after a download so the UI re-reads file state
    val recordingsVersion: Int = 0, // bumped when a recording is deleted
)

/**
 * Options, the language question and model downloads. Notes are made by
 * [NoteRunner] and recordings by [RecordingService], which both outlive this
 * view model.
 */
class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val ctx get() = getApplication<Application>()
    private val _ui = MutableStateFlow(UiState())
    val ui: StateFlow<UiState> = _ui

    private val busyMessage = "Poczekaj na koniec nagrania i notatki, potem spróbuj ponownie"

    /** One job at a time: a second one would fight the first for the UI and the cancel flag. */
    fun requestLanguage(src: Source) = _ui.update {
        val rec = RecordingService.state.value
        if (NoteRunner.state.value.busy || rec.recording || rec.finishing) it.copy(error = busyMessage)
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

    fun clearResult() {
        NoteRunner.clear()
        _ui.update { it.copy(error = null) }
    }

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
        val whisper = Models.whisper(_ui.value.fastWhisper)
        when (src) {
            Source.NewRecording -> startRecording()
            is Source.Imported -> startNote(NoteRequest(lang, audio = src.uri, whisper = whisper))
            is Source.Existing -> startNote(
                NoteRequest(
                    lang, audio = Uri.fromFile(src.file), whisper = whisper,
                    recording = src.file, deleteRecording = _ui.value.deleteRecording,
                ),
            )
        }
    }

    /** A recording ended; its language comes from the service, which outlives this view model. */
    fun recordingFinished(wav: File, lang: Language, live: LiveTranscript?) {
        val model = fileModel(Source.NewRecording)
        val del = _ui.value.deleteRecording
        if (live != null && model == null) {
            startNote(NoteRequest(lang, live = live, recording = wav, deleteRecording = del))
        } else {
            // No model chosen and no live text: the options were reset with a new view
            // model while a recording without live mode ran. Use a model that is here.
            val whisper = model ?: listOf(Models.whisperTurbo, Models.whisperSmall).firstOrNull { it.isReady(ctx) }
                ?: Models.whisperTurbo
            startNote(NoteRequest(lang, audio = Uri.fromFile(wav), whisper = whisper, recording = wav, deleteRecording = del))
        }
    }

    private fun startNote(req: NoteRequest) {
        if (!NoteRunner.start(ctx, req)) _ui.update { it.copy(error = busyMessage) }
    }

    fun cancel() = NoteRunner.cancel()

    fun deleteRecording(f: File) {
        f.delete()
        _ui.update { it.copy(recordingsVersion = it.recordingsVersion + 1) }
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
