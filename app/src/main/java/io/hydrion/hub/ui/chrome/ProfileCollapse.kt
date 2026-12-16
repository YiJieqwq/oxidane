package io.hydrion.hub.ui.chrome

import android.animation.ValueAnimator
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.FlingBehavior
import androidx.compose.foundation.gestures.ScrollScope
import androidx.compose.foundation.gestures.ScrollableDefaults
import androidx.compose.foundation.gestures.snapping.SnapLayoutInfoProvider
import androidx.compose.foundation.gestures.snapping.snapFlingBehavior
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import kotlin.math.min

private const val ProfileFlingPxPerSecond = 1000f

/** Use the list as the only clock. Keep its measured height constant even after
 * the name has stopped moving and the action row has given way to the cards. */
@Stable
internal class ProfileCollapse(private val scroll: ScrollState, val barHeight: Int) : SnapLayoutInfoProvider {
    var nameBottom by mutableIntStateOf(0)
    var heroHeight by mutableIntStateOf(0)
    var shortcutHeight by mutableIntStateOf(0)
    private val travel get() = (nameBottom - barHeight).coerceAtLeast(1)
    private val fullTravel get() = (heroHeight - barHeight).coerceAtLeast(travel)
    val rowsBehindBar get() = scroll.value + barHeight - heroHeight
    val consumed get() = min(scroll.value, travel)
    val pin get() = consumed.toFloat() / travel
    val squeeze get() = scroll.value - consumed
    val portrait get() = (pin / .8f).coerceAtMost(1f)

    private val pinnedOffset get() = min(travel, scroll.maxValue)
    private val foldedOffset get() = min(fullTravel, scroll.maxValue)
    private val betweenAnchors get() = scroll.value in 1 until foldedOffset && scroll.value != pinnedOffset

    // Finish only the transition a short list actually reaches. A page that
    // fits needs no scroll range, and reaching the title alone need not hide actions.
    fun scrollHeight(content: Int, viewport: Int): Int = when {
        content <= viewport -> content
        content <= viewport + travel -> viewport + travel
        else -> maxOf(content, viewport + fullTravel)
    }

    // Reveal the card and finish the current transition in the same scroll.
    fun statusEntry(default: BringIntoViewSpec) = object : BringIntoViewSpec by default {
        override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float {
            val required = default.calculateScrollDistance(offset, size, containerSize)
            if (required < 0f || (required == 0f && !betweenAnchors)) return required
            val landing = if (scroll.value + required > pinnedOffset) foldedOffset else pinnedOffset
            return maxOf(required, landing - scroll.value.toFloat())
        }
    }

    // Keep the existing portrait threshold. After the title pins, judge the
    // visible button height, but collapse the surrounding padding with it.
    override fun calculateApproachOffset(velocity: Float, decayOffset: Float) = 0f

    override fun calculateSnapOffset(velocity: Float): Float {
        val folding = scroll.value > pinnedOffset
        val advance = when {
            velocity > ProfileFlingPxPerSecond -> true
            velocity < -ProfileFlingPxPerSecond -> false
            folding -> squeeze > shortcutHeight * .5f
            else -> scroll.value > .4f * fullTravel
        }
        val target = when {
            folding && advance -> foldedOffset
            !folding && !advance -> 0
            else -> pinnedOffset
        }
        return target - scroll.value.toFloat()
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    fun flingBehavior(): FlingBehavior {
        val list = ScrollableDefaults.flingBehavior()
        val decay = TopAppBarDefaults.flingAnimationSpec
        val motion = TopAppBarDefaults.snapAnimationSpec
        return remember(this, list, decay, motion) {
            val settle = snapFlingBehavior(this, decay, motion)
            object : FlingBehavior {
                override suspend fun ScrollScope.performFling(initialVelocity: Float): Float {
                    // A fling from the cards can finish partway through the header.
                    val velocity = if (betweenAnchors) initialVelocity else {
                        val remaining = with(list) { performFling(initialVelocity) }
                        if (!betweenAnchors) return remaining
                        0f
                    }
                    if (ValueAnimator.areAnimatorsEnabled()) return with(settle) { performFling(velocity) }
                    scrollBy(calculateSnapOffset(velocity))
                    return 0f
                }
            }
        }
    }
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
