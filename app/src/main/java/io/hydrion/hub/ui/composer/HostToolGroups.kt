package io.hydrion.hub.ui.composer

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.hydrion.hub.R
import io.hydrion.hub.localtools.LocalMcpFixture
import io.hydrion.hub.localtools.mcpFile
import io.hydrion.hub.model.HubViewModel
import io.hydrion.hub.model.ManualPanelTool
import io.hydrion.hub.model.WorkspaceLoad
import io.hydrion.hub.model.Mode
import io.hydrion.hub.model.canAskUser
import io.hydrion.hub.ui.settings.assistantFeatureDirectory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class HostToolPage(@StringRes val label: Int, val manualTool: ManualPanelTool? = null) {
    Environment(R.string.panel_environment), Settings(R.string.env_edit), Files(R.string.panel_files),
    Terminal(R.string.panel_terminal),
    Time(R.string.panel_time, ManualPanelTool.Time), AskUser(R.string.panel_ask_user, ManualPanelTool.AskUser), Create(R.string.panel_create, ManualPanelTool.CreateEvent),
    Calendar(R.string.panel_calendar, ManualPanelTool.ViewCalendar), Browser(R.string.panel_browser, ManualPanelTool.Browser),
    Skills(R.string.panel_manage_skills), Mcp(R.string.panel_mcp_manage)
}

@Composable
internal fun <T> panelData(source: Any, revision: Int = 0, read: suspend () -> T): Result<T>? = key(source, revision) {
    produceState<Result<T>?>(null) {
        value = try { Result.success(read()) }
        catch (cancel: CancellationException) { throw cancel }
        catch (failure: Exception) { Result.failure(failure) }
    }.value
}

private data class Entry(val page: HostToolPage, @DrawableRes val icon: Int, val detail: String? = null,
    val enabled: Boolean = true)

@Composable
internal fun AgentCollaborationPermissions(compact: Boolean = false) {
    UnavailablePermission(R.string.panel_agent_messages, compact)
    UnavailablePermission(R.string.panel_agent_dispatch, compact)
}

@Composable
internal fun HostAgentTools(vm: HubViewModel, modes: @Composable () -> Unit) {
    val state by vm.state.collectAsStateWithLifecycle()
    val ready by vm.workspaceLoad.collectAsStateWithLifecycle()
    val chat = state.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var revision by remember { mutableIntStateOf(0) }
    // A system handler may have been installed or disabled while the host was in the background.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { revision++ }
    val file = remember(context, chat.assistantId) { mcpFile(context.assistantFeatureDirectory(), chat.assistantId) }
    val mcp = panelData(file, revision) { file.read() }
    var destination by remember(chat.id, chat.assistantId, chat.environmentId) { mutableStateOf<HostToolPage?>(null) }
    var saving by remember(file) { mutableStateOf(false) }
    var saveError by remember(file) { mutableStateOf(false) }
    val canUse = ready == WorkspaceLoad.Ready
    val denied = chat.panelActionsDenied
    val gate = when {
        !canUse -> stringResource(R.string.feature_unavailable)
        denied -> stringResource(R.string.panel_denied)
        else -> null
    }
    val handlers = panelData(context.packageManager, revision) {
        withContext(Dispatchers.IO) {
            PanelAppAction.entries.associateWith { action ->
                action.intent(address = "https://example.invalid/")?.resolveActivity(context.packageManager) != null
            }
        }
    }
    fun show(page: HostToolPage) { destination = page }
    @Composable fun appRow(page: HostToolPage, @DrawableRes icon: Int, action: PanelAppAction, detail: Int): Entry {
        val available = handlers?.getOrNull()?.get(action) == true
        val description = when {
            handlers == null -> R.string.panel_loading
            handlers.isFailure -> R.string.feature_unavailable
            !available -> R.string.panel_missing_app
            else -> detail
        }
        return Entry(page, icon, gate ?: stringResource(description), gate == null && available)
    }
    val models by vm.providers.catalog.collectAsStateWithLifecycle()
    val questionModel = models.selectedEntry(Mode.Chat)?.let { (model, provider) -> model.canAskUser(provider) } == true
    val localRows = listOf(
        Entry(HostToolPage.Time, R.drawable.lucide_clock),
        Entry(HostToolPage.AskUser, R.drawable.lucide_message_circle_question,
            gate ?: stringResource(if (questionModel) R.string.ask_panel_help else R.string.panel_ask_unavailable), questionModel && gate == null),
        appRow(HostToolPage.Create, R.drawable.lucide_calendar_plus, PanelAppAction.CreateEvent, R.string.panel_calendar_create_detail),
        appRow(HostToolPage.Calendar, R.drawable.lucide_calendar, PanelAppAction.ViewEvents, R.string.panel_calendar_view_detail),
        appRow(HostToolPage.Browser, R.drawable.lucide_app_window, PanelAppAction.Browser, R.string.panel_browser_detail)
    )
    val choices = state.assistants.find { it.id == chat.assistantId }?.manualPanelTools.orEmpty()
    val ownerName = state.assistants.find { it.id == chat.assistantId }?.name
    val active = localRows.count { canUse && it.enabled && it.page.manualTool in choices }
    val servers = mcp?.getOrNull()?.servers.orEmpty()
    val serverStatus = when {
        mcp == null -> stringResource(R.string.panel_loading)
        mcp.isFailure -> stringResource(R.string.feature_unavailable)
        servers.isEmpty() -> stringResource(R.string.panel_no_servers)
        else -> "${servers.count { it.canTest }}/${servers.size}"
    }
    @Composable fun manualRow(entry: Entry) {
        val tool = requireNotNull(entry.page.manualTool)
        val available = canUse && entry.enabled
        val selected = available && tool in choices
        val title = stringResource(entry.page.label)
        PanelToolRow(title, entry.icon, entry.detail.takeUnless { available }, selected, entry.page.name,
            available = available, highlight = selected, chevron = false, controls = {
                val label = if (tool == ManualPanelTool.AskUser) stringResource(R.string.ask_switch) else stringResource(R.string.panel_switch, title)
                ManualPanelSwitch(selected, available, label, entry.page.name) { on ->
                    vm.setManualPanelTool(chat.assistantId, tool, on)
                }
            }) { show(entry.page) }
    }
    val calendarPages = setOf(HostToolPage.Create, HostToolPage.Calendar)
    PanelSection("shell", stringResource(R.string.panel_oxidane_shell)) {
        // A conversation saved with an explicit denial must not be silently re-enabled
        // or left with no way to undo it after the old workspace policy row is removed.
        if (denied) {
            PanelStep {
                TextButton({ vm.setPanelActionsDenied(chat.id, false) }, enabled = canUse) {
                    Text(stringResource(R.string.panel_restore_actions))
                }
            }
        }
        UnavailablePermission(R.string.panel_cross_thread_records)
        AgentCollaborationPermissions()
    }
    PanelSection("agent-tools", stringResource(R.string.panel_agent_tools),
        stringResource(R.string.panel_manual_only, active, localRows.size)) {
        for (entry in localRows.filter { it.page in calendarPages }) manualRow(entry)
        UnavailablePermission(R.string.panel_phone_use)
        PanelToolRow(stringResource(HostToolPage.Mcp.label), R.drawable.lucide_server, serverStatus, canUse,
            HostToolPage.Mcp.name, value = ownerName) { show(HostToolPage.Mcp) }
        for (server in servers) {
            val local = server.definition.endpoint == null
            val selectable = local && server.trusted && canUse
            val detail = when {
                !local -> R.string.mcp_config_only
                !server.trusted -> R.string.panel_untrusted
                else -> R.string.mcp_in_process
            }
            val toolCount = if (local) {
                val count = LocalMcpFixture.toolNames.size
                pluralStringResource(R.plurals.panel_tool_count, count, count)
            } else null
            PanelToolRow(server.definition.name, R.drawable.lucide_server,
                stringResource(detail).takeUnless { selectable }, canUse && !saving, server.id,
                value = toolCount, checked = server.enabled.takeIf { selectable }) {
                if (!selectable) show(HostToolPage.Mcp)
                else if (!saving && vm.state.value.current.assistantId == chat.assistantId) {
                    saving = true
                    scope.launch {
                        try {
                            file.update { latest ->
                                val live = latest.servers.single { it.id == server.id }
                                require(live.trusted && live.definition == server.definition)
                                latest.enable(live.id, !server.enabled)
                            }
                            saveError = false
                        } catch (cancel: CancellationException) { throw cancel }
                        catch (_: Exception) { saveError = true }
                        finally { saving = false; revision++ }
                    }
                }
            }
        }
        if (saveError) Text(stringResource(R.string.runtime_error), color = MaterialTheme.colorScheme.error)
        PanelToolRow(stringResource(HostToolPage.Skills.label), R.drawable.lucide_wand_sparkles, enabled = canUse,
            id = HostToolPage.Skills.name, value = ownerName) { show(HostToolPage.Skills) }
        modes()
        for (entry in localRows.filterNot { it.page in calendarPages }) manualRow(entry)
    }
    destination?.let { page ->
        key(chat.id, chat.environmentId, page) {
            MaterialTheme(colorScheme = toolControlScheme()) {
                HostToolDestination(page, vm, chat, null, null, onSettings = null) {
                    destination = null
                    if (page == HostToolPage.Mcp) revision++
                }
            }
        }
    }
}
