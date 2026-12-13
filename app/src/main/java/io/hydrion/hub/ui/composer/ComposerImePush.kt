package io.hydrion.hub.ui.composer

import android.os.CancellationSignal
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsAnimationControlListenerCompat
import androidx.core.view.WindowInsetsAnimationControllerCompat
import androidx.core.view.WindowInsetsCompat
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

/** Shared only by the message surface and its own live editor. */
@Stable
internal class ComposerImePush {
    var editorReady by mutableStateOf(false)
    var expansion by mutableStateOf<Float?>(null)
}

/** Observe the original chat stroke without taking scroll deltas from the list. The dock moves
 * during the stroke, so measure penetration from its stationary edge, never from the last frame. */
@Composable
internal fun Modifier.pushComposerOnContact(
    state: ComposerImePush, bars: PaddingValues, enabled: Boolean, dock: () -> IntRect?,
): Modifier {
    if (!enabled || !state.editorReady) return this
    val ime = WindowInsets.ime
    val navigation = WindowInsets.navigationBars
    val view = LocalView.current
    val window = LocalActivity.current?.window
    val keyboard = LocalSoftwareKeyboardController.current
    var origin by remember { mutableStateOf(Offset.Zero) }
    return onGloballyPositioned { origin = it.positionInWindow() }.pointerInput(state, view, window, bars) {
        coroutineScope {
            val motion = this
            var settling: Job? = null
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                if (down.type != PointerType.Touch || settling?.isActive == true) return@awaitEachGesture
                val edge = dock() ?: return@awaitEachGesture
                val top = edge.top - origin.y
                if (down.position.y < bars.calculateTopPadding().toPx() || down.position.y >= top) return@awaitEachGesture
                val nav = navigation.getBottom(this)
                val travel = ime.getBottom(this) - nav
                if (travel <= 0) return@awaitEachGesture
                val tracker = VelocityTracker().apply { addPosition(down.uptimeMillis, down.position) }
                var vertical = false
                var press: ImePress? = null
                try {
                    while (true) {
                        val change = awaitPointerEvent(PointerEventPass.Initial).changes.singleOrNull() ?: break
                        if (change.id != down.id || change.isConsumed) break
                        val position = change.position
                        tracker.addPosition(change.uptimeMillis, position)
                        val distance = (position.y - top).coerceIn(0f, travel.toFloat())
                        if (!change.pressed) {
                            val active = press ?: break
                            val speed = tracker.calculateVelocity().y
                            val fling = 700.dp.toPx()
                            val hide = if (abs(speed) >= fling) speed > 0 && distance >= viewConfiguration.touchSlop
                                else distance >= travel / 2f
                            settling = motion.launch(start = CoroutineStart.UNDISPATCHED) {
                                active.settle(hide) { keyboard?.hide() }
                            }
                            press = null
                            break
                        }
                        if (!vertical) {
                            val delta = position - down.position
                            if (delta.getDistance() <= viewConfiguration.touchSlop) continue
                            if (abs(delta.x) > abs(delta.y)) break
                            vertical = true
                        }
                        if (press == null) {
                            if (distance <= 0f) continue
                            val x = position.x + origin.x
                            if (x < edge.left || x >= edge.right || ime.getBottom(this) != travel + nav) break
                            press = ImePress(state, nav, distance)
                            window?.let {
                                WindowCompat.getInsetsController(it, view).controlWindowInsetsAnimation(
                                    WindowInsetsCompat.Type.ime(), -1L, null, press.signal, press)
                            }
                        } else press.move(distance)
                    }
                } finally {
                    // Cancellation, another pointer or navigation cannot commit a dismissal.
                    press?.cancel()
                }
            }
        }
    }
}

/** One native control request per contact. Insets drive the existing layout, including the strip.
 * While held, keep a positive keyboard inset so hitting the bottom is still reversible. */
private class ImePress(
    private val state: ComposerImePush, private val navigation: Int, private var distance: Float,
) : WindowInsetsAnimationControlListenerCompat {
    val signal = CancellationSignal()
    private var control: WindowInsetsAnimationControllerCompat? = null

    override fun onReady(controller: WindowInsetsAnimationControllerCompat, types: Int) {
        if (signal.isCanceled) {
            if (controller.isReady) controller.finish(true)
            return
        }
        control = controller
        move(distance)
    }

    override fun onCancelled(controller: WindowInsetsAnimationControllerCompat?) {
        if (controller != null && controller === control) state.expansion = null
    }

    override fun onFinished(controller: WindowInsetsAnimationControllerCompat) = Unit

    fun move(depth: Float) {
        distance = depth
        val owner = control?.takeIf { it.isReady } ?: return
        state.expansion = 1f
        owner.position(owner.heldBottom())
    }

    // currentInsets can be one frame behind the last MOVE when UP is in the same input batch.
    private fun WindowInsetsAnimationControllerCompat.heldBottom() =
        (shownStateInsets.bottom - distance.roundToInt()).coerceAtLeast(navigation + 1)

    private fun WindowInsetsAnimationControllerCompat.position(bottom: Int) {
        val shown = shownStateInsets.bottom
        val hidden = hiddenStateInsets.bottom
        if (shown <= hidden) return
        val y = bottom.coerceIn(hidden, shown)
        setInsetsAndAlpha(Insets.of(0, 0, 0, y), 1f, (y - hidden).toFloat() / (shown - hidden))
    }

    suspend fun settle(hide: Boolean, fallback: () -> Unit) {
        val owner = control
        if (owner == null) {
            // Pre-Android 11, or a quick release before the system grants control.
            signal.cancel()
            if (hide) fallback()
            return
        }
        try {
            if (!owner.isReady) return
            val start = owner.heldBottom()
            val end = if (hide) owner.hiddenStateInsets.bottom else owner.shownStateInsets.bottom
            if (start != end) animate(0f, 1f, animationSpec = tween(170, easing = LinearOutSlowInEasing)) { fraction, _ ->
                if (owner.isReady) {
                    if (hide) state.expansion = 1f - fraction
                    owner.position((start + (end - start) * fraction).roundToInt())
                }
            }
            if (owner.isReady) owner.finish(!hide)
        } finally {
            cancel()
        }
    }

    fun cancel() {
        val owner = control
        if (owner == null) signal.cancel() else if (owner.isReady) owner.finish(true)
        state.expansion = null
    }
}
