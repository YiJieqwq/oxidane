package io.hydrion.hub.timeline.preview

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import io.hydrion.hub.R
import io.hydrion.hub.timeline.*
import io.hydrion.hub.ui.chrome.RailHints
import io.hydrion.hub.ui.chrome.RailLabel
import io.hydrion.hub.ui.chrome.railDateMarks
import io.hydrion.hub.ui.chrome.railPointer
import java.time.ZoneId
import kotlinx.coroutines.CancellationException

private enum class SeekMode { Preview, Drag, Commit }
private data class RailAim(val fraction: Float, val mode: SeekMode)

private fun LongRange.numberAt(fraction: Float): Long = when {
    fraction <= 0f -> first
    fraction >= 1f -> last
    else -> first + ((last - first + 1.0) * fraction).toLong().coerceIn(0L, last - first)
}

private fun LongRange.position(number: Long) = (number - first) / (last - first + 1.0)

/** Navigation reads a few headings, then asks the list for a bounded window only when needed. */
@Composable
internal fun RecordedRailNavigator(thread: String, page: RecordedPage, zone: ZoneId, current: String?,
    index: RecordedTimelineView, begin: () -> Unit, seek: (String) -> Unit,
    finish: (Boolean) -> Unit, unavailable: () -> Unit) {
    val range = page.railRange ?: return
    val locale = LocalConfiguration.current.locales[0]
    val scopeLabel = stringResource(R.string.timeline_rail_navigation)
    val firstLabel = stringResource(R.string.timeline_rail_first)
    val lastLabel = stringResource(R.string.timeline_rail_last)
    val latestSeek by rememberUpdatedState(seek)
    val latestFinish by rememberUpdatedState(finish)
    val latestError by rememberUpdatedState(unavailable)
    val loaded = remember(page.cards) { page.cards.associateBy { it.turn.number } }
    var aim by remember { mutableStateOf<RailAim?>(null) }
    val held = aim?.takeUnless { it.mode == SeekMode.Commit }
    val number = aim?.let { range.numberAt(it.fraction) }
    var lookup by remember { mutableStateOf<Pair<Long, RailPoint>?>(null) }
    val hit = number?.let { n -> loaded[n]?.turn?.let { RailPoint(n, it.id, it.observedAtMs.takeIf { t -> t >= 0 }) } }
        ?: lookup?.takeIf { it.first == number }?.second

    LaunchedEffect(number, aim?.mode) {
        val n = number ?: return@LaunchedEffect
        val mode = aim?.mode ?: return@LaunchedEffect
        try {
            val result = hit ?: index.landmarks(listOf(n)).singleOrNull()?.point
            if (result != null) {
                lookup = n to result
                if (mode != SeekMode.Preview) latestSeek(result.id)
            }
            if (mode == SeekMode.Commit || result == null) {
                latestFinish(result != null && mode == SeekMode.Commit)
                aim = null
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
        if (aim == null || aim?.mode == SeekMode.Commit) begin()
        aim = RailAim(fraction, mode)
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val strip = Modifier.align(Alignment.CenterStart).padding(start = 8.dp).width(32.dp).fillMaxHeight()
        if (held != null) {
            val limit = (maxHeight / 64.dp).toInt().coerceIn(2, 5)
            val maxTicks = (maxHeight / 3.dp).toInt().coerceIn(1, MAX_RAIL_MARKERS)
            val dense = range.last - range.first >= maxTicks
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
            FullRecordedRail(range, page.cards, landmarks, dense, strip)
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
        }.railPointer(thread, page.at, onPoint = { f, moving -> point(f, if (moving) SeekMode.Drag else SeekMode.Preview) },
            onFinish = { f ->
                if (f == null) { aim = null; latestFinish(false) }
                else point(f, SeekMode.Commit)
            }))
    }
}

@Composable
private fun FullRecordedRail(range: LongRange, cards: List<StoredTurnCard>, landmarks: List<RailLandmark>,
    dense: Boolean, modifier: Modifier) {
    val background = MaterialTheme.colorScheme.background
    val loadedNumbers = remember(cards) { cards.mapNotNull { it.turn.number }.toSet() }
    Canvas(modifier.testTag("timeline-full-rail")) {
        // Cover the local spine, leaving card contents and hit regions in place.
        drawRect(background)
        val width = 4.dp.toPx()
        val x = center.x - width / 2
        val slot = (size.height / (range.last - range.first + 1.0)).toFloat()
        drawRect(PhaseInk.OTHER.color(), Offset(x, 0f), Size(width, size.height))
        fun tick(y: Float, complete: Boolean) {
            val left = center.x - 7.dp.toPx()
            if (complete) drawRect(Color.White, Offset(left, y), Size(14.dp.toPx(), 1.dp.toPx()))
            else for (start in listOf(0, 5, 10)) drawRect(Color.White, Offset(left + start.dp.toPx(), y), Size(4.dp.toPx(), 1.dp.toPx()))
        }
        fun boundary(number: Long, complete: Boolean) {
            if (!dense || number == range.last) {
                val y = size.height * range.position(number).toFloat() + slot - 1.dp.toPx()
                tick(y.coerceIn(0f, (size.height - 1.dp.toPx()).coerceAtLeast(0f)), complete)
            }
        }
        for (card in cards) {
            val number = card.turn.number ?: continue
            val top = size.height * range.position(number).toFloat()
            for (band in card.railBands) {
                drawRect(band.ink.color(), Offset(x, top + slot * band.from.toFloat()),
                    Size(width, slot * (band.to - band.from).toFloat()))
            }
        }
        for (mark in landmarks) {
            if (mark.point.number !in loadedNumbers) boundary(mark.point.number, mark.complete)
        }
        for (card in cards) card.turn.number?.let { boundary(it, card.outcome == Outcome.COMPLETED) }
        tick(0f, true)
    }
}
