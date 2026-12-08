package io.hydrion.hub.timeline.preview

import android.content.res.Resources
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import io.hydrion.hub.R
import io.hydrion.hub.model.TimelinePageSelection
import io.hydrion.hub.timeline.TurnWindow
import io.hydrion.hub.ui.LocalFollowPageSearch
import io.hydrion.hub.ui.LocalSearchHitReveal
import io.hydrion.hub.ui.SearchHitReveal
import io.hydrion.hub.ui.LocalConversationReading
import io.hydrion.hub.ui.LocalThreadPageSearch
import io.hydrion.hub.ui.LocalTimelineBars
import io.hydrion.hub.ui.PageSearchItem
import io.hydrion.hub.ui.SearchHitViewport
import io.hydrion.hub.ui.messages.chatEdgeFades
import io.hydrion.hub.ui.readingKey
import java.time.ZoneId
import kotlinx.coroutines.CancellationException

internal data class RecordedPage(val at: Long, val first: String?, val last: String?, val cards: List<StoredTurnCard>,
    val nextBefore: Long? = cards.firstOrNull()?.turn?.seq, val nextAfter: Long? = cards.lastOrNull()?.turn?.seq,
    val railRange: LongRange? = null, val selection: TimelinePageSelection? = null)

private data class RailSearch(val needle: String, val visit: Int, val items: List<PageSearchItem>)
private data class RailBookmark(val page: RecordedPage, val index: Int, val offset: Int, val pin: String?,
    val reading: String?, val search: RailSearch?)

private val topReadingGap = 8.dp
private val bottomReadingGap = 20.dp

@Composable
internal fun TurnPageList(thread: String, read: suspend (RecordedPage?, Long, Resources, ZoneId) -> RecordedPage,
    refresh: Long = 0, navigate: (suspend (RecordedPage?, TurnWindow, Resources, ZoneId) -> RecordedPage)? = null,
    rail: RecordedRailIndex? = null,
    live: @Composable (StoredTurnCard, Boolean, ZoneId) -> StoredTurnCard = { card, _, _ -> card },
) = key(thread, LocalConfiguration.current) {
    val resources = LocalContext.current.resources
    val zone = remember { ZoneId.systemDefault() }
    val list = rememberLazyListState()
    val density = LocalDensity.current
    val reveal = remember(list, navigate != null, density) {
        // Only the floating controls obscure rows. The extra list spacing is readable.
        val topSpacing = with(density) { topReadingGap.roundToPx() }
        val bottomSpacing = with(density) { bottomReadingGap.roundToPx() }
        if (navigate == null) null else SearchHitReveal {
            val layout = list.layoutInfo
            SearchHitViewport(layout.viewportSize.height,
                (layout.beforeContentPadding - topSpacing).coerceAtLeast(0),
                (layout.afterContentPadding - bottomSpacing).coerceAtLeast(0), topSpacing, bottomSpacing)
        }
    }
    var window by remember { mutableStateOf<RecordedPage?>(null) }
    val reading = LocalConversationReading.current.takeIf { navigate != null }
    val entry = remember(reading) { reading?.enterTimeline() }
    var cursor by remember(refresh) { mutableStateOf<TurnWindow?>(null) }
    var bookmark by remember(refresh) { mutableStateOf<RailBookmark?>(null) }
    var pin by remember(refresh) { mutableStateOf<String?>(null) }
    var railSearch by remember(refresh) { mutableStateOf<RailSearch?>(null) }
    var loadedRevision by remember { mutableStateOf<Long?>(null) }
    var aligned by remember { mutableStateOf(false) }
    var lastVisible by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(true) }
    var failed by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    LaunchedEffect(refresh, cursor, retry) {
        loading = true
        failed = false
        val previous = window?.takeIf { loadedRevision == refresh }
        if (previous != null && cursor == null) {
            loading = false
            return@LaunchedEffect
        }
        val anchor = (cursor as? TurnWindow.Around)?.turnId ?: if (previous == null) lastVisible ?: entry else null
        val move = cursor ?: anchor?.let { TurnWindow.Around(it) }
        try {
            val page = when (move) {
                null -> read(null, Long.MAX_VALUE, resources, zone)
                is TurnWindow.Before -> read(previous, move.cursor, resources, zone)
                else -> requireNotNull(navigate)(previous, move, resources, zone)
            }
            window = when {
                previous == null || move is TurnWindow.Around -> page
                move is TurnWindow.After -> page.copy(cards = previous.cards + page.cards, nextBefore = previous.nextBefore)
                else -> page.copy(cards = page.cards + previous.cards, nextAfter = previous.nextAfter)
            }
            loadedRevision = refresh
            if (previous == null || move is TurnWindow.Around) {
                val index = page.cards.indexOfFirst { it.turn.id == anchor }
                if (index >= 0) list.requestScrollToItem(index)
                aligned = true
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
        } finally {
            loading = false
        }
    }

    // A commit can redact a previously visible message. Hide the old projection while refreshing.
    val cards = window?.takeIf { loadedRevision == refresh }?.cards.orEmpty()
    val hasEarlier = cards.isNotEmpty() && cards.first().turn.id != window?.first
    val hasLater = navigate != null && cards.isNotEmpty() && cards.last().turn.id != window?.last
    LaunchedEffect(reading, aligned) {
        if (!aligned || reading == null) return@LaunchedEffect
        var previous: Pair<Int, Int>? = null
        var previousViewport: Triple<Int, Int, Int>? = null
        snapshotFlow {
            val layout = list.layoutInfo
            val position = list.firstVisibleItemIndex to list.firstVisibleItemScrollOffset
            val viewport = Triple(layout.viewportSize.height, layout.beforeContentPadding, layout.afterContentPadding)
            Triple(list.readingKey(preferWhole = true), position, viewport)
        }.collect { (key, position, viewport) ->
            if (key != null && reading.timelineAtRest() && bookmark == null) {
                if (lastVisible != null && previous != null && position != previous && viewport == previousViewport && pin == null)
                    reading.timelineTurn = key
                lastVisible = key
            }
            previous = position
            previousViewport = viewport
        }
    }
    val search = LocalThreadPageSearch.current
    var followMatch by remember(search, search?.needle, search?.visit) { mutableStateOf(true) }
    val releaseFollow by rememberUpdatedState {
        if (bookmark == null) {
            pin = null
            followMatch = false
        }
    }
    LaunchedEffect(list, reveal) {
        snapshotFlow { list.isScrollInProgress }.collect { moving ->
            if (moving && bookmark == null && reveal?.isMoving != true) {
                if (reveal == null) pin = null else releaseFollow()
            }
        }
    }
    if (reveal != null) LaunchedEffect(list) {
        list.interactionSource.interactions.collect { interaction ->
            if (interaction is DragInteraction.Start) releaseFollow()
        }
    }
    val trackManualScroll = remember(reveal) {
        if (reveal == null) Modifier else Modifier.nestedScroll(object : NestedScrollConnection {
            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                // Accessibility, wheel, and keyboard scrolling need not start a touch drag.
                if (consumed.y != 0f && source == NestedScrollSource.UserInput && !reveal.isMoving) releaseFollow()
                return Offset.Zero
            }
        })
    }
    val index = remember(cards) {
        buildList {
            for (card in cards) {
                val turn = card.turn.id
                add(PageSearchItem(turn, "${card.title(resources)} ${card.labels.heading} ${card.labels.stamp}", turn))
                for (line in card.labels.lines) {
                    if (line.id !in card.generations) add(PageSearchItem(line.id, "${line.label} ${line.body}", turn))
                }
            }
        }
    }
    // A query left in the editor should retain its count without moving the reader on re-entry.
    var parkedQuery by remember(search) {
        mutableStateOf(search?.takeIf { entry != null && it.needle.isNotEmpty() }?.let { it.needle to it.visit })
    }
    val queryUnchanged = parkedQuery?.let { it.first == search?.needle && it.second == search?.visit } == true
    val preserved = railSearch?.takeIf { it.needle == search?.needle }
    SideEffect {
        if (!queryUnchanged) parkedQuery = null
        if (search != null && preserved == null) railSearch = null
        search?.publish(0, preserved?.items ?: index)
    }
    val pauseMatch = bookmark != null || (preserved != null && preserved.visit == search?.visit)
    val match = search?.current.takeUnless { pauseMatch }
    LaunchedEffect(match?.id, search?.visit, cards, pauseMatch, queryUnchanged, followMatch) {
        if (queryUnchanged || !followMatch) return@LaunchedEffect
        val target = match?.turn ?: return@LaunchedEffect
        val position = cards.indexOfFirst { it.turn.id == target }
        pin = target
        reading?.timelineTurn = target
        if (position < 0 && preserved != null && !loading && navigate != null) cursor = TurnWindow.Around(target)
        else if (position >= 0 && list.layoutInfo.visibleItemsInfo.none { it.key == target }) {
            if (reveal == null) list.scrollToItem(position) else reveal.move { list.scrollToItem(position) }
        }
    }
    val bars = LocalTimelineBars.current
    var controlsHeight by remember { mutableIntStateOf(0) }
    val top = bars.calculateTopPadding()
    val bottom = bars.calculateBottomPadding()
    val readingTop = top + with(density) { controlsHeight.toDp() }
    val background = MaterialTheme.colorScheme.background
    Box(Modifier.fillMaxSize()) {
        val showEarlier = bookmark?.page?.let { it.cards.firstOrNull()?.turn?.id != it.first } ?: hasEarlier
        Column(Modifier.fillMaxWidth().padding(top = top).zIndex(1f)
            .onSizeChanged { controlsHeight = it.height }.background(background)) {
            if (showEarlier && !failed) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { window?.nextBefore?.let { cursor = TurnWindow.Before(it) } }, enabled = !loading && bookmark == null) {
                        Text(stringResource(R.string.timeline_preview_older))
                    }
                    Text(stringResource(R.string.recorded_search_scope), style = MaterialTheme.typography.bodySmall)
                }
            }
            if (failed) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.recorded_unavailable))
                    TextButton(onClick = {
                        if (cursor == null) (pin ?: lastVisible)?.let { cursor = TurnWindow.Around(it) }
                        retry++
                    }) { Text(stringResource(R.string.env_retry)) }
                }
            } else if (cards.isEmpty()) {
                Text(stringResource(if (loading) R.string.panel_loading else R.string.recorded_empty), Modifier.padding(16.dp))
            }
        }
        Box(Modifier.fillMaxSize()) {
            CompositionLocalProvider(LocalThreadPageSearch provides search.takeUnless { pauseMatch },
                LocalFollowPageSearch provides (!queryUnchanged && followMatch), LocalSearchHitReveal provides reveal) {
                LazyColumn(Modifier.fillMaxSize().then(trackManualScroll).testTag("thread-timeline-list").chatEdgeFades(bars, list, background), state = list,
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = readingTop + topReadingGap, bottom = bottom + bottomReadingGap)) {
                    items(cards, key = { it.turn.id }) { card ->
                        val id = card.turn.id
                        var expanded by rememberSaveable(id) { mutableStateOf(false) }
                        var version by key(card.recordedGeneration) {
                            rememberSaveable(id) { mutableStateOf(card.recordedGeneration) }
                        }
                        val hit = match?.takeIf { it.turn == id && it.id != id }
                        if (hit != null && !queryUnchanged && followMatch) LaunchedEffect(hit.id, search?.visit) {
                            version = card.generationForMatch(hit.id, version)
                            expanded = true
                        }
                        val current = live(card, expanded, zone)
                        RecordedTurnRow(current, expanded, version, first = id == window?.first, last = id == window?.last,
                            showRecordedStatus = true, onSelect = { version = card.generations[it] }, toggle = { expanded = !expanded })
                    }
                    if (hasLater && !failed) item {
                        TextButton(onClick = { window?.nextAfter?.let { cursor = TurnWindow.After(it) } }, enabled = !loading && bookmark == null) {
                            Text(stringResource(R.string.timeline_newer_turns))
                        }
                    }
                }
            }
            val page = window
            if (rail != null && loadedRevision == refresh && page?.railRange != null && !failed) key(thread, refresh, page.at) {
                Box(Modifier.fillMaxSize().padding(top = readingTop, bottom = bottom)) {
                    RecordedRailNavigator(thread, page, zone, pin ?: lastVisible, rail, begin = {
                        bookmark = RailBookmark(page, list.firstVisibleItemIndex, list.firstVisibleItemScrollOffset,
                            pin, reading?.timelineTurn, railSearch)
                        if (search != null && search.needle.isNotEmpty())
                            railSearch = RailSearch(search.needle, search.visit, preserved?.items ?: index)
                    }, seek = { id ->
                        pin = id
                        reading?.timelineTurn = id
                        val position = cards.indexOfFirst { it.turn.id == id }
                        if (position >= 0) {
                            cursor = null
                            list.requestScrollToItem(position)
                        } else cursor = TurnWindow.Around(id)
                    }, finish = { committed ->
                        val saved = bookmark
                        if (!committed && saved != null && loadedRevision == refresh) {
                            cursor = null
                            window = saved.page
                            pin = saved.pin
                            reading?.timelineTurn = saved.reading
                            railSearch = saved.search
                            list.requestScrollToItem(saved.index, saved.offset)
                        }
                        bookmark = null
                    }, unavailable = { failed = true })
                }
            }
        }
    }
}
