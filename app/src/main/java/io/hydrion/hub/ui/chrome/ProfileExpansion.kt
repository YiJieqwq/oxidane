package io.hydrion.hub.ui.chrome

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.exp

internal val CompactProfileHeight = 208.dp
internal val ProfileMorph = tween<Float>(250, easing = CubicBezierEasing(.42f, 0f, .58f, 1f))

/**
 * The entry point only seeds this state. Pull down after the list has reached its top,
 * fold the photo before scrolling the list up. Inertial scrolling cannot open the photo.
 * The height can track a finger while the photo treatment animates independently.
 */
@Stable
internal class ProfileExpansion(initiallyOpen: Boolean, private val scope: CoroutineScope) : NestedScrollConnection {
    var distancePx = 0f
    var stretchLimitPx = 0f
    private var overpull by mutableFloatStateOf(0f)
    val stretchPx: Float get() = if (stretchLimitPx > 0f)
        stretchLimitPx * (1f - exp(-overpull / (2 * stretchLimitPx))) else 0f
    var expanded by mutableStateOf(initiallyOpen)
        private set
    var fraction by mutableFloatStateOf(if (initiallyOpen) 1f else 0f)
        private set
    private var moving: Job? = null
    private var springBack: Job? = null
    private var dragging = false

    private fun settle(open: Boolean) {
        if (open == expanded && moving?.isActive == true) return
        moving?.cancel()
        expanded = open
        val end = if (open) 1f else 0f
        if (fraction == end) return
        moving = scope.launch {
            animate(fraction, end, animationSpec = ProfileMorph) { value, _ -> fraction = value }
        }
    }

    fun expand() = settle(true)

    private fun drag(y: Float): Offset {
        if (distancePx <= 0f && !expanded) return Offset.Zero
        dragging = true
        // Once the portrait has sprung open, further downward motion should not
        // arrest the transition. The opposite direction can immediately take over.
        if (y > 0f && expanded && moving?.isActive == true) return Offset(0f, y)
        moving?.cancel()
        moving = null
        springBack?.cancel()
        // Reverse the elastic part of the drag before folding the cover. Only
        // motion left after both have returned to zero belongs to the list.
        var remaining = y
        if (overpull > 0f) {
            val used = remaining.coerceAtLeast(-overpull)
            overpull += used
            remaining -= used
        }
        if (remaining == 0f) return Offset(0f, y)
        if (expanded && fraction == 1f && remaining > 0f) {
            overpull += remaining
            return Offset(0f, y)
        }
        if (distancePx <= 0f) {
            settle(false)
            return Offset(0f, y - remaining)
        }
        val span = distancePx * if (expanded) 1f else 2f
        val used = remaining.coerceIn(-fraction * span, (1f - fraction) * span)
        fraction = (fraction + used / span).coerceIn(0f, 1f)
        if (expanded && remaining > used) overpull += remaining - used
        if (fraction < .33f) expanded = false else if (!expanded) expand()
        return Offset(0f, if (y > 0f) y else y - remaining + used)
    }

    override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset =
        if (source == NestedScrollSource.UserInput && available.y < 0f && fraction > 0f) drag(available.y)
        else Offset.Zero

    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset =
        if (source == NestedScrollSource.UserInput && available.y > 0f) drag(available.y)
        else Offset.Zero

    fun release() {
        if (!dragging) return
        dragging = false
        if (overpull > 0f) {
            springBack = scope.launch {
                animate(overpull, 0f, animationSpec = spring(dampingRatio = 1f, stiffness = 460f)) { value, _ ->
                    overpull = value.coerceAtLeast(0f)
                }
            }
        }
        settle(expanded)
    }

    override suspend fun onPreFling(available: Velocity): Velocity {
        val consume = dragging && (fraction > 0f || available.y > 0f)
        release()
        return if (consume) Velocity(0f, available.y) else Velocity.Zero
    }
}
