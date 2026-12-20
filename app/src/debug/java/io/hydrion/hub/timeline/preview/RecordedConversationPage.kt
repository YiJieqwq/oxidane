package io.hydrion.hub.timeline.preview

import android.content.res.Resources
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.hydrion.hub.R
import io.hydrion.hub.timeline.OutputOwner
import io.hydrion.hub.timeline.PlainChatTimeline
import io.hydrion.hub.timeline.ThreadTimeline
import io.hydrion.hub.ui.LocalThreadPageSearch
import io.hydrion.hub.ui.PageSearchItem
import java.nio.file.Files
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext



/** Only a fresh visit may reconcile an abandoned capture before pinning its read horizon. */
internal suspend fun PlainChatTimeline.readPage(thread: String, at: Long?, before: Long, resources: Resources,
    zone: ZoneId, limit: Int = 16): RecordedPage = withContext(Dispatchers.IO) {
    val directory = threadDirectory(thread)
    if (at == null && Files.notExists(directory.toPath())) return@withContext RecordedPage(0, null, null, emptyList(), totalTurns = 0)
    StoredTurnPreview.open(directory, expectedThread = thread, readAt = at).use { snapshot ->
        if (at != null || !snapshot.needsRecovery(process)) return@withContext snapshot.readPage(before, limit, resources, zone)
    }
    ThreadTimeline.open(directory, thread).use { it.recoverCaptures(process) }
    StoredTurnPreview.open(directory, expectedThread = thread).use { it.readPage(before, limit, resources, zone) }
}

private suspend fun StoredTurnPreview.readPage(before: Long, limit: Int, resources: Resources, zone: ZoneId) =
    RecordedPage(at, firstId, lastId, page(before, true, limit, resources, zone), totalTurns = turnCount())

@Composable
internal fun RecordedConversationPage(source: PlainChatTimeline, thread: String) = key(source, thread, LocalConfiguration.current) {
    TurnPageList(thread, read = { previous, before, resources, zone -> source.readPage(thread, previous?.at, before, resources, zone) },
        live = { card, expanded, zone -> liveOutputCard(source, thread, card, expanded, zone) })
}

/** Only the expanded synthetic execution follows new batches. Pagination keeps its original horizon. */
@Composable
private fun liveOutputCard(source: PlainChatTimeline, thread: String, card: StoredTurnCard, expanded: Boolean,
    zone: ZoneId): StoredTurnCard {
    if (!expanded || card.outcome != null || source.observedOutputTool != OUTPUT_FIXTURE_TOOL ||
        card.labels.heading !in outputFixturePrompts) return card
    val resources = LocalContext.current.resources
    val id = card.turn.id
    val owner = OutputOwner(thread, id)
    var live by remember(card) { mutableStateOf(card) }
    var readFailed by remember(card) { mutableStateOf(false) }
    LaunchedEffect(source, card) {
        try {
            var durable = card
            var lastRead: Long? = null
            source.liveOutput.map { it[owner] }
                .distinctUntilChanged().collect { active ->
                    if (active == null || lastRead != active.at) {
                        durable = withContext(Dispatchers.IO) {
                            StoredTurnPreview.open(source.threadDirectory(thread), expectedThread = thread,
                                readAt = active?.at).use { it.windowAt(id, 1, resources, zone).single() }
                        }
                        lastRead = active?.at
                    }
                    live = if (active == null || active.pending.isEmpty()) durable else {
                        val lines = durable.labels.lines.map { line ->
                            val call = line.call
                            if (line.id == active.proposal && call != null)
                                line.copy(call = call.copy(output = call.output + active.pending, pending = true)) else line
                        }
                        durable.copy(labels = durable.labels.copy(lines = lines))
                    }
                }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            readFailed = true
        }
    }
    if (readFailed) Text(stringResource(R.string.recorded_unavailable))
    return live
}
