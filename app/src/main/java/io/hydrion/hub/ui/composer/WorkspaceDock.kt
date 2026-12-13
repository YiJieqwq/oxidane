package io.hydrion.hub.ui.composer

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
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
import io.hydrion.hub.provider.ChatModelPickerBack
import io.hydrion.hub.runtime.ProotPreparation
import io.hydrion.hub.ui.behindToolsPage
import io.hydrion.hub.ui.theme.HubStyle
import kotlin.math.abs
import kotlin.math.roundToInt

internal val EnvironmentStripHeight = 36.dp
private val StripOverlap = 10.dp
private val StripInset = 10.dp

private val LocalGripScale = staticCompositionLocalOf<State<Float>?> { null }

/** Scale just the ink. A narrow editor keeps the same tap and drag targets. */
@Composable
internal fun Modifier.composerGrip(width: Dp, height: Dp): Modifier {
    val scale = LocalGripScale.current
    return size(width, height).graphicsLayer { scaleX = scale?.value ?: 1f }
}

/** The strip can be pulled from either end of the existing panel animation.
 * Keep the finger's travel in pixels until the lazily opened settings have a measured height. */
@Stable
internal class WorkspacePanelState {
    private val clock = PanelTravelClock()
    private var height = 0f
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

    fun reveal(px: Int): Int {
        height = px.toFloat()
        return (px * progress).roundToInt()
    }

    fun pull(delta: Float) {
        if (!clock.held) {
            if (progress == 0f && delta <= 0f || progress == 1f && delta >= 0f) return
            origin = progress
            distance = 0f
            clock.hold()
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
            abs(distance) >= travel -> distance > 0f
            else -> expanded
        }
        request(open)
    }

    private fun request(open: Boolean) {
        if (clock.held) clock.seek(progress)
        clock.release()
        expanded = open
        // A complete drag can arrive between two composition frames.
        revision++
    }

    fun open() = request(true)
    fun close() = request(false)
    fun toggle() = request(!expanded)

    @Composable
    fun Animate() {
        val target = expanded
        LaunchedEffect(this, revision, clock.held) {
            if (!clock.held) clock.animateTo(target) { expanded == target }
        }
    }
}

@Composable
internal fun rememberWorkspacePanel(conversationId: String): WorkspacePanelState =
    remember(conversationId) { WorkspacePanelState() }.also { it.Animate() }

/** The existing editor (or picker) keeps its full measurement and focus throughout a drag.
 * A short window can move it down behind the keyboard instead of crushing the settings list. */
@Composable
internal fun WorkspaceDock(vm: HubViewModel, panel: WorkspacePanelState, name: String?,
    modifier: Modifier, stripInput: Modifier, editorShape: Shape, coveringPanel: PanelTravelClock?,
    extraInset: Dp, editor: @Composable () -> Unit) {
    val active = panel.active
    val gripScale = remember { mutableFloatStateOf(1f) }
    val top = WindowInsets.statusBars
    val window = LocalWindowInfo.current
    val colors = MaterialTheme.colorScheme
    val fill = if (colors.darkChatPanel) HubStyle.DarkChatInset else colors.surfaceContainerHighest
    if (active) ChatModelPickerBack(panel::close)
    Layout(modifier = modifier.fillMaxWidth(), content = {
        CompositionLocalProvider(LocalGripScale provides gripScale) {
            Box(Modifier.behindToolsPage(coveringPanel != null)) {
                EnvironmentStrip(vm, name, panel, fill, stripInput)
                if (coveringPanel != null) BlockPanelTouches(Modifier.matchParentSize())
            }
            Box(Modifier.behindToolsPage(active)) {
                editor()
                if (active) Spacer(Modifier.matchParentSize().graphicsLayer { alpha = .45f * panel.progress }
                    .background(Color.Black, editorShape).clickable(remember { MutableInteractionSource() }, null) { panel.close() })
            }
        }
        if (active) WorkspaceSettings(panel, fill)
    }) { children, limits ->
        val expandedWidth = limits.maxWidth + 2 * extraInset.roundToPx().coerceAtLeast(0)
        gripScale.floatValue = limits.maxWidth.toFloat() / expandedWidth.coerceAtLeast(1)
        val overlap = StripOverlap.roundToPx()
        val handle = children[0].measure(limits)
        val fullStrip = (handle.height - overlap).coerceAtLeast(0)
        // Tools and models cover the strip as the shell grows. Measure their final
        // height without a reservation, so the travel stays constant during a drag.
        val reserved = if (coveringPanel == null) fullStrip else 0
        val capsule = children[1].measure(limits.copy(maxHeight = (limits.maxHeight - reserved).coerceAtLeast(0)))
        val covered = coveringPanel?.let { (maxOf(fullStrip.toFloat(), it.dragTravel) * it.progress).roundToInt() } ?: 0
        val strip = (fullStrip - covered).coerceIn(0, (limits.maxHeight - capsule.height).coerceAtLeast(0))
        val base = strip + capsule.height
        val topInset = maxOf(top.getTop(this) + 8.dp.roundToPx(), window.containerSize.height / 8)
        val available = (limits.maxHeight - topInset).coerceAtLeast(base)
        // Keep a normal draft docked. A taller picker can slide below the viewport,
        // leaving at least half of a short window for the scrollable settings.
        val keep = minOf(capsule.height, 216.dp.roundToPx(), (available - strip) / 2)
        val room = available - strip - keep
        val settings = children.getOrNull(2)?.measure(limits.copy(maxHeight = room + overlap))
        val slide = ((settings?.height ?: 0) - overlap).coerceAtLeast(0)
        val height = (base + slide).coerceAtMost(available)
        layout(limits.maxWidth, height) {
            if (strip > 0) handle.placeWithLayer(0, 0) { alpha = strip.toFloat() / fullStrip }
            settings?.place(0, strip)
            capsule.place(0, strip + slide)
        }
    }
}

@Composable
private fun EnvironmentStrip(vm: HubViewModel, name: String?, panel: WorkspacePanelState, fill: Color, input: Modifier) {
    val state by vm.state.collectAsStateWithLifecycle()
    val load by vm.workspaceLoad.collectAsStateWithLifecycle()
    val chat = state.current
    val store = vm.environments
    val revision by store.revision.collectAsStateWithLifecycle()
    var refresh by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { refresh++ }

    // Use the same read-only layout check as the terminal, even with the drawer shut.
    // An unbound workspace and a pending check have no verdict.
    val ready = chat.environmentId?.let { id ->
        panelData(Triple(store, id, revision), refresh) { store.prepare(id) is ProotPreparation.Ready }
            ?.getOrDefault(false)
    }
    val active = panel.active
    val interactive = panel.interactive
    val catalog = if (active) panelData(store to revision, refresh) { store.catalog() } else null
    val environment = catalog?.getOrNull()?.environments?.find { it.id == chat.environmentId }
    val available = load == WorkspaceLoad.Ready
    var destination by remember(chat.id, chat.assistantId, chat.environmentId, active) {
        mutableStateOf<HostToolPage?>(null)
    }
    fun show(page: HostToolPage) { if (panel.interactive) destination = page }
    val title = stringResource(R.string.panel_work)
    val label = name ?: stringResource(R.string.panel_unbound)
    val action = stringResource(if (panel.expanded) R.string.workspace_collapse else R.string.workspace_expand)
    val status = ready?.let { stringResource(if (it) R.string.workspace_ready else R.string.workspace_error) }
    val colors = MaterialTheme.colorScheme
    val density = LocalDensity.current
    Surface(
        modifier = input.fillMaxWidth().padding(horizontal = StripInset),
        color = fill,
        contentColor = if (colors.darkChatPanel) HubStyle.DarkChatInk else colors.onSurface,
        shape = RoundedCornerShape(topStart = 14.dp, topEnd = 14.dp),
    ) {
        Box(Modifier.padding(bottom = StripOverlap).fillMaxWidth().heightIn(min = EnvironmentStripHeight)
            .testTag("composer-environment").keepToolEditorFocus()
            .draggable(rememberDraggableState { panel.pull(-it) }, Orientation.Vertical,
                onDragStopped = { velocity -> with(density) { panel.settle(-velocity, 700.dp.toPx(), 42.dp.toPx()) } })
            .clickable(onClickLabel = action, role = Role.Button) { panel.toggle() }
            .semantics {
                contentDescription = "$title, $label"
                if (status != null) stateDescription = status
                if (panel.expanded) collapse(action) { panel.close(); true }
                else expand(action) { panel.open(); true }
            }) {
            Row(Modifier.align(Alignment.CenterStart).padding(start = 12.dp, end = 6.dp, top = 6.dp)
                .heightIn(min = 30.dp), verticalAlignment = Alignment.CenterVertically) {
                val choose = if (interactive) Modifier.testTag("panel-action:Environment").keepToolEditorFocus()
                    .clickable(enabled = available && catalog != null, role = Role.Button,
                        onClickLabel = stringResource(R.string.panel_choose)) { show(HostToolPage.Environment) }
                else Modifier.clearAndSetSemantics { }
                Box(Modifier.weight(1f).padding(end = 4.dp)) {
                    WorkspaceLabel(label, ready, choose)
                }
                if (active) {
                    Row(Modifier.behindToolsPage(!interactive).clipToBounds().layout { child, limits ->
                        val controls = child.measure(limits)
                        // Make room beside long labels before the icons appear. All three
                        // controls fade in at their final x positions, including in RTL.
                        val width = (controls.width * minOf(1f, 4f * panel.progress)).roundToInt()
                        layout(width, controls.height) { controls.placeRelative(0, 0) }
                    }.graphicsLayer {
                        alpha = ((panel.progress - .25f) / .75f).coerceIn(0f, 1f)
                        translationY = 4.dp.toPx() * (1f - alpha)
                    }) {
                        @Composable fun button(page: HostToolPage, icon: Int, enabled: Boolean) {
                            InlinePanelAction(stringResource(page.label), icon, enabled, page.name) { show(page) }
                        }
                        button(HostToolPage.Settings, R.drawable.lucide_settings2, available)
                        button(HostToolPage.Files, R.drawable.lucide_folder_open, available && environment != null && !chat.panelActionsDenied)
                        button(HostToolPage.Terminal, R.drawable.lucide_terminal, available && environment != null)
                    }
                }
            }
            // The name and shortcuts have expanded touch targets. A tap directly on
            // the grip must still toggle the drawer even when the name is ellipsized.
            Box(Modifier.align(Alignment.TopCenter).size(48.dp, 12.dp).keepToolEditorFocus()
                .clearAndSetSemantics { }
                .clickable(remember { MutableInteractionSource() }, null) { panel.toggle() },
                contentAlignment = Alignment.Center) {
                Spacer(Modifier.composerGrip(30.dp, 3.dp).testTag("workspace-grip")
                    .background(LocalContentColor.current.copy(alpha = .5f), RoundedCornerShape(2.dp)))
            }
        }
    }
    destination?.let { page ->
        MaterialTheme(colorScheme = toolControlScheme()) {
            HostToolDestination(page, vm, chat, catalog?.getOrNull(), environment,
                onSettings = { show(HostToolPage.Settings) }) {
                destination = null
                refresh++
            }
        }
    }
}

@Composable
internal fun WorkspaceLabel(label: String, ready: Boolean?, modifier: Modifier = Modifier) {
    Row(modifier.heightIn(min = 30.dp), horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Icon(painterResource(R.drawable.ic_header_environment), null, Modifier.size(16.dp))
        Text(label, Modifier.weight(1f, fill = false), fontSize = 13.sp, lineHeight = 18.sp,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (ready != null) {
            val lightInk = LocalContentColor.current.luminance() > .5f
            val color = if (ready) {
                if (lightInk) Color(0xFF73C878) else Color(0xFF23652D)
            } else if (lightInk) Color(0xFFFF7474) else Color(0xFFBA1A1A)
            Spacer(Modifier.size(6.dp).testTag("workspace-status").background(color, CircleShape))
        }
    }
}

@Composable
private fun WorkspaceSettings(panel: WorkspacePanelState, fill: Color) {
    val colors = MaterialTheme.colorScheme
    val surface = if (colors.darkChatPanel) HubStyle.DarkWorkspaceOptions else colors.chatPanelSurface
    val scheme = toolPanelScheme()
    val scroll = rememberScrollState()
    val title = stringResource(R.string.panel_workspace)
    val interactive = panel.interactive
    MaterialTheme(colorScheme = scheme) {
        Box(Modifier.fillMaxWidth().padding(horizontal = StripInset).clipToBounds().background(fill)
            .layout { child, limits ->
                val overlap = StripOverlap.roundToPx()
                val content = child.measure(limits.copy(maxHeight = limits.maxHeight - overlap))
                layout(content.width, panel.reveal(content.height) + overlap) { content.place(0, 0) }
            }.testTag("workspace-page")
            .semantics { paneTitle = title }.padding(start = 6.dp, end = 6.dp, bottom = 6.dp)) {
            Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp), color = surface) {
                PanelViewport(Modifier.fillMaxWidth(), surface, { scroll.value }, acceptingInput = interactive) {
                    Column(Modifier.testTag("chat-tools-section:workspace").verticalScroll(scroll, enabled = interactive)
                        .padding(vertical = 3.dp)) {
                        UnavailablePermission(R.string.panel_network_access, compact = true)
                        UnavailablePermission(R.string.panel_http_secrets, compact = true)
                    }
                }
            }
        }
    }
}
