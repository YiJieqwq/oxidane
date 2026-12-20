package io.hydrion.hub.ui.stickers

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyLayoutScrollScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.abs

/**
 * [starts] contains each full-width heading's grid index and a final exclusive end.
 * Empty groups occupy no rows. A hint before the first group isn't part of a shelf.
 */
@Composable
internal fun rememberStickerShelfNavigator(
    grid: LazyGridState,
    starts: List<Int>,
    columns: Int,
    rowHeight: Dp = 82.dp,
    headerHeight: Dp = 27.dp,
): suspend (Int) -> Unit {
    val density = LocalDensity.current
    return remember(grid, starts, columns, rowHeight, headerHeight, density) {
        val row = with(density) { rowHeight.roundToPx() }
        val heading = with(density) { headerHeight.roundToPx() }
        val navigate: suspend (Int) -> Unit = { shelf ->
            if (shelf in 0 until starts.lastIndex && starts[shelf] < starts[shelf + 1]) {
                grid.scrollToShelf(starts, columns, starts[shelf], row, heading)
            }
        }
        navigate
    }
}

// Treat each heading as its own line. The grid's generic off-screen estimate assumes
// equally populated rows, then starts a second animation once it can see the target.
private fun List<Int>.yOf(index: Int, columns: Int, row: Int, heading: Int): Int {
    var y = 0
    for (i in 0 until lastIndex) {
        val start = this[i]
        if (index <= start) break
        val end = this[i + 1]
        if (start == end) continue
        y += heading
        if (index < end) return y + (index - start - 1) / columns * row
        y += (end - start - 1 + columns - 1) / columns * row
    }
    return y
}

private suspend fun LazyGridState.scrollToShelf(
    starts: List<Int>, columns: Int, target: Int, rowHeight: Int, headerHeight: Int,
) = scroll {
    // One cancellable mutation: a finger or a later request can take over without
    // the old destination snapping back at the end.
    val scope = LazyLayoutScrollScope(this@scrollToShelf, this)
    val visible = layoutInfo.visibleItemsInfo
    val anchor = visible.firstOrNull { it.index >= starts.first() }
    if (anchor == null || abs(target - anchor.index) > 8 * columns) {
        scope.snapToItem(target)
        return@scroll
    }
    val row = visible.firstOrNull { it.index >= starts.first() && it.index !in starts }?.size?.height ?: rowHeight
    val heading = visible.firstOrNull { it.index in starts }?.size?.height ?: headerHeight
    fun measured() = layoutInfo.visibleItemsInfo.firstOrNull { it.index == target }?.offset?.y
    val distance = measured() ?: (anchor.offset.y + starts.yOf(target, columns, row, heading)
        - starts.yOf(anchor.index, columns, row, heading))
    if (distance == 0) return@scroll
    if (abs(distance) > row * 8) {
        scope.snapToItem(target)
        return@scroll
    }
    // Fold in measured text heights as the destination comes into view. The
    // remaining fraction is applied to the remaining distance, without restarting.
    var previous = 0f
    var remaining = distance.toFloat()
    animate(0f, 1f, animationSpec = tween(240)) { progress, _ ->
        val left = measured()?.toFloat() ?: remaining
        if (previous < 1f) {
            remaining = left - scrollBy(left * (progress - previous) / (1f - previous))
        }
        previous = progress
    }
}
