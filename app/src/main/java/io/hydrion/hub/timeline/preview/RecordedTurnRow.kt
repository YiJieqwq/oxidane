package io.hydrion.hub.timeline.preview

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.HelpOutline
import androidx.compose.material.icons.outlined.Cable
import androidx.compose.material.icons.outlined.Cancel
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.PauseCircleOutline
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import io.hydrion.hub.R
import io.hydrion.hub.timeline.*
import io.hydrion.hub.ui.chrome.RailInk
import io.hydrion.hub.ui.chrome.TimelineCard
import io.hydrion.hub.ui.chrome.TimelineDetails
import io.hydrion.hub.ui.chrome.TimelineHeading
import io.hydrion.hub.ui.chrome.TimelineRailMotion
import io.hydrion.hub.ui.chrome.railInset
import io.hydrion.hub.ui.chrome.railNode
import io.hydrion.hub.ui.chrome.railSegment
import io.hydrion.hub.ui.chrome.timelineRailMotion
import io.hydrion.hub.ui.pageSearchTarget
import io.hydrion.hub.ui.messages.ReplyVersionSwitcher
import io.hydrion.hub.ui.messages.StepIndication
import io.hydrion.hub.ui.messages.replyToolIcon
import java.util.Locale
import java.math.BigDecimal
import kotlin.math.roundToInt

private val neutralInk = Color(0xFF89909C)
private val markerBand = 12.dp
internal val turnEndRadius = 4.dp
internal val turnEndInset = markerBand / 2 - turnEndRadius

internal fun PhaseInk?.color(): Color = when (this) {
    PhaseInk.CONNECTION -> Color(0xFF74D6C5)
    PhaseInk.REASONING -> Color(0xFFBCA2EB)
    PhaseInk.TOOL -> Color(0xFFE7B66F)
    PhaseInk.TEXT -> Color(0xFF88C4E8)
    PhaseInk.OTHER, null -> neutralInk
}

internal fun turnRailWidth(expanded: Boolean) = if (expanded) 6.dp else 4.dp

private fun Modifier.cardRail(card: StoredTurnCard, palette: RailInk, width: State<Dp>, motion: TimelineRailMotion) = drawBehind {
    val x = motion.side.x(size.width, 8.dp.toPx())
    if (card.railBands.isEmpty()) railSegment(x, 0f, size.height, motion.fade(palette.phase(neutralInk)), width = width.value)
    else for (band in card.railBands) {
        railSegment(x, (band.from * size.height).roundToInt().toFloat(),
            (band.to * size.height).roundToInt().toFloat(), motion.fade(palette.phase(band.ink.color())),
            insetStart = band.from > 0, insetEnd = band.to < 1, width = width.value)
    }
}

@Composable
private fun RailStop(stroke: DividerStroke, tag: String, endpoint: Boolean, visible: Boolean) {
    val ink = MaterialTheme.colorScheme.onBackground
    val motion = timelineRailMotion()
    Canvas(Modifier.fillMaxWidth().height(markerBand).testTag(tag)) {
        if (!visible) return@Canvas
        railNode(Offset(motion.side.x(size.width, 8.dp.toPx()), center.y),
            (if (endpoint) turnEndRadius else 3.dp).toPx(), motion.fade(ink),
            complete = stroke == DividerStroke.SOLID)
    }
}

@Composable
internal fun RecordedTurnRow(card: StoredTurnCard, expanded: Boolean, version: String?, first: Boolean, last: Boolean,
    showRecordedStatus: Boolean = false, showRail: Boolean = true, onSelect: (Int) -> Unit, toggle: () -> Unit) {
    val id = card.turn.id
    val dividers = turnDividers(first, card.outcome)
    Column(Modifier.fillMaxWidth()) {
        dividers.opening?.let { RailStop(it, "preview-opening:$id", endpoint = true, visible = showRail) }
        val preview = remember(card, version) { card.previewVersion(version) }
        PreviewTurnCard(preview, expanded, version, showRecordedStatus, showRail, onSelect, toggle)
        RailStop(dividers.closing, "preview-end:$id", endpoint = last, visible = showRail)
    }
}

private fun Outcome?.label() = when (this) {
    Outcome.COMPLETED -> R.string.recorded_completed
    Outcome.INTERRUPTED -> R.string.recorded_interrupted
    Outcome.CANCELLED -> R.string.recorded_cancelled
    Outcome.FAILED -> R.string.recorded_failed
    null -> R.string.recorded_unknown
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PreviewTurnCard(card: StoredTurnCard, expanded: Boolean, version: String?, showRecordedStatus: Boolean,
    showRail: Boolean, onSelect: (Int) -> Unit, toggle: () -> Unit) {
    val colors = MaterialTheme.colorScheme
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
    val rail = remember(colors.onBackground) { RailInk(colors.onBackground) }
    val railWidth = animateDpAsState(turnRailWidth(expanded),
        animationSpec = MotionScheme.expressive().fastEffectsSpec(), label = "Expanded timeline rail")
    val motion = timelineRailMotion()
    val spine = if (showRail) Modifier.cardRail(card, rail, railWidth, motion) else Modifier
    Box(Modifier.fillMaxWidth().testTag("preview-rail:$id").then(spine).railInset(motion)) {
        TimelineCard(Modifier.fillMaxWidth().testTag("preview-card:$id")) {
            Box(Modifier.fillMaxWidth().testTag("preview-toggle:$id")
                .clickable(interactionSource = null, indication = StepIndication, role = Role.Button, onClick = toggle)
                .semantics { stateDescription = status }.padding(horizontal = 14.dp, vertical = 11.dp)) {
                Column(Modifier.fillMaxWidth().pageSearchTarget(id), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    TimelineHeading(card.title(resources), card.labels.stamp, expanded,
                        modifier = if (multipleVersions) Modifier else versionTarget)
                    Text(card.labels.heading, color = colors.onSurface, style = style.titleMediumEmphasized,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    val metrics = card.metrics(resources)
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(metrics, Modifier.testTag("preview-metrics:$id").semantics {
                                contentDescription = listOfNotNull(metrics, missingTokens, timingDescription).joinToString(". ")
                            }, color = colors.onSurfaceVariant, style = style.bodySmall.copy(fontFeatureSettings = "tnum"))
                            if (showRecordedStatus) RecordedStatus(card)
                        }
                        if (multipleVersions && version != null) {
                            ReplyVersionSwitcher(card.generations.indexOf(version), card.generations.size,
                                versionTarget.background(colors.onSurface.copy(alpha = .065f), CircleShape), onSelect = onSelect)
                        }
                    }
                }
            }
            if (expanded) TimelineDetails {
                for (line in card.labels.lines) {
                    // Generation records are represented by the summary's version control.
                    if (line.id != version && line.visibleIn(version)) key(line.id) { StepLine(card, line, showRecordedStatus, rail) }
                }
            }
        }
    }
}

@Composable
private fun RecordedStatus(card: StoredTurnCard) {
    val colors = MaterialTheme.colorScheme
    val icon = when (card.outcome) {
        Outcome.COMPLETED -> Icons.Outlined.CheckCircle
        Outcome.FAILED -> Icons.Outlined.ErrorOutline
        Outcome.INTERRUPTED -> Icons.Outlined.PauseCircleOutline
        Outcome.CANCELLED -> Icons.Outlined.Cancel
        null -> Icons.AutoMirrored.Outlined.HelpOutline
    }
    val tint = when (card.outcome) {
        Outcome.FAILED -> colors.error
        Outcome.INTERRUPTED -> colors.tertiary
        else -> colors.onSurfaceVariant
    }
    val label = stringResource(card.outcome.label())
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(13.dp), tint = tint)
        Text(if (card.terminalOrigin == Origin.RECOVERY) stringResource(R.string.recorded_locally, label) else label,
            style = MaterialTheme.typography.labelSmallEmphasized, color = tint)
    }
}

@Composable
private fun StepLine(card: StoredTurnCard, line: CardLine, showRecordedStatus: Boolean, rail: RailInk) {
    val colors = MaterialTheme.colorScheme
    val style = MaterialTheme.typography
    val ink = line.stepInk
    val target = Modifier.fillMaxWidth().pageSearchTarget(line.id)
    val summary = line.summary ?: line.body
    if (ink == null) {
        Column(target.padding(start = 32.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(line.label, color = colors.onSurfaceVariant, style = style.labelSmallEmphasized)
                if (summary.isNotEmpty()) Text(summary, color = colors.onSurfaceVariant, style = style.bodySmall,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            line.requestResult?.let { Text(it, color = colors.onSurfaceVariant, style = style.labelSmall) }
        }
        return
    }
    val color = ink.color()
    val iconInk = rail.phase(color)
    val phase = line.phase
    val elapsed = recordedMillis(phase?.start, phase?.end) ?: line.measure?.elapsed
    val span = remember(card, phase) {
        if (phase == null) null else (turnRail(card.start, card.end, listOf(phase), 1.0) as? TurnRail.Measured)
            ?.spans?.firstOrNull { it.event == line.id }
    }
    Row(target.testTag("preview-step:" + line.id).padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.size(24.dp).background(color.copy(alpha = .14f), ShapeDefaults.Small), contentAlignment = Alignment.Center) {
            if (ink == PhaseInk.CONNECTION) Icon(Icons.Outlined.Cable, null,
                Modifier.size(16.dp).testTag("preview-connection-icon:" + line.id), tint = iconInk)
            else if (ink == PhaseInk.TEXT) Icon(Icons.Outlined.ChatBubbleOutline, null, Modifier.size(16.dp), tint = iconInk)
            else {
                val glyph = when (ink) {
                    PhaseInk.REASONING -> R.drawable.lucide_lightbulb
                    PhaseInk.TOOL -> replyToolIcon(line.body)
                    else -> R.drawable.lucide_file_text
                }
                Icon(painterResource(glyph), null, Modifier.size(16.dp), tint = iconInk)
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            val fullText = line.summary == null && showRecordedStatus && ink == PhaseInk.TEXT
            Row(Modifier.fillMaxWidth().heightIn(min = 24.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                if (ink == PhaseInk.CONNECTION || fullText) {
                    Text(line.label, Modifier.weight(1f), color = colors.onSurface, style = style.labelLargeEmphasized)
                } else {
                    Text(line.label, color = colors.onSurface, style = style.labelLargeEmphasized)
                    Text(summary, Modifier.weight(1f), color = colors.onSurfaceVariant, style = style.bodySmall,
                        fontFamily = if (ink == PhaseInk.TOOL) FontFamily.Monospace else null,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (elapsed != null) Text(stringResource(R.string.turn_step_seconds, BigDecimal.valueOf(elapsed, 3)),
                    color = colors.onSurfaceVariant, style = style.labelSmall.copy(fontFeatureSettings = "tnum"))
                else if (ink == PhaseInk.CONNECTION || showRecordedStatus) Text(stringResource(R.string.thread_not_recorded),
                    color = colors.onSurfaceVariant, style = style.labelSmall)
            }
            if (fullText && summary.isNotEmpty()) Text(summary, style = style.bodyMedium, color = colors.onSurface)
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
                drawRoundRect(iconInk, Offset(left, 0f), Size((to - from).toFloat() * size.width, size.height), radius)
            }
        }
    }
}
