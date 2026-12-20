package io.hydrion.hub.timeline.preview

import android.content.res.Resources
import androidx.compose.runtime.*
import io.hydrion.hub.R
import io.hydrion.hub.timeline.RecordedTimelineView
import io.hydrion.hub.timeline.TurnWindow
import io.hydrion.hub.timeline.query.TimelineQuery
import io.hydrion.hub.ui.*
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal fun StoredTurnCard.searchText(resources: Resources): List<PageSearchItem> = buildList {
    val key = turn.id
    add(PageSearchItem(key, "${title(resources)} ${labels.heading} ${labels.stamp}", key, body = labels.heading, timeMs = headingTimeMs))
    for (line in labels.lines) {
        if (line.id in generations) continue
        // Request and deletion rows keep internal references in body, but only render
        // their summaries. Search the visible content, including full, untruncated steps.
        val content = if (line.stepInk != null) line.searchBody else line.searchBody.ifBlank { line.summary ?: line.body }
        val text = listOfNotNull(line.label, content.takeIf { it.isNotBlank() }, line.requestResult).joinToString(" ")
        add(PageSearchItem(line.id, text, key, body = line.searchBody, timeMs = line.observedAtMs))
    }
}

/** Reuse one authenticated reader and one event watermark for every page, even if the user
 * moves the rail while searching. Only retain destinations, never every message body. */
internal suspend fun RecordedTimelineView.findInThread(
    query: TimelineQuery, resources: Resources, zone: ZoneId,
): List<PageSearchItem> = withContext(Dispatchers.Default) {
    require(query.scopeProblem(threadId) == null)
    val timestamps = TurnTimeFormatter.from(resources, zone)
    val matches = ArrayDeque<List<PageSearchItem>>()
    var before = Long.MAX_VALUE
    while (true) {
        ensureActive()
        val page = cards(TurnWindow.Before(before), limit = 24)
        val earliest = page.cards.firstOrNull()?.recorded?.turn ?: break
        check(earliest.cursor < before)
        val found = buildList {
            for (facts in page.cards) {
                ensureActive()
                val card = facts.projectChatTurn(resources, timestamps)
                val entries = if (query.byMetadata) facts.searchFacts(card, resources) else card.searchText(resources)
                for (entry in entries) {
                    if (query.matches(entry.record, entry.text, entry.body)) add(entry.copy(text = "", body = ""))
                }
            }
        }
        if (found.isNotEmpty()) matches.addFirst(found)
        if (earliest.id == page.first) break
        before = earliest.cursor
    }
    query.orderedHits(matches.flatten())
}

@Composable
internal fun timelineScan(
    thread: String, window: RecordedPage?, search: ThreadPageSearch?, resources: Resources, zone: ZoneId,
): PageSearchScan? {
    val reader = window?.reader ?: return null
    val query = search?.query ?: return null
    if (query.scopeProblem(thread) != null || reader.threadId != thread) return null
    // A small fully loaded plain text search needs no additional SQLite work.
    if (!query.byMetadata && window.totalTurns != null && window.totalTurns <= window.cards.size) return null
    var result by remember(reader, query) { mutableStateOf<PageSearchResults?>(null) }
    LaunchedEffect(reader, query) {
        delay(120)
        result = try {
            PageSearchResults(reader.findInThread(query, resources, zone))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            PageSearchResults(emptyList(), resources.getString(R.string.timeline_filter_read_error))
        }
    }
    return remember(query, result) { PageSearchScan(query, result) }
}
