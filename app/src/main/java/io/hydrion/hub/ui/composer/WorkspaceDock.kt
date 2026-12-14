package io.hydrion.hub.ui.composer

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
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
import androidx.compose.ui.platform.LocalWindowInfo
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
import io.hydrion.hub.provider.ChatModelPickerBack
import io.hydrion.hub.provider.EffortCardTouches
import io.hydrion.hub.runtime.ProotPreparation
import io.hydrion.hub.ui.behindToolsPage
import io.hydrion.hub.ui.theme.HubStyle
import kotlin.math.abs
import kotlin.math.roundToInt

internal val EnvironmentStripHeight = 36.dp
internal val StripOverlap = 10.dp
internal val StripInset = 10.dp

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
    val touches = EffortCardTouches()
    private val clock = PanelTravelClock()
    // The first pull can precede measurement. Publish the measured travel so a held
    // finger updates the editor width and label ink without another pointer event.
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

    // Bring up the strip and the clipped settings as a single surface by the first row.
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

    // Only interrupt an existing close. A settled strip keeps its normal click/drag arbitration.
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

    var initialPage by mutableIntStateOf(0)
        private set
    fun startAt(page: Int) { if (!active) initialPage = page }
    fun open(page: Int = 0) { startAt(page); request(true) }
    fun close() = request(false)

    // The picker covers the strip before its normal close animation ends.
    // Finish that close while hidden so reversing the picker cannot expose stale rows.
    fun finishCoveredClose() {
        if (expanded || clock.held || clock.atStart) return
        clock.seek(0f)
        clock.release()
        revision++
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

/** The existing editor (or picker) keeps its full measurement and focus throughout a drag.
 * A short window can move it down behind the keyboard instead of crushing the settings list. */
@Composable
internal fun WorkspaceDock(vm: HubViewModel, panel: WorkspacePanelState, name: String?, connection: ConnectionInfo,
    modifier: Modifier, stripInput: Modifier, coveringPanel: PanelTravelClock?,
    pickerCover: Float, extraInset: Dp, editor: @Composable () -> Unit) {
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
    val catalog = if (active) panelData(store to revision, refresh) { store.catalog() } else null
    val environment = catalog?.getOrNull()?.environments?.find { it.id == chat.environmentId }
    val available = load == WorkspaceLoad.Ready
    var destination by remember(chat.id, chat.assistantId, chat.environmentId, active) {
        mutableStateOf<HostToolPage?>(null)
    }
    // The pager can retain its first callback across a rebind. Capture the actual
    // destination state for this binding, not an equal reference to a local function.
    val show: (HostToolPage) -> Unit = { if (panel.interactive) destination = it }
    val pager = if (active) key(panel) { rememberPagerState(initialPage = panel.initialPage) { 2 } } else null
    val gripScale = remember { mutableFloatStateOf(1f) }
    val top = WindowInsets.statusBars
    val window = LocalWindowInfo.current
    val colors = MaterialTheme.colorScheme
    val fill = if (colors.darkChatPanel) HubStyle.DarkChatInset else colors.surfaceContainerHighest
    val stripCovered = coveringPanel != null || pickerCover > 0f
    if (active && pickerCover >= 1f) SideEffect { panel.finishCoveredClose() }
    if (active && !stripCovered) ChatModelPickerBack(panel::close)
    Layout(modifier = modifier.fillMaxWidth(), content = {
        CompositionLocalProvider(LocalGripScale provides gripScale) {
            Box(Modifier.behindToolsPage(stripCovered)) {
                StatusStrip(name, ready, connection, panel, pager, fill, if (active) panel.statusSurface(stripInput) else stripInput)
                if (stripCovered) BlockPanelTouches(Modifier.matchParentSize())
            }
            Box { editor() }
        }
        if (pager != null && pickerCover < 1f) WorkspaceSettings(panel, pager, connection, fill, pickerCover) {
            WorkspaceActions(available, canChoose = catalog != null, selected = environment != null,
                filesAllowed = !chat.panelActionsDenied, show = show)
        }
    }) { children, limits ->
        val expandedWidth = limits.maxWidth + 2 * extraInset.roundToPx().coerceAtLeast(0)
        gripScale.floatValue = limits.maxWidth.toFloat() / expandedWidth.coerceAtLeast(1)
        val overlap = StripOverlap.roundToPx()
        val handle = children[0].measure(limits)
        val fullStrip = (handle.height - overlap).coerceAtLeast(0)
        // Tools and models cover the strip as the shell grows. Measure their final
        // height without a reservation, so the travel stays constant during a drag.
        val slideUnder = (fullStrip * pickerCover).roundToInt()
        val reserved = if (coveringPanel == null) fullStrip - slideUnder else 0
        val capsule = children[1].measure(limits.copy(maxHeight = (limits.maxHeight - reserved).coerceAtLeast(0)))
        val covered = maxOf(slideUnder, coveringPanel?.let { (maxOf(fullStrip.toFloat(), it.dragTravel) * it.progress).roundToInt() } ?: 0)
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
private fun WorkspaceSettings(panel: WorkspacePanelState, pager: PagerState, connection: ConnectionInfo,
    fill: Color, pickerCover: Float, actions: @Composable () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val surface = if (colors.darkChatPanel) fill else colors.chatPanelSurface
    val title = stringResource(if (pager.currentPage == 0) R.string.panel_workspace else R.string.status_connection)
    val interactive = panel.interactive
    MaterialTheme(colorScheme = toolPanelScheme()) {
        Box(panel.statusSurface(Modifier.fillMaxWidth().padding(horizontal = StripInset)).clipToBounds()
            .graphicsLayer { alpha = panel.surfaceAlpha }.background(fill)
            .layout { child, limits ->
                val overlap = StripOverlap.roundToPx()
                val content = child.measure(limits.copy(maxHeight = (limits.maxHeight - overlap).coerceAtLeast(0)))
                // The status rows leave with their header when the floating selector takes its place.
                val revealed = minOf(panel.reveal(content.height), (content.height * (1f - pickerCover)).roundToInt())
                layout(content.width, revealed + overlap) { content.place(0, 0) }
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
}

@Composable
private fun WorkspaceActions(available: Boolean, canChoose: Boolean, selected: Boolean, filesAllowed: Boolean,
    show: (HostToolPage) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 36.dp).padding(start = 12.dp, end = 5.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(if (selected) R.string.status_switch else R.string.panel_choose),
            Modifier.weight(1f).testTag("panel-action:Environment").keepToolEditorFocus()
                .clickable(enabled = available && canChoose, role = Role.Button) { show(HostToolPage.Environment) }
                .padding(vertical = 8.dp),
            maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 13.sp, lineHeight = 20.sp)
        @Composable fun button(page: HostToolPage, icon: Int, enabled: Boolean) {
            InlinePanelAction(stringResource(page.label), icon, enabled, page.name) { show(page) }
        }
        button(HostToolPage.Settings, R.drawable.lucide_settings2, available)
        button(HostToolPage.Files, R.drawable.lucide_folder_open, available && selected && filesAllowed)
        button(HostToolPage.Terminal, R.drawable.lucide_terminal, available && selected)
    }
}
