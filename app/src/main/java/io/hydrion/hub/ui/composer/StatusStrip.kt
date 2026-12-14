package io.hydrion.hub.ui.composer

import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp as lerpColor
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import io.hydrion.hub.R
import io.hydrion.hub.ui.PageIndicator
import io.hydrion.hub.ui.behindToolsPage
import io.hydrion.hub.ui.theme.HubStyle
import io.hydrion.hub.ui.messages.LocalMessageStyle
import io.hydrion.hub.ui.messages.timelineScheme
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

private const val EnvironmentShare = .55f

private fun Density.releasePanel(panel: WorkspacePanelState, velocityY: Float) {
    panel.settle(-velocityY, 700.dp.toPx(), 42.dp.toPx())
}

// During close the controls are inert. Pin the surface on down, before touch slop,
// and let a tap, cancellation or a second finger resume the interrupted close.
internal fun WorkspacePanelState.statusSurface(modifier: Modifier): Modifier = touches.card(modifier).pointerInput(this) {
    awaitEachGesture {
        val down = awaitFirstDown(pass = PointerEventPass.Initial)
        // Compose routes a second finger on the other surface as a separate first down.
        if (closingPointer != null) {
            down.consume()
            close()
            return@awaitEachGesture
        }
        if (!catchClose(down.id)) return@awaitEachGesture
        down.consume()
        var motion = Offset.Zero
        val velocity = VelocityTracker()
        velocity.addPointerInputChange(down)
        var dragging = false
        try {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val point = event.changes.singleOrNull() ?: break
                if (closingPointer != down.id || point.id != down.id || point.isConsumed) break
                // Both points use this frame's local coordinates, even as the strip moves.
                val delta = point.positionChange()
                motion += delta
                velocity.addPointerInputChange(point)
                point.consume()
                if (!point.pressed) {
                    if (dragging && event.type == PointerEventType.Release)
                        releasePanel(this@statusSurface, velocity.calculateVelocity().y)
                    break
                }
                if (!dragging) {
                    if (motion.getDistance() <= viewConfiguration.touchSlop) continue
                    if (abs(motion.x) >= abs(motion.y)) break
                    dragging = true
                    pull(-motion.y)
                } else pull(-delta.y)
            }
        } finally {
            if (closingPointer == down.id) close()
        }
    }
}

@Composable
internal fun Modifier.pullStatusPanel(panel: WorkspacePanelState, enabled: Boolean = true,
    onStart: (Float) -> Unit = {}): Modifier {
    val density = LocalDensity.current
    return draggable(rememberDraggableState { panel.pull(-it) }, Orientation.Vertical, enabled = enabled,
        onDragStarted = { onStart(it.x) },
        onDragStopped = { velocity -> density.releasePanel(panel, velocity) })
}

@Composable
internal fun StatusStrip(name: String?, ready: Boolean?, connection: ConnectionInfo,
    panel: WorkspacePanelState, pager: PagerState?, fill: Color, input: Modifier) {
    val colors = MaterialTheme.colorScheme
    val label = name ?: stringResource(R.string.panel_unbound)
    val work = stringResource(R.string.panel_work)
    val status = ready?.let { stringResource(if (it) R.string.workspace_ready else R.string.workspace_error) }
    val network = stringResource(R.string.status_connection)
    val link = stringResource(connection.state.label)
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val direction = if (rtl) 1f else -1f
    val scope = rememberCoroutineScope()
    val open = panel.interactive
    val density = LocalDensity.current
    val width = remember { mutableIntStateOf(0) }
    val page = pager?.currentPage ?: 0
    val fraction = pager?.let { (-it.getOffsetDistanceInPages(0)).coerceIn(0f, 1f) } ?: 0f
    // Keep the initial contact, the live drag and the tap boundary on the same split.
    val horizontal = rememberDraggableState { pager?.dispatchRawDelta(it * direction) }
    val reveal = panel.progress
    val restingInk = if (colors.darkChatPanel) Color(0xFF9C9FA6) else timelineScheme(LocalMessageStyle.current.tone).onSurfaceVariant
    val panelInk = if (colors.darkChatPanel) HubStyle.DarkChatInk else colors.onSurface
    Surface(modifier = Modifier.fillMaxWidth().padding(horizontal = StripInset).then(input).padding(bottom = StripOverlap),
        color = fill.copy(alpha = panel.surfaceAlpha), contentColor = lerpColor(restingInk, panelInk, reveal),
        shape = RoundedCornerShape(topStart = 14.dp, topEnd = 14.dp)) {
        Box(Modifier.fillMaxWidth().heightIn(min = EnvironmentStripHeight)
            .testTag("composer-environment").keepToolEditorFocus()
            .onSizeChanged { width.intValue = it.width }
            .pullStatusPanel(panel) { x ->
                val origin = if (rtl) width.intValue - x else x
                panel.startAt(if (origin < width.intValue * EnvironmentShare) 0 else 1)
            }
            .draggable(horizontal, Orientation.Horizontal, enabled = open, onDragStopped = { velocity ->
                if (pager != null) {
                    val target = if (abs(velocity) > with(density) { 700.dp.toPx() })
                        (if (velocity * direction > 0f) 1 else 0) else pager.currentPage
                    pager.animateScrollToPage(target)
                }
            })
            .semantics {
                if (page == 0) {
                    contentDescription = "$work, $label"
                    if (status != null) stateDescription = status
                } else {
                    contentDescription = "$network, ${connection.mode}"
                    stateDescription = link
                }
                if (panel.expanded) collapse { panel.close(); true }
                else expand { panel.open(); true }
            }, contentAlignment = Alignment.Center) {
            SlidingLabels(panel, fraction, label, ready, connection)
            if (pager == null) {
                Row(Modifier.matchParentSize()) {
                    Box(Modifier.weight(EnvironmentShare).fillMaxHeight().testTag("status-environment")
                        .keepToolEditorFocus().clickable(role = Role.Button) { panel.open(0) }
                        .semantics {
                            contentDescription = "$work, $label"
                            if (status != null) stateDescription = status
                        })
                    Box(Modifier.weight(1f - EnvironmentShare).fillMaxHeight().testTag("status-network")
                        .keepToolEditorFocus().clickable(role = Role.Button) { panel.open(1) }
                        .semantics { contentDescription = "$network, ${connection.mode}"; stateDescription = link })
                }
            } else {
                Row(Modifier.matchParentSize().behindToolsPage(!open).graphicsLayer {
                    alpha = ((panel.progress - .45f) / .55f).coerceIn(0f, 1f)
                }, horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(44.dp, EnvironmentStripHeight).testTag("status-back").keepToolEditorFocus()
                        .clip(CircleShape).clickable(enabled = open, role = Role.Button) { panel.close() },
                        contentAlignment = Alignment.Center) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, stringResource(R.string.status_close), Modifier.size(18.dp))
                    }
                    PageIndicator("status-indicator", if (page == 0) network else work, fraction,
                        Modifier.size(46.dp, EnvironmentStripHeight)) {
                        if (panel.interactive) scope.launch { pager.animateScrollToPage(1 - page) }
                    }
                }
            }
        }
    }
}

/** Reposition the actual label as a single unit. A long name can grow into the centre,
 * but never into the back button or the page switch. Hidden labels have no hit boxes. */
@Composable
private fun SlidingLabels(panel: WorkspacePanelState, page: Float, label: String, ready: Boolean?, info: ConnectionInfo) {
    Layout(content = {
        WorkspaceLabel(label, ready, Modifier.testTag("workspace-label"))
        ConnectionLabel(info, Modifier.testTag("connection-label"))
    }, modifier = Modifier.fillMaxWidth().clipToBounds().clearAndSetSemantics { }) { children, limits ->
        val width = limits.maxWidth
        val reveal = panel.progress
        // Vacate the opposite side before expanding a long name into that space.
        val travel = ((reveal - .22f) / .78f).coerceIn(0f, 1f)
        val split = (width * EnvironmentShare).roundToInt()
        val inset = 6.dp.roundToPx()
        val safeWidth = (width - 2 * 48.dp.roundToPx()).coerceAtLeast(0)
        val content = children.mapIndexed { index, child ->
            val room = (if (index == 0) split else width - split) - inset - 3.dp.roundToPx()
            child.measure(limits.copy(minWidth = 0, maxWidth = lerp(room.coerceAtLeast(0), safeWidth, travel)))
        }
        val height = content.maxOf { it.height }
        layout(width, height) {
            content.forEachIndexed { index, child ->
                // Move the outgoing caption clear before the next one occupies the centre.
                val offPage = (abs(index - page) * 2f).coerceAtMost(1f)
                val opacity = 1f - offPage * (reveal * 4.55f).coerceAtMost(1f)
                if (opacity > 0f) {
                    val side = if (index == 0) inset else width - inset - child.width
                    val middle = (width - child.width) / 2
                    val drift = (index - page) * 22.dp.toPx() * reveal
                    val x = lerp(side, middle, travel) + drift.roundToInt()
                    child.placeRelativeWithLayer(x, (height - child.height) / 2) { alpha = opacity }
                }
            }
        }
    }
}
