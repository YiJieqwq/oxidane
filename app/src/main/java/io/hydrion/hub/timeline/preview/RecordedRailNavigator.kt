package io.hydrion.hub.timeline.preview

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.hydrion.hub.R
import io.hydrion.hub.timeline.*
import io.hydrion.hub.ui.chrome.RailHints
import io.hydrion.hub.ui.chrome.RailInk
import io.hydrion.hub.ui.chrome.RailLabel
import io.hydrion.hub.ui.chrome.heldRailBackground
import io.hydrion.hub.ui.chrome.railDateMarks
import io.hydrion.hub.ui.chrome.railNode
import io.hydrion.hub.ui.chrome.railPointer
import io.hydrion.hub.ui.chrome.railScrim
import io.hydrion.hub.ui.chrome.railSegment
import io.hydrion.hub.ui.chrome.railStrip
import io.hydrion.hub.ui.chrome.timelineRailMotion
import java.time.ZoneId
import kotlinx.coroutines.CancellationException

private enum class SeekMode { Preview, Drag, Commit }
private data class RailAim(val fraction: Float, val mode: SeekMode, val origin: String?)

private fun LongRange.numberAt(fraction: Float): Long = when {
    fraction <= 0f -> first
    fraction >= 1f -> last
    else -> first + ((last - first + 1.0) * fraction).toLong().coerceIn(0L, last - first)
}

private fun LongRange.position(number: Long) = (number - first) / (last - first + 1.0)

/** Navigation reads a few headings, then asks the list for a bounded window only when needed. */
@Composable
internal fun RecordedRailNavigator(thread: String, page: RecordedPage, zone: ZoneId, current: String?,
    index: RecordedTimelineView, expandedTurns: Set<String>, track: PaddingValues, begin: (State<Boolean>) -> Unit,
    seek: (String) -> Unit, finish: (Boolean) -> Unit, unavailable: () -> Unit) {
    val range = page.railRange ?: return
    val locale = LocalConfiguration.current.locales[0]
    val scopeLabel = stringResource(R.string.timeline_rail_navigation)
    val firstLabel = stringResource(R.string.timeline_rail_first)
    val lastLabel = stringResource(R.string.timeline_rail_last)
    val haptics by rememberUpdatedState(LocalHapticFeedback.current)
    val latestSeek by rememberUpdatedState(seek)
    val latestFinish by rememberUpdatedState(finish)
    val latestError by rememberUpdatedState(unavailable)
    val loaded = remember(page.cards) { page.cards.associateBy { it.turn.number } }
    var aim by remember { mutableStateOf<RailAim?>(null) }
    // A commit can await a different window. Restore the row strokes as soon as
    // the overview goes away, even while the navigation bookmark is still live.
    val previewing = remember { derivedStateOf { aim != null && aim?.mode != SeekMode.Commit } }
    val held = if (previewing.value) aim else null
    val number = aim?.let { range.numberAt(it.fraction) }
    var lookup by remember { mutableStateOf<Pair<Long, RailPoint>?>(null) }
    val hit = number?.let { n -> loaded[n]?.turn?.let { RailPoint(n, it.id, it.observedAtMs.takeIf { t -> t >= 0 }) } }
        ?: lookup?.takeIf { it.first == number }?.second

    LaunchedEffect(number, aim?.mode) {
        val n = number ?: return@LaunchedEffect
        val target = aim ?: return@LaunchedEffect
        val mode = target.mode
        try {
            val result = hit ?: index.landmarks(listOf(n)).singleOrNull()?.point
            if (result != null) {
                lookup = n to result
                if (mode != SeekMode.Preview) latestSeek(result.id)
            }
            if (mode == SeekMode.Commit || result == null) {
                val committed = result != null && mode == SeekMode.Commit
                latestFinish(committed)
                aim = null
                if (committed && result?.id != target.origin) {
                    haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            latestFinish(false)
            aim = null
            latestError()
        }
    }

    fun point(fraction: Float, mode: SeekMode) {
        // Drag previews update current, so compare against the turn at finger-down.
        val previous = aim
        val starting = previous == null || previous.mode == SeekMode.Commit
        if (starting) begin(previewing)
        aim = RailAim(fraction, mode, if (starting) current else previous?.origin)
    }
    val scrim = if (held == null) Modifier else Modifier.background(railScrim)
    BoxWithConstraints(Modifier.fillMaxSize().then(scrim).padding(track)) {
        val strip = railStrip(timelineRailMotion().side)
        val maxTicks = (maxHeight / 3.dp).toInt().coerceIn(1, MAX_RAIL_MARKERS)
        val dense = range.last - range.first >= maxTicks
        // On a dense rail a round stop's center can lie beyond the first or last turn's slot.
        val slot = maxHeight / (range.last - range.first + 1f)
        val endRadius = minOf(turnEndRadius, maxHeight / 4, if (dense) maxHeight else slot / 3)
        if (held != null) {
            val limit = (maxHeight / 64.dp).toInt().coerceIn(2, 5)
            var landmarks by remember { mutableStateOf(emptyList<RailLandmark>()) }
            LaunchedEffect(maxTicks, limit) {
                val targets = if (dense) (0 until limit).map { range.numberAt(it.toFloat() / (limit - 1)) }.distinct()
                    else range.toList()
                try {
                    landmarks = index.landmarks(targets)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // The selected turn has its own lookup; missing overview data stays unpainted.
                }
            }
            val marks = remember(landmarks, zone, locale, limit) {
                railDateMarks(landmarks.size, { landmarks[it].point.time }, limit, zone, locale).map {
                    val point = landmarks[it.turn].point
                    val center = (point.number - range.first + .5) / (range.last - range.first + 1.0)
                    RailLabel(center.toFloat(), it.label)
                }
            }
            FullRecordedRail(range, page.cards, expandedTurns, landmarks, dense, endRadius, strip)
            RailHints(held.fraction, hit?.time, marks, zone, Modifier.matchParentSize(), pending = hit == null)
        }
        Spacer(strip.testTag("timeline-rail").semantics {
            contentDescription = scopeLabel
            if (range.first != range.last) {
                val position = page.cards.find { it.turn.id == current }?.turn?.number ?: range.first
                progressBarRangeInfo = ProgressBarRangeInfo(((position - range.first).toDouble() / (range.last - range.first)).toFloat(), 0f..1f)
                setProgress { point(it.coerceIn(0f, 1f), SeekMode.Commit); true }
                customActions = listOf(CustomAccessibilityAction(firstLabel) { point(0f, SeekMode.Commit); true },
                    CustomAccessibilityAction(lastLabel) { point(1f, SeekMode.Commit); true })
            }
        }.railPointer(thread, page.at, edgeInset = endRadius,
            onPoint = { f, moving -> point(f, if (moving) SeekMode.Drag else SeekMode.Preview) },
            onFinish = { f ->
                if (f == null) { aim = null; latestFinish(false) }
                else point(f, SeekMode.Commit)
            }))
    }
}

@Composable
private fun FullRecordedRail(range: LongRange, cards: List<StoredTurnCard>, expandedTurns: Set<String>,
    landmarks: List<RailLandmark>, dense: Boolean, endRadius: Dp, modifier: Modifier) {
    val background = heldRailBackground
    val node = MaterialTheme.colorScheme.onBackground
    val palette = remember(node) { RailInk(node) }
    val loadedNumbers = remember(cards) { cards.mapNotNull { it.turn.number }.toSet() }
    // The gaps around the terminal dots extend past their radii. Keep that ink
    // inside the same track as the pointer and time labels.
    Canvas(modifier.clipToBounds().testTag("timeline-full-rail")) {
        drawRect(background)
        val slot = (size.height / (range.last - range.first + 1.0)).toFloat()
        val radius = endRadius.toPx()
        val inner = minOf(3.dp.toPx(), slot * .22f)
        fun stop(y: Float, r: Float, complete: Boolean) {
            val point = Offset(center.x, y.coerceIn(r, size.height - r))
            // Leave air around the node without changing the lookup positions.
            drawCircle(background, r * 1.5f, point)
            railNode(point, r, node, complete)
        }
        fun boundary(number: Long, complete: Boolean) {
            if (number == range.last || (!dense && slot >= 6.dp.toPx())) {
                val y = size.height * range.position(number).toFloat() + slot
                stop(y, if (number == range.last) radius else inner, complete)
            }
        }

        val neutral = palette.phase(PhaseInk.OTHER.color())
        railSegment(center.x, 0f, size.height, neutral, width = turnRailWidth(false))
        for (card in cards) {
            val number = card.turn.number ?: continue
            val expanded = card.turn.id in expandedTurns
            val top = size.height * range.position(number).toFloat()
            val width = turnRailWidth(expanded)
            if (card.railBands.isEmpty()) {
                if (expanded) railSegment(center.x, top, top + slot, neutral, width = width)
                continue
            }
            drawRect(background, Offset(0f, top), Size(size.width, slot))
            for (band in card.railBands) {
                railSegment(center.x, top + slot * band.from.toFloat(), top + slot * band.to.toFloat(),
                    palette.phase(band.ink.color()), insetStart = band.from > 0, insetEnd = band.to < 1, width = width)
            }
        }
        for (mark in landmarks) {
            if (mark.point.number !in loadedNumbers) boundary(mark.point.number, mark.complete)
        }
        for (card in cards) card.turn.number?.let { boundary(it, card.outcome == Outcome.COMPLETED) }
        stop(0f, radius, complete = true)
    }
}
