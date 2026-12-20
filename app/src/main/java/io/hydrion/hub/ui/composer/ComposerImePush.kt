package io.hydrion.hub.ui.composer

import android.os.CancellationSignal
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Density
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs
import kotlin.math.roundToInt

/** Shared only by the message surface and its own live editor. */
@Stable
internal class ComposerImePush(private val ime: WindowInsets) {
    var editorReady by mutableStateOf(false)
    var dragExpansion by mutableStateOf<Float?>(null)
    // Null follows the IME immediately. A press animates toward compact (true) or back
    // to normal (false), even before Android grants control of the IME.
    var narrowOnContact by mutableStateOf<Boolean?>(null)
    val expansion: Float? get() = if (returning != null && editorReady) 1f else dragExpansion

    private class PendingLayout(val bottom: Int)
    private var returning by mutableStateOf<PendingLayout?>(null)

    fun keepShown(bottom: Int) {
        if (editorReady) returning = PendingLayout(bottom)
    }

    // finish(true) can end the animation while Compose still has its original hidden
    // layout target. Keep the editor, its focus and the reading edge on the same inset
    // until the shown layout arrives. Never request focus or reopen a revoked keyboard.
    val layoutInsets = object : WindowInsets by ime {
        override fun getBottom(density: Density): Int {
            val bottom = ime.getBottom(density)
            val hold = returning ?: return bottom
            return if (editorReady) maxOf(bottom, hold.bottom) else bottom
        }
    }

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    fun ObserveReturn() {
        val pending = returning ?: return
        val target = WindowInsets.imeAnimationTarget
        val navigation = WindowInsets.navigationBars
        val density = LocalDensity.current
        val ready = editorReady
        LaunchedEffect(pending, ready) {
            // Bound the handoff if the system actually keeps the IME hidden.
            if (ready) withTimeoutOrNull(250) {
                snapshotFlow {
                    val nav = navigation.getBottom(density)
                    ime.getBottom(density) > nav && target.getBottom(density) > nav
                }.first { it }
            }
            if (returning === pending) returning = null
        }
    }
}

/** Let the usual click handlers own taps. Once an upward drag wins on a folded, empty
 * composer, suppress the trailing up even if the keyboard arrives under the finger. */
@Composable
internal fun Modifier.pullUpToEdit(enabled: Boolean, onRaise: () -> Unit): Modifier {
    val canBegin by rememberUpdatedState(enabled)
    val raise by rememberUpdatedState(onRaise)
    return pointerInput(Unit) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            if (!canBegin || down.type != PointerType.Touch) return@awaitEachGesture
            var claimed = false
            var raised = false
            while (true) {
                val change = awaitPointerEvent(PointerEventPass.Initial).changes.singleOrNull() ?: break
                if (change.id != down.id || change.isConsumed) break
                val delta = change.position - down.position
                if (!claimed) {
                    if (!change.pressed) break
                    if (delta.getDistance() <= viewConfiguration.touchSlop) continue
                    if (delta.y >= 0f || abs(delta.x) > -delta.y) break
                    claimed = true
                }
                change.consume()
                if (!raised && canBegin && -delta.y >= maxOf(viewConfiguration.touchSlop, 20.dp.toPx())) {
                    raised = true
                    raise()
                }
                if (!change.pressed) break
            }
        }
    }
}

/** Observe the original chat stroke without taking scroll deltas from the list. The dock moves
 * during the stroke, so measure penetration from its stationary edge, never from the last frame. */
@Composable
internal fun Modifier.pushComposerOnContact(
    state: ComposerImePush, bars: PaddingValues, enabled: Boolean, direct: Boolean = false,
    toolbarOnly: Boolean = false, dock: () -> IntRect?,
): Modifier {
    // Focus can arrive halfway through a long press on the folded field. Keep the direct
    // gesture chain installed until the stroke (including any controlled settle) ends.
    if (!enabled || !direct && !state.editorReady) return this
    val ime = WindowInsets.ime
    val navigation = WindowInsets.navigationBars
    val view = LocalView.current
    val window = LocalActivity.current?.window
    val keyboard = LocalSoftwareKeyboardController.current
    var origin by remember { mutableStateOf(Offset.Zero) }
    return onGloballyPositioned { origin = it.positionInWindow() }.pointerInput(state, view, window, bars, direct, toolbarOnly) {
        coroutineScope {
            val motion = this
            var settling: Job? = null
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                if (!state.editorReady || down.type != PointerType.Touch || settling?.isActive == true) return@awaitEachGesture
                val edge = dock() ?: return@awaitEachGesture
                val initialOrigin = origin
                val top = if (direct) down.position.y else edge.top - initialOrigin.y
                if (direct) {
                    // Don't compete with selection, scrolling or attachment gestures in a draft.
                    if (toolbarOnly && down.position.y < size.height - 48.dp.toPx()) return@awaitEachGesture
                } else if (down.position.y < bars.calculateTopPadding().toPx() || down.position.y >= top) return@awaitEachGesture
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
                        val position = if (direct) change.position + (origin - initialOrigin) else change.position
                        tracker.addPosition(change.uptimeMillis, position)
                        val distance = (position.y - top).coerceIn(0f, travel.toFloat())
                        if (!change.pressed) {
                            val active = press ?: break
                            if (direct) change.consume()
                            val hide = shouldDismissPanel(distance, travel.toFloat(), tracker.calculateVelocity().y)
                            settling = motion.launch(start = CoroutineStart.UNDISPATCHED) {
                                active.settle(hide) { keyboard?.hide() }
                            }
                            press = null
                            break
                        }
                        if (!vertical) {
                            val delta = position - down.position
                            if (delta.getDistance() <= viewConfiguration.touchSlop) continue
                            if (abs(delta.x) > abs(delta.y) || direct && delta.y <= 0f) break
                            vertical = true
                        }
                        if (press == null) {
                            if (distance <= 0f) continue
                            val x = position.x + initialOrigin.x
                            if (x < edge.left || x >= edge.right || ime.getBottom(this) != travel + nav) break
                            press = ImePress(state, nav, travel + nav, distance)
                            window?.let {
                                WindowCompat.getInsetsController(it, view).controlWindowInsetsAnimation(
                                    WindowInsetsCompat.Type.ime(), -1L, null, press.signal, press)
                            }
                        } else press.move(distance)
                        if (direct) change.consume()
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
    private val state: ComposerImePush, private val navigation: Int, private val shownBottom: Int,
    private var distance: Float,
) : WindowInsetsAnimationControlListenerCompat {
    val signal = CancellationSignal()
    private var control: WindowInsetsAnimationControllerCompat? = null

    init { state.narrowOnContact = true }

    override fun onReady(controller: WindowInsetsAnimationControllerCompat, types: Int) {
        if (signal.isCanceled) {
            if (controller.isReady) controller.finish(true)
            return
        }
        control = controller
        move(distance)
    }

    override fun onCancelled(controller: WindowInsetsAnimationControllerCompat?) {
        if (controller != null && controller === control) {
            state.keepShown(shownBottom)
            state.dragExpansion = null
            state.narrowOnContact = null
        }
    }

    override fun onFinished(controller: WindowInsetsAnimationControllerCompat) = Unit

    fun move(depth: Float) {
        distance = depth
        if (control?.isReady == false) return
        state.narrowOnContact = depth > 0f
        val owner = control ?: return
        state.dragExpansion = 1f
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
            cancel()
            if (hide) fallback()
            return
        }
        try {
            if (!owner.isReady) return
            state.narrowOnContact = hide
            val start = owner.heldBottom()
            val end = if (hide) owner.hiddenStateInsets.bottom else owner.shownStateInsets.bottom
            if (start != end) animate(0f, 1f, animationSpec = tween(170, easing = LinearOutSlowInEasing)) { fraction, _ ->
                if (owner.isReady) {
                    if (hide) state.dragExpansion = 1f - fraction
                    owner.position((start + (end - start) * fraction).roundToInt())
                }
            }
            // Only a completed dismissal can commit a hide. Every other owned exit
            // (including cancellation during the tween) returns to the shown layout.
            if (hide && owner.isReady) owner.finish(false)
        } finally {
            cancel()
        }
    }

    fun cancel() {
        val owner = control
        if (owner == null) signal.cancel() else if (owner.isReady) {
            state.keepShown(shownBottom)
            owner.finish(true)
        }
        state.dragExpansion = null
        // A reversal can reach the edge and lift in one batch. Keep its return animation
        // running even after the IME has finished, but drop an interrupted press at once.
        if (state.narrowOnContact == true) state.narrowOnContact = null
    }
}
