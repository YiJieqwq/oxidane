package io.hydrion.hub.ui.composer

import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.hydrion.hub.R
import io.hydrion.hub.ui.PageIndicator
import io.hydrion.hub.ui.behindToolsPage
import io.hydrion.hub.ui.chrome.ChatHeaderLayout
import io.hydrion.hub.ui.messages.LocalMessageStyle
import io.hydrion.hub.ui.messages.MessageTone
import kotlinx.coroutines.launch
import kotlin.math.abs

private fun Density.releasePanel(panel: WorkspacePanelState, velocityY: Float) {
    panel.settle(velocityY, 700.dp.toPx(), 42.dp.toPx())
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
                // Both points use this frame's local coordinates, even as the panel moves.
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
                    pull(motion.y)
                } else pull(delta.y)
            }
        } finally {
            if (closingPointer == down.id) close()
        }
    }
}

@Composable
internal fun Modifier.pullStatusPanel(panel: WorkspacePanelState, enabled: Boolean = true,
    onStart: () -> Unit = {}): Modifier {
    val density = LocalDensity.current
    return draggable(rememberDraggableState { panel.pull(it) }, Orientation.Vertical, enabled = enabled,
        onDragStarted = { onStart() },
        onDragStopped = { velocity -> density.releasePanel(panel, velocity) })
}

// A held press can still turn into a pull. Resolve the shortcut on release so the
// quick panel never jumps to its end while the user is preparing to drag.
@Composable
private fun Modifier.holdForQuickPanel(label: String, peek: () -> Unit): Modifier {
    val onPeek by rememberUpdatedState(peek)
    return semantics { onLongClick(label) { onPeek(); true } }.pointerInput(Unit) {
        awaitEachGesture {
            val down = awaitFirstDown(pass = PointerEventPass.Initial)
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val point = event.changes.singleOrNull() ?: break
                if (point.id != down.id || point.isConsumed ||
                    (point.position - down.position).getDistance() > viewConfiguration.touchSlop) break
                if (!point.pressed) {
                    if (event.type == PointerEventType.Release &&
                        point.uptimeMillis - down.uptimeMillis >= viewConfiguration.longPressTimeoutMillis) {
                        point.consume()
                        onPeek()
                    }
                    break
                }
            }
        }
    }
}

/** Tap for the full profile. Long press or pull for a quick look above the live editor. */
@Composable
internal fun HeaderStatus(name: String?, ready: Boolean?, connection: ConnectionInfo,
    panel: WorkspacePanelState, room: Dp, onProfile: ((Int) -> Unit)? = null, onEnter: () -> Unit) {
    val label = name ?: stringResource(R.string.panel_unbound)
    val work = stringResource(R.string.panel_work)
    val status = ready?.let { stringResource(if (it) R.string.workspace_ready else R.string.workspace_error) }
    val network = stringResource(R.string.status_connection)
    val link = stringResource(connection.state.label)
    val style = LocalMessageStyle.current
    val ink = when {
        style.tone != MessageTone.Dark -> if (style.blueGlassHeader) Color(0xFF405F7B) else Color(0xFF555B63)
        style.blueGlassHeader -> Color(0xFFA6B6C7)
        else -> Color(0xFFB1B2B6)
    }
    @Composable fun Modifier.target(page: Int): Modifier {
        val peek = {
            onEnter()
            if (panel.expanded && panel.pager.currentPage == page) panel.close() else panel.open(page)
        }
        return keepToolEditorFocus().pullStatusPanel(panel) { onEnter(); panel.startAt(page) }
            .holdForQuickPanel(if (page == 0) work else network, peek)
            .clickable(role = Role.Button) {
                if (onProfile == null || panel.active) peek() else {
                    onEnter()
                    onProfile(page)
                }
            }
    }
    val measurer = rememberTextMeasurer()
    val compact = room < ChatHeaderLayout.CompactTextWidth
    val detail = LocalTextStyle.current.copy(fontSize = 11.5.sp, lineHeight = 15.sp, letterSpacing = 0.sp)
    val density = LocalDensity.current
    fun textWidth(text: String) = with(density) {
        measurer.measure(text, style = detail, maxLines = 1).size.width.toDp()
    }
    // Show the state at a glance. The protocol stays in the accessible label and connection page.
    // Keep the rounding allowance in the connection target, including when
    // the title capsule wraps its contents instead of filling the entire row.
    val allowance = minOf(2.dp, room)
    val budget = room - allowance
    val minTarget = minOf(44.dp, budget / 2)
    // Split the gutter across the two touch targets. The glyphs add their own side bearings.
    val halfGap = 2.25.dp
    val iconSpace = StatusIconSize + StatusLabelGap
    val visibleName = if (name == null && textWidth(label) + iconSpace + halfGap > budget * .55f)
        stringResource(R.string.header_unbound_short) else label
    val nameWidth = textWidth(visibleName) + iconSpace + halfGap
    val caption = when {
        !compact && nameWidth + iconSpace + halfGap + textWidth(link) <= budget -> link
        connection.state == LinkState.Local -> stringResource(R.string.header_local_short)
        connection.state == LinkState.Pending -> stringResource(R.string.header_pending_short)
        connection.state == LinkState.Closed -> stringResource(R.string.header_closed_short)
        else -> link
    }
    // Hand unused space back to long environment names after reserving the current state.
    val linkWidth = maxOf(minTarget, iconSpace + halfGap + textWidth(caption))
    val maxName = (budget - linkWidth).coerceAtLeast(minTarget)
    CompositionLocalProvider(LocalContentColor provides ink, LocalTextStyle provides detail) {
        Row(panel.statusSurface(Modifier.fillMaxWidth().testTag("header-status")),
            verticalAlignment = Alignment.CenterVertically) {
            WorkspaceLabel(visibleName, ready,
                Modifier.widthIn(min = minTarget, max = maxName)
                    .testTag("status-environment").target(0).semantics {
                        contentDescription = "$work, $label"
                        if (status != null) stateDescription = status
                    }.padding(end = halfGap))
            ConnectionLabel(connection, caption, Modifier.weight(1f).widthIn(min = linkWidth + allowance).testTag("status-network")
                .target(1).semantics { contentDescription = "$network, ${connection.mode}"; stateDescription = link }
                .padding(start = halfGap))
        }
    }
}

@Composable
internal fun StatusHeading(panel: WorkspacePanelState, name: String?, connection: ConnectionInfo) {
    val pager = panel.pager
    val page = pager.currentPage
    val label = if (page == 0) name ?: stringResource(R.string.panel_unbound) else connection.mode
    val other = stringResource(if (page == 0) R.string.status_connection else R.string.panel_work)
    val direction = if (LocalLayoutDirection.current == LayoutDirection.Rtl) 1f else -1f
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val open = panel.interactive
    val horizontal = rememberDraggableState { pager.dispatchRawDelta(it * direction) }
    Box(panel.statusSurface(Modifier.fillMaxWidth().padding(horizontal = 2.dp).testTag("status-heading")).keepToolEditorFocus()
        .pullStatusPanel(panel)
        .draggable(horizontal, Orientation.Horizontal, enabled = open, onDragStopped = { velocity ->
            val target = if (abs(velocity) > with(density) { 700.dp.toPx() })
                (if (velocity * direction > 0f) 1 else 0) else pager.currentPage
            pager.animateScrollToPage(target)
        }).semantics { collapse { panel.close(); true } }, contentAlignment = Alignment.Center) {
        Text(label, Modifier.padding(horizontal = 50.dp).testTag("status-title"),
            maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 14.sp, lineHeight = 19.sp)
        Row(Modifier.fillMaxWidth().behindToolsPage(!open),
            horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(44.dp, 38.dp).testTag("status-back").keepToolEditorFocus()
                .clip(CircleShape).clickable(enabled = open, role = Role.Button) { panel.close() },
                contentAlignment = Alignment.Center) {
                Icon(Icons.AutoMirrored.Outlined.ArrowBack, stringResource(R.string.status_close), Modifier.size(18.dp))
            }
            PageIndicator("status-indicator", other, (-pager.getOffsetDistanceInPages(0)).coerceIn(0f, 1f),
                Modifier.size(46.dp, 38.dp)) {
                if (panel.interactive) scope.launch { pager.animateScrollToPage(1 - page) }
            }
        }
    }
}
