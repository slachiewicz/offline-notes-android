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
    val liveTranscription: Boolean = true,  // show text during the meeting
    val accurateFinalPass: Boolean = false, // after a live recording, transcribe the file again
    /** Live model per language (see SpeechModel.all): Nemotron streams well in English only. */
    val liveModelIds: Map<Language, String> = Language.entries.associateWith { SpeechModel.Whisper(Models.whisperSmall).id },
    val fileModelId: String = SpeechModel.Whisper(Models.whisperTurbo).id, // files, and the pass above
    val deleteRecording: Boolean = false,   // drop the audio once the note exists, instead of compressing it
    val downloads: Map<String, Float> = emptyMap(), // model id -> fraction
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
    private val prefs = app.getSharedPreferences("ui", android.content.Context.MODE_PRIVATE)
    private val _ui = MutableStateFlow(
        UiState().let { d ->
            d.copy(
                liveModelIds = Language.entries.associateWith { l ->
                    prefs.getString("liveModel.${l.name}", null) ?: legacyLiveModel(l) ?: d.liveModelIds.getValue(l)
                },
                fileModelId = prefs.getString("fileModel", null) ?: d.fileModelId,
            )
        },
    )
    val ui: StateFlow<UiState> = _ui

    private val busyMessage = "Poczekaj na koniec nagrania i notatki, potem spróbuj ponownie"

    /** One job at a time: a second one would fight the first for the UI and the cancel flag. */
    fun requestLanguage(src: Source) = _ui.update {
        val rec = RecordingService.state.value
        if (NoteRunner.state.value.busy || rec.recording || rec.finishing) it.copy(error = busyMessage)
        else it.copy(askLanguageFor = src, error = null)
    }
    fun dismissLanguage() = _ui.update { it.copy(askLanguageFor = null) }
    fun setLive(v: Boolean) = _ui.update { it.copy(liveTranscription = v) }
    fun setAccurateFinalPass(v: Boolean) = _ui.update { it.copy(accurateFinalPass = v) }
    fun setDeleteRecording(v: Boolean) = _ui.update { it.copy(deleteRecording = v) }
    /** The choices are kept across app starts, unlike the switches above. */
    fun setLiveModel(lang: Language, m: SpeechModel) {
        prefs.edit().putString("liveModel.${lang.name}", m.id).apply()
        _ui.update { it.copy(liveModelIds = it.liveModelIds + (lang to m.id)) }
    }

    /**
     * The one live choice of earlier builds: kept for both languages, except that
     * Nemotron becomes Parakeet for Polish (16.6% against 7.3% WER on FLEURS).
     */
    private fun legacyLiveModel(lang: Language): String? {
        val old = prefs.getString("liveModel", null) ?: return null
        return if (lang == Language.PL && old == SpeechModel.Nemotron.id) SpeechModel.Parakeet.id else old
    }
    fun setFileModel(m: SpeechModel) {
        prefs.edit().putString("fileModel", m.id).apply()
        _ui.update { it.copy(fileModelId = m.id) }
    }

    /** Model for live text during a recording in [lang], or null when live mode is off. */
    fun liveModel(lang: Language): SpeechModel? =
        if (!_ui.value.liveTranscription) null
        else SpeechModel.byId(_ui.value.liveModelIds[lang]) ?: SpeechModel.Whisper(Models.whisperSmall)

    /** Model for transcribing a whole file, or null when the live transcript is used as is. */
    private fun fileModel(src: Source): SpeechModel? {
        val u = _ui.value
        if (src is Source.NewRecording && u.liveTranscription && !u.accurateFinalPass) return null
        return SpeechModel.byId(u.fileModelId)?.takeIf { it.forFiles } ?: SpeechModel.Whisper(Models.whisperTurbo)
    }

    fun clearResult() {
        NoteRunner.clear()
        _ui.update { it.copy(error = null) }
    }

    /** Labels of the models this job needs that are not downloaded yet. */
    private fun missingModels(src: Source, lang: Language): List<String> =
        listOfNotNull(if (src is Source.NewRecording) liveModel(lang) else null, fileModel(src))
            .distinctBy { it.id }.filterNot { it.isReady(ctx) }.map { it.label } +
            listOf(lang.llm).filterNot { it.isReady(ctx) }.map { it.label }

    /** Called from the language dialog: the user's choice decides both models. */
    fun languageChosen(lang: Language, startRecording: () -> Unit) {
        val src = _ui.value.askLanguageFor ?: return
        _ui.update { it.copy(askLanguageFor = null) }
        val missing = missingModels(src, lang)
        if (missing.isNotEmpty()) {
            _ui.update { it.copy(error = "Brakuje modeli: ${missing.joinToString()}. Pobierz je w ustawieniach.") }
            return
        }
        val speech = fileModel(src)
        when (src) {
            Source.NewRecording -> startRecording()
            is Source.Imported -> startNote(NoteRequest(lang, audio = src.uri, speech = speech))
            is Source.Existing -> startNote(
                NoteRequest(
                    lang, audio = Uri.fromFile(src.file), speech = speech,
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
            val speech = model ?: SpeechModel.all.filter { it.forFiles }.reversed().firstOrNull { it.isReady(ctx) }
                ?: SpeechModel.Whisper(Models.whisperTurbo)
            startNote(NoteRequest(lang, audio = Uri.fromFile(wav), speech = speech, recording = wav, deleteRecording = del))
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

    /** Downloads the files of one model in turn under [key], reporting progress over all of them. */
    fun download(key: String, label: String, files: List<ModelFile>) {
        if (key in _ui.value.downloads) return
        viewModelScope.launch {
            _ui.update { it.copy(downloads = it.downloads + (key to 0f), error = null) }
            try {
                val total = files.sumOf { it.sizeBytes }.toFloat()
                var before = 0L
                for (m in files) {
                    Models.download(ctx, m) { f ->
                        _ui.update { it.copy(downloads = it.downloads + (key to (before + f * m.sizeBytes) / total)) }
                    }
                    before += m.sizeBytes
                }
            } catch (e: Exception) {
                _ui.update { it.copy(error = "Pobieranie $label: ${e.message}") }
            } finally {
                _ui.update { it.copy(downloads = it.downloads - key, modelsVersion = it.modelsVersion + 1) }
            }
        }
    }
}
