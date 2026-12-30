package dev.offlinenotes

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** Audio waiting for the user to say which language the meeting was in. */
sealed interface Source {
    data object NewRecording : Source
    data class Imported(val uri: Uri) : Source
    /** A recording kept in the app, e.g. one whose transcription failed; done again from the list. */
    data class Existing(val file: File) : Source
}

data class UiState(
    val askLanguageFor: Source? = null,
    val liveTranscription: Boolean = true,  // show text during the meeting
    val accurateFinalPass: Boolean = false, // after a live recording, transcribe the file again
    val liveModelIds: Map<Language, String> = Language.entries.associateWith { SpeechModel.Tinyasr.id },
    val fileModelId: String = SpeechModel.Tinyasr.id, // files, and the pass above
    val deleteRecording: Boolean = false,   // drop the audio once the transcript exists, instead of compressing it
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

    init {
        // Choices made before tinyasr became the model for both languages are dropped once.
        if (!prefs.getBoolean("tinyasrDefault", false)) {
            prefs.edit().remove("liveModel").remove("liveModel.PL").remove("liveModel.EN").remove("fileModel")
                .putBoolean("tinyasrDefault", true).apply()
        }
        viewModelScope.launch(Dispatchers.IO) { Models.deleteRetired(app) }
    }

    private val _ui = MutableStateFlow(
        UiState().let { d ->
            d.copy(
                liveModelIds = Language.entries.associateWith { l ->
                    prefs.getString("liveModel.${l.name}", null) ?: d.liveModelIds.getValue(l)
                },
                fileModelId = prefs.getString("fileModel", null) ?: d.fileModelId,
            )
        },
    )
    val ui: StateFlow<UiState> = _ui

    private val busyMessage = "Poczekaj na koniec nagrania i transkrypcji, potem spróbuj ponownie"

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

    fun setFileModel(m: SpeechModel) {
        prefs.edit().putString("fileModel", m.id).apply()
        _ui.update { it.copy(fileModelId = m.id) }
    }

    /** Model for live text during a recording in [lang], or null when live mode is off. */
    fun liveModel(lang: Language): SpeechModel? =
        if (!_ui.value.liveTranscription) null
        else SpeechModel.byId(_ui.value.liveModelIds[lang])?.takeIf { it.forLive } ?: SpeechModel.Tinyasr

    /** Model for transcribing a whole file. */
    private fun fileModel(): SpeechModel = SpeechModel.byId(_ui.value.fileModelId)?.takeIf { it.forFiles } ?: SpeechModel.Tinyasr

    fun clearResult() {
        NoteRunner.clear()
        _ui.update { it.copy(error = null) }
    }

    /** Labels of the models this job needs that are not downloaded yet. */
    private fun missingModels(src: Source, lang: Language): List<String> {
        val live = if (src is Source.NewRecording) liveModel(lang) else null
        val file = if (live == null || _ui.value.accurateFinalPass) fileModel() else null
        return listOfNotNull(live, file).distinctBy { it.id }.filterNot { it.isReady(ctx) }.map { it.label }
    }

    /** Called from the language dialog: the user's choice decides the model and its language. */
    fun languageChosen(lang: Language, startRecording: () -> Unit) {
        val src = _ui.value.askLanguageFor ?: return
        _ui.update { it.copy(askLanguageFor = null) }
        val missing = missingModels(src, lang)
        if (missing.isNotEmpty()) {
            _ui.update { it.copy(error = "Brakuje modeli: ${missing.joinToString()}. Pobierz je w ustawieniach.") }
            return
        }
        when (src) {
            Source.NewRecording -> startRecording()
            is Source.Imported -> start(NoteRequest(lang, audio = src.uri, speech = fileModel()))
            is Source.Existing -> start(
                NoteRequest(
                    lang, audio = Uri.fromFile(src.file), speech = fileModel(),
                    recording = src.file, deleteRecording = _ui.value.deleteRecording,
                ),
            )
        }
    }

    /**
     * A recording ended; its language comes from the service, which outlives this
     * view model. The live transcript is the result, unless the user asked for a
     * second pass or the live model failed on the way.
     */
    fun recordingFinished(wav: File, lang: Language, live: LiveTranscript?) {
        val del = _ui.value.deleteRecording
        if (live != null && live.complete && !_ui.value.accurateFinalPass) {
            start(NoteRequest(lang, live = live, recording = wav, deleteRecording = del))
        } else {
            // The chosen model may be missing here: it is checked before a recording only
            // when the recording is known to need it. Use one that is downloaded.
            val speech = fileModel().takeIf { it.isReady(ctx) }
                ?: SpeechModel.all.firstOrNull { it.forFiles && it.isReady(ctx) } ?: fileModel()
            start(NoteRequest(lang, audio = Uri.fromFile(wav), speech = speech, recording = wav, deleteRecording = del))
        }
    }

    /** Opens a transcript from the list of saved ones. */
    fun open(t: SavedText) {
        _ui.update { it.copy(error = null) }
        viewModelScope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { NotePipeline.parse(t.file.readText(), t.file) }.getOrNull() }
            if (r == null) _ui.update { it.copy(error = "Nie udało się otworzyć ${t.file.name}") } else NoteRunner.show(r)
        }
    }

    /** Writes a note for a finished transcript, when the user asks for one. */
    fun makeNote(t: NoteResult) {
        val rec = RecordingService.state.value
        if (rec.recording || rec.finishing) _ui.update { it.copy(error = busyMessage) }
        else if (!t.lang.llm.isReady(ctx)) _ui.update { it.copy(error = "Brakuje modelu: ${t.lang.llm.label}. Pobierz go w ustawieniach.") }
        else start(NoteRequest(t.lang, noteFor = t))
    }

    private fun start(req: NoteRequest) {
        _ui.update { it.copy(error = null) }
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
