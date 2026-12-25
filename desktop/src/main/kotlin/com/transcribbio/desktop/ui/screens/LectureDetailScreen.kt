package com.transcribbio.desktop.ui.screens

import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material3.IconButton
import com.transcribbio.desktop.ui.components.ConfirmDialog
import com.transcribbio.desktop.ui.components.GenerateDialog
import com.transcribbio.desktop.ui.components.GroupDialog
import com.transcribbio.desktop.ui.components.TextPromptDialog
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoFixHigh
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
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
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.unit.dp
import com.transcribbio.desktop.ui.AppState
import com.transcribbio.desktop.ui.Screen
import kotlinx.coroutines.delay
import com.transcribbio.desktop.ui.components.MarkdownText
import com.transcribbio.desktop.ui.util.exportFileName
import com.transcribbio.desktop.ui.util.formatDuration
import com.transcribbio.desktop.ui.util.languageLabel
import com.transcribbio.shared.model.Flashcard
import com.transcribbio.shared.model.Lecture
import com.transcribbio.shared.model.LectureStatus
import com.transcribbio.shared.model.StudyMaterialKind
import com.transcribbio.shared.model.Transcript
import java.nio.file.Files
import java.nio.file.Path

private val TABS = listOf("Transcript", "Summary", "Notes", "Takeaways", "Flashcards")

@Composable
fun LectureDetailScreen(
    state: AppState,
    lectureId: String,
    pickSaveFile: (String) -> Path?,
) {
    val lectures by state.repo.lectures.collectAsState()
    val running by state.orchestrator.busyMaterials.collectAsState()
    val queued by state.aiQueued.collectAsState()
    val busy = running + queued
    val errors by state.orchestrator.materialErrors.collectAsState()
    val progressMap by state.orchestrator.progress.collectAsState()
    val lecture = lectures.firstOrNull { it.id == lectureId } ?: run {
        Box(Modifier.fillMaxSize(), Alignment.Center) { Text("Lecture not found") }
        return
    }
    var tab by remember { mutableStateOf(0) }
    val progress = progressMap[lectureId]

    Column(Modifier.fillMaxSize()) {
        DetailHeader(state, lecture, busy, errors)

        if (progress != null && lecture.status != LectureStatus.DONE) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp)) {
                LinearProgressIndicator(
                    progress = { progress.fraction.toFloat() },
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(progress.message, style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 4.dp))
            }
        }

        if (lecture.transcript == null) {
            NotProcessedYet(state, lecture)
            return@Column
        }

        TabRow(selectedTabIndex = tab, modifier = Modifier.padding(top = 8.dp)) {
            TABS.forEachIndexed { i, label ->
                Tab(selected = tab == i, onClick = { tab = i }, text = { Text(label) })
            }
        }

        Box(Modifier.fillMaxSize().padding(24.dp)) {
            when (tab) {
                0 -> TranscriptTab(lecture.transcript!!, busy.contains("${lecture.id}:correct")) { state.reCorrect(lecture.id) }
                1 -> MaterialTab(state, lecture, StudyMaterialKind.SUMMARY, busy, errors, pickSaveFile)
                2 -> MaterialTab(state, lecture, StudyMaterialKind.NOTES, busy, errors, pickSaveFile)
                3 -> MaterialTab(state, lecture, StudyMaterialKind.TAKEAWAYS, busy, errors, pickSaveFile)
                4 -> FlashcardsTab(state, lecture, busy, errors, pickSaveFile)
            }
        }
    }
}

@Composable
private fun DetailHeader(state: AppState, lecture: Lecture, busy: Set<String>, errors: Map<String, String>) {
    var renaming by remember { mutableStateOf(false) }
    var grouping by remember { mutableStateOf(false) }
    var generating by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(lecture.title, style = MaterialTheme.typography.headlineSmall, modifier = Modifier.weight(1f, fill = false))
            IconButton(onClick = { renaming = true }) {
                Icon(Icons.Default.Edit, "Rename", Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Spacer(Modifier.height(6.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AssistChip(
                onClick = { grouping = true },
                leadingIcon = { Icon(Icons.Default.Folder, null, Modifier.size(16.dp)) },
                label = { Text(lecture.group ?: "Add to group", style = MaterialTheme.typography.labelLarge) },
            )
            val t = lecture.transcript
            InfoChip(languageLabel(lecture.language))
            if (lecture.durationS > 0) InfoChip(formatDuration(lecture.durationS))
            if (t != null) {
                InfoChip(if (t.device == "cuda") "GPU" else t.device.uppercase())
                t.snrDb?.let { InfoChip("SNR ${it.toInt()} dB") }
                if (t.denoised == true) InfoChip("Denoised")
                t.correctionProvider?.let { InfoChip("Corrected: $it") }
            }
        }
        Spacer(Modifier.height(12.dp))
        val aiRunning = busy.any { it.startsWith("${lecture.id}:") }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            if (lecture.transcript != null) {
                Button(onClick = { generating = true }) {
                    if (aiRunning) {
                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onPrimary)
                        Text("  Working… (add more)")
                    } else {
                        Icon(Icons.Default.AutoFixHigh, null, Modifier.size(18.dp)); Text("  Generate with AI…")
                    }
                }
            }
            if (isProcessing(lecture.status)) {
                // One button, always in the same place: stops the run, or leaves the queue.
                OutlinedButton(onClick = { state.stopProcessing(lecture.id) }) {
                    Icon(Icons.Default.Stop, null, Modifier.size(18.dp))
                    Text(if (lecture.status == LectureStatus.QUEUED) "  Remove from queue" else "  Stop")
                }
            } else if (lecture.status != LectureStatus.DONE) {
                Button(onClick = { state.processLecture(lecture.id) }) {
                    Icon(Icons.Default.PlayArrow, null, Modifier.size(18.dp))
                    Text(if (lecture.status == LectureStatus.ERROR) "  Retry" else "  Transcribe")
                }
            }
            TextButton(onClick = { deleting = true }) {
                Icon(Icons.Default.Delete, null, Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.error)
                Text("  Delete", color = MaterialTheme.colorScheme.error)
            }
        }
        errors["${lecture.id}:correct"]?.let { err ->
            Spacer(Modifier.height(10.dp))
            ErrorNote(err) { state.navigate(Screen.Settings) }
        }
    }

    if (renaming) TextPromptDialog("Rename lecture", "Title", lecture.title, onDismiss = { renaming = false }) {
        state.renameLecture(lecture.id, it); renaming = false
    }
    if (grouping) GroupDialog(lecture.group, state.repo.groups(), onDismiss = { grouping = false }) {
        state.setLectureGroup(lecture.id, it); grouping = false
    }
    if (generating) GenerateDialog(lecture, onDismiss = { generating = false }) { correct, kinds ->
        state.generateSelected(lecture.id, correct, kinds); generating = false
    }
    if (deleting) ConfirmDialog("Delete lecture?",
        "“${lecture.title}” — its recording, transcript and notes — will be deleted from this PC.", "Delete",
        onDismiss = { deleting = false }) { deleting = false; state.deleteLecture(lecture.id) }
}

@Composable
private fun InfoChip(text: String) {
    AssistChip(onClick = {}, label = { Text(text, style = MaterialTheme.typography.labelLarge) })
}

@Composable
private fun NotProcessedYet(state: AppState, lecture: Lecture) {
    Box(Modifier.fillMaxSize(), Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (lecture.status == LectureStatus.ERROR) {
                Text("Processing failed", style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.error)
                lecture.errorMessage?.let {
                    Text(it, style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            } else {
                Text("This lecture hasn't been transcribed yet.",
                    style = MaterialTheme.typography.titleMedium)
            }
            if (isProcessing(lecture.status)) {
                Text(if (lecture.status == LectureStatus.QUEUED) "Waiting in the transcription queue…" else "Transcribing…",
                    style = MaterialTheme.typography.titleMedium)
            } else {
                Button(onClick = { state.processLecture(lecture.id) }) {
                    Icon(Icons.Default.PlayArrow, null, Modifier.size(18.dp))
                    Text(if (lecture.status == LectureStatus.ERROR) "  Retry" else "  Transcribe now")
                }
            }
        }
    }
}

/** True while a lecture is waiting in the queue or being processed. */
internal fun isProcessing(status: LectureStatus) = status == LectureStatus.QUEUED ||
    status == LectureStatus.PREPROCESSING || status == LectureStatus.TRANSCRIBING ||
    status == LectureStatus.CORRECTING || status == LectureStatus.GENERATING

@Composable
private fun TranscriptTab(transcript: Transcript, correcting: Boolean, onCorrect: () -> Unit) {
    var showRaw by remember { mutableStateOf(false) }
    val clipboard = LocalClipboardManager.current
    var copied by remember { mutableStateOf(false) }
    val shownText = if (showRaw || transcript.cleanText == null) transcript.rawText else transcript.cleanText!!
    LaunchedEffect(copied) { if (copied) { delay(1500); copied = false } }
    Column(Modifier.fillMaxSize()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                when {
                    transcript.cleanText == null -> "Transcript"
                    showRaw -> "Raw transcript (low-confidence highlighted)"
                    else -> "Corrected transcript"
                },
                style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f),
            )
            if (transcript.cleanText == null) {
                TextButton(onClick = onCorrect, enabled = !correcting) {
                    Icon(Icons.Default.AutoFixHigh, null, Modifier.size(18.dp))
                    Text(if (correcting) "  Correcting…" else "  Correct with AI")
                }
            }
            if (transcript.cleanText != null) {
                TextButton(onClick = { showRaw = !showRaw }) {
                    Text(if (showRaw) "Show corrected" else "Show raw")
                }
            }
            TextButton(onClick = { clipboard.setText(AnnotatedString(shownText)); copied = true }) {
                Icon(Icons.Default.ContentCopy, null, Modifier.size(18.dp))
                Text(if (copied) "  Copied!" else "  Copy")
            }
        }
        Spacer(Modifier.height(10.dp))
        // A 90-minute lecture is tens of thousands of words. Laying that out as one Text (and
        // rebuilding it on every progress tick) made the whole window lag, so the text is split
        // into paragraphs once, cached, and only the visible ones are laid out.
        val highlight = MaterialTheme.colorScheme.errorContainer
        val raw = showRaw || transcript.cleanText == null
        val paragraphs = remember(transcript, raw, highlight) {
            if (raw) rawParagraphs(transcript, highlight)
            else transcript.cleanText!!.split(Regex("""\n\s*\n""")).flatMap { splitLong(it) }.map { AnnotatedString(it.trim()) }
                .filter { it.isNotEmpty() }
        }
        SelectionContainer {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                items(paragraphs.size) { i -> Text(paragraphs[i], style = MaterialTheme.typography.bodyLarge) }
            }
        }
    }
}

/** Split very long blocks (Whisper/LLM output often has no blank lines) at sentence ends. */
private fun splitLong(text: String, target: Int = 900): List<String> {
    if (text.length <= target) return listOf(text)
    val out = mutableListOf<String>()
    val sb = StringBuilder()
    for (sentence in text.split(Regex("""(?<=[.!?…])\s+"""))) {
        if (sb.isNotEmpty() && sb.length + sentence.length > target) { out += sb.toString(); sb.clear() }
        if (sb.isNotEmpty()) sb.append(' ')
        sb.append(sentence)
    }
    if (sb.isNotEmpty()) out += sb.toString()
    // No sentence punctuation at all (possible in raw Whisper output): hard-split so a single
    // paragraph can never be the whole lecture again.
    return out.flatMap { if (it.length > target * 3) it.chunked(target) else listOf(it) }
}

/** Raw transcript as paragraphs of ~12 segments, low-confidence segments highlighted. */
private fun rawParagraphs(transcript: Transcript, highlight: androidx.compose.ui.graphics.Color): List<AnnotatedString> {
    if (transcript.segments.isEmpty()) return splitLong(transcript.rawText).map { AnnotatedString(it) }
    return transcript.segments.chunked(12).map { chunk ->
        buildAnnotatedString {
            chunk.forEachIndexed { i, seg ->
                if (i > 0) append(" ")
                if (seg.lowConfidence) {
                    pushStyle(SpanStyle(background = highlight)); append(seg.text.trim()); pop()
                } else append(seg.text.trim())
            }
        }
    }
}

@Composable
private fun MaterialTab(state: AppState, lecture: Lecture, kind: StudyMaterialKind, busy: Set<String>, errors: Map<String, String>, pickSaveFile: (String) -> Path?) {
    val material = lecture.materials[kind]
    val key = "${lecture.id}:${kind.api}"
    val isBusy = busy.contains(key)
    when {
        material?.markdown != null -> MaterialDocument(
            label = kind.name.lowercase().replaceFirstChar { it.uppercase() },
            markdown = material.markdown!!,
            provider = material.provider,
            onSave = { text ->
                pickSaveFile(exportFileName(lecture.title, "${kind.api}.md"))?.let { Files.writeString(it, text) } != null
            },
            onRegenerate = { state.generateMaterial(lecture.id, kind) },
        )
        else -> GeneratePrompt(kind.name.lowercase(), isBusy, errors[key],
            onOpenSettings = { state.navigate(Screen.Settings) }) { state.generateMaterial(lecture.id, kind) }
    }
}

/** Generated notes with copy / download pinned above the scrolling text. [onSave] returns false if cancelled. */
@Composable
internal fun MaterialDocument(
    label: String,
    markdown: String,
    provider: String,
    onSave: (String) -> Boolean,
    onRegenerate: () -> Unit,
) {
    val clipboard = LocalClipboardManager.current
    var copied by remember { mutableStateOf(false) }
    var saved by remember { mutableStateOf(false) }
    var saveError by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(copied) { if (copied) { delay(1500); copied = false } }
    LaunchedEffect(saved) { if (saved) { delay(1500); saved = false } }
    Column(Modifier.fillMaxSize()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            TextButton(onClick = { clipboard.setText(AnnotatedString(markdown)); copied = true }) {
                Icon(Icons.Default.ContentCopy, null, Modifier.size(18.dp))
                Text(if (copied) "  Copied!" else "  Copy")
            }
            TextButton(onClick = {
                saveError = null
                runCatching { onSave(markdown) }
                    .onSuccess { if (it) saved = true }
                    .onFailure { saveError = "Couldn't save the file. Check that it isn't open in another app, or pick another folder." }
            }) {
                Icon(Icons.Default.Download, null, Modifier.size(18.dp))
                Text(if (saved) "  Saved!" else "  Download")
            }
        }
        saveError?.let {
            Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
        }
        Spacer(Modifier.height(10.dp))
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            MarkdownText(markdown)
            Spacer(Modifier.height(8.dp))
            ProviderNote(provider, onRegenerate)
        }
    }
}

@Composable
private fun FlashcardsTab(state: AppState, lecture: Lecture, busy: Set<String>, errors: Map<String, String>, pickSaveFile: (String) -> Path?) {
    val material = lecture.materials[StudyMaterialKind.FLASHCARDS]
    val cards = material?.flashcards
    val key = "${lecture.id}:flashcards"
    val isBusy = busy.contains(key)
    if (cards.isNullOrEmpty()) {
        GeneratePrompt("flashcards", isBusy, errors[key],
            onOpenSettings = { state.navigate(Screen.Settings) }) { state.generateMaterial(lecture.id, StudyMaterialKind.FLASHCARDS) }
        return
    }
    val scroll = rememberScrollState()
    Column(Modifier.fillMaxSize()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("${cards.size} flashcards", style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.weight(1f))
            OutlinedButton(onClick = {
                pickSaveFile(exportFileName(lecture.title, "flashcards.csv"))?.let { writeAnkiCsv(it, cards) }
            }) {
                Icon(Icons.Default.Download, null, Modifier.size(18.dp)); Text("  Export for Anki")
            }
            Spacer(Modifier.size(8.dp))
            TextButton(onClick = { state.generateMaterial(lecture.id, StudyMaterialKind.FLASHCARDS) }) {
                Text("Regenerate")
            }
        }
        Spacer(Modifier.height(10.dp))
        Column(Modifier.fillMaxSize().verticalScroll(scroll),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            cards.forEach { FlashcardCard(it) }
        }
    }
}

@Composable
private fun FlashcardCard(card: Flashcard) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f))) {
        Column(Modifier.padding(14.dp)) {
            SelectionContainer {
                Column {
                    Text(card.question, style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(6.dp))
                    Text(card.answer, style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun GeneratePrompt(
    name: String,
    busy: Boolean,
    error: String? = null,
    onOpenSettings: () -> Unit = {},
    onGenerate: () -> Unit,
) {
    Box(Modifier.fillMaxSize(), Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (busy) {
                CircularProgressIndicator()
                Text("Generating $name…", style = MaterialTheme.typography.bodyLarge)
            } else {
                if (error != null) {
                    ErrorNote(error, onOpenSettings)
                } else {
                    Text("No $name generated yet.", style = MaterialTheme.typography.bodyLarge)
                }
                Button(onClick = onGenerate) {
                    Icon(Icons.Default.AutoFixHigh, null, Modifier.size(18.dp))
                    Text(if (error != null) "  Try again" else "  Generate $name")
                }
            }
        }
    }
}

@Composable
private fun ErrorNote(message: String, onOpenSettings: () -> Unit) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
        Column(Modifier.padding(14.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(message, style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onErrorContainer)
            TextButton(onClick = onOpenSettings) {
                Icon(Icons.Default.Settings, null, Modifier.size(18.dp))
                Text("  Open Settings")
            }
        }
    }
}

@Composable
private fun ProviderNote(provider: String, onRegenerate: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Generated via $provider", style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
        TextButton(onClick = onRegenerate) { Text("Regenerate") }
    }
}

private fun writeAnkiCsv(path: Path, cards: List<Flashcard>) {
    val sb = StringBuilder()
    for (c in cards) {
        sb.append('"').append(c.question.replace("\"", "\"\"")).append('"').append(',')
        sb.append('"').append(c.answer.replace("\"", "\"\"")).append('"').append('\n')
    }
    Files.writeString(path, sb.toString())
}
