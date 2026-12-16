package io.hydrion.hub.ui.chrome

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import java.time.ZoneId
import kotlin.math.abs
import io.hydrion.hub.R
import kotlin.math.roundToInt

/** The regular chat history provides ordered phases, without comparable start/end pairs for every phase. */
internal data class TurnAxisBands(val colors: List<Color>, val completed: Boolean)

private fun DrawScope.drawTurnBands(bands: TurnAxisBands, x: Float, top: Float, bottom: Float, gap: Float = 0f) {
    val width = 4.dp.toPx()
    var y = top
    for ((i, ink) in bands.colors.withIndex()) {
        val end = if (i == bands.colors.lastIndex) bottom + gap else
            (top + (bottom - top) * (i + 1) / bands.colors.size).roundToInt().toFloat().coerceIn(top, bottom)
        if (end > y) drawRect(ink, Offset(x - width / 2, y), Size(width, end - y))
        y = end
    }
}

private fun DrawScope.tick(x: Float, y: Float, solid: Boolean, ink: Color) {
    val left = x - 6.dp.toPx()
    val unit = 1.dp.toPx()
    if (solid) drawRect(ink, Offset(left, y), Size(12 * unit, unit))
    else for (i in 0..2) drawRect(ink, Offset(left + 4.5f * i * unit, y), Size(3 * unit, unit))
}

internal fun Modifier.localTurnAxis(bands: TurnAxisBands, first: Boolean, last: Boolean, ink: Color) = drawBehind {
    val x = if (layoutDirection == LayoutDirection.Ltr) 8.dp.toPx() else size.width - 8.dp.toPx()
    val gap = if (last) 0f else 12.dp.roundToPx().toFloat()
    val bottom = (size.height - gap).coerceAtLeast(0f)
    drawTurnBands(bands, x, 0f, bottom, gap)
    if (first) tick(x, 0f, true, ink)
    tick(x, if (last) (bottom - 1.dp.toPx()).coerceAtLeast(0f) else bottom + gap / 2, bands.completed, ink)
}

/** Preview on down. Only a committed tap or an intentional vertical drag moves the list. */
@Composable
private fun Modifier.seekRail(threadId: String, list: LazyListState, count: Int, onHold: (RailHold?) -> Unit): Modifier {
    var lastIndex by remember(threadId, list, count) { mutableIntStateOf(-1) }
    fun index(fraction: Float) = (fraction.toDouble() * count).toInt().coerceIn(0, count - 1)
    fun seek(target: Int) {
        if (target != lastIndex) {
            list.requestScrollToItem(target)
            lastIndex = target
        }
    }
    return railPointer(threadId, count, onPoint = { fraction, moving ->
        val target = index(fraction)
        onHold(RailHold(target, fraction))
        if (moving) seek(target)
    }, onFinish = { fraction ->
        if (fraction != null) seek(index(fraction))
        lastIndex = -1
        onHold(null)
    })
}

/** A down previews. A horizontal exit or OS cancellation is never a committed seek. */
@Composable
internal fun Modifier.railPointer(threadId: String, identity: Any, edgeInset: Dp = 1.dp,
    onPoint: (Float, Boolean) -> Unit, onFinish: (Float?) -> Unit): Modifier {
    val point by rememberUpdatedState(onPoint)
    val finish by rememberUpdatedState(onFinish)
    val edge by rememberUpdatedState(edgeInset)
    return pointerInput(threadId, identity) {
        awaitEachGesture {
            val down = awaitFirstDown()
            if (down.position.x !in 0f..size.width.toFloat() || down.position.y !in 0f..size.height.toFloat())
                return@awaitEachGesture
            fun fraction(y: Float) = when {
                y <= edge.toPx() -> 0f
                y >= size.height - edge.toPx() -> 1f
                else -> y / size.height.coerceAtLeast(1)
            }
            var committed: Float? = null
            var dragging = false
            point(fraction(down.position.y), false)
            try {
                while (true) {
                    val event = awaitPointerEvent()
                    val move = event.changes.firstOrNull { it.id == down.id } ?: break
                    if (move.isConsumed || event.changes.count { it.pressed } > 1) break
                    val delta = move.position - down.position
                    if (!dragging && abs(delta.x) > viewConfiguration.touchSlop && abs(delta.x) > abs(delta.y)) break
                    if (abs(delta.y) > viewConfiguration.touchSlop) dragging = true
                    val target = fraction(move.position.y)
                    if (!move.pressed) {
                        committed = target
                        move.consume()
                        break
                    }
                    point(target, dragging)
                    if (dragging) move.consume()
                }
            } finally {
                finish(committed)
            }
        }
    }
}

internal data class RailHold(val index: Int, val fraction: Float)

@Composable
private fun WholeThreadRail(count: Int, at: (Int) -> TurnAxisBands, list: LazyListState, ink: Color, modifier: Modifier) {
    Box(modifier) {
        Canvas(Modifier.matchParentSize().graphicsLayer()) {
            if (count == 0 || size.height < 1f) return@Canvas
            val height = size.height
            val x = center.x
            val slot = height / count
            // Subpixel turns cannot each paint a separate row. Sample at pixel centers, using the same
            // ordinal coordinates as the gesture. Avoid replaying thousands of invisible event bands.
            if (slot < 1f) {
                for (pixel in 0 until height.toInt()) {
                    val position = (pixel + .5) * count / height
                    val index = position.toInt().coerceIn(0, count - 1)
                    val colors = at(index).colors
                    val phase = ((position - index) * colors.size).toInt().coerceIn(colors.indices)
                    drawRect(colors[phase], Offset(x - 2.dp.toPx(), pixel.toFloat()), Size(4.dp.toPx(), 1f))
                }
            } else {
                for (i in 0 until count) {
                    val top = (height * i / count).roundToInt().toFloat()
                    val end = (height * (i + 1) / count).roundToInt().toFloat()
                    val band = at(i)
                    drawTurnBands(band, x, top, end)
                    if (i < count - 1 && slot >= 2.dp.toPx()) tick(x, end - 1.dp.toPx(), band.completed, ink)
                }
            }
            tick(x, 0f, true, ink)
            tick(x, height - 1.dp.toPx(), at(count - 1).completed, ink)
        }
        Canvas(Modifier.matchParentSize()) {
            if (count == 0 || size.height < 1f) return@Canvas
            val height = size.height
            val slot = height / count
            val layout = list.layoutInfo
            val first = layout.visibleItemsInfo.firstOrNull() ?: return@Canvas
            val last = layout.visibleItemsInfo.last()
            fun fraction(px: Int, start: Int, length: Int) = ((px - start).toFloat() / length.coerceAtLeast(1)).coerceIn(0f, 1f)
            val from = slot * (first.index + fraction(layout.viewportStartOffset, first.offset, first.size))
            val to = slot * (last.index + fraction(layout.viewportEndOffset, last.offset, last.size))
            val markerX = center.x + (if (layoutDirection == LayoutDirection.Ltr) 8 else -10).dp.toPx()
            drawRect(ink, Offset(markerX, from.coerceIn(0f, (height - 1f))), Size(2.dp.toPx(), (to - from).coerceAtLeast(1f)))
        }
    }
}

@Composable
internal fun TimelineAxisLayout(threadId: String, list: LazyListState, count: Int, at: (Int) -> TurnAxisBands,
    timeAt: (Int) -> Long?, zone: ZoneId, content: @Composable (full: Boolean) -> Unit) {
    var held by remember(threadId, count) { mutableStateOf<RailHold?>(null) }
    Box(Modifier.fillMaxSize()) {
        content(held != null)
        if (count > 0) {
            val strip = Modifier.align(Alignment.CenterStart).padding(start = 8.dp).width(32.dp).fillMaxHeight()
            // Keep the input node mounted while the representation underneath the finger changes.
            if (held != null) WholeThreadRail(count, at, list, MaterialTheme.colorScheme.onSurface, strip)
            RailDateOverlay(held, count, timeAt, zone, Modifier.matchParentSize())
            Spacer(strip.testTag("timeline-rail").railNavigation(list, count).seekRail(threadId, list, count) { held = it })
        }
    }
}

@Composable
private fun Modifier.railNavigation(list: LazyListState, count: Int): Modifier {
    val rail = stringResource(R.string.timeline_rail_navigation)
    val first = stringResource(R.string.timeline_rail_first)
    val last = stringResource(R.string.timeline_rail_last)
    return semantics {
        contentDescription = rail
        if (count > 1) {
            progressBarRangeInfo = ProgressBarRangeInfo((list.firstVisibleItemIndex + 1).toFloat(), 1f..count.toFloat(), count - 2)
            setProgress { value ->
                list.requestScrollToItem(value.roundToInt().coerceIn(1, count) - 1)
                true
            }
            customActions = listOf(
                CustomAccessibilityAction(first) { list.requestScrollToItem(0); true },
                CustomAccessibilityAction(last) { list.requestScrollToItem(count - 1); true }
            )
        }
    }
}
