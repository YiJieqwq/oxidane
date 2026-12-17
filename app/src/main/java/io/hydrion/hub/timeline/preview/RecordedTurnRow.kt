package io.hydrion.hub.timeline.preview

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Cable
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import io.hydrion.hub.R
import io.hydrion.hub.timeline.*
import io.hydrion.hub.ui.pageSearchTarget
import io.hydrion.hub.ui.messages.ReplyVersionSwitcher
import io.hydrion.hub.ui.messages.replyToolIcon
import io.hydrion.hub.ui.theme.HubShapes
import java.util.Locale
import java.math.BigDecimal
import kotlin.math.roundToInt

private val neutralInk = Color(0xFF89909C)
private val markerBand = 12.dp
private val railWidth = 4.dp

private fun DrawScope.railCenter() = if (layoutDirection == LayoutDirection.Ltr) 8.dp.toPx() else size.width - 8.dp.toPx()

internal fun PhaseInk?.color(): Color = when (this) {
    PhaseInk.CONNECTION -> Color(0xFF74D6C5)
    PhaseInk.REASONING -> Color(0xFFBCA2EB)
    PhaseInk.TOOL -> Color(0xFFE7B66F)
    PhaseInk.TEXT -> Color(0xFF88C4E8)
    PhaseInk.OTHER, null -> neutralInk
}

// Each segment stays within its recorded interval. Reserve up to 1 dp on each
// side of a split and shrink the gap before sacrificing a short observation.
internal fun DrawScope.railSegment(x: Float, start: Float, end: Float, color: Color,
    insetStart: Boolean = false, insetEnd: Boolean = false) {
    if (end <= start) return
    val gap = minOf(1.dp.toPx(), ((end - start - 1f) / 2).coerceAtLeast(0f))
    val top = if (insetStart) start + gap else start
    val bottom = if (insetEnd) end - gap else end
    val width = railWidth.toPx()
    val radius = minOf(width, bottom - top) / 2
    drawRoundRect(color, Offset(x - width / 2, top), Size(width, bottom - top), CornerRadius(radius))
}

internal fun DrawScope.railNode(point: Offset, radius: Float, ink: Color, complete: Boolean) {
    if (complete) drawCircle(ink, radius, point)
    else {
        val stroke = radius * .5f
        drawCircle(ink, radius - stroke / 2, point, style = Stroke(stroke))
    }
}

private fun Modifier.cardRail(card: StoredTurnCard) = drawBehind {
    val x = railCenter()
    if (card.railBands.isEmpty()) railSegment(x, 0f, size.height, neutralInk)
    else for (band in card.railBands) {
        railSegment(x, (band.from * size.height).roundToInt().toFloat(),
            (band.to * size.height).roundToInt().toFloat(), band.ink.color(),
            insetStart = band.from > 0, insetEnd = band.to < 1)
    }
}

@Composable
private fun RailStop(stroke: DividerStroke, tag: String, endpoint: Boolean) {
    val ink = MaterialTheme.colorScheme.onBackground
    Canvas(Modifier.fillMaxWidth().height(markerBand).testTag(tag)) {
        railNode(Offset(railCenter(), center.y), (if (endpoint) 4.dp else 3.dp).toPx(), ink,
            complete = stroke == DividerStroke.SOLID)
    }
}

@Composable
internal fun RecordedTurnRow(card: StoredTurnCard, expanded: Boolean, version: String?, first: Boolean, last: Boolean,
    showRecordedStatus: Boolean = false, onSelect: (Int) -> Unit, toggle: () -> Unit) {
    val id = card.turn.id
    val dividers = turnDividers(first, card.outcome)
    Column(Modifier.fillMaxWidth()) {
        dividers.opening?.let { RailStop(it, "preview-opening:$id", endpoint = true) }
        PreviewTurnCard(card, expanded, version, showRecordedStatus, onSelect, toggle)
        RailStop(dividers.closing, "preview-end:$id", endpoint = last)
    }
}

private fun Outcome?.label() = when (this) {
    Outcome.COMPLETED -> R.string.recorded_completed
    Outcome.INTERRUPTED -> R.string.recorded_interrupted
    Outcome.CANCELLED -> R.string.recorded_cancelled
    Outcome.FAILED -> R.string.recorded_failed
    null -> R.string.recorded_unknown
}

@Composable
private fun PreviewTurnCard(card: StoredTurnCard, expanded: Boolean, version: String?, showRecordedStatus: Boolean, onSelect: (Int) -> Unit, toggle: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val fill = if (colors.surface.luminance() < colors.onSurface.luminance()) Color(0xFF1B2023) else colors.surfaceContainerHigh
    val style = MaterialTheme.typography
    val id = card.turn.id
    val status = stringResource(if (expanded) R.string.turn_expanded else R.string.turn_collapsed)
    val resources = LocalContext.current.resources
    val multipleVersions = card.generations.size > 1
    val versionTarget = if (version != null) Modifier.pageSearchTarget(version) else Modifier
    val missingTokens = stringResource(R.string.timeline_preview_unreported_tokens)
    val timeStatus = card.timing as? TurnRail.Unavailable
    val timingDescription = if (timeStatus != null) stringResource(if (timeStatus == TurnRail.Unavailable.OVERLAP)
        R.string.timeline_preview_overlap else R.string.timeline_preview_no_time) else null
    Box(Modifier.fillMaxWidth().testTag("preview-rail:$id").cardRail(card).padding(start = 24.dp)) {
        Column(Modifier.fillMaxWidth().testTag("preview-card:$id")
            .background(fill, HubShapes.Small).animateContentSize()) {
            Box(Modifier.fillMaxWidth().testTag("preview-toggle:$id").clickable(role = Role.Button, onClick = toggle)
                .semantics { stateDescription = status }.padding(horizontal = 14.dp, vertical = 12.dp)) {
                Column(Modifier.fillMaxWidth().pageSearchTarget(id), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Row(Modifier.fillMaxWidth().then(if (multipleVersions) Modifier else versionTarget), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        Text(card.title(resources), Modifier.weight(1f).semantics { heading() },
                            color = colors.onSurfaceVariant, style = style.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(card.labels.stamp, color = colors.onSurfaceVariant, style = style.labelMedium, maxLines = 1)
                        Icon(if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, null,
                            Modifier.size(16.dp), tint = colors.onSurfaceVariant)
                    }
                    Text(card.labels.heading, color = colors.onSurface, style = style.bodyLarge, maxLines = 1,
                        overflow = TextOverflow.Ellipsis)
                    val metrics = card.metrics(resources)
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(metrics, Modifier.weight(1f).testTag("preview-metrics:$id").semantics {
                            contentDescription = listOfNotNull(metrics, missingTokens, timingDescription).joinToString(". ")
                        }, color = colors.onSurfaceVariant, style = style.bodySmall.copy(fontFeatureSettings = "tnum"))
                        if (showRecordedStatus) {
                            val statusLabel = stringResource(card.outcome.label())
                            Text(if (card.terminalOrigin == Origin.RECOVERY) stringResource(R.string.recorded_locally, statusLabel)
                                else statusLabel, style = style.labelSmall, color = colors.onSurfaceVariant)
                        }
                        if (multipleVersions && version != null) {
                            ReplyVersionSwitcher(card.generations.indexOf(version), card.generations.size, versionTarget, onSelect = onSelect)
                        }
                    }
                }
            }
            if (expanded) Column(Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, bottom = 14.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)) {
                HorizontalDivider(color = colors.outlineVariant)
                for (line in card.labels.lines) {
                    // Generation records are represented by the summary's version control.
                    if (line.id != version && line.visibleIn(version)) key(line.id) { StepLine(card, line, showRecordedStatus) }
                }
            }
        }
    }
}

@Composable
private fun StepLine(card: StoredTurnCard, line: CardLine, showRecordedStatus: Boolean) {
    val colors = MaterialTheme.colorScheme
    val style = MaterialTheme.typography
    val ink = line.stepInk
    val target = Modifier.fillMaxWidth().pageSearchTarget(line.id)
    val summary = line.summary ?: line.body
    if (ink == null) {
        Column(target.padding(start = 32.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(line.label, color = colors.onSurfaceVariant, style = style.labelSmall)
                if (summary.isNotEmpty()) Text(summary, color = colors.onSurfaceVariant, style = style.bodySmall,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            line.requestResult?.let { Text(it, color = colors.onSurfaceVariant, style = style.labelSmall) }
        }
        return
    }
    val color = ink.color()
    val phase = line.phase
    val elapsed = recordedMillis(phase?.start, phase?.end) ?: line.measure?.elapsed
    val span = remember(card, phase) {
        if (phase == null) null else (turnRail(card.start, card.end, listOf(phase), 1.0) as? TurnRail.Measured)
            ?.spans?.firstOrNull { it.event == line.id }
    }
    Row(target.testTag("preview-step:" + line.id).padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.size(24.dp).background(color.copy(alpha = .14f), HubShapes.Small), contentAlignment = Alignment.Center) {
            if (ink == PhaseInk.CONNECTION) Icon(Icons.Outlined.Cable, null,
                Modifier.size(16.dp).testTag("preview-connection-icon:" + line.id), tint = color)
            else if (ink == PhaseInk.TEXT) Icon(Icons.Outlined.ChatBubbleOutline, null, Modifier.size(16.dp), tint = color)
            else {
                val glyph = when (ink) {
                    PhaseInk.REASONING -> R.drawable.lucide_lightbulb
                    PhaseInk.TOOL -> replyToolIcon(line.body)
                    else -> R.drawable.lucide_file_text
                }
                Icon(painterResource(glyph), null, Modifier.size(16.dp), tint = color)
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Row(Modifier.fillMaxWidth().heightIn(min = 24.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                if (ink == PhaseInk.CONNECTION) {
                    Text(line.label, Modifier.weight(1f), color = colors.onSurface, style = style.labelLarge)
                } else {
                    Text(line.label, color = colors.onSurface, style = style.labelLarge)
                    Text(summary, Modifier.weight(1f), color = colors.onSurfaceVariant, style = style.bodySmall,
                        fontFamily = if (ink == PhaseInk.TOOL) FontFamily.Monospace else null,
                        maxLines = if (line.summary == null && showRecordedStatus && ink == PhaseInk.TEXT) Int.MAX_VALUE else 1, overflow = TextOverflow.Ellipsis)
                }
                if (elapsed != null) Text(stringResource(R.string.turn_step_seconds, BigDecimal.valueOf(elapsed, 3)),
                    color = colors.onSurfaceVariant, style = style.labelSmall.copy(fontFeatureSettings = "tnum"))
                else if (ink == PhaseInk.CONNECTION || showRecordedStatus) Text(stringResource(R.string.thread_not_recorded),
                    color = colors.onSurfaceVariant, style = style.labelSmall)
            }
            line.call?.let { call ->
                Text(call.state, style = style.labelSmall, color = colors.onSurfaceVariant)
                if (call.partial && call.output.isNotEmpty()) Text(stringResource(R.string.recorded_partial_output),
                    style = style.labelSmall, color = colors.onSurfaceVariant)
                for (chunk in call.output) {
                    val text = when (chunk.display) {
                        OutputDisplay.TEXT -> chunk.text
                        OutputDisplay.REDACTED -> stringResource(R.string.recorded_output_redacted)
                        OutputDisplay.TRUNCATED -> stringResource(R.string.recorded_output_truncated)
                        null -> continue
                    }
                    Text("${chunk.channel.name.lowercase(Locale.ROOT)} · $text", style = style.bodySmall, fontFamily = FontFamily.Monospace)
                }
                if (call.pending) Text(stringResource(R.string.recorded_output_pending),
                    style = style.labelSmall, color = colors.onSurfaceVariant)
                call.displayJson?.takeIf { line.summary == null }?.let { Text(it, style = style.bodySmall, fontFamily = FontFamily.Monospace) }
                Text(when {
                    call.delivered -> stringResource(R.string.recorded_tool_written)
                    call.queuedSlot != null -> stringResource(R.string.recorded_tool_enqueued, call.queuedSlot.toLong() + 1)
                    else -> stringResource(R.string.recorded_tool_no_delivery)
                },
                    style = style.labelSmall, color = colors.onSurfaceVariant)
            }
            if (showRecordedStatus && ink == PhaseInk.TEXT) {
                val status = stringResource(line.outcome.label())
                val source = when (line.terminalOrigin) {
                    Origin.CLIENT, Origin.RECOVERY -> R.string.recorded_locally
                    Origin.PROVIDER -> R.string.recorded_by_provider
                    else -> null
                }
                Text(if (source == null) status else stringResource(source, status),
                    style = style.labelSmall, color = colors.onSurfaceVariant)
            }
            val from = span?.topPx ?: line.measure?.from
            val to = span?.bottomPx ?: line.measure?.to
            if (from != null && to != null) Canvas(Modifier.fillMaxWidth().height(3.dp).testTag("preview-duration:" + line.id)) {
                val radius = CornerRadius(size.height / 2)
                drawRoundRect(colors.outlineVariant, cornerRadius = radius)
                val left = (if (layoutDirection == LayoutDirection.Ltr) from else 1 - to).toFloat() * size.width
                drawRoundRect(color, Offset(left, 0f), Size((to - from).toFloat() * size.width, size.height), radius)
            }
        }
    }
}
