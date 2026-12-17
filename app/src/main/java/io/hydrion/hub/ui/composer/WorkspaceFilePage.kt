package io.hydrion.hub.ui.composer

import android.text.format.Formatter
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import io.hydrion.hub.R
import io.hydrion.hub.provider.ModelSettingsFrame
import io.hydrion.hub.runtime.ProotEnvironmentStore
import io.hydrion.hub.runtime.WorkspaceFileConflict
import io.hydrion.hub.runtime.WorkspaceFileTarget
import io.hydrion.hub.runtime.WorkspaceTextLimit
import java.nio.file.NoSuchFileException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun WorkspaceFilePage(store: ProotEnvironmentStore, target: WorkspaceFileTarget, listedBytes: Long,
    permitted: () -> Boolean, close: () -> Unit) = key(target) {
    var revision by remember { mutableIntStateOf(0) }
    val loaded = panelData(target, revision) { store.previewFile(target, permitted) }
    val document = loaded?.getOrNull()
    var startEditing by remember { mutableStateOf(false) }
    var draft by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    var confirmLeave by remember { mutableStateOf(false) }
    var failure by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    val dirty = draft != null && draft != document?.text
    LaunchedEffect(startEditing, loaded) {
        if (startEditing && loaded != null) {
            startEditing = false
            if (document?.writable == true && permitted()) draft = document.text
        }
    }

    fun returnToPreview() {
        draft = null
        failure = 0
        confirmLeave = false
        revision++
    }
    fun back() {
        if (saving) return
        when {
            dirty -> confirmLeave = true
            draft != null -> returnToPreview()
            else -> close()
        }
    }
    fun save() {
        val snapshot = document ?: return
        val text = draft ?: return
        if (saving || !dirty) return
        confirmLeave = false
        saving = true
        failure = 0
        scope.launch {
            try {
                store.saveFile(snapshot, text, permitted)
                returnToPreview()
            } catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) {
                failure = when (error) {
                    is WorkspaceFileConflict, is NoSuchFileException -> R.string.workspace_file_conflict
                    is WorkspaceTextLimit -> R.string.workspace_file_draft_limit
                    else -> R.string.workspace_file_save_failed
                }
            } finally { saving = false }
        }
    }

    PanelWindow(::back) {
        ModelSettingsFrame(target.guestPath.substringAfterLast('/'), ::back, action = {
            if (draft != null) {
                TextButton(::back, enabled = !saving) { Text(stringResource(android.R.string.cancel)) }
                TextButton(::save, enabled = dirty && !saving) { Text(stringResource(R.string.settings_save)) }
            } else if (document?.writable == true) {
                TextButton({
                    if (permitted()) {
                        startEditing = true
                        revision++ // Start from the live file and its current permissions.
                    }
                }) { Text(stringResource(R.string.workspace_file_edit)) }
            }
        }) {
            Column(Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(target.guestPath, style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (failure != 0) Text(stringResource(failure), color = MaterialTheme.colorScheme.error)
                val body = draft
                when {
                    body != null -> {
                        val focus = remember { FocusRequester() }
                        val keyboard = LocalSoftwareKeyboardController.current
                        OutlinedTextField(body, { if (!saving) draft = it },
                            Modifier.fillMaxSize().focusRequester(focus).testTag("workspace-file-editor"),
                            readOnly = saving, label = { Text(stringResource(R.string.workspace_file_edit)) },
                            textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace))
                        LaunchedEffect(Unit) { focus.requestFocus(); keyboard?.show() }
                    }
                    loaded == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                    document == null -> {
                        Text(Formatter.formatShortFileSize(LocalContext.current, listedBytes))
                        Text(stringResource(if (loaded.isFailure) R.string.workspace_file_open_failed else R.string.workspace_file_metadata))
                        if (loaded.isFailure) TextButton({ revision++ }) { Text(stringResource(R.string.env_retry)) }
                    }
                    else -> {
                        if (!document.writable) Text(stringResource(R.string.workspace_file_read_only))
                        SelectionContainer {
                            Text(document.text, Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                                .testTag("workspace-file-text"), fontFamily = FontFamily.Monospace,
                                style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }
        }
    }
    if (confirmLeave) AlertDialog(onDismissRequest = { confirmLeave = false },
        title = { Text(stringResource(R.string.workspace_file_unsaved)) },
        text = { Text(target.guestPath.substringAfterLast('/')) },
        confirmButton = { TextButton(::save) { Text(stringResource(R.string.settings_save)) } },
        dismissButton = { Row {
            TextButton({ confirmLeave = false }) { Text(stringResource(R.string.model_settings_keep)) }
            TextButton(::returnToPreview) { Text(stringResource(R.string.model_settings_drop)) }
        } })
}
