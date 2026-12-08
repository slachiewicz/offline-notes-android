package dev.offlinenotes

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.content.IntentCompat
import java.io.File

class MainActivity : ComponentActivity() {
    private val vm: MainViewModel by viewModels()

    private val pickAudio = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.requestLanguage(Source.Imported(uri))
    }
    private val askMic = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        if (granted[Manifest.permission.RECORD_AUDIO] == true) vm.requestLanguage(Source.NewRecording)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) handleShare(intent) // not again after a rotation
        setContent { MaterialTheme { Screen() } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShare(intent)
    }

    /** "Share → Notatki offline" from the Plaud app, a file manager or a voice recorder. */
    private fun handleShare(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND) return
        val uri = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java) ?: return
        vm.requestLanguage(Source.Imported(uri))
    }

    private fun startRecording() {
        val perms = buildList {
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            vm.requestLanguage(Source.NewRecording)
        } else {
            askMic.launch(perms.toTypedArray())
        }
    }

    private fun share(r: NoteResult) {
        val uri = FileProvider.getUriForFile(this, "$packageName.files", r.file)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/markdown"
            putExtra(Intent.EXTRA_TEXT, r.note)
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(send, "Udostępnij notatkę"))
    }

    @Composable
    private fun Screen() {
        val ui by vm.ui.collectAsState()
        val rec by RecordingService.state.collectAsState()
        val live by LiveTranscriber.state.collectAsState()
        val run by NoteRunner.state.collectAsState()

        // Recording stopped: hand the file to the pipeline with the language chosen at start.
        // The language comes from the service: the view model may be a new one if the
        // activity was closed (swiped from recents) while the service kept recording.
        LaunchedEffect(rec.recording, rec.finishing) {
            val f = rec.file
            val lang = rec.lang
            if (!rec.recording && !rec.finishing && f != null && lang != null) {
                val live = rec.live
                RecordingService.consume()
                vm.recordingFinished(f, lang, live)
            }
        }

        Scaffold { pad ->
            Column(
                Modifier.padding(pad).padding(16.dp).fillMaxSize().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("Notatki offline", style = MaterialTheme.typography.headlineSmall)
                Text(
                    "Nagranie, transkrypcja i notatka zostają na telefonie. Internet jest potrzebny tylko do pobrania modeli.",
                    style = MaterialTheme.typography.bodySmall,
                )

                // Main actions
                if (rec.recording) {
                    val m = rec.seconds / 60; val s = rec.seconds % 60
                    Text("● Nagrywam  %02d:%02d  (%s)".format(m, s, rec.lang?.label ?: ""))
                    LinearProgressIndicator(progress = { rec.level.coerceIn(0f, 1f) }, Modifier.fillMaxWidth())
                    Button(onClick = { RecordingService.stop(this@MainActivity) }, Modifier.fillMaxWidth()) { Text("Zatrzymaj i zrób notatkę") }
                    if (live.active) LiveText(live)
                } else if (rec.finishing) {
                    Text("Kończę transkrypcję na żywo (w kolejce: ${live.queued})", style = MaterialTheme.typography.titleMedium)
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    LiveText(live)
                } else if (!run.busy) {
                    Button(onClick = { startRecording() }, Modifier.fillMaxWidth().height(56.dp)) { Text("Nagraj spotkanie") }
                    OutlinedButton(onClick = { pickAudio.launch(arrayOf("audio/*", "application/ogg", "application/octet-stream")) }, Modifier.fillMaxWidth()) {
                        Text("Importuj nagranie (np. z Plauda)")
                    }
                    Option(ui.liveTranscription, vm::setLive, "Transkrypcja na żywo podczas nagrywania")
                    Option(
                        ui.accurateFinalPass, vm::setAccurateFinalPass,
                        "Po spotkaniu popraw transkrypcję dokładnym modelem (dłużej)", enabled = ui.liveTranscription,
                    )
                    Option(ui.fastWhisper, vm::setFastWhisper, "Szybki model dla importowanych plików (więcej błędów)")
                    Option(ui.deleteRecording, vm::setDeleteRecording, "Usuń nagranie po zrobieniu notatki (zostaje notatka i transkrypcja)")
                }

                ui.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                run.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }

                if (run.busy) {
                    Text(run.stepLabel, style = MaterialTheme.typography.titleMedium)
                    val p = run.progress
                    if (p != null) LinearProgressIndicator(progress = { p }, Modifier.fillMaxWidth())
                    else LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text("Możesz wygasić ekran: notatka powstaje dalej w tle.", style = MaterialTheme.typography.bodySmall)
                    OutlinedButton(onClick = vm::cancel) { Text("Przerwij") }
                    Card { Text(run.liveText, Modifier.padding(12.dp), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall) }
                }

                run.result?.let { r ->
                    r.warnings.forEach { Text("⚠ $it", color = MaterialTheme.colorScheme.error) }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { share(r) }) { Text("Udostępnij") }
                        OutlinedButton(onClick = {
                            getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("notatka", r.note))
                        }) { Text("Kopiuj") }
                        TextButton(onClick = vm::clearResult) { Text("Zamknij") }
                    }
                    Card { SelectionContainer { Text(r.note, Modifier.padding(12.dp)) } }
                    Text("Zapisano: ${r.file.name}", style = MaterialTheme.typography.bodySmall)
                }

                Spacer(Modifier.height(8.dp))
                RecordingsSection(ui, rec, run.busy, run.result)
                Spacer(Modifier.height(8.dp))
                ModelsSection(ui)
            }
        }

        if (ui.askLanguageFor != null) {
            AlertDialog(
                onDismissRequest = vm::dismissLanguage,
                title = { Text("W jakim języku jest spotkanie?") },
                text = {
                    Text(
                        "Polski: transkrypcja po polsku i notatka modelem Bielik.\n" +
                            "English: English transcript and note by Gemma.",
                    )
                },
                confirmButton = {
                    Row {
                        Language.entries.forEach { lang ->
                            TextButton(onClick = {
                                vm.languageChosen(lang) {
                                    RecordingService.start(this@MainActivity, lang, vm.liveModel()?.file(this@MainActivity))
                                }
                            }) { Text(lang.label) }
                        }
                    }
                },
                dismissButton = { TextButton(onClick = vm::dismissLanguage) { Text("Anuluj") } },
            )
        }
    }

    @Composable
    private fun Option(checked: Boolean, onChange: (Boolean) -> Unit, label: String, enabled: Boolean = true) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked = checked && enabled, onCheckedChange = onChange, enabled = enabled)
            Text(label)
        }
    }

    @Composable
    private fun LiveText(live: LiveState) {
        live.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (live.queued > 1) {
            Text("Telefon nie nadąża: ${live.queued} fragmenty czekają, tekst dojdzie po spotkaniu", style = MaterialTheme.typography.bodySmall)
        }
        Card {
            Text(
                live.text.takeLast(3000).ifEmpty { "Tekst pojawi się po pierwszej pauzie w mowie…" },
                Modifier.padding(12.dp), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall,
            )
        }
    }

    /**
     * Recordings kept in the app: compressed ones after a note, and WAVs whose
     * note failed or was cancelled. Each can be made into a note again.
     */
    @Composable
    private fun RecordingsSection(ui: UiState, rec: RecState, busy: Boolean, lastResult: NoteResult?) {
        var toDelete by remember { mutableStateOf<File?>(null) }
        // The list lives on disk, so it is re-read when something that changes it happens.
        val files = remember(ui.recordingsVersion, lastResult, busy, rec.recording, rec.file) {
            (File(filesDir, "recordings").listFiles() ?: emptyArray())
                .filter { it.extension in setOf("wav", "ogg", "m4a") && !((rec.recording || rec.finishing) && it == rec.file) }
                .sortedByDescending { it.name }
        }
        if (files.isEmpty()) return
        Text("Nagrania", style = MaterialTheme.typography.titleMedium)
        files.forEach { f ->
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.weight(1f)) {
                    Text(f.nameWithoutExtension.replace('_', ' '))
                    Text(
                        "%s, %.1f MB%s".format(f.extension.uppercase(), f.length() / 1e6, if (f.extension == "wav") " — bez notatki" else ""),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                TextButton(enabled = !busy && !rec.recording, onClick = { vm.requestLanguage(Source.Existing(f)) }) { Text("Notatka") }
                TextButton(enabled = !busy, onClick = { toDelete = f }) { Text("Usuń") }
            }
        }
        toDelete?.let { f ->
            AlertDialog(
                onDismissRequest = { toDelete = null },
                title = { Text("Usunąć nagranie?") },
                text = { Text("${f.name} zostanie trwale usunięte z telefonu. Notatki zostają.") },
                confirmButton = { TextButton(onClick = { vm.deleteRecording(f); toDelete = null }) { Text("Usuń") } },
                dismissButton = { TextButton(onClick = { toDelete = null }) { Text("Anuluj") } },
            )
        }
    }

    @Composable
    private fun ModelsSection(ui: UiState) {
        Text("Modele", style = MaterialTheme.typography.titleMedium)
        listOf(Models.whisperSmall, Models.whisperTurbo, Models.bielik, Models.gemma).forEach { m ->
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.weight(1f)) {
                    Text(m.label)
                    Text("%.2f GB".format(m.sizeBytes / 1e9), style = MaterialTheme.typography.bodySmall)
                    ui.downloads[m.fileName]?.let { f -> LinearProgressIndicator(progress = { f }, Modifier.fillMaxWidth()) }
                }
                when {
                    m.isReady(this@MainActivity) -> Text("✓ gotowy")
                    m.fileName in ui.downloads -> Text("%d%%".format((100 * (ui.downloads[m.fileName] ?: 0f)).toInt()))
                    else -> TextButton(onClick = { vm.download(m) }) { Text("Pobierz") }
                }
            }
        }
    }
}
