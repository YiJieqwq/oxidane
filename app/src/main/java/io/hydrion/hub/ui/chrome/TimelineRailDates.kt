package io.hydrion.hub.ui.chrome

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import io.hydrion.hub.R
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
    val pattern = when {
        step >= 365 * 86_400_000L -> "uuuu"
        step >= 28 * 86_400_000L -> "uuuu-MM"
        step >= 86_400_000L -> "uuuu-MM-dd"
        step >= 60_000 -> "MM-dd HH:mm"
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

internal data class RailLabel(val fraction: Float, val label: String)

@Composable
internal fun RailHints(fraction: Float, time: Long?, marks: List<RailLabel>, zone: ZoneId,
    modifier: Modifier, pending: Boolean = false) {
    val locale = LocalConfiguration.current.locales[0]
    val stamp = remember(zone, locale) { DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss.SSS", locale).withZone(zone) }
    val bubble = if (pending) stringResource(R.string.panel_loading)
        else time?.let { stamp.format(Instant.ofEpochMilli(it)) } ?: stringResource(R.string.thread_not_recorded)
    Box(modifier) {
        Canvas(Modifier.matchParentSize().testTag("timeline-rail-dates")) {
            val x = if (layoutDirection == LayoutDirection.Ltr) 24.dp.toPx() else size.width - 24.dp.toPx()
            for (mark in marks) {
                val y = size.height * mark.fraction
                drawCircle(Color.DarkGray, 3.8.dp.toPx(), Offset(x, y))
                drawCircle(Color.White, 2.5.dp.toPx(), Offset(x, y))
            }
            val handle = minOf(18.dp.toPx(), size.height)
            val top = (fraction * size.height - handle / 2).coerceIn(0f, size.height - handle)
            drawRoundRect(Color.White, Offset(x - 3.dp.toPx(), top), Size(6.dp.toPx(), handle), CornerRadius(3.dp.toPx()))
        }
        Layout(modifier = Modifier.matchParentSize(), content = {
            for (mark in marks) {
                Text(mark.label, Modifier.testTag("timeline-rail-date-mark").background(Color(0xFF1D1D1D), CircleShape).padding(horizontal = 6.dp, vertical = 2.dp),
                    style = MaterialTheme.typography.labelSmall, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Text(bubble, Modifier.testTag("timeline-rail-time").background(Color(0xFF181818), CircleShape)
                .border(1.dp, Color(0xFF787878), CircleShape)
                .padding(horizontal = 10.dp, vertical = 5.dp), style = MaterialTheme.typography.labelLarge,
                color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }) { children, bounds ->
            val x = 38.dp.roundToPx().coerceAtMost(bounds.maxWidth)
            val limits = Constraints(maxWidth = bounds.maxWidth - x, maxHeight = bounds.maxHeight)
            val tip = children.last().measure(limits)
            fun top(fraction: Float, height: Int) = (fraction * bounds.maxHeight - height / 2f)
                .roundToInt().coerceIn(0, bounds.maxHeight - height)
            val tipTop = top(fraction, tip.height)
            val labels = children.dropLast(1).map { it.measure(limits) }
            val gap = 4.dp.roundToPx()
            layout(bounds.maxWidth, bounds.maxHeight) {
                var lastBottom = -gap
                for ((i, label) in labels.withIndex()) {
                    val y = top(marks[i].fraction, label.height)
                    if (y < lastBottom + gap || (y < tipTop + tip.height + gap && y + label.height + gap > tipTop)) continue
                    label.placeRelative(x, y)
                    lastBottom = y + label.height
                }
                tip.placeRelative(x, tipTop)
            }
        }
    }
}
