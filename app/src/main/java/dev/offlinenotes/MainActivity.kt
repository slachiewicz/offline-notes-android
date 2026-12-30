package dev.offlinenotes

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.RadioButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.content.IntentCompat
import dev.offlinenotes.ui.AppIcons
import dev.offlinenotes.ui.AppTheme
import dev.offlinenotes.ui.RecordRed
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale

class MainActivity : ComponentActivity() {
    private val vm: MainViewModel by viewModels()

    private val pickAudio = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.requestLanguage(Source.Imported(uri))
    }
    private val askMic = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        if (granted[Manifest.permission.RECORD_AUDIO] == true) vm.requestLanguage(Source.NewRecording)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) handleShare(intent) // not again after a rotation
        nerdOpen = getSharedPreferences("ui", MODE_PRIVATE).getBoolean("nerd", false)
        setContent { AppTheme { Screen() } }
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

    private fun importAudio() = pickAudio.launch(arrayOf("audio/*", "application/ogg", "application/octet-stream"))

    private fun share(r: NoteResult) {
        val uri = FileProvider.getUriForFile(this, "$packageName.files", r.file)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/markdown"
            // Past Android's limit for one call to another app the text goes only as the file.
            (r.note ?: r.transcript).takeIf { it.length <= MAX_SHARED_CHARS }?.let { putExtra(Intent.EXTRA_TEXT, it) }
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(send, if (r.note != null) "Udostępnij notatkę" else "Udostępnij transkrypcję"))
    }

    /** Shares the diagnostic report as text, e.g. to e-mail or a messenger. */
    private fun shareReport() {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "Notatki offline: raport diagnostyczny")
            putExtra(Intent.EXTRA_TEXT, CrashReport.build(this@MainActivity))
        }
        startActivity(Intent.createChooser(send, "Wyślij raport"))
    }

    private fun copy(r: NoteResult) {
        val text = r.note ?: r.transcript
        if (text.length > MAX_SHARED_CHARS) {
            Toast.makeText(this, "Tekst jest za długi do skopiowania, udostępnij plik", Toast.LENGTH_LONG).show()
            return
        }
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("notatka", text))
        // Android 13+ shows its own confirmation.
        if (Build.VERSION.SDK_INT < 33) Toast.makeText(this, "Skopiowano", Toast.LENGTH_SHORT).show()
    }

    @Composable
    private fun Screen() {
        val ui by vm.ui.collectAsState()
        val rec by RecordingService.state.collectAsState()
        val live by Live.state.collectAsState()
        val run by NoteRunner.state.collectAsState()
        var showSettings by remember { mutableStateOf(false) }
        var crashed by remember { mutableStateOf(CrashReport.pending(this)) }

        // Recording stopped: hand the file to the pipeline with the language chosen at start.
        // The language comes from the service: the view model may be a new one if the
        // activity was closed (swiped from recents) while the service kept recording.
        // A job still running would refuse it, so the recording waits for its end.
        LaunchedEffect(rec.recording, rec.finishing, run.busy) {
            val f = rec.file
            val lang = rec.lang
            if (!rec.recording && !rec.finishing && !run.busy && f != null && lang != null) {
                val live = rec.live
                RecordingService.consume()
                vm.recordingFinished(f, lang, live)
            }
        }

        // Re-read on download so the "get models" hint disappears once they are here.
        val modelsMissing = remember(ui.modelsVersion) {
            SpeechModel.all.none { it.isReady(this) }
        }

        val scroll = rememberScrollState()
        val scope = rememberCoroutineScope()
        var cardTop by remember { mutableStateOf(0) }
        var opening by remember { mutableStateOf<File?>(null) } // chosen from the list, not on screen yet
        LaunchedEffect(ui.error) {
            if (ui.error != null && opening != null) {
                opening = null
                scroll.animateScrollTo(0) // the error shows above the list
            }
        }
        Scaffold(containerColor = MaterialTheme.colorScheme.background) { pad ->
            Column(
                Modifier.padding(pad).fillMaxSize().verticalScroll(scroll)
                    .padding(horizontal = 20.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Header(onSettings = { showSettings = true })
                if (crashed) CrashBanner(
                    onShare = { shareReport() },
                    onDismiss = { CrashReport.dismiss(this@MainActivity); crashed = false },
                )

                val stage = when {
                    rec.recording -> Stage.Recording
                    rec.finishing -> Stage.Finishing
                    run.busy -> Stage.Working
                    else -> Stage.Idle
                }
                AnimatedContent(stage, transitionSpec = { fadeIn() togetherWith fadeOut() }, label = "stage") { s ->
                    when (s) {
                        Stage.Recording -> RecordingPanel(rec, live)
                        Stage.Finishing -> FinishingPanel(live)
                        Stage.Working -> WorkingPanel(run)
                        Stage.Idle -> IdlePanel(ui, modelsMissing, onSettings = { showSettings = true })
                    }
                }

                ui.error?.let { ErrorBanner(it) }
                run.error?.let { ErrorBanner(it) }
                run.result?.let {
                    key(it.file) { // another text starts at its top
                        Box(Modifier.onGloballyPositioned { at ->
                            cardTop = at.positionInParent().y.toInt()
                            if (opening == it.file) {
                                opening = null
                                scope.launch { scroll.animateScrollTo(cardTop) }
                            }
                        }) { ResultCard(it, run.busy) }
                    }
                }

                SavedSection(run) {
                    // The text opens above the list. One already open is not read again: that would
                    // clear an error banner above it and move the text away from the scroll target.
                    if (run.result?.file == it.file) {
                        scope.launch { scroll.animateScrollTo(cardTop) }
                    } else {
                        opening = it.file
                        vm.open(it)
                    }
                }
                RecordingsSection(ui, rec, run.busy, run.result, run.compressing)
                Spacer(Modifier.height(8.dp))
            }
        }

        if (ui.askLanguageFor != null) LanguageSheet(ui.askLanguageFor!!)
        if (showSettings) SettingsSheet(ui, onDismiss = { showSettings = false })
    }

    /**
     * The height for a text with its own scroll area: at most half the window, so in
     * landscape there is still room to reach what is below it.
     */
    @Composable
    private fun textHeight(max: Dp): Dp {
        val window = LocalWindowInfo.current.containerSize.height
        return max.coerceAtMost(with(LocalDensity.current) { window.toDp() } / 2)
    }

    private enum class Stage { Idle, Recording, Finishing, Working }

    @Composable
    private fun Header(onSettings: () -> Unit) {
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Notatki", style = MaterialTheme.typography.headlineLarge, modifier = Modifier.weight(1f))
                IconButton(onClick = onSettings) { Icon(AppIcons.Tune, contentDescription = "Ustawienia i modele") }
            }
            Pill(
                AppIcons.Lock, "Wszystko zostaje na telefonie",
                MaterialTheme.colorScheme.secondaryContainer, MaterialTheme.colorScheme.onSecondaryContainer,
            )
        }
    }

    @Composable
    private fun Pill(icon: ImageVector?, text: String, bg: Color, fg: Color) {
        Surface(color = bg, contentColor = fg, shape = CircleShape) {
            Row(Modifier.padding(horizontal = 10.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                if (icon != null) {
                    Icon(icon, null, Modifier.size(14.dp))
                    Spacer(Modifier.width(6.dp))
                }
                Text(text, style = MaterialTheme.typography.labelMedium)
            }
        }
    }

    /** A rounded panel in the surface colour; every stage of the main area sits in one. */
    @Composable
    private fun Panel(content: @Composable () -> Unit) {
        Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = MaterialTheme.shapes.large, modifier = Modifier.fillMaxWidth()) {
            Column(
                Modifier.padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) { content() }
        }
    }

    @Composable
    private fun IdlePanel(ui: UiState, modelsMissing: Boolean, onSettings: () -> Unit) {
        Panel {
            // Breathing halo around the record button: the app is ready to listen.
            val breathe by rememberInfiniteTransition(label = "halo").animateFloat(
                1f, 1.12f, infiniteRepeatable(tween(1600), RepeatMode.Reverse), label = "halo",
            )
            Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(top = 8.dp).size(132.dp)) {
                Box(Modifier.size(112.dp).scale(breathe).clip(CircleShape).background(RecordRed.copy(alpha = 0.18f)))
                Box(
                    Modifier.size(88.dp).clip(CircleShape).background(RecordRed).clickable(onClickLabel = "Nagraj spotkanie") { startRecording() },
                    contentAlignment = Alignment.Center,
                ) { Icon(AppIcons.Mic, contentDescription = "Nagraj spotkanie", tint = Color.White, modifier = Modifier.size(36.dp)) }
            }
            Text("Nagraj spotkanie", style = MaterialTheme.typography.titleLarge)
            Text(
                "Język wybierzesz przed startem",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            FilledTonalButton(onClick = { importAudio() }, modifier = Modifier.fillMaxWidth()) {
                Icon(AppIcons.Upload, null, Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Importuj nagranie (np. z Plauda)")
            }
            FilterChip(
                selected = ui.liveTranscription,
                onClick = { vm.setLive(!ui.liveTranscription) },
                label = { Text("Transkrypcja na żywo") },
                leadingIcon = if (ui.liveTranscription) {
                    { Icon(AppIcons.Check, null, Modifier.size(FilterChipDefaults.IconSize)) }
                } else null,
            )
            if (modelsMissing) {
                HorizontalDivider()
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "Na początek pobierz modele (jednorazowo, potrzebny internet).",
                        style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = onSettings) { Text("Modele") }
                }
            }
        }
    }

    @Composable
    private fun RecordingPanel(rec: RecState, live: LiveState) {
        // A rolling history of input levels drawn as bars, newest on the right.
        val levels = remember { mutableStateListOf<Float>().apply { repeat(BARS) { add(0f) } } }
        LaunchedEffect(Unit) {
            while (isActive) {
                levels.removeAt(0)
                levels.add(RecordingService.state.value.level.coerceIn(0f, 1f))
                delay(120)
            }
        }
        Panel {
            // Compact header: the transcript, not the clock, gets the room.
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Pill(null, "●  Nagrywam · ${rec.lang?.name ?: ""}", RecordRed.copy(alpha = 0.16f), RecordRed)
                Spacer(Modifier.weight(1f))
                Text(
                    "%02d:%02d".format(rec.seconds / 60, rec.seconds % 60),
                    style = MaterialTheme.typography.headlineMedium,
                    fontFamily = FontFamily.Monospace,
                )
            }
            LevelBars(levels, MaterialTheme.colorScheme.tertiary)
            if (live.active || live.text.isNotEmpty()) LiveText(live, tall = true)
            if (live.active) NerdStats()
            Button(
                onClick = { RecordingService.stop(this@MainActivity) },
                colors = ButtonDefaults.buttonColors(containerColor = RecordRed, contentColor = Color.White),
                modifier = Modifier.fillMaxWidth().height(56.dp),
            ) {
                Icon(AppIcons.Stop, null)
                Spacer(Modifier.width(8.dp))
                Text("Zakończ")
            }
        }
    }

    @Composable
    private fun LevelBars(levels: List<Float>, color: Color) {
        Canvas(Modifier.fillMaxWidth().height(36.dp)) {
            val step = size.width / levels.size
            val w = step * 0.55f
            levels.forEachIndexed { i, l ->
                // Square root lifts quiet speech so the bars move during a normal conversation.
                val h = (size.height * (0.08f + 0.92f * kotlin.math.sqrt(l))).coerceAtMost(size.height)
                drawRoundRect(
                    color = color.copy(alpha = 0.35f + 0.65f * (i + 1) / levels.size),
                    topLeft = Offset(i * step + (step - w) / 2, (size.height - h) / 2),
                    size = Size(w, h),
                    cornerRadius = CornerRadius(w / 2, w / 2),
                )
            }
        }
    }

    @Composable
    private fun FinishingPanel(live: LiveState) {
        Panel {
            CircularProgressIndicator()
            Text("Kończę transkrypcję na żywo", style = MaterialTheme.typography.titleMedium)
            if (live.queued > 0) {
                Text("W kolejce: ${live.queued}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            LiveText(live)
            NerdStats()
        }
    }

    @Composable
    private fun WorkingPanel(run: RunState) {
        // Elapsed times tick once a second even when no step changes.
        var now by remember { mutableStateOf(SystemClock.elapsedRealtime()) }
        LaunchedEffect(Unit) {
            while (isActive) {
                now = SystemClock.elapsedRealtime()
                delay(1000)
            }
        }
        Panel {
            Text(if (run.phases.any { it.key == "note" }) "Tworzę notatkę" else "Transkrybuję", style = MaterialTheme.typography.titleLarge, modifier = Modifier.fillMaxWidth())
            run.phases.forEach { PhaseRow(it, now) }
            Text(
                "Możesz wygasić ekran: praca trwa dalej w tle.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth(),
            )
            if (run.liveText.isNotBlank()) {
                val scroll = rememberScrollState()
                LaunchedEffect(run.liveText.length) { scroll.animateScrollTo(scroll.maxValue) }
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerLowest, shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.fillMaxWidth().height(textHeight(220.dp)),
                ) {
                    Text(
                        run.liveText.takeLast(3000), Modifier.verticalScroll(scroll).padding(12.dp),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
            NerdStats()
            OutlinedButton(onClick = vm::cancel) { Text("Przerwij") }
        }
    }

    @Composable
    private fun PhaseRow(p: Phase, now: Long) {
        val elapsed = when {
            p.done -> p.endedAt - p.startedAt
            p.active -> now - p.startedAt
            else -> -1
        }
        Column(Modifier.fillMaxWidth()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(28.dp), contentAlignment = Alignment.Center) {
                    when {
                        p.done -> Box(
                            Modifier.size(24.dp).clip(CircleShape).background(MaterialTheme.colorScheme.secondaryContainer),
                            contentAlignment = Alignment.Center,
                        ) { Icon(AppIcons.Check, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSecondaryContainer) }
                        p.active -> CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 3.dp)
                        else -> Box(Modifier.size(20.dp).clip(CircleShape).background(MaterialTheme.colorScheme.outlineVariant))
                    }
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        p.title, style = MaterialTheme.typography.titleSmall,
                        color = if (p.active || p.done) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    val eta = p.progress?.takeIf { p.active && it in 0.05f..0.99f && elapsed > 3000 }
                        ?.let { " · zostało ~${clock((elapsed * (1 - it) / it).toLong())}" } ?: ""
                    if (p.active && (p.detail.isNotEmpty() || eta.isNotEmpty())) {
                        Text(p.detail + eta, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                if (elapsed >= 0) {
                    Text(clock(elapsed), style = MaterialTheme.typography.labelLarge, fontFamily = FontFamily.Monospace)
                }
            }
            if (p.active) {
                val prog = p.progress
                val mod = Modifier.fillMaxWidth().padding(start = 40.dp, top = 6.dp)
                if (prog != null) {
                    val shown by animateFloatAsState(prog, label = "phase")
                    LinearProgressIndicator(progress = { shown }, modifier = mod)
                } else {
                    LinearProgressIndicator(modifier = mod)
                }
            }
        }
    }

    /** Folded by default; the choice is remembered across notes and app starts. */
    private var nerdOpen by mutableStateOf(false)

    @Composable
    private fun NerdStats() {
        val rows by Nerd.rows.collectAsState()
        var device by remember { mutableStateOf(emptyList<Pair<String, String>>()) }
        LaunchedEffect(nerdOpen) {
            while (isActive && nerdOpen) {
                device = withContext(Dispatchers.IO) { Nerd.device(this@MainActivity) }
                delay(1000)
            }
        }
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerLowest, shape = MaterialTheme.shapes.medium,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.animateContentSize().padding(horizontal = 12.dp, vertical = 8.dp)) {
                Row(
                    Modifier.fillMaxWidth().clickable {
                        nerdOpen = !nerdOpen
                        getSharedPreferences("ui", MODE_PRIVATE).edit().putBoolean("nerd", nerdOpen).apply()
                    }.padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Statystyki dla nerdów", style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f))
                    Text(if (nerdOpen) "▾" else "▸", style = MaterialTheme.typography.labelLarge)
                }
                if (nerdOpen) {
                    (rows.toList() + device).forEach { (k, v) ->
                        Row(Modifier.fillMaxWidth().padding(vertical = 1.dp)) {
                            Text(
                                k, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(0.42f),
                            )
                            Text(
                                v, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace,
                                modifier = Modifier.weight(0.58f),
                            )
                        }
                    }
                }
            }
        }
    }

    private fun clock(ms: Long): String {
        val s = (ms / 1000).coerceAtLeast(0)
        return "%d:%02d".format(s / 60, s % 60)
    }

    /**
     * The live transcript as the meeting goes on: final sentences, the newest one
     * strongest, then the tentative text of what is being said now. It scrolls
     * itself to the end as text arrives.
     */
    @Composable
    private fun LiveText(live: LiveState, tall: Boolean = false) {
        live.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        if (live.queued > 1) {
            Text(
                "Telefon nie nadąża: ${live.queued} fragmenty czekają, tekst dojdzie po spotkaniu",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        // Timestamps help when reviewing, not while listening.
        val lines = remember(live.text) {
            live.text.lines().map { it.substringAfter("] ").trim() }.filter { it.isNotEmpty() }.takeLast(40)
        }
        val scroll = rememberScrollState()
        LaunchedEffect(lines.size, live.partial) { scroll.animateScrollTo(scroll.maxValue) }
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerLowest, shape = MaterialTheme.shapes.medium,
            modifier = Modifier.fillMaxWidth().height(textHeight(if (tall) 300.dp else 180.dp)),
        ) {
            Column(Modifier.verticalScroll(scroll).padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Na żywo", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (lines.isEmpty() && live.partial.isEmpty()) {
                    Text("Słucham… tekst pojawi się po pierwszych słowach.", style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                lines.forEachIndexed { i, line ->
                    val newest = i == lines.lastIndex && live.partial.isEmpty()
                    Text(
                        line,
                        style = MaterialTheme.typography.bodyLarge,
                        color = if (newest) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (live.partial.isNotEmpty()) {
                    Text(
                        live.partial + " ▍",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Normal),
                        color = MaterialTheme.colorScheme.tertiary,
                    )
                }
            }
        }
    }

    @Composable
    private fun CrashBanner(onShare: () -> Unit, onDismiss: () -> Unit) {
        Surface(color = MaterialTheme.colorScheme.errorContainer, contentColor = MaterialTheme.colorScheme.onErrorContainer, shape = MaterialTheme.shapes.medium) {
            Column(Modifier.fillMaxWidth().padding(14.dp)) {
                Text("Aplikacja ostatnio się zamknęła z błędem", style = MaterialTheme.typography.titleSmall)
                Text(
                    "Wyślij raport: jest w nim model telefonu, przyczyna zamknięcia i log aplikacji. Nie ma w nim nagrań ani notatek.",
                    style = MaterialTheme.typography.bodySmall,
                )
                Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) {
                    TextButton(onClick = onDismiss) { Text("Ukryj") }
                    Button(onClick = onShare) {
                        Icon(AppIcons.Share, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Wyślij raport")
                    }
                }
            }
        }
    }

    @Composable
    private fun ErrorBanner(text: String) {
        Surface(color = MaterialTheme.colorScheme.errorContainer, contentColor = MaterialTheme.colorScheme.onErrorContainer, shape = MaterialTheme.shapes.medium) {
            Text(text, Modifier.fillMaxWidth().padding(14.dp), style = MaterialTheme.typography.bodyMedium)
        }
    }

    @Composable
    private fun ResultCard(r: NoteResult, busy: Boolean) {
        Surface(color = MaterialTheme.colorScheme.surfaceContainerLowest, shape = MaterialTheme.shapes.large, border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(if (r.note != null) "Notatka" else "Transkrypcja", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                    IconButton(onClick = { share(r) }) { Icon(AppIcons.Share, "Udostępnij") }
                    IconButton(onClick = { copy(r) }) { Icon(AppIcons.Copy, "Kopiuj") }
                    IconButton(onClick = vm::clearResult) { Icon(AppIcons.Close, "Zamknij") }
                }
                r.warnings.forEach {
                    Pill(null, "⚠ $it", MaterialTheme.colorScheme.tertiaryContainer, MaterialTheme.colorScheme.onTertiaryContainer)
                }
                var showTranscript by remember(r.file, r.note) { mutableStateOf(r.note == null) }
                if (r.note != null) {
                    SelectionContainer { NoteText(r.note) }
                    TextButton(onClick = { showTranscript = !showTranscript }) {
                        Text(if (showTranscript) "Ukryj transkrypcję" else "Pokaż transkrypcję")
                    }
                }
                if (showTranscript) {
                    // Its own scroll area: an hour of talk would push everything else off the screen.
                    Box(Modifier.fillMaxWidth().heightIn(max = textHeight(360.dp)).verticalScroll(rememberScrollState())) {
                        SelectionContainer { Text(r.transcript, style = MaterialTheme.typography.bodyMedium) }
                    }
                }
                if (r.note == null) {
                    FilledTonalButton(onClick = { vm.makeNote(r) }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                        Icon(AppIcons.Notes, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Zrób notatkę (${r.lang.llm.label})")
                    }
                }
                Text("Zapisano: ${r.file.name}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }

    /**
     * Just enough Markdown for the notes the models write: headings, bullets,
     * bold, and tables shown as aligned monospace rows.
     */
    @Composable
    private fun NoteText(md: String) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            md.lines().forEach { raw ->
                val line = raw.trimEnd()
                when {
                    line.isBlank() -> Spacer(Modifier.height(4.dp))
                    line.startsWith("#") -> Text(
                        inline(line.trimStart('#').trim()),
                        style = if (line.startsWith("# ")) MaterialTheme.typography.titleLarge else MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                    line.trimStart().startsWith("- ") || line.trimStart().startsWith("* ") -> Row {
                        val indent = (line.length - line.trimStart().length).coerceAtMost(8)
                        Text("•", Modifier.padding(start = (indent * 4).dp, end = 8.dp), color = MaterialTheme.colorScheme.tertiary)
                        Text(inline(line.trimStart().drop(2)), style = MaterialTheme.typography.bodyMedium)
                    }
                    line.startsWith("|") -> if (!line.all { it in "|-: " }) {
                        Text(
                            line.trim('|').split('|').joinToString("  ·  ") { it.trim() },
                            style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace,
                        )
                    }
                    else -> Text(inline(line), style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }

    private fun inline(s: String): AnnotatedString = buildAnnotatedString {
        // **bold** only; the parts alternate plain, bold, plain…
        s.split("**").forEachIndexed { i, part ->
            if (i % 2 == 1) withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { append(part) } else append(part)
        }
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun LanguageSheet(src: Source) {
        ModalBottomSheet(onDismissRequest = vm::dismissLanguage) {
            Column(Modifier.padding(horizontal = 20.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    if (src is Source.NewRecording) "W jakim języku jest spotkanie?" else "W jakim języku jest nagranie?",
                    style = MaterialTheme.typography.titleLarge,
                )
                LanguageCard(Language.PL, "Polski", "Transkrypcja po polsku", MaterialTheme.colorScheme.primary, MaterialTheme.colorScheme.onPrimary)
                LanguageCard(Language.EN, "English", "English transcript", MaterialTheme.colorScheme.tertiary, MaterialTheme.colorScheme.onTertiary)
            }
        }
    }

    @Composable
    private fun LanguageCard(lang: Language, title: String, detail: String, badge: Color, onBadge: Color) {
        Surface(
            onClick = { vm.languageChosen(lang) { RecordingService.start(this, lang, vm.liveModel(lang)) } },
            color = MaterialTheme.colorScheme.surfaceContainerLowest,
            shape = MaterialTheme.shapes.medium,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(44.dp).clip(MaterialTheme.shapes.small).background(badge), contentAlignment = Alignment.Center) {
                    Text(lang.name, color = onBadge, style = MaterialTheme.typography.titleMedium)
                }
                Spacer(Modifier.width(14.dp))
                Column {
                    Text(title, style = MaterialTheme.typography.titleMedium)
                    Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun SettingsSheet(ui: UiState, onDismiss: () -> Unit) {
        ModalBottomSheet(onDismissRequest = onDismiss) {
            Column(
                Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text("Transkrypcja", style = MaterialTheme.typography.titleMedium)
                Toggle(ui.liveTranscription, vm::setLive, "Na żywo podczas nagrywania", "Tekst widać w trakcie spotkania")
                Language.entries.forEach { l ->
                    ModelChoice(
                        "Model na żywo: ${l.label}", SpeechModel.all.filter { it.forLive }, ui.liveModelIds.getValue(l), ui.modelsVersion,
                        { m -> vm.setLiveModel(l, m) }, enabled = ui.liveTranscription,
                    )
                }
                Toggle(
                    ui.accurateFinalPass, vm::setAccurateFinalPass, "Druga transkrypcja po spotkaniu",
                    "Jeszcze raz całe nagranie modelem dla plików", enabled = ui.liveTranscription,
                )
                ModelChoice(
                    "Model dla plików", SpeechModel.all.filter { it.forFiles }, ui.fileModelId, ui.modelsVersion, vm::setFileModel,
                )
                Toggle(
                    ui.deleteRecording, vm::setDeleteRecording, "Usuń nagranie po transkrypcji",
                    "Zostaje sam tekst na liście transkrypcji",
                )
                Spacer(Modifier.height(8.dp))
                HorizontalDivider()
                Spacer(Modifier.height(8.dp))
                Text("Modele", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Pobierane raz, potem działają bez internetu.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                ModelsList(ui)
                Spacer(Modifier.height(8.dp))
                HorizontalDivider()
                TextButton(onClick = { shareReport() }) { Text("Wyślij raport diagnostyczny") }
            }
        }
    }

    /** Radio list of speech models; ones not downloaded yet say so, and the start of a job names them too. */
    @Composable
    private fun ModelChoice(
        title: String, options: List<SpeechModel>, selected: String, modelsVersion: Int,
        onPick: (SpeechModel) -> Unit, enabled: Boolean = true,
    ) {
        val alpha = if (enabled) 1f else 0.5f
        Text(
            title, style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = alpha), modifier = Modifier.padding(top = 4.dp),
        )
        options.forEach { m ->
            val ready = remember(modelsVersion) { m.isReady(this) }
            Row(
                Modifier.fillMaxWidth().clip(MaterialTheme.shapes.small).clickable(enabled = enabled) { onPick(m) },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected = m.id == selected, onClick = { onPick(m) }, enabled = enabled)
                Text(
                    m.label + if (ready) "" else " · nie pobrany", style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = alpha),
                )
            }
        }
    }

    @Composable
    private fun Toggle(checked: Boolean, onChange: (Boolean) -> Unit, title: String, detail: String, enabled: Boolean = true) {
        Row(
            Modifier.fillMaxWidth().clip(MaterialTheme.shapes.small).clickable(enabled = enabled) { onChange(!checked) }.padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                val alpha = if (enabled) 1f else 0.5f
                Text(title, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface.copy(alpha = alpha))
                Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = alpha))
            }
            Switch(checked = checked && enabled, onCheckedChange = onChange, enabled = enabled)
        }
    }

    @Composable
    private fun ModelsList(ui: UiState) {
        // One row per model; Parakeet is four files downloaded as one.
        val rows = SpeechModel.all.map { Triple(it.id, it.label, it.files) } +
            listOf(Models.bielik, Models.gemma).map { Triple(it.fileName, "${it.label} · do notatek", listOf(it)) }
        rows.forEach { (key, label, files) ->
            val ready = remember(ui.modelsVersion) { files.all { it.isReady(this) } }
            val progress = ui.downloads[key]
            Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(label, style = MaterialTheme.typography.bodyLarge)
                    Text("%.2f GB".format(files.sumOf { it.sizeBytes } / 1e9), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (progress != null) LinearProgressIndicator(progress = { progress }, Modifier.fillMaxWidth().padding(top = 6.dp))
                }
                Spacer(Modifier.width(12.dp))
                when {
                    ready -> Pill(AppIcons.Check, "Gotowy", MaterialTheme.colorScheme.secondaryContainer, MaterialTheme.colorScheme.onSecondaryContainer)
                    progress != null -> Text("%d%%".format((100 * progress).toInt()), style = MaterialTheme.typography.labelLarge)
                    else -> FilledTonalButton(onClick = { vm.download(key, label, files) }) {
                        Icon(AppIcons.Download, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Pobierz")
                    }
                }
            }
        }
    }

    /** Every saved transcript, with or without a note; a tap opens it in the card above. */
    @Composable
    private fun SavedSection(run: RunState, onOpen: (SavedText) -> Unit) {
        // Read again when a job has saved something.
        val saved by produceState(emptyList<SavedText>(), run.result, run.busy) {
            value = withContext(Dispatchers.IO) { NotePipeline.saved(this@MainActivity) }
        }
        if (saved.isEmpty()) return
        Column {
            Text("Transkrypcje", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(bottom = 4.dp))
            saved.forEach { t ->
                Column(
                    Modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium)
                        .clickable(enabled = !run.busy, onClickLabel = "Otwórz") { onOpen(t) }.padding(vertical = 8.dp),
                ) {
                    Text(
                        "${prettyName(t.file)} · ${t.lang.name}${if (t.hasNote) " · z notatką" else ""}",
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    Text(
                        t.preview, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }

    /**
     * Recordings kept in the app: compressed ones after a transcript, and WAVs whose
     * transcription failed or was cancelled. Each can be transcribed again.
     */
    @Composable
    private fun RecordingsSection(ui: UiState, rec: RecState, busy: Boolean, lastResult: NoteResult?, compressing: File?) {
        var toDelete by remember { mutableStateOf<File?>(null) }
        // The list lives on disk, so it is re-read when something that changes it happens.
        val files = remember(ui.recordingsVersion, lastResult, busy, rec.recording, rec.file, compressing) {
            (File(filesDir, "recordings").listFiles() ?: emptyArray())
                .filter { it.extension in setOf("wav", "ogg", "m4a") && !((rec.recording || rec.finishing) && it == rec.file) }
                .sortedByDescending { it.name }
        }
        if (files.isEmpty()) return
        Column {
            Text("Nagrania", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(bottom = 4.dp))
            files.forEach { f ->
                val packing = f == compressing
                val noText = f.extension == "wav" && !packing
                Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier.size(40.dp).clip(CircleShape).background(MaterialTheme.colorScheme.tertiaryContainer),
                        contentAlignment = Alignment.Center,
                    ) { Icon(AppIcons.Wave, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onTertiaryContainer) }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(prettyName(f), style = MaterialTheme.typography.bodyLarge)
                        Text(
                            if (packing) "Kompresuję w tle…"
                            else "%s · %.1f MB%s".format(f.extension.uppercase(), f.length() / 1e6, if (noText) " · bez transkrypcji" else ""),
                            style = MaterialTheme.typography.bodySmall,
                            color = if (noText) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    IconButton(enabled = !busy && !rec.recording && !packing, onClick = { vm.requestLanguage(Source.Existing(f)) }) {
                        Icon(AppIcons.Notes, "Transkrybuj")
                    }
                    IconButton(enabled = !busy && !packing, onClick = { toDelete = f }) { Icon(AppIcons.Delete, "Usuń") }
                }
            }
        }
        toDelete?.let { f ->
            AlertDialog(
                onDismissRequest = { toDelete = null },
                title = { Text("Usunąć nagranie?") },
                text = { Text("${prettyName(f)} zostanie trwale usunięte z telefonu. Transkrypcje i notatki zostają.") },
                confirmButton = { TextButton(onClick = { vm.deleteRecording(f); toDelete = null }) { Text("Usuń") } },
                dismissButton = { TextButton(onClick = { toDelete = null }) { Text("Anuluj") } },
            )
        }
    }

    private companion object {
        const val BARS = 32
        const val MAX_SHARED_CHARS = 100_000
        private val fileStamp = SimpleDateFormat("yyyy-MM-dd_HHmmss", Locale.ROOT)
        private val shown = SimpleDateFormat("d MMM yyyy, HH:mm", Locale.forLanguageTag("pl"))

        /** "2026-12-08_104233.ogg" → "8 gru 2026, 10:42"; other names as they are. */
        fun prettyName(f: File): String =
            runCatching { shown.format(fileStamp.parse(f.nameWithoutExtension)!!) }.getOrElse { f.nameWithoutExtension }
    }
}
