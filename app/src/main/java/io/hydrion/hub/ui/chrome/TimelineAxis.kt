package io.hydrion.hub.ui.chrome

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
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
import androidx.compose.ui.unit.dp
import java.time.ZoneId
import kotlin.math.abs
import io.hydrion.hub.R
import kotlin.math.roundToInt

/** The regular chat history provides ordered phases, without comparable start/end pairs for every phase. */
internal data class TurnAxisBands(val colors: List<Color>, val completed: Boolean)

/** Both timelines use the same phase colours. The original pastels need darker ink on light surfaces. */
internal class RailInk(private val node: Color) {
    private val onLight = node.luminance() < .5f
    fun phase(color: Color): Color = if (onLight) lerp(color, node, .43f) else color
}

// Each segment stays within its interval. Shrink the split before sacrificing a short observation.
internal fun DrawScope.railSegment(x: Float, start: Float, end: Float, color: Color,
    insetStart: Boolean = false, insetEnd: Boolean = false, width: Dp = 4.dp) {
    if (end <= start) return
    val gap = minOf(1.dp.toPx(), ((end - start - 1f) / 2).coerceAtLeast(0f))
    val top = if (insetStart) start + gap else start
    val bottom = if (insetEnd) end - gap else end
    val px = width.toPx()
    val radius = minOf(px, bottom - top) / 2
    drawRoundRect(color, Offset(x - px / 2, top), Size(px, bottom - top), CornerRadius(radius))
}

internal fun DrawScope.railNode(point: Offset, radius: Float, ink: Color, complete: Boolean) {
    if (radius <= 0f) return
    if (complete) drawCircle(ink, radius, point)
    else {
        val stroke = radius * .5f
        drawCircle(ink, radius - stroke / 2, point, style = Stroke(stroke))
    }
}

private fun DrawScope.drawTurnBands(bands: TurnAxisBands, x: Float, top: Float, bottom: Float, colors: RailInk, motion: TimelineRailMotion? = null) {
    if (bottom <= top) return
    var y = top
    for ((i, ink) in bands.colors.withIndex()) {
        val end = if (i == bands.colors.lastIndex) bottom else
            (top + (bottom - top) * (i + 1) / bands.colors.size).roundToInt().toFloat().coerceIn(top, bottom)
        val color = colors.phase(ink)
        railSegment(x, y, end, motion?.fade(color) ?: color, insetStart = i > 0, insetEnd = i < bands.colors.lastIndex)
        y = end
    }
}

internal fun Modifier.localTurnAxis(bands: TurnAxisBands, first: Boolean, last: Boolean, ink: Color, motion: TimelineRailMotion) = drawBehind {
    val x = motion.side.x(size.width, 8.dp.toPx())
    val gap = if (last) 0f else 12.dp.roundToPx().toFloat()
    val bottom = (size.height - gap).coerceAtLeast(0f)
    val radius = minOf(4.dp.toPx(), bottom / 5)
    val start = if (first) radius * 2.5f else 0f
    val end = if (last) bottom - radius * 2.5f else bottom
    drawTurnBands(bands, x, start, end, RailInk(ink), motion)
    if (first) railNode(Offset(x, radius), radius, motion.fade(ink), complete = true)
    val close = if (last) bottom - radius else bottom + gap / 2
    railNode(Offset(x, close), if (last) radius else 3.dp.toPx(), motion.fade(ink), bands.completed)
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
    val motion = timelineRailMotion()
    return pointerInput(threadId, identity, motion) {
        awaitEachGesture {
            val down = awaitFirstDown()
            if (motion.moving) return@awaitEachGesture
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
    val palette = remember(ink) { RailInk(ink) }
    val page = heldRailBackground
    val positionInk = MaterialTheme.colorScheme.onPrimaryContainer
    val side = timelineRailMotion().side
    Box(modifier) {
        Canvas(Modifier.matchParentSize().graphicsLayer { clip = true }) {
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
                    drawRect(palette.phase(colors[phase]), Offset(x - 2.dp.toPx(), pixel.toFloat()), Size(4.dp.toPx(), 1f))
                }
            } else {
                for (i in 0 until count) {
                    val top = (height * i / count).roundToInt().toFloat()
                    val end = (height * (i + 1) / count).roundToInt().toFloat()
                    drawTurnBands(at(i), x, top, end, palette)
                }
            }
            fun stop(y: Float, radius: Float, complete: Boolean) {
                val point = Offset(x, y)
                drawCircle(page, radius * 1.5f, point)
                railNode(point, radius, ink, complete)
            }
            if (slot >= 6.dp.toPx()) {
                val inner = minOf(3.dp.toPx(), slot * .22f)
                for (i in 1 until count) stop(height * i / count, inner, at(i - 1).completed)
            }
            // Match the existing 1 dp edge snap if a turn is too short for a round terminal.
            val radius = minOf(4.dp.toPx(), height / 4, maxOf(1.dp.toPx(), slot / 3))
            if (radius <= 1.dp.toPx()) {
                val cap = radius * 2
                val edge = 4.dp.toPx()
                drawRoundRect(ink, Offset(x - edge, 0f), Size(edge * 2, cap), CornerRadius(radius))
                if (at(count - 1).completed) {
                    drawRoundRect(ink, Offset(x - edge, height - cap), Size(edge * 2, cap), CornerRadius(radius))
                } else {
                    drawRect(page, Offset(x - edge, height - cap), Size(edge * 2, cap))
                    for (left in listOf(x - edge, x + radius)) {
                        drawRoundRect(ink, Offset(left, height - cap), Size(edge - radius, cap), CornerRadius(radius))
                    }
                }
            } else {
                stop(radius, radius, complete = true)
                stop(height - radius, radius, at(count - 1).completed)
            }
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
            val markerX = center.x + (if (side == TimelineRailSide.Left) 9 else -9).dp.toPx()
            val top = from.coerceIn(0f, height - 1f)
            railSegment(markerX, top, to.coerceIn(top + 1f, height), positionInk, width = 2.dp)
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
            val strip = railStrip(timelineRailMotion().side)
            // Keep the input node mounted while the representation underneath the finger changes.
            if (held != null) {
                Spacer(Modifier.matchParentSize().background(railScrim))
                WholeThreadRail(count, at, list, MaterialTheme.colorScheme.onSurface, strip)
            }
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
