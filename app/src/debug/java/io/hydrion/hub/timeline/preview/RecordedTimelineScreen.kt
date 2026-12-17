package io.hydrion.hub.timeline.preview

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Cable
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import io.hydrion.hub.R
import io.hydrion.hub.timeline.*
import io.hydrion.hub.timeline.search.*
import io.hydrion.hub.ui.LocalThreadPageSearch
import io.hydrion.hub.ui.PageSearchItem
import io.hydrion.hub.ui.PageSearchResults
import io.hydrion.hub.ui.ThreadPageSearch
import io.hydrion.hub.ui.composer.PageSearchComposer
import io.hydrion.hub.ui.pageSearchTarget
import io.hydrion.hub.ui.rememberThreadPageSearch
import io.hydrion.hub.ui.messages.ReplyVersionSwitcher
import io.hydrion.hub.ui.messages.replyToolIcon
import io.hydrion.hub.ui.theme.HubShapes
import kotlinx.coroutines.CancellationException
import java.util.Locale
import java.math.BigDecimal
import java.time.ZoneId
import kotlin.math.roundToInt

private sealed interface WindowRequest {
    data object Latest : WindowRequest
    data object Idle : WindowRequest
    data class Page(val edge: Long, val older: Boolean) : WindowRequest
    data class Match(val item: PageSearchItem, val visit: Int, val needle: String) : WindowRequest
}

@Composable
internal fun RecordedTimelineScreen(snapshot: StoredTurnPreview, observations: List<Observation>) = key(snapshot, LocalConfiguration.current) {
    val resources = LocalContext.current.resources
    val zone = remember { ZoneId.systemDefault() }
    val scope = remember { TimelineReadScope.current(fieldNotesThread) }
    val engine = remember(snapshot, resources, zone, scope) {
        TimelineSearch(scope, FieldNotesSearchSource(observations, resources, zone), zone)
    }
    val resolve: (String) -> PageSearchResults = remember(engine, resources) {
        { raw ->
            val result = engine.find(raw)
            PageSearchResults(result.hits.map { PageSearchItem(it.target, it.content, it.turnKey) },
                result.issue?.let { resources.getString(it.messageResource()) })
        }
    }
    val search = rememberThreadPageSearch(resolve)
    val list = rememberLazyListState()
    var cards by remember { mutableStateOf(emptyList<StoredTurnCard>()) }
    // Keep browsing choices outside lazy items and replacement page windows. The snapshot stays read-only.
    val versionByTurn = remember { mutableStateMapOf<String, String>() }
    var request by remember { mutableStateOf<WindowRequest>(WindowRequest.Latest) }
    var failed by remember { mutableStateOf(false) }
    val match = search.current
    LaunchedEffect(match?.id, search.visit, search.needle) {
        if (match != null) request = WindowRequest.Match(match, search.visit, search.needle)
        else if (request is WindowRequest.Match)
            request = if (cards.isEmpty()) WindowRequest.Latest else WindowRequest.Idle
    }
    LaunchedEffect(request) {
        val pageSize = 2
        try {
            when (val action = request) {
                WindowRequest.Idle -> Unit
                WindowRequest.Latest -> cards = snapshot.page(Long.MAX_VALUE, true, pageSize, resources, zone)
                is WindowRequest.Page -> {
                    val added = snapshot.page(action.edge, action.older, pageSize, resources, zone)
                    cards = if (action.older) added + cards else cards + added
                }
                is WindowRequest.Match -> {
                    val id = action.item.turn ?: return@LaunchedEffect
                    if (cards.none { it.turn.id == id }) cards = snapshot.windowAt(id, pageSize, resources, zone)
                    val index = cards.indexOfFirst { it.turn.id == id }
                    val card = cards.getOrNull(index) ?: return@LaunchedEffect
                    val current = versionByTurn[id] ?: card.recordedGeneration
                    card.generationForMatch(action.item.id, current)?.let { versionByTurn[id] = it }
                    // Position on the layout that consumes the new keys, even when replacing the whole window.
                    if (list.layoutInfo.visibleItemsInfo.none { it.key == id }) list.requestScrollToItem(index)
                }
            }
        } catch (cancel: CancellationException) { throw cancel }
        catch (error: Exception) { failed = true }
    }

    val colors = MaterialTheme.colorScheme
    CompositionLocalProvider(LocalThreadPageSearch provides search) {
        Column(Modifier.fillMaxSize().background(colors.background).systemBarsPadding()) {
            Row(Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.timeline_preview_title), Modifier.weight(1f).semantics { heading() },
                    style = MaterialTheme.typography.titleLarge, color = colors.onSurface)
                val first = cards.firstOrNull()?.turn
                val last = cards.lastOrNull()?.turn
                if (first != null && first.id != snapshot.firstId) {
                    TextButton({ request = WindowRequest.Page(first.seq, true) }, Modifier.testTag("preview-older")) {
                        Text(stringResource(R.string.timeline_preview_older), color = colors.onSurfaceVariant)
                    }
                }
                if (last != null && last.id != snapshot.lastId) {
                    TextButton({ request = WindowRequest.Page(last.seq, false) }, Modifier.testTag("preview-newer")) {
                        Text(stringResource(R.string.timeline_preview_newer), color = colors.onSurfaceVariant)
                    }
                }
            }
            LazyColumn(Modifier.weight(1f).fillMaxWidth().testTag("preview-turn-list"), state = list,
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 20.dp)) {
                if (failed || snapshot.firstId == null) item {
                    Text(stringResource(if (failed) R.string.timeline_preview_failed else R.string.thread_timeline_empty),
                        color = colors.onSurfaceVariant)
                }
                items(cards, key = { it.turn.id }) { card ->
                    val id = card.turn.id
                    var expanded by rememberSaveable(id) { mutableStateOf(false) }
                    val version = versionByTurn[id] ?: card.recordedGeneration
                    val target = match?.takeIf { it.turn == id && it.id != id && it.id !in card.generations }
                    if (target != null) LaunchedEffect(target.id, search.visit, search.needle) { expanded = true }
                    RecordedTurnRow(card, expanded, version, first = id == snapshot.firstId, last = id == snapshot.lastId,
                        onSelect = { versionByTurn[id] = card.generations[it] }, toggle = { expanded = !expanded })
                }
            }
            QueryHints(search, scope)
            PageSearchComposer(search, R.string.timeline_search_hint,
                totalItems = if (search.needle.isEmpty()) remember(engine) { engine.total() } else 0)
        }
    }
}

private fun QueryIssue.messageResource() = when (this) {
    QueryIssue.INCOMPLETE -> R.string.timeline_query_incomplete
    QueryIssue.SYNTAX -> R.string.timeline_query_syntax
    QueryIssue.FILTER -> R.string.timeline_query_filter
    QueryIssue.VALUE -> R.string.timeline_query_value
    QueryIssue.FIELD -> R.string.timeline_query_field
    QueryIssue.SORT -> R.string.timeline_query_sort
    QueryIssue.LIMIT -> R.string.timeline_query_limit
    QueryIssue.SCOPE -> R.string.timeline_query_scope
}

@Composable
private fun QueryHints(search: ThreadPageSearch, scope: TimelineReadScope) {
    search.issue?.let { message ->
        Text(message, Modifier.fillMaxWidth().testTag("timeline-query-issue").padding(horizontal = 16.dp),
            color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
    }
    val input = search.input
    if (!search.focused || !input.selection.collapsed || input.text.isEmpty()) return
    val options = remember(input.text, input.selection, scope) { timelineCompletions(input.text, input.selection.start, scope) }
    options.firstNotNullOfOrNull { it.rangeHint }?.let { kind ->
        val hint = when (kind) {
            RangeKind.ORDINAL -> R.string.timeline_query_ordinal_range_hint
            RangeKind.DATE -> R.string.timeline_query_date_range_hint
        }
        Text(stringResource(hint), Modifier.padding(horizontal = 16.dp),
            color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
    }
    if (options.isNotEmpty()) LazyRow(Modifier.fillMaxWidth().testTag("timeline-completions"),
        contentPadding = PaddingValues(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        items(options, key = { it.text }) { option ->
            TextButton(onClick = {
                search.edit(TextFieldValue(option.applyTo(input.text), TextRange(option.start + option.text.length)))
            }, modifier = Modifier.testTag("timeline-complete:" + option.text)) { Text(option.text) }
        }
    }
}
