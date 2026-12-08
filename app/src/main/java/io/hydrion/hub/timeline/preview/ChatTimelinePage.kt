package io.hydrion.hub.timeline.preview

import android.content.res.Resources
import android.database.sqlite.SQLiteDatabase
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import io.hydrion.hub.R
import io.hydrion.hub.model.*
import io.hydrion.hub.timeline.*
import io.hydrion.hub.ui.messages.ReplyBlock
import io.hydrion.hub.ui.messages.replyPlainText
import io.hydrion.hub.ui.messages.replyBlocks
import io.hydrion.hub.ui.messages.toolSlots
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun ChatTimelinePage(store: ThreadChatStore, thread: String) {
    val revision by store.revision.collectAsState()
    TurnPageList(thread, refresh = revision, read = { previous, before, resources, zone ->
        store.timelinePage(thread, previous, TurnWindow.Before(before), resources, zone)
    }, rail = remember(store, thread) { RecordedRailIndex(store, thread) }, navigate = { previous, move, resources, zone ->
        store.timelinePage(thread, previous, move, resources, zone)
    })
}

internal suspend fun ThreadChatStore.timelinePage(thread: String, previous: RecordedPage?, move: TurnWindow,
    resources: Resources, zone: ZoneId, limit: Int = 24): RecordedPage =
    readChatPage(thread, previous?.at, previous?.selection, move, resources, zone, limit)

// An explicit event watermark starts a new read with the selection current at open.
internal suspend fun ThreadChatStore.page(thread: String, at: Long?, before: Long, resources: Resources,
    zone: ZoneId, limit: Int = 24, move: TurnWindow = TurnWindow.Before(before)): RecordedPage =
    readChatPage(thread, at, null, move, resources, zone, limit)

private suspend fun ThreadChatStore.readChatPage(thread: String, at: Long?, previous: TimelinePageSelection?,
    move: TurnWindow, resources: Resources, zone: ZoneId, limit: Int): RecordedPage = withContext(Dispatchers.IO) {
    require(limit in 1..128)
    val (snapshot, selection) = cardSnapshot(thread, at, previous)
        ?: return@withContext RecordedPage(0, null, null, emptyList())
    snapshot.use { reader ->
        if (reader.readConnection.hasForkIndex()) return@use reader.forkPage(limit, resources, zone, move, selection)
        val heads = reader.turnPage(move, limit)
        val cards = heads.map { turn ->
            reader.readConnection.projectChatTurn(TimelineTurn(turn.id, turn.seq, turn), reader.at, resources, zone, selection.byTurn[turn.id].orEmpty())
        }
        fun number(id: String?) = id?.let {
            reader.readConnection.query("SELECT ordinal FROM evt WHERE eid=?", it).use { row ->
                if (row.moveToFirst()) row.getLong(0) else null
            }
        }
        val first = number(reader.firstId)
        val last = number(reader.lastId)
        RecordedPage(reader.at, reader.firstId, reader.lastId, cards,
            railRange = if (first != null && last != null) first..last else null, selection = selection)
    }
}

private suspend fun ThreadTurnSnapshot.forkPage(limit: Int, resources: Resources, zone: ZoneId, move: TurnWindow,
    selection: TimelinePageSelection): RecordedPage {
    val index = ForkTurnIndex(readConnection, at)
    val window = index.turnPage(move, limit)
    val cards = window.map { turn ->
        val copies = index.copiedSourceIds(turn.id).mapNotNull { source ->
            readConnection.readOptionalJson("body:$source")?.let(::readMessage)
        }
        readConnection.projectChatTurn(turn, at, resources, zone, selection.byTurn[turn.id].orEmpty(), copies)
    }
    val first = index.first()
    val last = index.last()
    return RecordedPage(at, first?.id, last?.id, cards, nextBefore = window.firstOrNull()?.cursor,
        nextAfter = window.lastOrNull()?.cursor, railRange = if (first != null && last != null) first.cursor..last.cursor else null,
        selection = selection)
}

private val spacing = Regex("""\s+""")

internal fun stepSummary(text: String): String {
    val sample = replyPlainText(text.take(512)).replace(spacing, " ").trim()
    if (sample.length <= 72 && text.length <= 512) return sample
    return sample.take(72).trimEnd().trimEnd { it.isHighSurrogate() } + "…"
}

private fun SQLiteDatabase.projectChatTurn(position: TimelineTurn, at: Long, resources: Resources, zone: ZoneId,
    selection: List<SelectedChatRevision>, copies: List<Message> = emptyList()): StoredTurnCard {
    // The card renderer uses an undated heading for local copies that have no observed event.
    val turn = position.event ?: EventHead(seq = 0, id = position.id, kind = FactKind.TURN, turn = position.id, generation = null,
        parent = null, number = position.cursor, observedAtMs = -1, origin = Origin.CLIENT, clockRun = null,
        elapsedMs = null, subject = null, outcome = null, endedAtMs = null)
    val events = query("SELECT * FROM evt WHERE turn=? AND seq<=? ORDER BY seq", turn.id, at).use { rows ->
        buildList { while (rows.moveToNext()) add(rows.stored()) }
    }
    val inputs = events.filter { it.head.kind == FactKind.INPUT }
    val copiedReplies = copies.filter { it.role == Role.Assistant }.associateBy { "source:" + it.sourceId }
    val generations = (copiedReplies.keys + events.filter { it.head.kind == FactKind.GENERATION }.map { it.head.id }).toList()
    val writes = RequestWriteSnapshot.at(at, events, Stored::head) {
        it.data.writtenToolSlots(it.head.kind)
    }
    val recorded = projectRecordedTurn(position, events, writes, selection, copies.map { it.sourceId })
    val requests = recorded.requests.associateBy { it.id }
    val selected = recorded.selected.mapTo(mutableSetOf()) { it.sourceId }
    val selectedVersion = recorded.selectedGeneration.takeIf { copies.isEmpty() }
        ?: generations.lastOrNull { it.removePrefix("source:") in selected } ?: generations.lastOrNull()
    val heading = inputs.firstOrNull { it.subject in selected } ?: inputs.firstOrNull()
    // Always consult current source ownership, even when paging at an older event waterline.
    // No request owns another copy of the input.
    fun body(source: Stored?): Message? {
        if (source == null || source.data.optBoolean("deleted")) return null
        return readOptionalJson("body:" + source.subject)?.let(::readMessage)
    }
    val copiedInput = copies.firstOrNull { it.role == Role.User }
    val headingBody = if (copiedInput != null && (heading == null || copiedInput.sourceId in selected && heading.subject !in selected))
        copiedInput else body(heading)
    val title = headingBody?.text?.takeIf(String::isNotBlank) ?: headingBody?.attachments?.firstOrNull()?.name
        ?: resources.getString(if (heading?.data?.optBoolean("deleted") == true) R.string.chat_revision_deleted else R.string.timeline_preview_untitled)
    val terminals = events.filter { it.head.kind == FactKind.ENTITY_END }.associateBy { it.head.parent }
    val terminal = terminals[selectedVersion]?.head
    val outcome = terminal?.outcome?.let(Outcome::valueOf)
    val lines = buildList {
        for ((id, copy) in copiedReplies) {
            if (copy.text.isNotBlank()) add(CardLine("$id:copy", id, resources.getString(R.string.chat_fork_reply), copy.text, PhaseInk.TEXT, summary = stepSummary(copy.text)))
        }
        for (event in events) {
            val head = event.head
            if (head.kind == FactKind.VERSION_DELETED || event.data.optBoolean("deleted")) {
                add(CardLine(head.id, head.generation, resources.getString(if (head.kind == FactKind.VERSION_DELETED)
                    R.string.chat_revision_deletion else R.string.chat_revision_deleted), head.id + " · " + head.startStamp(zone), summary = head.startStamp(zone)))
                continue
            }
            when (head.kind) {
                FactKind.INPUT -> if (event != heading) {
                    val text = body(event)?.text.orEmpty()
                    add(CardLine(head.id, null, resources.getString(R.string.timeline_preview_input), text, summary = stepSummary(text)))
                }
                FactKind.GENERATION -> {
                    if (head.id in copiedReplies) continue
                    val row = body(event) ?: continue
                    val end = terminals[head.id]?.head
                    val final = end?.outcome?.let(Outcome::valueOf)
                    val calls = row.toolSlots()
                    val blocks = row.replyBlocks(calls)
                    val timing = row.timing
                    val first = timing?.firstBodyMs
                    val total = timing?.elapsedMs
                    // First visible text to terminal is attributable only to a single uninterrupted final body.
                    val bodyMeasure = if (blocks.lastOrNull() is ReplyBlock.Body && blocks.count { it is ReplyBlock.Body } == 1 &&
                        calls.isEmpty() && first != null && total != null && first in 0..total)
                        StepMeasure.observed(total - first, total, first) else null
                    for ((n, block) in blocks.withIndex()) when (block) {
                        is ReplyBlock.Body -> add(CardLine(head.id + ":text:" + n, head.id, resources.getString(R.string.timeline_reply),
                            block.text, PhaseInk.TEXT, outcome = final, terminalOrigin = end?.origin,
                            summary = stepSummary(block.text), measure = bodyMeasure))
                        is ReplyBlock.Chain -> for (step in block.steps) when (step) {
                            is ReplyStep.Thought -> {
                                val thought = row.thought.substring(step.start, step.end)
                                add(CardLine(head.id + ":reasoning:" + step.slot, head.id,
                                    resources.getString(R.string.turn_thinking), thought, PhaseInk.REASONING,
                                    summary = stepSummary(thought), measure = StepMeasure.observed(step.observedMs, total)))
                            }
                            is ReplyStep.Tool -> calls[step.slot]?.let { call ->
                                add(CardLine(head.id + ":tool:" + step.slot, head.id, resources.getString(R.string.timeline_preview_tool),
                                    call.name, PhaseInk.TOOL, summary = call.name, measure = StepMeasure.observed(step.observedMs, total),
                                    call = RecordedCall(resources.getString(when (call.state) {
                                        ToolCallState.Completed -> R.string.recorded_tool_completed
                                        ToolCallState.Failed -> R.string.recorded_failed
                                        ToolCallState.Requested -> R.string.recorded_tool_proposed
                                        ToolCallState.Running -> R.string.recorded_tool_started
                                        ToolCallState.Incomplete -> R.string.recorded_tool_unknown
                                    }), call.result, writes.wasToolResultWritten(head.id, step.slot, call.delivery))))
                            }
                        }
                    }
                }
                FactKind.REQUEST -> {
                    var deletedInputs = 0
                    val refs = query("""SELECT s.event,s.deleted FROM chat_input_ref r JOIN chat_source s ON s.source=r.source
                        WHERE r.request=? ORDER BY r.position""", head.id).use { rows ->
                        buildList {
                            while (rows.moveToNext()) {
                                val id = rows.getString(0)
                                if (rows.getInt(1) == 1) {
                                    deletedInputs++
                                    add(resources.getString(R.string.chat_deleted_reference, id))
                                } else add(id)
                            }
                        }
                    }
                    val label = when (requests.getValue(head.id).evidence) {
                        RequestEvidence.WRITTEN -> R.string.chat_request_written
                        RequestEvidence.LOCAL -> R.string.chat_request_local
                        RequestEvidence.UNCONFIRMED -> R.string.chat_request_unconfirmed
                        RequestEvidence.WRITE_SEQUENCE_UNKNOWN -> R.string.chat_request_write_position_unknown
                    }
                    add(CardLine(head.id, head.generation, resources.getString(label), refs.joinToString(", "), summary = if (deletedInputs == 0) "" else
                        resources.getString(R.string.timeline_deleted_inputs, deletedInputs)))
                }
                else -> Unit
            }
        }
    }
    val generationStart = events.firstOrNull { it.head.id == selectedVersion && it.head.id !in copiedReplies }?.head
    fun time(h: EventHead?) = h?.elapsedMs?.let { ms -> h.clockRun?.let { RailTime(it,ms) } }
    val stamp = if (turn.observedAtMs < 0 && copies.isNotEmpty()) resources.getString(R.string.chat_fork_local_copy) else turn.startStamp(zone)
    return StoredTurnCard(turn, TurnLabels(title, stamp, lines), time(generationStart), time(terminal),
        outcome, terminal?.origin, generations, selectedVersion)
}
