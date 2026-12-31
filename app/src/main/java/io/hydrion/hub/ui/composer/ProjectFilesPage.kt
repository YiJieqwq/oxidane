package io.hydrion.hub.ui.composer

import android.text.format.Formatter
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AttachFile
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.hydrion.hub.R
import io.hydrion.hub.model.Conversation
import io.hydrion.hub.model.FileProjectStore
import io.hydrion.hub.model.ProjectAccessChanged
import io.hydrion.hub.model.ProjectRecord
import io.hydrion.hub.model.ProjectSourceChanged
import io.hydrion.hub.model.Role as MessageRole
import io.hydrion.hub.project.CopyResult
import io.hydrion.hub.project.ProjectAttachment
import io.hydrion.hub.project.ProjectBinding
import io.hydrion.hub.project.ProjectCopy
import io.hydrion.hub.project.ProjectOutcome
import io.hydrion.hub.provider.ModelSettingsCard
import io.hydrion.hub.provider.ModelSettingsFrame
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

private data class Candidate(val source: ProjectAttachment, val number: Int, val time: Long, val summary: String)

private fun candidates(chat: Conversation): List<Candidate> = buildList {
    for (i in chat.messages.indices.reversed()) {
        val row = chat.messages[i]
        if (row.role != MessageRole.User) continue
        row.attachments.forEachIndexed { index, file ->
            val source = ProjectAttachment(row.id, row.sourceId, index, file)
            add(Candidate(source, i + 1, row.sourceCreatedAt, row.text.trim().take(96)))
        }
    }
}

@Composable
internal fun ProjectFilesPage(store: FileProjectStore, binding: ProjectBinding, chat: Conversation,
    permitted: (ProjectAttachment?) -> Boolean, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    val active by rememberUpdatedState(permitted)
    var picker by remember { mutableStateOf(false) }
    var plan by remember { mutableStateOf<ProjectCopy?>(null) }
    var conflict by remember { mutableStateOf(false) }
    var detail by remember { mutableStateOf<ProjectRecord?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }
    var failure by remember { mutableIntStateOf(0) }
    var saved by remember { mutableStateOf<String?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    // A preview replaces the list. Keep its position only for this visit and directory load.
    val directoryState = remember(binding, refresh) { LazyListState() }
    val records = panelData(binding, refresh) { store.list(binding) { active(null) } }
    val busy = job != null
    val pending = plan
    if (pending != null && !busy && chat.messages.none(pending.source::matches)) {
        LaunchedEffect(pending.operationId) {
            plan = null
            conflict = false
            failure = R.string.project_changed
        }
    }

    fun cancel() {
        job?.cancel()
        plan = null
        conflict = false
        refresh++
    }
    fun back() {
        when {
            busy || plan != null -> cancel()
            detail != null -> detail = null
            picker -> { picker = false; failure = 0 }
            else -> close()
        }
    }
    fun runAction(preparing: Boolean, task: suspend () -> Unit) {
        if (job != null || !active(null)) return
        failure = 0
        job = scope.launch {
            try { task() }
            catch (cancel: CancellationException) { throw cancel }
            catch (e: Exception) {
                plan = null
                conflict = false
                failure = when (e) {
                    is ProjectSourceChanged -> R.string.project_changed
                    is ProjectAccessChanged -> R.string.project_denied
                    else -> if (preparing) R.string.project_source_unavailable else R.string.project_failed
                }
                refresh++
            } finally { job = null }
        }
    }
    fun confirm(copy: ProjectCopy) {
        val keepBoth = conflict
        runAction(false) {
            when (val result = store.copy(copy, keepBoth) { active(copy.source) }) {
                CopyResult.NameTaken -> conflict = true
                CopyResult.Uncertain -> {
                    failure = R.string.project_unknown
                    plan = null
                    picker = false
                    conflict = false
                    refresh++
                }
                is CopyResult.Saved -> {
                    saved = result.receipt.name
                    plan = null
                    picker = false
                    conflict = false
                    refresh++
                }
            }
        }
    }

    PanelWindow(::back) {
        val current = detail
        val title = when {
            current != null -> current.receipt.name
            picker -> stringResource(R.string.project_picker)
            else -> stringResource(R.string.project_files)
        }
        ModelSettingsFrame(title, ::back, action = {
            if (!picker && current == null) IconButton({ saved = null; failure = 0; refresh++ }) {
                Icon(Icons.Outlined.Refresh, stringResource(R.string.project_retry))
            }
        }) {
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (failure != 0) Notice(stringResource(failure), error = true)
            when {
                current != null -> ProjectDetails(store, binding, current) { active(null) }
                picker -> AttachmentPicker(chat, busy) { candidate ->
                    runAction(true) { plan = store.prepare(binding, candidate) { active(candidate) } }
                }
                records == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                records.isFailure -> Notice(stringResource(if (records.exceptionOrNull() is ProjectAccessChanged)
                    R.string.project_denied else R.string.project_failed), error = true)
                else -> ProjectDirectory(records.getOrThrow(), saved, directoryState,
                    pick = { picker = true; failure = 0; saved = null },
                    open = { detail = it; failure = 0; saved = null })
            }
        }
        plan?.let { copy ->
            SaveDialog(copy, conflict, busy, ::cancel) { confirm(copy) }
        }
    }
}

@Composable
private fun Notice(text: String, error: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    Text(text, Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.bodyMedium,
        color = if (error) colors.error else colors.primary)
}

@Composable
private fun ProjectDirectory(rows: List<ProjectRecord>, saved: String?, state: LazyListState,
    pick: () -> Unit, open: (ProjectRecord) -> Unit) {
    val colors = MaterialTheme.colorScheme
    LazyColumn(Modifier.fillMaxSize().testTag("project-directory"), state = state, contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Icon(Icons.Outlined.Folder, null, Modifier.size(28.dp), tint = colors.primary)
                Column {
                    Text("/workspace", style = MaterialTheme.typography.titleMedium)
                    Text(stringResource(R.string.project_description), color = colors.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        item {
            FilledTonalButton(pick, Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("project-copy")) {
                Icon(Icons.Outlined.AttachFile, null, Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.project_copy))
            }
        }
        if (saved != null) item { Notice(stringResource(R.string.project_saved, saved)) }
        if (rows.isEmpty()) item { EmptyProject(R.string.project_empty, R.string.project_empty_hint) }
        items(rows, key = { it.receipt.operationId }) { row ->
            val file = row.receipt
            val caption = if (row.state == ProjectOutcome.Saved)
                Formatter.formatShortFileSize(LocalContext.current, file.bytes) + " · " + localTime(file.savedAt)
            else stringResource(R.string.project_unknown)
            FileRow(file.name, caption, "", Icons.Outlined.Description, "project-file:${file.name}") { open(row) }
        }
    }
}

@Composable
private fun AttachmentPicker(chat: Conversation, busy: Boolean, select: (ProjectAttachment) -> Unit) {
    val entries = remember(chat.messages) { candidates(chat) }
    LazyColumn(Modifier.fillMaxSize().testTag("project-attachments"), contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (entries.isEmpty()) item { EmptyProject(R.string.project_picker, R.string.project_no_attachments) }
        items(entries) { row ->
            val source = row.source
            val origin = stringResource(R.string.project_origin, row.number, source.ordinal + 1, localTime(row.time))
            FileRow(source.attachment.name, origin, row.summary, Icons.Outlined.AttachFile,
                "project-source:${row.number}:${source.ordinal}", enabled = !busy) { select(source) }
        }
    }
}

@Composable
private fun localTime(timestamp: Long): String {
    val locale = LocalConfiguration.current.locales[0]
    val format = remember(locale) { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT, locale) }
    return format.format(Date(timestamp))
}

@Composable
private fun EmptyProject(title: Int, body: Int) {
    Column(Modifier.fillMaxWidth().padding(16.dp, 28.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(stringResource(title), style = MaterialTheme.typography.titleMedium)
        Text(stringResource(body), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun FileRow(name: String, caption: String, summary: String, icon: ImageVector, tag: String,
    enabled: Boolean = true, click: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    ModelSettingsCard {
        Row(Modifier.fillMaxWidth().testTag(tag).clickable(enabled = enabled, role = Role.Button, onClick = click)
            .padding(14.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(icon, null, Modifier.size(22.dp), tint = colors.primary)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(name, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(caption, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                if (summary.isNotEmpty()) Text(summary, style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            Icon(Icons.Outlined.ChevronRight, null, Modifier.size(18.dp), tint = colors.onSurfaceVariant)
        }
    }
}

@Composable
private fun SaveDialog(copy: ProjectCopy, conflict: Boolean, busy: Boolean, cancel: () -> Unit, save: () -> Unit) {
    AlertDialog(
        onDismissRequest = cancel,
        title = { Text(stringResource(if (conflict) R.string.project_taken else R.string.project_confirm)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("/workspace/${copy.source.attachment.name}", style = MaterialTheme.typography.titleSmall)
                Text(stringResource(R.string.project_size, copy.bytes))
                if (conflict) Text(stringResource(R.string.project_preserve))
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        },
        dismissButton = { TextButton(cancel) { Text(stringResource(android.R.string.cancel)) } },
        confirmButton = {
            TextButton(save, Modifier.testTag(if (conflict) "project-keep" else "project-save"), enabled = !busy) {
                Text(stringResource(if (conflict) R.string.project_keep_both else R.string.project_save))
            }
        },
    )
}

@Composable
private fun ProjectDetails(store: FileProjectStore, binding: ProjectBinding, row: ProjectRecord, permitted: () -> Boolean) {
    val file = row.receipt
    val preview = if (row.state == ProjectOutcome.Saved) panelData(file) {
        store.preview(binding, file.operationId, permitted)
    } else null
    val colors = MaterialTheme.colorScheme
    if (preview?.exceptionOrNull() is ProjectAccessChanged) {
        Notice(stringResource(R.string.project_denied), error = true)
        return
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)) {
        when {
            row.state != ProjectOutcome.Saved -> Notice(stringResource(R.string.project_unknown), error = true)
            preview == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
            preview.isFailure -> Notice(stringResource(R.string.project_unavailable), error = true)
            else -> {
                val body = preview.getOrThrow().text
                Text(stringResource(R.string.workspace_file_read_only), color = colors.primary,
                    style = MaterialTheme.typography.labelLarge)
                ModelSettingsCard {
                    SelectionContainer {
                        Text(when {
                            body == null -> stringResource(R.string.workspace_file_metadata)
                            body.isEmpty() -> stringResource(R.string.project_empty_text)
                            else -> body
                        }, Modifier.padding(16.dp).testTag("project-body"), style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        }
        Text(stringResource(if (row.state == ProjectOutcome.Saved) R.string.project_receipt else R.string.project_operation),
            style = MaterialTheme.typography.titleMedium)
        ModelSettingsCard {
            SelectionContainer {
                Column(Modifier.fillMaxWidth().testTag("project-receipt").padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    ReceiptValue(R.string.project_destination, file.destination)
                    Text(stringResource(R.string.project_size, file.bytes), style = MaterialTheme.typography.bodyMedium)
                    Text(stringResource(R.string.project_stamp, file.generation, localTime(file.savedAt)),
                        style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    ReceiptValue(R.string.project_version, file.sourceRef)
                    ReceiptValue(R.string.project_digest, file.digest)
                    ReceiptValue(R.string.project_operation, file.operationId)
                }
            }
        }
    }
}

@Composable
private fun ReceiptValue(label: Int, value: String) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(label), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}
