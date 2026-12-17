package io.hydrion.hub.ui.chrome

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Timeline
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.hydrion.hub.R
import io.hydrion.hub.model.Message
import io.hydrion.hub.model.isActive
import io.hydrion.hub.model.visibleTextTokens
import io.hydrion.hub.provider.ModelSettingsFrame
import io.hydrion.hub.ui.composer.PanelWindow
import io.hydrion.hub.ui.messages.LocalMessageStyle
import io.hydrion.hub.ui.messages.timelineScheme
import io.hydrion.hub.ui.theme.HubShapes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.withContext
import java.text.NumberFormat
import java.util.Locale

internal val ContextPart.label: Int get() = when (this) {
    ContextPart.Messages -> R.string.context_messages
    ContextPart.Tools -> R.string.context_tools
    ContextPart.Skills -> R.string.context_skills
    ContextPart.System -> R.string.context_system
    ContextPart.Memory -> R.string.context_memory
    ContextPart.Workspace -> R.string.context_workspace
    ContextPart.Search -> R.string.context_search
    ContextPart.Attachments -> R.string.profile_attachments
    ContextPart.Cached -> R.string.context_cached_input
    ContextPart.Uncached -> R.string.turn_uncached
    ContextPart.Unattributed -> R.string.context_unattributed
    ContextPart.Free -> R.string.context_free
}

internal fun ContextPart.color(dark: Boolean): Color = when (this) {
    ContextPart.Messages -> Color(0xFF3B82F6)
    ContextPart.Tools -> Color(0xFFF59E0B)
    ContextPart.Skills -> Color(0xFFEAB308)
    ContextPart.System -> Color(0xFF909096)
    ContextPart.Memory -> Color(0xFF14B8A6)
    ContextPart.Workspace -> Color(0xFF64748B)
    ContextPart.Search -> Color(0xFF06B6D4)
    ContextPart.Attachments -> Color(0xFFBA8B69)
    ContextPart.Cached -> Color(0xFF3B82F6)
    ContextPart.Uncached -> Color(0xFF14B8A6)
    ContextPart.Unattributed -> if (dark) Color(0xFFA79AD1) else Color(0xFF736498)
    ContextPart.Free -> if (dark) Color(0xFF383838) else Color(0xFFCED3DC)
}

internal class ContextNumbers(locale: Locale) {
    private val counts = NumberFormat.getIntegerInstance(locale)
    private val compact = NumberFormat.getNumberInstance(locale).apply { maximumFractionDigits = 1 }
    private val percent = NumberFormat.getPercentInstance(locale).apply { maximumFractionDigits = 1 }

    fun exact(count: Long) = counts.format(count)
    fun count(count: Long): String = when {
        count >= 1_000_000 -> compact.format(count / 1_000_000.0) + "M"
        count >= 10_000 -> compact.format(count / 1_000.0) + "k"
        else -> exact(count)
    }
    fun share(fraction: Double): String {
        if (fraction > 0 && fraction < 0.001) return "<" + percent.format(0.001)
        val label = percent.format(fraction)
        if (fraction != 1.0 && label == percent.format(1)) return (if (fraction < 1) "<" else ">") + label
        return label
    }
}

internal val ContextUsage.sourceLabel: Int get() = when {
    usesEstimate -> R.string.context_estimated
    tokens != null -> R.string.context_reported
    else -> R.string.context_unreported
}

/** Only subscribed while the panel is visible. The rest of history is immutable during a
 * stream, so sampling an in-flight reply never requires recounting past turns or the draft. */
@Composable
internal fun visibleHistoryEstimate(history: List<Message>, active: Message?): Long? {
    val latest by rememberUpdatedState(active)
    val count = remember(history) { mutableStateOf<Long?>(null) }
    LaunchedEffect(count) {
        val base = withContext(Dispatchers.Default) {
            history.sumOf { message ->
                ensureActive()
                if (message.status.isActive) 0L else message.visibleTextTokens()
            }
        }
        snapshotFlow { latest }.conflate().collect { row ->
            count.value = if (row == null) base else base + withContext(Dispatchers.Default) { row.visibleTextTokens() }
            if (row != null) delay(300)
        }
    }
    return count.value
}

private enum class InteractionDetail { Summary, Usage, Requests }

@Composable
internal fun InteractionContextWindow(usage: ContextUsage, historyTokens: Long?, onManage: (() -> Unit)?, close: () -> Unit) {
    var detail by rememberSaveable { mutableStateOf(InteractionDetail.Summary) }
    val scroll = rememberScrollState()
    val back = {
        when (detail) {
            InteractionDetail.Summary -> close()
            InteractionDetail.Usage -> detail = InteractionDetail.Summary
            InteractionDetail.Requests -> detail = InteractionDetail.Usage
        }
    }
    MaterialTheme(colorScheme = timelineScheme(LocalMessageStyle.current.tone)) {
        PanelWindow(back) {
            Box(Modifier.fillMaxSize().testTag("interaction-context-window")) {
                when (detail) {
                    InteractionDetail.Summary -> ModelSettingsFrame(stringResource(R.string.panel_interaction_context), back) {
                        ContextWindowPanel(usage, historyTokens, onManage, { detail = InteractionDetail.Usage }, scroll)
                    }
                    else -> Box(Modifier.fillMaxSize().safeDrawingPadding()) {
                        if (detail == InteractionDetail.Usage) ContextUsageDetails(usage, back) { detail = InteractionDetail.Requests }
                        else ContextRequestTimeline(usage.timeline, back)
                    }
                }
            }
        }
    }
}

@Composable
private fun ContextWindowPanel(usage: ContextUsage, historyTokens: Long?, onManage: (() -> Unit)?,
    onUsage: () -> Unit, scroll: ScrollState) {
    val locale = LocalConfiguration.current.locales[0]
    val numbers = remember(locale) { ContextNumbers(locale) }
    val colors = MaterialTheme.colorScheme
    val unknown = stringResource(R.string.context_unmeasured)
    val limit = usage.window?.toLong()
    val unknownLimit = stringResource(R.string.context_unknown_limit)
    val used = usage.tokens?.let { (if (usage.usesEstimate) "≈" else "") + numbers.count(it) }
    val ratio = stringResource(R.string.context_used_of, used ?: "—", limit?.let(numbers::count) ?: unknownLimit)
    val exact = stringResource(R.string.context_used_of, usage.tokens?.let(numbers::exact) ?: unknown, limit?.let(numbers::exact) ?: unknownLimit)
    val share = usage.share(usage.tokens)?.let(numbers::share)
    val parts = remember(usage) {
        ContextPart.entries.filter {
            when (it) {
                ContextPart.Unattributed -> usage.reportedInput != null
                ContextPart.Cached, ContextPart.Uncached, ContextPart.Attachments -> false
                else -> true
            }
        }
    }
    val heading = stringResource(R.string.context_window)
    val reading = if (share == null) ratio else stringResource(R.string.context_used_share, ratio, share)
    val source = stringResource(usage.sourceLabel)
    val limitText = limit?.let(numbers::exact) ?: unknownLimit
    val historyText = historyTokens?.let { "≈" + numbers.exact(it) } ?: unknown
    val historyScope = stringResource(R.string.context_history_scope)
    Column(Modifier.fillMaxWidth().summaryScrollbar(scroll, colors.onSurfaceVariant)
        .verticalScroll(scroll).padding(horizontal = 14.dp, vertical = 10.dp)) {
        Column(Modifier.fillMaxWidth().testTag("context-usage-summary")
            .clickable(role = Role.Button, onClickLabel = stringResource(R.string.context_usage_details), onClick = onUsage)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(heading, Modifier.weight(1f), fontSize = 17.sp,
                    lineHeight = 21.sp, fontWeight = FontWeight.SemiBold, color = colors.onSurface)
                Text(reading,
                    Modifier.weight(1.2f).semantics { stateDescription = exact }, fontSize = 14.sp, lineHeight = 18.sp,
                    textAlign = TextAlign.End, fontWeight = FontWeight.Medium, color = colors.onSurface)
            }
            Text(source, Modifier.fillMaxWidth(), style = MaterialTheme.typography.labelSmall,
                color = if (usage.usesEstimate) colors.primary else colors.onSurfaceVariant, textAlign = TextAlign.End)
            Spacer(Modifier.height(8.dp))
            ContextSegments(usage, parts)
        }
        Spacer(Modifier.height(6.dp))
        ContextInfoRow(R.string.context_model_limit, limitText, "context-model-limit", usage.modelName)
        ContextInfoRow(R.string.context_visible_history, historyText, "context-visible-history")
        Text(historyScope, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
        Spacer(Modifier.height(6.dp))
        ContextPartRows(usage, parts, numbers)
        Spacer(Modifier.height(4.dp))
        if (onManage != null) {
            Row(Modifier.fillMaxWidth().clip(HubShapes.Small).clickable(role = Role.Button, onClick = onManage)
                .heightIn(min = 48.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(painterResource(R.drawable.ic_context_management), null, Modifier.size(19.dp), tint = colors.onSurface)
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.context_management), fontSize = 15.sp, fontWeight = FontWeight.Medium, color = colors.onSurface)
                    Text(stringResource(R.string.context_manage_limit), style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                }
                Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null, Modifier.size(19.dp), tint = colors.onSurfaceVariant)
            }
        }
    }
}

@Composable
internal fun ContextSegments(usage: ContextUsage, parts: List<ContextPart>) {
    val colors = MaterialTheme.colorScheme
    val dark = colors.surface.luminance() < colors.onSurface.luminance()
    Canvas(Modifier.fillMaxWidth().height(8.dp).clip(CircleShape).testTag("context-segments")) {
        // A neutral track with no colored segment means the share is unknown.
        drawRect(colors.outlineVariant.copy(alpha = .4f))
        var used = 0f
        for (part in parts) {
            val amount = usage.share(usage.count(part)) ?: continue
            val width = (size.width * amount.coerceIn(0.0, 1.0)).toFloat().coerceAtMost((size.width - used).coerceAtLeast(0f))
            val x = if (layoutDirection == LayoutDirection.Ltr) used else size.width - used - width
            if (width > 0f) drawRect(part.color(dark), Offset(x, 0f), Size(width, size.height))
            used += width
        }
    }
}

@Composable
internal fun ContextPartRows(usage: ContextUsage, parts: List<ContextPart>, numbers: ContextNumbers,
    compact: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    val dark = colors.surface.luminance() < colors.onSurface.luminance()
    val unknown = stringResource(R.string.context_unmeasured)
    for (part in parts) {
        val amount = usage.count(part)
        val portion = usage.share(amount)
        val unmeasured = compact && amount == null
        Row(Modifier.fillMaxWidth().heightIn(min = 24.dp)
            .testTag("context-part-" + part.name).semantics(mergeDescendants = true) {
                if (unmeasured) stateDescription = unknown
            },
            verticalAlignment = Alignment.CenterVertically) {
            val dot = part.color(dark)
            Spacer(Modifier.size(8.dp).background(if (unmeasured) dot.copy(alpha = .5f) else dot, RoundedCornerShape(3.dp)))
            Spacer(Modifier.width(6.dp))
            Text(stringResource(part.label), Modifier.weight(1.65f), fontSize = 14.sp, lineHeight = 18.sp,
                fontWeight = FontWeight.Medium, color = colors.onSurface)
            // A missing measurement gets one placeholder across both numeric columns.
            Text(amount?.let(numbers::count) ?: if (compact) "—" else unknown,
                Modifier.weight(if (unmeasured) 1.65f else 1f), fontSize = 13.sp, lineHeight = 17.sp,
                color = colors.onSurfaceVariant, textAlign = TextAlign.End)
            if (!unmeasured && (portion != null || compact)) {
                Text(portion?.let(numbers::share) ?: "—", Modifier.weight(.65f).padding(start = 4.dp),
                    fontSize = 13.sp, lineHeight = 17.sp, color = colors.onSurfaceVariant, textAlign = TextAlign.End)
            }
        }
    }
}

@Composable
private fun ContextPanelLink(label: Int, icon: ImageVector, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().clip(HubShapes.Small).clickable(role = Role.Button, onClick = onClick)
        .heightIn(min = 48.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(19.dp), tint = colors.onSurface)
        Spacer(Modifier.width(10.dp))
        Text(stringResource(label), Modifier.weight(1f), fontSize = 15.sp, fontWeight = FontWeight.Medium, color = colors.onSurface)
        Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null, Modifier.size(19.dp), tint = colors.onSurfaceVariant)
    }
}

@Composable
internal fun ContextDetailPage(title: Int, tag: String, onBack: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    val colors = MaterialTheme.colorScheme
    val scroll = rememberScrollState()
    Column(Modifier.fillMaxWidth().testTag(tag)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, stringResource(R.string.settings_back)) }
            Text(stringResource(title), style = MaterialTheme.typography.titleMedium, color = colors.onSurface)
        }
        Column(Modifier.fillMaxWidth().weight(1f, fill = false).summaryScrollbar(scroll, colors.onSurfaceVariant)
            .verticalScroll(scroll).padding(start = 14.dp, end = 14.dp, bottom = 12.dp), content = content)
    }
}

@Composable
internal fun ContextUsageDetails(usage: ContextUsage, onBack: () -> Unit, onTimeline: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val locale = LocalConfiguration.current.locales[0]
    val numbers = remember(locale) { ContextNumbers(locale) }
    val estimate = usage.estimate
    val reported = usage.reported
    ContextDetailPage(R.string.context_usage_details, "context-usage-details", onBack) {
        usage.modelName?.let { Text(it, style = MaterialTheme.typography.labelLarge, color = colors.onSurface) }
        Text(usage.requestNumber?.let { stringResource(R.string.context_usage_request_number, it) }
            ?: stringResource(R.string.context_usage_request_scope),
            style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        UsageSection(R.string.context_local_estimate)
        ContextInfoRow(R.string.context_input_tokens, estimate?.let { "≈" + numbers.exact(it.total) }
            ?: stringResource(R.string.context_no_estimate), "usage-estimate")
        if (estimate != null) {
            ContextInfoRow(R.string.context_messages, "≈" + numbers.exact(estimate.messages), "usage-estimate-messages")
            ContextInfoRow(R.string.context_system, "≈" + numbers.exact(estimate.system), "usage-estimate-system")
            ContextInfoRow(R.string.context_tools, "≈" + numbers.exact(estimate.tools), "usage-estimate-tools")
        } else {
            Text(stringResource(R.string.context_estimate_scope), style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant)
        }
        UsageSection(R.string.context_provider_usage)
        ContextInfoRow(R.string.context_input_tokens, usage.reportedInput?.let(numbers::exact)
            ?: stringResource(R.string.context_usage_not_reported), "usage-reported-input")
        ReportedCount(R.string.context_cached_input, reported?.cachedInputTokens, numbers, "usage-reported-cache")
        ReportedCount(R.string.context_output_tokens, reported?.outputTokens, numbers, "usage-reported-output")
        ReportedCount(R.string.context_reasoning_tokens, reported?.reasoningTokens, numbers, "usage-reported-reasoning")
        ReportedCount(R.string.context_total_tokens, reported?.totalTokens, numbers, "usage-reported-total")
        if (estimate != null && usage.reportedInput != null) {
            val difference = usage.reportedInput - estimate.total
            HorizontalDivider(Modifier.padding(vertical = 8.dp))
            ContextInfoRow(R.string.context_input_difference, (if (difference > 0) "+" else "") + numbers.exact(difference),
                "usage-input-difference")
        }
        ContextPanelLink(R.string.context_request_timeline, Icons.Outlined.Timeline, onTimeline)
    }
}

@Composable
private fun UsageSection(title: Int) {
    Text(stringResource(title), Modifier.padding(top = 12.dp, bottom = 4.dp).semantics { heading() },
        style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
}

@Composable
private fun ReportedCount(label: Int, count: Long?, numbers: ContextNumbers, tag: String) {
    if (count != null && count >= 0) ContextInfoRow(label, numbers.exact(count), tag)
}

/** Draw on the viewport. Its native scroll state already owns touch and accessibility. */
internal fun Modifier.summaryScrollbar(scroll: ScrollState, ink: Color) = drawWithContent {
    drawContent()
    val overflow = scroll.maxValue
    if (overflow <= 0 || overflow == Int.MAX_VALUE || size.height <= 0f) return@drawWithContent
    val thickness = 3.dp.toPx()
    val x = size.width - 4.dp.toPx() - thickness
    val top = minOf(16.dp.toPx(), size.height / 4f)
    val track = size.height - 2f * top
    val visibleFraction = size.height / (size.height + overflow)
    val thumb = (track * visibleFraction).coerceAtLeast(minOf(thickness, track))
    val offset = (track - thumb) * (scroll.value.toFloat() / overflow).coerceIn(0f, 1f)
    val radius = CornerRadius(thickness / 2f)
    drawRoundRect(ink.copy(alpha = .22f), Offset(x, top), Size(thickness, track), radius)
    drawRoundRect(ink.copy(alpha = .86f), Offset(x, top + offset), Size(thickness, thumb), radius)
}

@Composable
private fun ContextInfoRow(label: Int, value: String, tag: String, detail: String? = null) {
    ContextInfoRow(stringResource(label), value, tag, detail)
}

@Composable
internal fun ContextInfoRow(label: String, value: String, tag: String, detail: String? = null) {
    Row(Modifier.fillMaxWidth().heightIn(min = 24.dp).testTag(tag).semantics(mergeDescendants = true) {},
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 8.dp)) {
            Text(label, fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurface)
            if (detail != null) Text(detail, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Text(value, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
