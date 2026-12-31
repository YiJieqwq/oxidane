package io.hydrion.hub.ui.composer

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.hydrion.hub.R
import io.hydrion.hub.model.HubViewModel
import io.hydrion.hub.model.WorkspaceLoad
import io.hydrion.hub.project.ProjectBinding
import io.hydrion.hub.provider.ChatModelPickerBack
import io.hydrion.hub.provider.EffortCardTouches
import io.hydrion.hub.runtime.ProotPreparation
import androidx.compose.foundation.border
import kotlin.math.abs
import kotlin.math.roundToInt

private val LocalGripScale = staticCompositionLocalOf<State<Float>?> { null }

/** Scale just the ink. A narrow editor keeps the same tap and drag targets. */
@Composable
internal fun Modifier.composerGrip(width: Dp, height: Dp): Modifier {
    val scale = LocalGripScale.current
    return size(width, height).graphicsLayer { scaleX = scale?.value ?: 1f }
}

@Composable
internal fun ComposerFrame(modifier: Modifier, extraInset: Dp, editor: @Composable () -> Unit) {
    val scale = remember { mutableFloatStateOf(1f) }
    Layout(modifier = modifier.fillMaxWidth(), content = {
        CompositionLocalProvider(LocalGripScale provides scale, content = editor)
    }) { children, limits ->
        val full = limits.maxWidth + 2 * extraInset.roundToPx().coerceAtLeast(0)
        scale.floatValue = limits.maxWidth.toFloat() / full.coerceAtLeast(1)
        val capsule = children.single().measure(limits)
        layout(capsule.width, capsule.height) { capsule.place(0, 0) }
    }
}

/** Pull the status panel down from either subtitle or back up from its contents.
 * Keep the finger's travel in pixels until the lazily opened settings have a measured height. */
@Stable
internal class WorkspacePanelState {
    val touches = EffortCardTouches()
    private val clock = PanelTravelClock()
    // The first pull can precede measurement. Publish the measured travel so a held
    // finger updates the editor width without another pointer event.
    private var height by mutableFloatStateOf(0f)
    private var origin = 0f
    private var distance by mutableFloatStateOf(0f)
    private var revision by mutableIntStateOf(0)
    var expanded by mutableStateOf(false)
        private set
    val active by derivedStateOf { expanded || clock.held || !clock.atStart }
    val interactive by derivedStateOf { expanded && clock.atEnd }
    val progress get() = if (clock.held && height > 0f) {
        (origin + distance / height).coerceIn(0f, 1f)
    } else clock.progress

    // Bring up the heading and the clipped settings as a single surface by the first row.
    val surfaceAlpha get() = (progress * 3f).coerceIn(0f, 1f)

    fun reveal(px: Int): Int {
        height = px.toFloat()
        return (px * progress).roundToInt()
    }

    private fun hold() {
        origin = progress
        distance = 0f
        clock.hold()
    }

    // Both hit paths share the same drag owner. A cancelled pointer can outlive the close.
    var closingPointer: PointerId? = null
        private set

    // Only interrupt an existing close. A settled panel keeps its normal click/drag arbitration.
    fun catchClose(pointer: PointerId): Boolean {
        if (expanded || clock.held || clock.atStart) return false
        closingPointer = pointer
        hold()
        return true
    }

    fun pull(delta: Float) {
        if (!clock.held) {
            if (progress == 0f && delta <= 0f || progress == 1f && delta >= 0f) return
            hold()
        }
        distance += delta
        if (height > 0f) {
            distance = distance.coerceIn(-origin * height, (1f - origin) * height)
        }
    }

    fun settle(speed: Float, fling: Float, threshold: Float) {
        if (!clock.held) return
        val travel = if (height > 0f) minOf(threshold, height / 2) else threshold
        val open = when {
            abs(speed) >= fling -> speed > 0f
            // A short remaining path can clamp distance below the normal threshold.
            // Test the displayed endpoint, so reversing away from it still counts.
            closingPointer != null && height > 0f && (height * progress).roundToInt() == height.toInt() -> true
            abs(distance) >= travel -> distance > 0f
            else -> expanded
        }
        request(open)
    }

    private fun request(open: Boolean) {
        closingPointer = null
        if (clock.held) clock.seek(progress)
        clock.release()
        expanded = open
        // A complete drag can arrive between two composition frames.
        revision++
    }

    val pager = PagerState(pageCount = { 2 })
    var refresh by mutableIntStateOf(0)
    fun startAt(page: Int) { if (!active) pager.requestScrollToPage(page) }
    fun open(page: Int) {
        pager.requestScrollToPage(page)
        request(true)
    }
    fun close() = request(false)

    fun dismissCovered() {
        if (!active) return
        request(false)
        clock.seek(0f)
        clock.release()
    }

    @Composable
    fun Animate() {
        val target = expanded
        val request = revision
        LaunchedEffect(this, request, clock.held) {
            if (!clock.held) clock.animateTo(target) { expanded == target && revision == request }
        }
    }
}

@Composable
internal fun rememberWorkspacePanel(conversationId: String): WorkspacePanelState =
    remember(conversationId) { WorkspacePanelState() }.also { it.Animate() }

/** The header uses the same layout check as the terminal. No verdict during a
 * pending check or for an unbound conversation. */
@Composable
internal fun workspaceReady(vm: HubViewModel, panel: WorkspacePanelState, id: String?): Boolean? {
    id ?: return null
    val store = vm.environments
    val revision by store.revision.collectAsStateWithLifecycle()
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { panel.refresh++ }
    return panelData(Triple(store, id, revision), panel.refresh) { store.prepare(id) is ProotPreparation.Ready }
        ?.getOrDefault(false)
}

/** The compact pull-down and the full profile use the same gates and destinations. */
internal class WorkspaceActions(
    val available: Boolean, val canChoose: Boolean, val selected: Boolean,
    val filesAllowed: Boolean, val fileOnly: Boolean, val show: (HostToolPage) -> Unit,
) {
    fun enabled(page: HostToolPage): Boolean = available && when (page) {
        HostToolPage.Environment -> canChoose
        HostToolPage.Settings -> true
        HostToolPage.Files -> selected && filesAllowed
        HostToolPage.Terminal -> selected
        else -> false
    }
}

private data class WorkspaceVisit(val page: HostToolPage, val filesFor: ProjectBinding?)

@Composable
internal fun WorkspaceDestinations(vm: HubViewModel, panel: WorkspacePanelState, interactive: Boolean,
    content: @Composable (WorkspaceActions) -> Unit) {
    val state by vm.state.collectAsStateWithLifecycle()
    val load by vm.workspaceLoad.collectAsStateWithLifecycle()
    val chat = state.current
    val store = vm.environments
    val revision by store.revision.collectAsStateWithLifecycle()
    val catalog = panelData(store to revision, panel.refresh) { store.catalog() }
    val environment = catalog?.getOrNull()?.environments?.find { it.id == chat.environmentId }
    val observed by vm.currentProject.collectAsStateWithLifecycle()
    val project = observed?.takeIf { it.threadId == chat.id }
    val fileOnly = chat.environmentId == null && project?.enabled == true
    val available = load == WorkspaceLoad.Ready
    var destination by remember(chat.id, chat.assistantId, chat.environmentId) { mutableStateOf<WorkspaceVisit?>(null) }
    val show: (HostToolPage) -> Unit = { page ->
        if (interactive) destination = WorkspaceVisit(page, project?.takeIf { fileOnly && page == HostToolPage.Files })
    }
    content(WorkspaceActions(available, catalog != null || project != null, environment != null || fileOnly,
        !chat.panelActionsDenied && !chat.archived, fileOnly, show))
    destination?.let { (page, filesFor) ->
        // Capture the binding at the tap. Even reattaching the same project advances its generation.
        if (filesFor != null && filesFor != project) return@let
        MaterialTheme(colorScheme = toolControlScheme()) {
            HostToolDestination(page, vm, chat, catalog?.getOrNull(), environment,
                onSettings = { show(HostToolPage.Settings) }, project = project) {
                destination = null
                panel.refresh++
            }
        }
    }
}

/** A popover attached to the header. It does not take height from the editor or
 * change the reading position when the user moves between its two pages. */
@Composable
internal fun HeaderStatusPanel(vm: HubViewModel, panel: WorkspacePanelState, name: String?,
    connection: ConnectionInfo, anchorBottom: Float) {
    WorkspaceDestinations(vm, panel, panel.interactive) { actions ->
        QuickStatusPanel(panel, name, connection, anchorBottom, actions)
    }
}

@Composable
private fun QuickStatusPanel(panel: WorkspacePanelState, name: String?, connection: ConnectionInfo,
    anchorBottom: Float, actions: WorkspaceActions) {
    val colors = MaterialTheme.colorScheme
    val fill = colors.surfaceContainerHighest
    val edge = colors.outlineVariant
    val density = LocalDensity.current
    var top by remember { mutableFloatStateOf(0f) }
    if (panel.expanded) ChatModelPickerBack(panel::close)
    Box(Modifier.fillMaxSize().onGloballyPositioned { top = it.positionInRoot().y }
        .padding(top = with(density) { (anchorBottom - top).coerceAtLeast(0f).toDp() } + 6.dp,
            start = 10.dp, end = 10.dp, bottom = 6.dp), contentAlignment = Alignment.TopCenter) {
        val shape = RoundedCornerShape(20.dp)
        Surface(Modifier.widthIn(max = 440.dp).fillMaxWidth().graphicsLayer { alpha = panel.surfaceAlpha }
            .border(.67.dp, edge, shape), shape = shape, color = fill, shadowElevation = 5.dp) {
            Column(Modifier.fillMaxWidth()) {
                StatusHeading(panel, name, connection)
                WorkspaceSettings(panel, panel.pager, connection, fill) {
                    QuickActions(actions)
                }
            }
        }
    }
}

@Composable
private fun WorkspaceSettings(panel: WorkspacePanelState, pager: PagerState, connection: ConnectionInfo,
    fill: Color, actions: @Composable () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val surface = if (colors.darkChatPanel) fill else colors.surfaceContainerHigh
    val title = stringResource(if (pager.currentPage == 0) R.string.panel_workspace else R.string.status_connection)
    val interactive = panel.interactive
    Box(panel.statusSurface(Modifier.fillMaxWidth()).clipToBounds()
        .layout { child, limits ->
            val content = child.measure(limits)
            layout(content.width, panel.reveal(content.height)) { content.place(0, 0) }
        }.testTag("workspace-page")
        .semantics { paneTitle = title }) {
        HorizontalPager(pager, Modifier.fillMaxWidth().testTag("status-pages"),
            userScrollEnabled = panel.expanded, verticalAlignment = Alignment.Top) { page ->
            Surface(Modifier.fillMaxWidth().padding(start = 6.dp, end = 6.dp, bottom = 6.dp),
                shape = RoundedCornerShape(12.dp), color = surface) {
                val scroll = rememberScrollState()
                val tag = if (page == 0) "chat-tools-section:workspace" else "connection-page"
                PanelViewport(Modifier.fillMaxWidth(),
                    surface, { scroll.value }, acceptingInput = interactive) {
                    Column(Modifier.fillMaxWidth().testTag(tag)
                        .verticalScroll(scroll, enabled = interactive && scroll.maxValue > 0)
                        .pullStatusPanel(panel, enabled = scroll.maxValue == 0)
                        .padding(vertical = 3.dp)) {
                        if (page == 0) {
                            actions()
                            UnavailablePermission(R.string.panel_network_access, compact = true)
                            UnavailablePermission(R.string.panel_http_secrets, compact = true)
                        } else ConnectionDetails(connection)
                    }
                }
            }
        }
    }
}

@Composable
private fun QuickActions(actions: WorkspaceActions) {
    Row(Modifier.fillMaxWidth().heightIn(min = 36.dp).padding(start = 12.dp, end = 5.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(if (actions.selected) R.string.status_switch else R.string.panel_choose),
            Modifier.weight(1f).testTag("panel-action:Environment").keepToolEditorFocus()
                .clickable(enabled = actions.enabled(HostToolPage.Environment), role = Role.Button) { actions.show(HostToolPage.Environment) }
                .padding(vertical = 8.dp),
            maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 13.sp, lineHeight = 20.sp)
        @Composable fun button(page: HostToolPage, icon: Int) {
            InlinePanelAction(stringResource(page.label), icon, actions.enabled(page), page.name) { actions.show(page) }
        }
        button(HostToolPage.Settings, R.drawable.lucide_settings2)
        button(HostToolPage.Files, R.drawable.lucide_folder_open)
        button(HostToolPage.Terminal, R.drawable.lucide_terminal)
    }
}
