package io.hydrion.hub.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.LocalPinnableContainer
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalDensity
import io.hydrion.hub.timeline.query.QueryProblem
import io.hydrion.hub.timeline.query.QuerySort
import io.hydrion.hub.timeline.query.TimelineQuery
import io.hydrion.hub.timeline.query.TimelineRecord
import kotlinx.coroutines.flow.collectLatest

internal data class PageSearchItem(
    val id: String, val text: String, val turn: String? = null, val record: TimelineRecord? = null,
    val body: String = text, val timeMs: Long? = null,
)
internal data class PageSearchResults(val items: List<PageSearchItem>, val issue: String? = null)

internal data class PageSearchScan(val query: TimelineQuery, val result: PageSearchResults?)

internal fun TimelineQuery.scopeProblem(threadId: String?): QueryProblem? =
    problem ?: if (thread != null && (thread == "all" || !thread.equals(threadId, ignoreCase = true))) QueryProblem.SCOPE else null

/** A displayed tool or heading may be the target for several distinct facts.
 * Evaluate every condition against one fact, then navigate each target only once. */
internal fun TimelineQuery.orderedHits(hits: List<PageSearchItem>): List<PageSearchItem> {
    val ordered = when (sort) {
        null -> hits
        QuerySort.TIME_ASC -> hits.sortedWith(compareBy(nullsLast(), { it.record?.timeMs ?: it.timeMs }))
        QuerySort.TIME_DESC -> hits.sortedWith(compareBy(nullsLast(reverseOrder()), { it.record?.timeMs ?: it.timeMs }))
    }
    return ordered.distinctBy { it.turn to it.id }
}

internal val TimelineQuery.byMetadata: Boolean
    get() = fields.any { it != "keyword" && it != "thread" && it != "sort" }

/** Contains labels from the page the user can browse. Never stored in conversation history. */
@Stable
internal class ThreadPageSearch(value: TextFieldValue = TextFieldValue(), preferred: String? = null,
    private val resolve: ((String) -> PageSearchResults)? = null) {
    var input by mutableStateOf(value)
        private set
    var focused by mutableStateOf(false)
    var totalTurns: Int? by mutableStateOf(null)
    var scopeThread: String? by mutableStateOf(null)
    var scan: PageSearchScan? by mutableStateOf(null)
    val externalSearch get() = resolve != null
    var labelsOnly by mutableStateOf(false)
    val showFilters get() = !externalSearch && !labelsOnly
    private var preferred by mutableStateOf(preferred)
    var visit by mutableIntStateOf(0)
        private set
    private val sections = mutableStateMapOf<Int, List<PageSearchItem>>()
    private val records = mutableStateMapOf<Int, List<PageSearchItem>>()
    val items by derivedStateOf { sections.keys.sorted().flatMap { sections[it].orEmpty() } }
    // Cursor moves and trailing whitespace must not invalidate a completed, multi-window scan.
    var needle by mutableStateOf(value.text.trim())
        private set
    val query by derivedStateOf {
        if (!showFilters || needle.isEmpty()) null else TimelineQuery.parse(needle)
    }
    val problem get() = query?.scopeProblem(scopeThread)
    private val activeScan get() = scan?.takeIf { it.query === query }
    val checking get() = activeScan?.let { it.result == null } == true
    private val resolved by derivedStateOf { if (needle.isEmpty()) null else resolve?.invoke(needle) }
    val issue get() = resolved?.issue ?: activeScan?.result?.issue
    val matches by derivedStateOf {
        val filter = query
        val batch = activeScan
        when {
            needle.isEmpty() || problem != null -> emptyList()
            labelsOnly -> items.filter { it.text.contains(needle, ignoreCase = true) }
            filter == null -> resolved?.items.orEmpty()
            batch != null -> batch.result?.items.orEmpty()
            filter.byMetadata -> filter.orderedHits(records.keys.sorted().flatMap { section ->
                records[section].orEmpty().filter { filter.matches(it.record, it.text, it.body) }
            })
            else -> filter.orderedHits(items.filter { filter.matches(it.record, it.text, it.body) })
        }
    }
    val position by derivedStateOf { if (matches.isEmpty()) -1 else matches.indexOfFirst { it.id == this.preferred }.coerceAtLeast(0) }
    val current by derivedStateOf { matches.getOrNull(position) }

    fun publish(section: Int, updated: List<PageSearchItem>, facts: List<PageSearchItem> = emptyList()) {
        if (sections[section] == updated && records[section] == facts) return
        val selected = current?.id
        sections[section] = updated
        records[section] = facts
        if (selected != null) preferred = selected
    }
    fun edit(value: TextFieldValue) {
        val next = value.text.trim()
        if (next != needle) {
            preferred = null
            needle = next
        }
        input = value
    }
    fun step(delta: Int) {
        if (matches.isNotEmpty()) {
            preferred = matches[Math.floorMod(position + delta, matches.size)].id
            visit++
        }
    }

    companion object {
        fun saver(resolve: ((String) -> PageSearchResults)?) = listSaver<ThreadPageSearch, Any>(
            save = { listOf(it.input.text, it.input.selection.start, it.input.selection.end, it.preferred.orEmpty()) },
            restore = { ThreadPageSearch(TextFieldValue(it[0] as String, TextRange(it[1] as Int, it[2] as Int)),
                (it[3] as String).ifEmpty { null }, resolve) },
        )
    }
}

@Composable
internal fun rememberThreadPageSearch(resolve: ((String) -> PageSearchResults)? = null) =
    rememberSaveable(resolve, saver = remember(resolve) { ThreadPageSearch.saver(resolve) }) { ThreadPageSearch(resolve = resolve) }

internal val LocalThreadPageSearch = compositionLocalOf<ThreadPageSearch?> { null }
// A swiping page can report the total in its loaded window without activating search or hit navigation.
internal val LocalTimelinePreviewTotal = compositionLocalOf<((Int?) -> Unit)?> { null }
internal val LocalFollowPageSearch = compositionLocalOf { true }
internal data class SearchHitViewport(
    val height: Int, val topCover: Int, val bottomCover: Int, val topSpacing: Int, val bottomSpacing: Int,
) {
    fun target(rowHeight: Int, firstVisit: Boolean): Rect {
        val above = topCover + if (firstVisit) topSpacing else 0
        val below = bottomCover + if (firstVisit) bottomSpacing else 0
        val available = (height - above - below).coerceAtLeast(0)
        return Rect(0f, -above.toFloat(), 1f, (rowHeight.coerceAtMost(available) + below).toFloat())
    }
}

/** Scrolls requested by search share the same underlying nested-scroll source as user input. */
internal class SearchHitReveal(val viewport: () -> SearchHitViewport) {
    private var requests = 0
    val isMoving get() = requests > 0

    suspend fun move(block: suspend () -> Unit) {
        requests++
        try {
            block()
        } finally {
            requests--
        }
    }
}

internal val LocalSearchHitReveal = compositionLocalOf<SearchHitReveal?> { null }

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun Modifier.pageSearchTarget(id: String): Modifier {
    val search = LocalThreadPageSearch.current ?: return this
    if (search.current?.id != id) return this
    val requester = remember(id) { BringIntoViewRequester() }
    var height by remember(id) { mutableIntStateOf(0) }
    val topBand = with(LocalDensity.current) { 40.dp.toPx() }
    val follow = LocalFollowPageSearch.current
    val reveal = LocalSearchHitReveal.current
    // Keep just the current lazy item placed while its viewport shrinks, even if it falls
    // completely behind the IME before relocation runs. A manual scroll releases it.
    val pinnable = if (reveal != null && follow) LocalPinnableContainer.current else null
    DisposableEffect(pinnable) {
        val handle = pinnable?.pin()
        onDispose { handle?.release() }
    }
    LaunchedEffect(requester, height, follow, search.needle, search.visit, reveal) {
        if (height <= 0 || !follow) return@LaunchedEffect
        if (reveal == null) {
            requester.bringIntoView(Rect(0f, 0f, 1f, topBand))
            return@LaunchedEffect
        }
        var firstVisit = true
        snapshotFlow { reveal.viewport() }.collectLatest { viewport ->
            // Keep the initial jump's reading margins. On resize, a hit still visible inside
            // those margins can stay put; bringIntoView only moves a covered rectangle.
            if (viewport.height > viewport.topCover + viewport.bottomCover) {
                val target = viewport.target(height, firstVisit)
                firstVisit = false
                reveal.move { requester.bringIntoView(target) }
            }
        }
    }
    return this.bringIntoViewRequester(requester).onPlaced { height = if (reveal == null) 1 else it.size.height }
        .testTag("page-match:$id")
        .semantics { selected = true }.background(MaterialTheme.colorScheme.primary.copy(alpha = .16f))
}
