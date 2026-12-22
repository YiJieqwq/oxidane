package io.hydrion.hub.ui.chrome

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.offset
import androidx.core.content.edit
import kotlin.math.abs
import kotlin.math.roundToInt

/** A hand preference is physical. Moving the rail must never mirror the card or pager. */
internal enum class TimelineRailSide {
    Left, Right;

    fun x(width: Float, inset: Float) = if (this == Right) width - inset else inset
}

private const val RightRail = "rail_on_right"

internal class TimelineRailSetting(
    private val prefs: SharedPreferences,
    private val defaultRight: Boolean,
    private val feedback: () -> Unit,
) {
    private fun read() = if (prefs.getBoolean(RightRail, defaultRight)) TimelineRailSide.Right else TimelineRailSide.Left
    var side by mutableStateOf(read())
        private set
    val detector = TimelineShakeDetector()

    fun sync() {
        if (!detector.touching) side = read()
    }

    fun switch() {
        if (detector.touching) return
        prefs.edit { putBoolean(RightRail, side == TimelineRailSide.Left) }
        sync()
        feedback()
    }
}

@Composable
internal fun rememberTimelineRailSetting(): TimelineRailSetting {
    val app = LocalContext.current.applicationContext
    val prefs = remember(app) { app.getSharedPreferences("timeline_navigation", Context.MODE_PRIVATE) }
    val defaultRight = LocalLayoutDirection.current == LayoutDirection.Rtl
    val haptics by rememberUpdatedState(LocalHapticFeedback.current)
    val rail = remember(prefs, defaultRight) {
        TimelineRailSetting(prefs, defaultRight) { haptics.performHapticFeedback(HapticFeedbackType.SegmentTick) }
    }
    DisposableEffect(rail) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> rail.sync() }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        rail.sync()
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return rail
}

// One clock drives every visible row, including rows composed partway through a switch.
// Read progress only in placement and drawing. Card widths and line breaks stay fixed.
internal class TimelineRailMotion(private val fraction: State<Float>, private val setting: TimelineRailSetting? = null) {
    val side by derivedStateOf { if (fraction.value < .5f) TimelineRailSide.Left else TimelineRailSide.Right }
    // Include the frame between requesting a switch and the animation starting.
    val moving get() = (setting != null && side != setting.side) || (fraction.value > 0f && fraction.value < 1f)
    fun cardOffset(space: Int) = ((1f - fraction.value) * space).roundToInt()
    fun fade(ink: Color): Color = ink.copy(alpha = ink.alpha * abs(2f * fraction.value - 1f))
}

private val LocalRailMotion = compositionLocalOf<TimelineRailMotion?> { null }

@Composable
internal fun timelineRailMotion(): TimelineRailMotion {
    LocalRailMotion.current?.let { return it }
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    return remember(rtl) { TimelineRailMotion(mutableFloatStateOf(if (rtl) 1f else 0f)) }
}

internal fun Modifier.railInset(motion: TimelineRailMotion): Modifier = layout { measurable, constraints ->
    val space = 24.dp.roundToPx().coerceAtMost(constraints.maxWidth)
    val card = measurable.measure(constraints.offset(horizontal = -space))
    layout(card.width + space, card.height) { card.place(motion.cardOffset(space), 0) }
}

internal fun BoxScope.railStrip(side: TimelineRailSide): Modifier {
    val right = side == TimelineRailSide.Right
    return Modifier.align(if (right) AbsoluteAlignment.CenterRight else AbsoluteAlignment.CenterLeft)
        .then(if (right) Modifier.absolutePadding(right = 8.dp) else Modifier.absolutePadding(left = 8.dp))
        .width(32.dp).fillMaxHeight()
}

@Composable
internal fun TimelineRailHost(rail: TimelineRailSetting, shakeEnabled: Boolean, content: @Composable () -> Unit) {
    val fraction = animateFloatAsState(if (rail.side == TimelineRailSide.Right) 1f else 0f,
        animationSpec = tween(240), label = "Timeline rail side")
    val motion = remember(fraction, rail) { TimelineRailMotion(fraction, rail) }
    if (shakeEnabled) TimelineShakeEffect(rail)
    CompositionLocalProvider(LocalRailMotion provides motion) {
        Box(Modifier.fillMaxSize().pointerInput(rail) {
            // Watch the whole pointer stream without stealing it from the rail, list or pager.
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                rail.detector.touch(true, SystemClock.elapsedRealtimeNanos())
                try {
                    do {
                        val event = awaitPointerEvent(PointerEventPass.Final)
                    } while (event.changes.any { it.pressed })
                } finally {
                    rail.detector.touch(false, SystemClock.elapsedRealtimeNanos())
                    rail.sync()
                }
            }
        }) { content() }
    }
}
