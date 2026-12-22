package io.hydrion.hub.ui.chrome

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import io.hydrion.hub.R
import io.hydrion.hub.ui.TurnTimeFormatter
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

internal data class RailDateMark(val turn: Int, val label: String)

/** Pick a label precision from the recorded range. Each mark belongs to an actual turn;
 * calendar gaps, clock adjustments and turns without timestamps never create synthetic dates. */
internal fun railDateMarks(count: Int, timeAt: (Int) -> Long?, limit: Int, zone: ZoneId, locale: Locale): List<RailDateMark> {
    var first = -1
    var last = -1
    var low = Long.MAX_VALUE
    var high = Long.MIN_VALUE
    for (i in 0 until count) {
        val time = timeAt(i) ?: continue
        if (first < 0) first = i
        last = i
        low = minOf(low, time)
        high = maxOf(high, time)
    }
    if (first < 0) return emptyList()
    val intervals = (limit - 1).coerceAtLeast(1)
    val step = (high.toDouble() - low) / intervals
    // Mirror the chat date order, retaining just enough detail to separate landmarks.
    val chinese = locale.language == Locale.CHINESE.language
    val pattern = when {
        step >= 365 * 86_400_000L -> if (chinese) "uuuu年" else "uuuu"
        step >= 28 * 86_400_000L -> if (chinese) "uuuu年M月" else "MMM uuuu"
        step >= 86_400_000L -> if (chinese) "uuuu年M月d日" else "MMM d, uuuu"
        step >= 60_000 -> if (chinese) "M月d日 HH:mm" else "MMM d, HH:mm"
        step >= 1_000 -> "HH:mm:ss"
        else -> "HH:mm:ss.SSS"
    }
    val formatter = DateTimeFormatter.ofPattern(pattern, locale).withZone(zone)
    val spacing = (last - first).toDouble() / intervals
    val seen = mutableSetOf<String>()
    var next = first.toDouble()
    return buildList {
        for (i in first..last) {
            if (i != last && (i < next || (i != first && last - i < spacing))) continue
            val time = timeAt(i) ?: continue
            next = i + spacing
            val label = formatter.format(Instant.ofEpochMilli(time))
            if (seen.add(label)) add(RailDateMark(i, label))
        }
    }
}

@Composable
internal fun RailDateOverlay(hold: RailHold?, count: Int, timeAt: (Int) -> Long?, zone: ZoneId, modifier: Modifier) {
    val locale = LocalConfiguration.current.locales[0]
    if (hold == null) return
    BoxWithConstraints(modifier) {
        val limit = (maxHeight / 64.dp).toInt().coerceIn(2, 5)
        val marks = remember(count, timeAt, zone, locale, limit) {
            railDateMarks(count, timeAt, limit, zone, locale).map { RailLabel((it.turn + .5f) / count, it.label) }
        }
        RailHints(hold.fraction, timeAt(hold.index), marks, zone, Modifier.matchParentSize())
    }
}

// Dim the list before drawing the rail and its labels. The track can be much
// shorter than the viewport, so it must never bound the scrim.
internal val railScrim = Color.Black.copy(alpha = .48f)
internal val heldRailBackground: Color
    @Composable get() = railScrim.compositeOver(MaterialTheme.colorScheme.background)

internal data class RailLabel(val fraction: Float, val label: String)

private val railCenter = 24.dp
private val railLabelStart = railCenter + 40.dp

@Composable
internal fun RailHints(fraction: Float, time: Long?, marks: List<RailLabel>, zone: ZoneId,
    modifier: Modifier, pending: Boolean = false) {
    val stamp = TurnTimeFormatter.current(zone)
    val bubble = if (pending) stringResource(R.string.panel_loading)
        else time?.let(stamp::format) ?: stringResource(R.string.thread_not_recorded)
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    // Animate the grip only on entry. The time and vertical position track the pointer without lag.
    val reveal = remember { Animatable(0f) }
    LaunchedEffect(Unit) { reveal.animateTo(1f, MotionScheme.expressive().fastSpatialSpec()) }
    val background = heldRailBackground
    val side = timelineRailMotion().side
    Box(modifier) {
        Canvas(Modifier.matchParentSize().clipToBounds().testTag("timeline-rail-dates")) {
            val x = side.x(size.width, railCenter.toPx())
            for (mark in marks) {
                val y = size.height * mark.fraction
                // In dense threads the first and last marks would obscure the actual terminal nodes.
                if (y < 8.dp.toPx() || y > size.height - 8.dp.toPx()) continue
                drawCircle(background, 4.dp.toPx(), Offset(x, y))
                drawCircle(colors.onSurfaceVariant, 2.5.dp.toPx(), Offset(x, y))
            }
            val handle = minOf(12.dp.toPx() + 10.dp.toPx() * reveal.value, size.height)
            val top = (fraction * size.height - handle / 2).coerceIn(0f, size.height - handle)
            val half = 2.dp.toPx() + 2.dp.toPx() * reveal.value
            val gap = 1.5.dp.toPx()
            drawRoundRect(background, Offset(x - half - gap, top - gap),
                Size(2 * (half + gap), handle + 2 * gap), CornerRadius(half + gap))
            val grip = colors.onPrimaryContainer
            drawRoundRect(grip, Offset(x - half, top), Size(2 * half, handle), CornerRadius(half))
            // Run under the rounded cap so the line stays connected when the label
            // is clamped at either end of the track.
            val length = (railLabelStart - railCenter + 16.dp).toPx()
            val join = if (side == TimelineRailSide.Right) x - length else x
            drawRoundRect(grip, Offset(join, top + handle / 2 - 1.dp.toPx()),
                Size(length, 2.dp.toPx()), CornerRadius(1.dp.toPx()))
        }
        Layout(modifier = Modifier.matchParentSize(), content = {
            for (mark in marks) {
                Text(mark.label, Modifier.testTag("timeline-rail-date-mark")
                    .background(colors.surfaceContainerHigh, CircleShape)
                    .border(.5.dp, colors.outlineVariant, CircleShape)
                    .padding(horizontal = 8.dp, vertical = 3.dp),
                    style = type.labelSmallEmphasized.copy(fontFeatureSettings = "tnum"),
                    color = colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Text(bubble, Modifier.testTag("timeline-rail-time")
                .background(colors.primary, CircleShape)
                .padding(horizontal = 12.dp, vertical = 7.dp),
                style = type.labelLargeEmphasized.copy(fontFeatureSettings = "tnum"),
                color = colors.onPrimary, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }) { children, bounds ->
            val x = railLabelStart.roundToPx().coerceAtMost(bounds.maxWidth)
            val limits = Constraints(maxWidth = (bounds.maxWidth - x - 8.dp.roundToPx()).coerceAtLeast(0), maxHeight = bounds.maxHeight)
            val tip = children.last().measure(limits)
            fun top(fraction: Float, height: Int) = (fraction * bounds.maxHeight - height / 2f)
                .roundToInt().coerceIn(0, bounds.maxHeight - height)
            val tipTop = top(fraction, tip.height)
            val labels = children.dropLast(1).map { it.measure(limits) }
            val gap = 4.dp.roundToPx()
            fun labelX(width: Int) = if (side == TimelineRailSide.Right) bounds.maxWidth - x - width else x
            layout(bounds.maxWidth, bounds.maxHeight) {
                var lastBottom = -gap
                for ((i, label) in labels.withIndex()) {
                    val y = top(marks[i].fraction, label.height)
                    if (y < lastBottom + gap || (y < tipTop + tip.height + gap && y + label.height + gap > tipTop)) continue
                    label.place(labelX(label.width), y)
                    lastBottom = y + label.height
                }
                tip.place(labelX(tip.width), tipTop)
            }
        }
    }
}
