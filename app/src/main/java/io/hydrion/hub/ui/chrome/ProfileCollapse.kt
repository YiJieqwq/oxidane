package io.hydrion.hub.ui.chrome

import androidx.compose.foundation.ScrollState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import kotlin.math.min

/** Use the list as the only clock. Keep its measured height constant even after
 * the name has stopped moving and the action row has given way to the cards. */
@Stable
internal class ProfileCollapse(private val scroll: ScrollState, val barHeight: Int) {
    var nameBottom by mutableIntStateOf(0)
    private val travel get() = (nameBottom - barHeight).coerceAtLeast(1)
    val consumed get() = min(scroll.value, travel)
    val pin get() = consumed.toFloat() / travel
    val squeeze get() = scroll.value - consumed
    val portrait get() = (pin / .8f).coerceAtMost(1f)
}

internal fun Float.interval(start: Float, end: Float) = ((this - start) / (end - start)).coerceIn(0f, 1f)

// The path is in display coordinates. Ignore notches, corner cameras and
// windows whose centre doesn't actually line up with the cutout.
internal fun Density.profileCamera(bounds: Rect?, centerX: Float, safeTop: Float): Rect? =
    bounds?.takeIf {
        it.top > 0f && it.bottom <= safeTop + 1.dp.toPx() &&
            it.width in 5.dp.toPx()..32.dp.toPx() && it.height in it.width * .75f..it.width * 1.25f &&
            kotlin.math.abs(it.center.x - centerX) <= 3.dp.toPx()
    }

/** A short, reversible bridge to the actual camera. No simulated hole. */
internal fun DrawScope.portraitBridge(path: Path, hole: Rect, centerY: Float, radius: Float, t: Float) {
    val join = t.interval(.44f, .72f)
    if (join == 0f || t >= 1f) return
    val x = center.x
    val y = hole.center.y
    val d = centerY - y
    val cap = hole.width * .4f
    val neck = min(radius * .8f, cap * (1f + join))
    path.rewind()
    path.moveTo(x - cap, y)
    path.cubicTo(x + cap * .45f, y + d * .6f, x - neck, centerY - radius, x - neck, centerY)
    path.lineTo(x + neck, centerY)
    path.cubicTo(x + neck, centerY - radius, x - cap * .45f, y + d * .6f, x + cap, y)
    path.close()
    drawPath(path, Color.Black, alpha = join * (1f - t.interval(.92f, 1f)))
}
