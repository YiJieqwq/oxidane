package io.hydrion.hub.ui.chrome

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animate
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
    var expanded by mutableStateOf(initiallyOpen)
        private set
    var fraction by mutableFloatStateOf(if (initiallyOpen) 1f else 0f)
        private set
    private var moving: Job? = null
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
        if (distancePx <= 0f) return Offset.Zero
        dragging = true
        // Once the portrait has sprung open, further downward motion should not
        // arrest the transition. The opposite direction can immediately take over.
        if (y > 0f && expanded && moving?.isActive == true) return Offset(0f, y)
        moving?.cancel()
        moving = null
        val span = distancePx * if (expanded) 1f else 2f
        val used = y.coerceAtLeast(-fraction * span)
        fraction = (fraction + used / span).coerceIn(0f, 1f)
        if (fraction < .33f) expanded = false else if (!expanded) expand()
        return Offset(0f, used)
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
        settle(expanded)
    }

    override suspend fun onPreFling(available: Velocity): Velocity {
        val consume = dragging && (fraction > 0f || available.y > 0f)
        release()
        return if (consume) Velocity(0f, available.y) else Velocity.Zero
    }
}
