package com.phuockhanhle.whispervi

import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.phuockhanhle.whispervi.core.Language
import com.phuockhanhle.whispervi.core.Session
import com.phuockhanhle.whispervi.core.TranscriptLine
import com.phuockhanhle.whispervi.core.clock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.ceil

@Composable
fun WhisperViTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val context = LocalContext.current
    val colors = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
            if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        dark -> darkColorScheme()
        else -> lightColorScheme()
    }
    MaterialTheme(colorScheme = colors) {
        Surface(Modifier.fillMaxSize(), content = content)
    }
}

@Composable
fun App(
    micDenied: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onOpenSettings: () -> Unit,
    onShare: (Session) -> Unit,
    onSaveText: (Session) -> Unit,
    onSaveAudio: (Session) -> Unit,
) {
    var history by rememberSaveable { mutableStateOf(false) }
    var openId by rememberSaveable { mutableStateOf<String?>(null) }
    Column(Modifier.safeDrawingPadding().padding(horizontal = 20.dp, vertical = 12.dp)) {
        val id = openId
        when {
            id != null -> {
                BackHandler { openId = null }
                SessionScreen(id, { openId = null }, onShare, onSaveText, onSaveAudio)
            }
            history -> {
                BackHandler { history = false }
                HistoryScreen({ history = false }, { openId = it })
            }
            else -> LiveScreen(micDenied, onStart, onStop, onOpenSettings) { history = true }
        }
    }
}

@Composable
private fun ColumnScope.LiveScreen(
    micDenied: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onOpenSettings: () -> Unit,
    onHistory: () -> Unit,
) {
    val context = LocalContext.current
    val state by RecordingService.state.collectAsStateWithLifecycle()
    val download by Downloads.state.collectAsStateWithLifecycle()
    val settings = remember { Settings(context) }
    var language by remember { mutableStateOf(settings.language) }
    var keepAudio by remember { mutableStateOf(settings.keepAudio) }
    val missing = remember(language, download.running) { models(context).missing(listOf(language)) }
    var details by rememberSaveable { mutableStateOf(false) }

    Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
        Text("WhisperVi", style = MaterialTheme.typography.headlineSmall)
        TextButton(onClick = onHistory) { Text("History") }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Language.entries.forEach {
            FilterChip(
                selected = it == language,
                enabled = !state.active && !download.running,
                onClick = { language = it; settings.language = it },
                label = { Text(it.label) },
            )
        }
        Text("→ Vietnamese")
    }

    if (missing.isNotEmpty() && !state.active) {
        Setup(download, missing.sumOf { it.size }, language)
        return
    }

    Column(Modifier.weight(1f)) {
        Transcript(state.lines, state.partial, state.active)
    }

    state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    if (micDenied) {
        Text("WhisperVi needs the microphone.", color = MaterialTheme.colorScheme.error)
        TextButton(onClick = onOpenSettings) { Text("Open app settings") }
    }
    if (state.droppedMs > 0) {
        Text("${state.droppedMs / 1000} s of speech was skipped because the phone could not keep up.", color = MaterialTheme.colorScheme.error)
    }
    val status = when (state.phase) {
        Phase.IDLE -> "Ready"
        Phase.LOADING -> "Loading models. You can already speak."
        Phase.LISTENING -> if (state.capture.muted) "Muted by Android or another app" else "Listening. You can lock the screen."
        Phase.FINISHING -> "Finishing the last sentences"
    }
    Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
        Text(status, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        TextButton(onClick = { details = !details }) { Text(if (details) "Hide details" else "Details") }
    }
    if (details) Details(state)
    LinearProgressIndicator(
        progress = { if (state.active) ((state.capture.levelDb + 60f) / 60f).coerceIn(0f, 1f) else 0f },
        modifier = Modifier.fillMaxWidth().height(8.dp),
    )
    Row(
        Modifier.fillMaxWidth().padding(vertical = 8.dp), Arrangement.SpaceBetween, Alignment.CenterVertically,
    ) {
        Text("Keep audio (about 115 MB per hour)", Modifier.weight(1f))
        Switch(keepAudio, { keepAudio = it; settings.keepAudio = it }, enabled = !state.active)
    }
    Button(
        onClick = if (state.active) onStop else onStart,
        enabled = state.phase != Phase.FINISHING,
        modifier = Modifier.fillMaxWidth().height(56.dp),
    ) {
        Text(if (state.active) "Stop" else "Start")
    }
}

@Composable
private fun Setup(download: DownloadState, bytes: Long, language: Language) {
    val context = LocalContext.current
    val view = LocalView.current
    if (download.running) {
        DisposableEffect(Unit) {
            view.keepScreenOn = true
            onDispose { view.keepScreenOn = false }
        }
    }
    Column(Modifier.padding(top = 32.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text("Download the ${language.label} models", style = MaterialTheme.typography.titleLarge)
        Text("${bytes / 1_000_000} MB, once. After that, WhisperVi works without internet, and your voice and text stay on this phone. Wi-Fi is best.")
        download.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (download.running) {
            LinearProgressIndicator(
                progress = { if (download.total > 0) download.done.toFloat() / download.total else 0f },
                modifier = Modifier.fillMaxWidth().height(8.dp),
            )
            Text("${download.done / 1_000_000} of ${download.total / 1_000_000} MB. Keep the app open.")
            TextButton(onClick = Downloads::pause) { Text("Pause") }
        } else {
            Button(onClick = { Downloads.start(context, listOf(language)) }, modifier = Modifier.fillMaxWidth().height(56.dp)) {
                Text("Download")
            }
        }
    }
}

@Composable
private fun Transcript(lines: List<TranscriptLine>, partial: String, active: Boolean) {
    val list = rememberLazyListState()
    val atEnd = !list.canScrollForward
    val count = lines.size + 1
    // Follow new text, unless the reader has scrolled up.
    LaunchedEffect(count, partial, lines.lastOrNull()?.translation) {
        if (atEnd) list.animateScrollToItem(count - 1, Int.MAX_VALUE / 2)
    }
    SelectionContainer {
        LazyColumn(Modifier.fillMaxSize().padding(vertical = 8.dp), list, verticalArrangement = Arrangement.spacedBy(16.dp)) {
            items(lines, key = { it.id }) { Line(it, active) }
            item {
                Text(
                    partial, style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                )
            }
        }
    }
}

@Composable
private fun Line(line: TranscriptLine, active: Boolean) {
    Column {
        Text(
            "${clock(line.startMs)}  ${line.text}", style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(line.translation ?: if (active) "…" else "Not translated", style = MaterialTheme.typography.titleMedium)
    }
}

@Composable
private fun Details(state: RecordingState) {
    val c = state.capture
    val sorted = state.latenciesMs.sorted()
    fun percentile(p: Double) =
        if (sorted.isEmpty()) "-" else "${sorted[(ceil(p * sorted.size).toInt() - 1).coerceAtLeast(0)]} ms"
    Column(Modifier.padding(bottom = 8.dp)) {
        Stat("Time passed", clock(c.elapsedMs))
        Stat("Captured", String.format(Locale.ROOT, "%.1f%%", c.captureRatio * 100))
        Stat("Longest gap", "${c.longestGapMs} ms")
        Stat("Time muted", clock(c.mutedMs))
        Stat("Mic restarts", c.restarts.toString())
        Stat("Translation delay, typical", percentile(0.5))
        Stat("Translation delay, slowest 5%", percentile(0.95))
        Stat("Waiting audio", "${state.backlogMs} ms")
        Stat("Peak memory", "${state.peakMemoryMb} MB")
    }
}

@Composable
private fun Stat(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, style = MaterialTheme.typography.bodySmall)
        Text(value, style = MaterialTheme.typography.bodySmall)
    }
}

private fun date(session: Session): String =
    DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(session.startedAt))

@Composable
private fun HistoryScreen(onBack: () -> Unit, onOpen: (String) -> Unit) {
    val context = LocalContext.current
    var query by rememberSaveable { mutableStateOf("") }
    val all by produceState<List<Session>?>(null) {
        value = withContext(Dispatchers.IO) { sessions(context).list() }
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = onBack) { Text("Back") }
        Text("History", style = MaterialTheme.typography.headlineSmall)
    }
    OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), label = { Text("Search") }, singleLine = true)
    val shown = all?.filter { it.matches(query) } ?: return
    if (shown.isEmpty()) {
        Text(if (query.isBlank()) "Your recordings will appear here." else "Nothing found.", Modifier.padding(top = 24.dp))
    }
    LazyColumn {
        items(shown, key = { it.id }) { s ->
            Column(Modifier.fillMaxWidth().clickable { onOpen(s.id) }.padding(vertical = 14.dp)) {
                Text(
                    s.lines.firstOrNull { it.matches(query) }?.text ?: "Audio only", maxLines = 1,
                    overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    "${date(s)} · ${s.language.label} · ${clock(s.durationMs)}" + if (s.audio != null) " · audio" else "",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            HorizontalDivider()
        }
    }
}

private fun TranscriptLine.matches(query: String) =
    query.isBlank() || text.contains(query, true) || translation?.contains(query, true) == true

@Composable
private fun SessionScreen(
    id: String,
    onBack: () -> Unit,
    onShare: (Session) -> Unit,
    onSaveText: (Session) -> Unit,
    onSaveAudio: (Session) -> Unit,
) {
    val context = LocalContext.current
    var confirm by remember { mutableStateOf(false) }
    val state by RecordingService.state.collectAsStateWithLifecycle()
    var reload by remember { mutableIntStateOf(0) }
    LaunchedEffect(state.active) { reload++ }
    val session by produceState<Session?>(null, id, reload) {
        value = withContext(Dispatchers.IO) { sessions(context).read(id) }
    }
    TextButton(onClick = onBack) { Text("Back") }
    val s = session ?: return
    Text(date(s), style = MaterialTheme.typography.titleLarge)
    Row(Modifier.fillMaxWidth()) {
        TextButton(onClick = { onShare(s) }) { Text("Share") }
        TextButton(onClick = { onSaveText(s) }) { Text("Save text") }
        if (s.audio != null) TextButton(onClick = { onSaveAudio(s) }) { Text("Save audio") }
        TextButton(onClick = { confirm = true }, enabled = !state.active) { Text("Delete") }
    }
    SelectionContainer {
        Column(Modifier.verticalScroll(rememberScrollState()), Arrangement.spacedBy(16.dp)) {
            s.lines.forEach { Line(it, active = false) }
        }
    }
    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("Delete this recording?") },
            text = { Text("The text and any saved audio will be removed for good.") },
            confirmButton = {
                TextButton(onClick = { sessions(context).delete(id); onBack() }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } },
        )
    }
}
