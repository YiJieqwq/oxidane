package io.hydrion.hub.ui.messages

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.hydrion.hub.R
import io.hydrion.hub.ui.theme.HubShapes
import java.math.BigDecimal
import java.math.RoundingMode
import java.text.NumberFormat

@Composable
internal fun replyUsagePercent(value: Double): String {
    val locale = LocalConfiguration.current.locales[0]
    return remember(locale, value) {
        NumberFormat.getPercentInstance(locale).apply { maximumFractionDigits = 1 }.format(value)
    }
}

@Composable
internal fun ReplyUsagePanel(usage: ReplyUsageReading) {
    val colors = MaterialTheme.colorScheme
    val shares = usage.contextShares
    val bands = listOf(
        UsageBand("cached", R.string.turn_usage_cached_short, usage.input.subset, shares?.cached, colors.primary),
        UsageBand("input", R.string.turn_input, usage.input.remainder, shares?.uncached, colors.primary.copy(alpha = .45f)),
        UsageBand("output", R.string.turn_output, usage.output.total, shares?.output, colors.tertiary),
        UsageBand("free", null, null, shares?.remaining, colors.surfaceContainerHighest)
    )
    val unrecorded = stringResource(R.string.thread_not_recorded)
    val config = LocalConfiguration.current
    val locale = config.locales[0]
    val numbers = remember(locale) { NumberFormat.getIntegerInstance(locale) }
    val total = usage.contextTotal
    val ratio = usage.contextFraction
    val context = when {
        total == null -> unrecorded
        usage.window == null || ratio == null -> numbers.format(total)
        else -> {
            val percent = remember(locale, ratio) {
                NumberFormat.getPercentInstance(locale).apply {
                    maximumFractionDigits = 0
                    roundingMode = RoundingMode.HALF_UP
                }.format(ratio)
            }
            stringResource(R.string.turn_usage_popup_context, compactContextCount(total),
                compactContextCount(usage.window.toLong()), percent)
        }
    }
    Surface(modifier = Modifier.testTag("turn-usage-panel"), shape = HubShapes.Small,
        color = colors.surface, shadowElevation = 4.dp) {
        // Material's rich tooltip cap gives the three legend entries room on a regular phone.
        Column(Modifier.width((config.screenWidthDp - 16).coerceIn(1, 320).dp)
            .heightIn(max = (config.screenHeightDp - 16).coerceAtLeast(1).dp)
            .verticalScroll(rememberScrollState()).padding(horizontal = 14.dp, vertical = 11.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(stringResource(R.string.turn_usage_popup_title), style = MaterialTheme.typography.titleSmall)
            UsageMetric(R.string.thread_context, context, modifier = Modifier.testTag("usage-context-row"),
                valueColor = if ((ratio ?: 0.0) >= .9) colors.error else colors.onSurface)
            val painted = bands.filter { (it.share ?: 0.0) > 0 }
            if (painted.isNotEmpty()) ContextBar(painted)
            val named = bands.filter { it.label != null && (it.count ?: 0) > 0 }
            if (named.isNotEmpty()) ContextLegend(named, numbers)
            val hasTokenRecord = usage.total != null || usage.input.total != null || usage.input.subset != null ||
                usage.output.total != null || usage.output.subset != null
            if (hasTokenRecord && (total == null || usage.input.remainder == null)) {
                Text(stringResource(R.string.turn_usage_breakdown_incomplete), style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant)
            }
            HorizontalDivider(Modifier.padding(vertical = 2.dp), color = colors.outlineVariant)
            usage.recordedSteps?.let { UsageMetric(R.string.turn_usage_request_steps, numbers.format(it)) }
            UsageMetric(R.string.turn_tps, usage.tokensPerSecond?.let { stringResource(R.string.turn_tps_value, it) } ?: unrecorded)
            UsageMetric(R.string.turn_elapsed, usage.durationMs?.let {
                stringResource(R.string.turn_usage_duration_seconds, BigDecimal.valueOf(it, 3))
            } ?: unrecorded)
            UsageMetric(R.string.turn_usage_ttft_short, usage.ttftMs?.let { localizedDuration(it) } ?: unrecorded)
        }
    }
}

internal data class UsageBand(val key: String, val label: Int?, val count: Long?, val share: Double?, val color: Color)

@Composable
private fun compactContextCount(count: Long): String {
    val locale = LocalConfiguration.current.locales[0]
    return remember(count, locale) {
        val (unit, suffix) = when {
            count >= 1_000_000_000L -> 1_000_000_000L to "B"
            count >= 1_000_000L -> 1_000_000L to "M"
            count >= 1_000L -> 1_000L to "K"
            else -> 1L to ""
        }
        NumberFormat.getNumberInstance(locale).apply {
            isGroupingUsed = false
            maximumFractionDigits = if (count % unit == 0L) 0 else 1
            minimumFractionDigits = maximumFractionDigits
            roundingMode = RoundingMode.HALF_UP
        }.format(BigDecimal.valueOf(count).divide(BigDecimal.valueOf(unit))) + suffix
    }
}

@Composable
internal fun ContextBar(bands: List<UsageBand>, tag: String = "usage-context-bar") {
    BoxWithConstraints(Modifier.fillMaxWidth().height(8.dp).testTag(tag).clearAndSetSemantics {}) {
        if (maxWidth <= 0.dp) return@BoxWithConstraints
        val gap = minOf(2.dp / maxWidth, .5f / bands.size)
        val paint = 1f - gap * (bands.size - 1)
        val dot = minOf(8.dp / maxWidth, paint / bands.size)
        // Keep a real nonzero category visible. Reserve space for later categories before sizing this one.
        val minimums = bands.map { band ->
            if (band.label == null) minOf(dot, band.share!!.toFloat() * paint) else dot
        }
        var remainingMinimum = minimums.sum()
        var remaining = paint
        var left = 0f
        bands.forEachIndexed { index, band ->
            remainingMinimum = (remainingMinimum - minimums[index]).coerceAtLeast(0f)
            val desired = maxOf(minimums[index], band.share!!.toFloat() * paint)
            val width = if (index == bands.lastIndex) remaining else minOf(desired, (remaining - remainingMinimum).coerceAtLeast(0f))
            MeasuredBarSegment(band.color, Modifier.matchParentSize().testTag("usage-segment-${band.key}"), left, width)
            remaining = (remaining - width).coerceAtLeast(0f)
            left += width + gap
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ContextLegend(bands: List<UsageBand>, numbers: NumberFormat) {
    FlowRow(Modifier.fillMaxWidth().testTag("usage-context-legend"),
        horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        bands.forEach { band ->
            Row(Modifier.width(IntrinsicSize.Max).testTag("usage-legend-${band.key}").semantics(mergeDescendants = true) {},
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Box(Modifier.size(6.dp).background(band.color, CircleShape))
                Text(stringResource(band.label!!), style = MaterialTheme.typography.labelSmall)
                Text(numbers.format(band.count), style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

@Composable
private fun UsageMetric(label: Int, value: String, modifier: Modifier = Modifier,
    valueColor: Color = MaterialTheme.colorScheme.onSurface) {
    Row(modifier.fillMaxWidth().semantics(mergeDescendants = true) {}, horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(label), Modifier.weight(1f), style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.labelMedium, color = valueColor)
    }
}
