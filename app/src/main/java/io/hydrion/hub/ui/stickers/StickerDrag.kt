package io.hydrion.hub.ui.stickers

import android.os.SystemClock
import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.isOutOfBounds
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.math.abs

private const val SELECTION_HOLD_MS = 220L

/** Only the released selection belongs in saveable state. A cancelled gesture
 * discards its projection, including when interrupted from outside the grid. */
internal class StickerDrag {
    var held = false
    var preview by mutableStateOf<List<String>?>(null)

    fun cancel() {
        held = false
        preview = null
    }
}

// Indices belong to the rendered grid, including headers. Preserve prior pick
// order and append new keys in the direction the finger travelled.
private fun selectedRange(
    tiles: List<String?>, initial: List<String>, start: Int, end: Int,
): List<String> {
    val selected = initial.toMutableSet()
    val adding = tiles[start] !in selected
    for (i in if (end >= start) start..end else start downTo end) {
        val key = tiles[i] ?: continue
        if (adding) selected.add(key) else selected.remove(key)
    }
    return selected.toList()
}

private fun LazyGridState.hit(position: Offset, extending: Boolean = false): Int? {
    val layout = layoutInfo
    val visible = layout.visibleItemsInfo
    val last = visible.lastOrNull() ?: return null
    // A held range can end in the blank part of a short last row, including
    // after edge scrolling. Empty space can never initiate a gesture.
    val atEnd = extending && last.index == layout.totalItemsCount - 1 && position.y >= last.offset.y
    return visible.firstOrNull {
        val inRow = if (atEnd) it.offset.y == last.offset.y
            else position.y >= it.offset.y && position.y < it.offset.y + it.size.height
        inRow && position.x >= it.offset.x && position.x < it.offset.x + it.size.width
    }?.index ?: last.index.takeIf { atEnd }
}

// With the pager locked, travel beyond slop must still cancel the hold and
// cell tap, even if the gesture ends before a drag recognizer claims it.
private suspend fun AwaitPointerEventScope.awaitSelectionHold(first: PointerInputChange): Boolean {
    val ended = withTimeoutOrNull(SELECTION_HOLD_MS) {
        while (true) {
            val touch = awaitPointerEvent(PointerEventPass.Initial).changes.singleOrNull() ?: break
            if (touch.id != first.id || touch.isConsumed) break
            val moved = touch.isOutOfBounds(size, extendedTouchPadding) ||
                (touch.position - first.position).getDistance() > viewConfiguration.touchSlop
            if (!touch.pressed) {
                if (moved) touch.consume()
                break
            }
            // Give the vertical grid first refusal. In the final pass a consumed
            // move also cancels the child's pending checkbox press.
            if (awaitPointerEvent(PointerEventPass.Final).changes.any { it.isConsumed }) break
            if (moved) {
                touch.consume()
                break
            }
        }
    }
    return ended == null
}

/** Keep capture on the grid even after the original lazy cell scrolls away. */
@Composable
internal fun Modifier.dragStickerSelection(
    drag: StickerDrag, grid: LazyGridState, tiles: List<String?>,
    selection: () -> List<String>, current: () -> Boolean, commit: (List<String>) -> Unit,
    stagedKeys: Set<String> = emptySet(),
): Modifier {
    val selected by rememberUpdatedState(selection)
    val active by rememberUpdatedState(current)
    val finish by rememberUpdatedState(commit)
    val haptics by rememberUpdatedState(LocalHapticFeedback.current)
    val inset = panelNavigationInset
    return pointerInput(drag, grid, tiles, inset, stagedKeys) {
        val edge = 40.dp.toPx()
        val maxSpeed = 540.dp.toPx()
        coroutineScope {
            awaitEachGesture {
                // Read the down after the checkbox. Its normal press consumes the
                // down, but subsequent movement can still cancel the hold.
                val first = awaitFirstDown(requireUnconsumed = false)
                val start = grid.hit(first.position) ?: return@awaitEachGesture
                val origin = tiles.getOrNull(start) ?: return@awaitEachGesture
                if (!active()) return@awaitEachGesture
                drag.held = true
                var scrolling: Job? = null
                try {
                    if (!awaitSelectionHold(first) || !drag.held || !active()) return@awaitEachGesture
                    val original = selected()
                    // Keep the same index space as the grid. A library stroke can only
                    // add OR remove, even when the same asset occurs in several shelves.
                    val removing = origin in stagedKeys
                    val range = if (stagedKeys.isEmpty()) tiles else tiles.map { key ->
                        key?.takeIf { (it in stagedKeys) == removing }
                    }
                    var end = start
                    drag.preview = selectedRange(range, original, start, start)
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    var position = first.position
                    var speed = 0f
                    var lastTick = 0L
                    fun extend() {
                        val index = grid.hit(position, extending = true) ?: return
                        if (index == end || index !in tiles.indices) return
                        end = index
                        val next = selectedRange(range, original, start, index)
                        if (next == drag.preview) return
                        drag.preview = next
                        // Pointer events and frame callbacks can have different time origins.
                        val now = SystemClock.uptimeMillis()
                        if (now - lastTick >= SLIDE_TICK_INTERVAL_MS) {
                            haptics.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
                            lastTick = now
                        }
                    }
                    while (true) {
                        val touch = awaitPointerEvent(PointerEventPass.Initial).changes.singleOrNull() ?: break
                        if (touch.id != first.id || touch.isConsumed) break
                        // A pause can discard the range without an Android CANCEL.
                        // The old release must not reach the checkbox as a tap.
                        touch.consume()
                        if (!drag.held || !active()) break
                        val bottom = (size.height - inset.toPx()).coerceAtLeast(1f)
                        position = Offset(touch.position.x.coerceIn(0f, size.width - 1f),
                            touch.position.y.coerceIn(0f, bottom - 1f))
                        extend()
                        if (!touch.pressed) {
                            drag.preview?.let(finish)
                            break
                        }
                        val zone = minOf(edge, bottom / 3)
                        speed = when {
                            position.y < zone -> (position.y - zone) / zone
                            position.y > bottom - zone -> (position.y - bottom + zone) / zone
                            else -> 0f
                        } * maxSpeed
                        if (speed == 0f) scrolling?.cancel()
                        else if (scrolling?.isActive != true) scrolling = launch {
                            grid.scroll(MutatePriority.UserInput) {
                                var last = withFrameMillis { it }
                                while (true) {
                                    val now = withFrameMillis { it }
                                    if (!drag.held || speed == 0f || !active()) break
                                    val delta = speed * (now - last).coerceAtMost(40) / 1000f
                                    last = now
                                    if (abs(scrollBy(delta)) < .01f) break
                                    extend()
                                }
                            }
                        }
                    }
                } finally {
                    scrolling?.cancel()
                    drag.cancel()
                }
            }
        }
    }
}
