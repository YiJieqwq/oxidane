package io.hydrion.hub.ui.composer

import android.graphics.Insets
import android.os.CancellationSignal
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsAnimation
import android.view.WindowInsetsAnimationControlListener
import android.view.WindowInsetsAnimationController
import android.view.animation.Interpolator
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowInsetsController

/** The activity, touch dispatch and inset consumers are real. Only the system IME is synthetic. */
@Implements(className = "android.view.InsetsController", isInAndroidSdk = false)
internal class InteractiveKeyboard : ShadowInsetsController() {
    lateinit var content: View
    lateinit var insets: (Int) -> WindowInsetsCompat
    var height = 0
    var requests = 0
    val finishes = mutableListOf<Boolean>()
    var deferControl = false
    var pending: CancellationSignal? = null
    var interrupt: (() -> Unit)? = null
    var holdFrame = false
    var applyFrame: (() -> Unit)? = null
    var deferShownInsets = false
    var applyShownInsets: (() -> Unit)? = null

    @Implementation
    protected fun controlWindowInsetsAnimation(
        types: Int, durationMillis: Long, interpolator: Interpolator?,
        signal: CancellationSignal, listener: WindowInsetsAnimationControlListener,
    ) {
        check(types == WindowInsets.Type.ime())
        requests++
        if (deferControl) {
            pending = signal
            signal.setOnCancelListener { listener.onCancelled(null) }
            return
        }
        val full = Insets.of(0, 0, 0, height)
        val animation = WindowInsetsAnimation(types, interpolator, durationMillis)
        content.dispatchWindowInsetsAnimationPrepare(animation)
        ViewCompat.dispatchApplyWindowInsets(content, insets(0))
        content.dispatchWindowInsetsAnimationStart(animation, WindowInsetsAnimation.Bounds(Insets.NONE, full))
        fun end(bottom: Int) {
            // The controller can finish before the next layout delivers the restored IME.
            // Until then Compose's last onApplyWindowInsets still describes a hidden target.
            val apply = { ViewCompat.dispatchApplyWindowInsets(content, insets(bottom)); Unit }
            if (bottom > 0 && deferShownInsets) applyShownInsets = apply else apply()
            content.dispatchWindowInsetsAnimationEnd(animation)
        }
        val control = object : WindowInsetsAnimationController {
            var current = full
            var cancelled = false
            var finished = false
            override fun getTypes() = types
            override fun getHiddenStateInsets(): Insets = Insets.NONE
            override fun getShownStateInsets(): Insets = full
            override fun getCurrentInsets() = current
            override fun getCurrentAlpha() = 1f
            override fun getCurrentFraction() = current.bottom.toFloat() / height
            override fun isCancelled() = cancelled
            override fun isFinished() = finished
            override fun setInsetsAndAlpha(insets: Insets?, alpha: Float, fraction: Float) {
                check(isReady && alpha == 1f && fraction in 0f..1f)
                val inset = requireNotNull(insets)
                check(inset.bottom in 0..height)
                fun apply() {
                    current = inset
                    animation.fraction = fraction
                    val frame = this@InteractiveKeyboard.insets(current.bottom)
                    content.dispatchWindowInsetsAnimationProgress(requireNotNull(frame.toWindowInsets()), listOf(animation))
                }
                if (holdFrame) applyFrame = ::apply else apply()
            }
            override fun finish(shown: Boolean) {
                check(isReady)
                finishes += shown
                finished = true
                listener.onFinished(this)
                end(if (shown) height else 0)
            }
        }
        interrupt = {
            control.cancelled = true
            listener.onCancelled(control)
            end(height)
        }
        listener.onReady(control, types)
    }
}
