package io.hydrion.hub.ui

import android.animation.ValueAnimator
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.MotionDurationScale

internal fun uiMotionEnabled(scale: MotionDurationScale?): Boolean =
    (scale?.scaleFactor ?: 1f) > 0f && ValueAnimator.areAnimatorsEnabled()

@Composable
internal fun uiMotionEnabled(): Boolean = uiMotionEnabled(rememberCoroutineScope().coroutineContext[MotionDurationScale])

private val disclosureEasing = CubicBezierEasing(.2f, .8f, .2f, 1f)
internal fun <T> disclosureSpec(durationMillis: Int = 300) = tween<T>(durationMillis, easing = disclosureEasing)

// Keep every row at its final position under the heading. Only the bottom edge moves.
@Composable
internal fun VerticalDisclosure(expanded: Boolean, durationMillis: Int = 300, content: @Composable () -> Unit) {
    if (uiMotionEnabled()) {
        AnimatedVisibility(expanded,
            enter = expandVertically(disclosureSpec(durationMillis), expandFrom = Alignment.Top),
            exit = shrinkVertically(disclosureSpec(durationMillis), shrinkTowards = Alignment.Top)) {
            content()
        }
    } else if (expanded) content()
}
