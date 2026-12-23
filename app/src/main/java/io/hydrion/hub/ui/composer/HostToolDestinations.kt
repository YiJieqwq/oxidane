package io.hydrion.hub.ui.composer

import android.content.ActivityNotFoundException
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.hydrion.hub.R
import io.hydrion.hub.model.Conversation
import io.hydrion.hub.model.HubViewModel
import io.hydrion.hub.model.ProjectAccessChanged
import io.hydrion.hub.model.WorkspaceLoad
import io.hydrion.hub.project.ProjectBinding
import io.hydrion.hub.provider.ModelSettingsFrame
import io.hydrion.hub.runtime.ProotCatalog
import io.hydrion.hub.runtime.ProotEnvironment
import io.hydrion.hub.runtime.ProotPreparation
import io.hydrion.hub.runtime.WorkspaceEntry
import io.hydrion.hub.runtime.WorkspaceFileTarget
import io.hydrion.hub.ui.settings.ContainerSettings
import io.hydrion.hub.ui.settings.SkillSettings
import io.hydrion.hub.ui.settings.McpSettings
import io.hydrion.hub.ui.settings.runtimeUnavailableLabel
import java.text.DateFormat
import java.util.Date
import java.util.TimeZone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun HostToolDestination(page: HostToolPage, vm: HubViewModel, chat: Conversation, catalog: ProotCatalog?,
    env: ProotEnvironment?, onSettings: (() -> Unit)?, project: ProjectBinding? = null, close: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val title = stringResource(page.label)
    val gateOpen = !chat.panelActionsDenied
    val local = project?.takeIf { it.threadId == chat.id && it.enabled && chat.environmentId == null }
    fun current() = vm.workspaceLoad.value == WorkspaceLoad.Ready && vm.state.value.current.let {
        it.id == chat.id && it.assistantId == chat.assistantId && it.environmentId == chat.environmentId
    }
    fun permitted() = current() && !vm.state.value.current.panelActionsDenied && (page.manualTool?.let { tool ->
        vm.state.value.assistants.any { it.id == chat.assistantId && tool in it.manualPanelTools }
    } ?: true)
    when (page) {
        HostToolPage.Settings -> PanelWindow(close) { ContainerSettings(vm, close) }
        HostToolPage.Skills -> PanelWindow(close) {
            ModelSettingsFrame(title, close) { SkillSettings(vm, close, ownerId = chat.assistantId) }
        }
        HostToolPage.Mcp -> PanelWindow(close) {
            ModelSettingsFrame(title, close) { McpSettings(vm, close, ownerId = chat.assistantId) }
        }
        HostToolPage.Environment -> {
            var failure by remember { mutableStateOf<Int?>(null) }
            var busy by remember { mutableStateOf(false) }
            fun bind(id: String?, filesOnly: Boolean = false) {
                if (busy) return
                if (!current()) {
                    failure = R.string.project_binding_changed
                    return
                }
                busy = true
                failure = null
                scope.launch {
                    try { vm.bindEnvironment(chat.id, id, project, filesOnly); close() }
                    catch (cancel: CancellationException) { throw cancel }
                    catch (_: ProjectAccessChanged) { failure = R.string.project_binding_changed }
                    catch (_: Exception) { failure = R.string.runtime_error }
                    finally { busy = false }
                }
            }
            PanelDialog(stringResource(R.string.panel_choose), close) {
                Column(Modifier.verticalScroll(rememberScrollState()).selectableGroup()) {
                    if (project != null) RadioChoice(stringResource(R.string.project_files_only),
                        local != null, !busy) { bind(null, filesOnly = true) }
                    if (catalog == null) Text(stringResource(R.string.runtime_error))
                    else if (catalog.environments.isEmpty() && project == null) Text(stringResource(R.string.env_none))
                    for (item in catalog?.environments.orEmpty()) {
                        val name = item.name.ifBlank { item.id.take(8) }
                        RadioChoice(name, chat.environmentId == item.id, !busy) { bind(item.id) }
                    }
                    if (chat.environmentId != null || local != null) TextButton({ bind(null) }, enabled = !busy) {
                        Text(stringResource(R.string.panel_clear_binding))
                    }
                    if (onSettings != null) TextButton(onSettings, enabled = !busy) { Text(stringResource(R.string.env_edit)) }
                    failure?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
                }
            }
        }
        HostToolPage.Terminal -> if (local != null) {
            PanelDialog(title, close) { Text(stringResource(R.string.project_no_terminal)) }
        } else if (env != null) {
            val ready = panelData(env) { vm.environments.prepare(env.id) }
            PanelDialog(title, close) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(env.name.ifBlank { env.id.take(8) }, style = MaterialTheme.typography.titleMedium)
                    val container = catalog?.containers?.find { it.id == env.containerId }
                    Text(stringResource(R.string.container_section) + " · " + container?.let { it.name.ifBlank { it.id.take(8) } }.orEmpty())
                    Text(env.guestCwd)
                    val status = when (val result = ready?.getOrNull()) {
                        is ProotPreparation.Unavailable -> runtimeUnavailableLabel(result.reason)
                        is ProotPreparation.Ready -> R.string.panel_layout_ready
                        null -> if (ready == null) R.string.panel_loading else R.string.runtime_error
                    }
                    Text(stringResource(status))
                    Text(stringResource(R.string.panel_terminal_unavailable))
                    if (onSettings != null) TextButton(onSettings) { Text(stringResource(R.string.env_edit)) }
                }
            }
        }
        HostToolPage.Files -> if (local != null && gateOpen && !chat.archived) {
            key(local) {
                ProjectFilesPage(requireNotNull(vm.fileProjects), local, chat, permitted = { source ->
                    val now = vm.state.value.current
                    permitted() && vm.currentProject.value == local && !now.archived &&
                        (source == null || now.messages.any(source::matches))
                }, close = close)
            }
        } else if (env != null && gateOpen) {
            // Only an explicit tap can open the bound sandbox. Recheck ownership on each file action.
            WorkspaceDirectoryPage(vm, env, permitted = ::permitted, close = close)
        }
        HostToolPage.Time -> {
            val locale = LocalConfiguration.current.locales[0]
            val value = remember(locale) {
                DateFormat.getDateTimeInstance(DateFormat.FULL, DateFormat.LONG, locale).format(Date()) + "\n" + TimeZone.getDefault().id
            }
            PanelDialog(title, close) { Text(value, Modifier.testTag("panel-current-time")) }
        }
        HostToolPage.Create, HostToolPage.Calendar, HostToolPage.Browser -> if (gateOpen) {
            val action = when (page) {
                HostToolPage.Create -> PanelAppAction.CreateEvent
                HostToolPage.Calendar -> PanelAppAction.ViewEvents
                else -> PanelAppAction.Browser
            }
            var address by remember { mutableStateOf("") }
            var failed by remember(address) { mutableStateOf(false) }
            val reason = when (action) {
                PanelAppAction.CreateEvent -> R.string.panel_calendar_create_detail
                PanelAppAction.ViewEvents -> R.string.panel_calendar_view_detail
                PanelAppAction.Browser -> R.string.panel_browser_detail
            }
            fun openApp() {
                if (!permitted()) { close(); return }
                val intent = action.intent(address = address) ?: return
                try {
                    if (intent.resolveActivity(context.packageManager) == null) failed = true
                    else { context.startActivity(intent); close() }
                } catch (_: ActivityNotFoundException) { failed = true }
                catch (_: SecurityException) { failed = true }
            }
            if (action == PanelAppAction.Browser) {
                PanelWindow(close) {
                    ModelSettingsFrame(title, close) {
                        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text(stringResource(reason))
                            OutlinedTextField(address, { address = it }, Modifier.fillMaxWidth(), singleLine = true,
                                label = { Text(stringResource(R.string.panel_address)) })
                            if (failed) Text(stringResource(R.string.panel_app_failed), color = MaterialTheme.colorScheme.error)
                            Button(onClick = ::openApp, enabled = action.intent(address = address) != null) {
                                Text(stringResource(R.string.panel_open_app))
                            }
                        }
                    }
                }
            } else AlertDialog(onDismissRequest = close, title = { Text(title) }, text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(reason))
                    if (failed) Text(stringResource(R.string.panel_app_failed), color = MaterialTheme.colorScheme.error)
                }
            }, confirmButton = { TextButton(::openApp) { Text(stringResource(R.string.panel_open_app)) } },
                dismissButton = { TextButton(close) { Text(stringResource(android.R.string.cancel)) } })
        }
        HostToolPage.AskUser -> PanelDialog(title, close) { Text(stringResource(R.string.ask_panel_help)) }
    }
    if (!gateOpen && page in listOf(HostToolPage.Files, HostToolPage.Create, HostToolPage.Calendar, HostToolPage.Browser))
        LaunchedEffect(page) { close() }
}

@Composable
private fun RadioChoice(title: String, selected: Boolean, enabled: Boolean = true, select: () -> Unit) {
    Row(Modifier.fillMaxWidth().selectable(selected, enabled = enabled, role = Role.RadioButton, onClick = select)
        .heightIn(min = 48.dp).padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        if (selected) Icon(Icons.Outlined.Check, null, tint = MaterialTheme.colorScheme.primary)
    }
}

@Composable
internal fun PanelWindow(close: () -> Unit, content: @Composable () -> Unit) {
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Surface(Modifier.fillMaxSize(), content = content)
    }
}

@Composable
private fun PanelDialog(title: String, close: () -> Unit, content: @Composable () -> Unit) {
    AlertDialog(onDismissRequest = close, title = { Text(title) }, text = content,
        confirmButton = { TextButton(close) { Text(stringResource(android.R.string.ok)) } })
}

@Composable
private fun DirectoryRow(name: String, icon: ImageVector, id: String, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.small).testTag("panel-action:$id").keepToolEditorFocus()
        .clickable(role = Role.Button, onClick = onClick)
        .heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Icon(icon, null, Modifier.size(20.dp), tint = colors.onSurfaceVariant)
        Text(name, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = colors.onSurface)
        Icon(Icons.Outlined.ChevronRight, null, Modifier.size(16.dp), tint = colors.onSurfaceVariant)
    }
}

@Composable
private fun WorkspaceDirectoryPage(vm: HubViewModel, env: ProotEnvironment, permitted: () -> Boolean, close: () -> Unit) {
    var path by rememberSaveable(env.id) { mutableStateOf(env.guestCwd) }
    var revision by remember { mutableIntStateOf(0) }
    val entries = panelData(env.id to path, revision) { vm.environments.directory(env.id, path) }
    val list = rememberLazyListState()
    var selected by remember(env.id, env.workspaceId, path) { mutableStateOf<WorkspaceEntry?>(null) }
    val file = selected
    if (file != null) {
        val target = WorkspaceFileTarget(env.id, env.workspaceId, path + "/" + file.name)
        WorkspaceFilePage(vm.environments, target, file.bytes, permitted) { selected = null; revision++ }
        return
    }
    fun parent() { path = path.substringBeforeLast('/') }
    PanelWindow(close) {
        ModelSettingsFrame(stringResource(R.string.panel_files), close) {
            Column(Modifier.padding(horizontal = 16.dp)) {
                Text(path, Modifier.testTag("panel-directory-path"), style = MaterialTheme.typography.titleSmall)
                if (path != "/workspace") DirectoryRow(stringResource(R.string.panel_parent_folder), Icons.Outlined.ArrowUpward,
                    "Parent") { if (permitted()) parent() }
                if (entries?.isFailure == true) {
                    Text(stringResource(R.string.panel_directory_failed), color = MaterialTheme.colorScheme.error)
                    TextButton({ revision++ }) { Text(stringResource(R.string.env_retry)) }
                }
                if (entries == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                val items = entries?.getOrNull().orEmpty()
                if (entries?.isSuccess == true && items.isEmpty()) Text(stringResource(R.string.panel_empty_folder), Modifier.padding(vertical = 12.dp))
                LazyColumn(Modifier.weight(1f), state = list) {
                    items(items, key = { it.name }) { item ->
                        if (item.directory) DirectoryRow(item.name, Icons.Outlined.Folder, "folder:" + item.name) {
                            if (permitted()) path += "/" + item.name
                        } else Row(Modifier.fillMaxWidth().testTag("panel-action:file:" + item.name)
                            .clickable(role = Role.Button, onClickLabel = stringResource(R.string.workspace_file_preview)) {
                                if (permitted()) selected = item
                            }.padding(12.dp), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Icon(Icons.Outlined.Description, null, Modifier.size(20.dp))
                            Text(item.name, Modifier.weight(1f))
                            Text(android.text.format.Formatter.formatShortFileSize(LocalContext.current, item.bytes), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }
    }
}
