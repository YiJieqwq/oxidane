package io.hydrion.hub.timeline.preview

import android.content.res.Resources
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import io.hydrion.hub.R
import io.hydrion.hub.model.*
import io.hydrion.hub.timeline.*
import io.hydrion.hub.ui.TurnTimeFormatter
import io.hydrion.hub.ui.messages.ReplyBlock
import io.hydrion.hub.ui.messages.replyPlainText
import io.hydrion.hub.ui.messages.replyBlocks
import io.hydrion.hub.ui.messages.toolSlots
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun ChatTimelinePage(store: RecordedTimelineSource, thread: String, revisions: kotlinx.coroutines.flow.StateFlow<Long>) {
    val revision by revisions.collectAsState()
    TurnPageList(thread, refresh = revision, read = { previous, before, resources, zone ->
        store.timelinePage(thread, previous, TurnWindow.Before(before), resources, zone)
    }, navigate = { previous, move, resources, zone ->
        store.timelinePage(thread, previous, move, resources, zone)
    })
}

internal suspend fun RecordedTimelineSource.timelinePage(thread: String, previous: RecordedPage?, move: TurnWindow,
    resources: Resources, zone: ZoneId, limit: Int = 24): RecordedPage =
    (previous?.reader?.also { require(it.threadId == thread) } ?: openCardView(thread, previous?.at)).render(move, resources, zone, limit)

internal suspend fun RecordedTimelineSource.page(thread: String, at: Long?, before: Long, resources: Resources,
    zone: ZoneId, limit: Int = 24, move: TurnWindow = TurnWindow.Before(before)): RecordedPage =
    openCardView(thread, at).render(move, resources, zone, limit)

private suspend fun RecordedTimelineView?.render(move: TurnWindow, resources: Resources, zone: ZoneId, limit: Int): RecordedPage {
    val view = this ?: return RecordedPage(0, null, null, emptyList(), totalTurns = 0)
    val window = view.cards(move, limit)
    return withContext(Dispatchers.Default) {
        val timestamps = TurnTimeFormatter.from(resources, zone)
        RecordedPage(view.watermark, window.first, window.last, window.cards.map { it.projectChatTurn(resources, timestamps) },
            window.cards.firstOrNull()?.recorded?.turn?.cursor, window.cards.lastOrNull()?.recorded?.turn?.cursor,
            window.range, view, window.totalTurns)
    }
}

private val spacing = Regex("""\s+""")

internal fun stepSummary(text: String): String {
    val sample = replyPlainText(text.take(512)).replace(spacing, " ").trim()
    if (sample.length <= 72 && text.length <= 512) return sample
    return sample.take(72).trimEnd().trimEnd { it.isHighSurrogate() } + "…"
}

/** Both timeline views index the same visible label, including the selected revision's saved codes. */
internal fun Message.timelineInputLabel(): String? =
    text.takeIf(String::isNotBlank) ?: attachments.firstOrNull()?.name
    ?: stickers.takeIf { it.isNotEmpty() }?.joinToString(" · ") { item ->
        if (item.emoji.isBlank()) item.code else "${item.emoji} ${item.code}"
    }

internal data class TurnHeading(val event: EventHead?, val message: Message?)

// A selected fork copy can own the heading without ever having an INPUT in this
// thread. Keep independently submitted revisions as their own searchable rows.
internal fun TimelineCardFacts.turnHeading(): TurnHeading {
    val selected = recorded.selected.mapTo(mutableSetOf()) { it.sourceId }
    val inputs = events.filter { it.kind == FactKind.INPUT }
    val selectedInput = inputs.firstOrNull { it.subject in selected }
    if (selectedInput == null) {
        val copy = copies.firstOrNull { it.role == Role.User }
        if (copy != null && (inputs.isEmpty() || copy.sourceId in selected)) return TurnHeading(null, copy)
    }
    val input = selectedInput ?: inputs.firstOrNull()
    return TurnHeading(input, bodies[input?.subject])
}

internal fun TimelineCardFacts.projectChatTurn(resources: Resources, timestamps: TurnTimeFormatter): StoredTurnCard {
    val position = recorded.turn
    // The card renderer uses an undated heading for local copies that have no observed event.
    val turn = position.event ?: EventHead(seq = 0, id = position.id, kind = FactKind.TURN, turn = position.id, generation = null,
        parent = null, number = position.cursor, observedAtMs = -1, origin = Origin.CLIENT, clockRun = null,
        elapsedMs = null, subject = null, outcome = null, endedAtMs = null)
    val copiedReplies = copies.filter { it.role == Role.Assistant }.associateBy { "source:" + it.sourceId }
    val requests = recorded.requests.associateBy { it.id }
    val selectedVersion = display.id
    val (heading, headingBody) = turnHeading()
    fun body(source: EventHead) = bodies[source.subject]
    val title = headingBody?.timelineInputLabel()
        ?: resources.getString(if (heading?.id in deleted) R.string.chat_revision_deleted else R.string.timeline_preview_untitled)
    val terminals = events.filter { it.kind == FactKind.ENTITY_END }.associateBy { it.parent }
    val generations = events.filter { it.kind == FactKind.GENERATION }.associateBy { it.id }
    val lines = buildList {
        for ((id, copy) in copiedReplies) {
            if (copy.text.isNotBlank()) add(CardLine("$id:copy", id, resources.getString(R.string.chat_fork_reply), copy.text,
                PhaseInk.TEXT, summary = stepSummary(copy.text), searchBody = replyPlainText(copy.text),
                observedAtMs = generations[id]?.searchTime))
        }
        for (head in events) {
            if (head.kind == FactKind.VERSION_DELETED || head.id in deleted) {
                val deletedStamp = head.startStamp(timestamps)
                add(CardLine(head.id, head.generation, resources.getString(if (head.kind == FactKind.VERSION_DELETED)
                    R.string.chat_revision_deletion else R.string.chat_revision_deleted), head.id + " · " + deletedStamp, summary = deletedStamp, observedAtMs = head.searchTime))
                continue
            }
            when (head.kind) {
                FactKind.INPUT -> if (head != heading) {
                    val text = body(head)?.timelineInputLabel().orEmpty()
                    add(CardLine(head.id, null, resources.getString(R.string.timeline_preview_input), text, summary = stepSummary(text), searchBody = text, observedAtMs = head.searchTime))
                }
                FactKind.GENERATION -> {
                    if (head.id in copiedReplies) continue
                    val row = body(head) ?: continue
                    val end = terminals[head.id]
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
                            summary = stepSummary(block.text), measure = bodyMeasure,
                            searchBody = replyPlainText(block.text), observedAtMs = head.searchTime))
                        is ReplyBlock.Chain -> for (step in block.steps) when (step) {
                            is ReplyStep.Thought -> {
                                val thought = row.thought.substring(step.start, step.end)
                                add(CardLine(head.id + ":reasoning:" + step.slot, head.id,
                                    resources.getString(R.string.turn_thinking), thought, PhaseInk.REASONING,
                                    summary = stepSummary(thought), measure = StepMeasure.observed(step.observedMs, total),
                                    searchBody = replyPlainText(thought), observedAtMs = head.searchTime))
                            }
                            is ReplyStep.Tool -> calls[step.slot]?.let { call ->
                                add(CardLine(head.id + ":tool:" + step.slot, head.id, resources.getString(R.string.timeline_preview_tool),
                                    call.name, PhaseInk.TOOL, summary = call.name, measure = StepMeasure.observed(step.observedMs, total),
                                    observedAtMs = head.searchTime,
                                    call = RecordedCall(resources.getString(when (call.state) {
                                        ToolCallState.Completed -> R.string.recorded_tool_completed
                                        ToolCallState.Failed -> R.string.recorded_failed
                                        ToolCallState.Requested -> R.string.recorded_tool_proposed
                                        ToolCallState.Running -> R.string.recorded_tool_started
                                        ToolCallState.Incomplete -> R.string.recorded_tool_unknown
                                    }), call.result, writes.wasToolResultWritten(head.id, step.slot, call.delivery),
                                        queuedSlot = step.slot.takeIf { writes.wasToolResultEnqueued(head.id, it) })))
                            }
                        }
                    }
                }
                FactKind.REQUEST -> {
                    val inputsForRequest = references[head.id].orEmpty()
                    val deletedInputs = inputsForRequest.count { it.deleted }
                    val refs = inputsForRequest.map {
                        if (it.deleted) resources.getString(R.string.chat_deleted_reference, it.event) else it.event
                    }
                    val request = requests.getValue(head.id)
                    val label = when (request.evidence) {
                        RequestEvidence.ENQUEUED -> R.string.chat_request_enqueued
                        RequestEvidence.WRITTEN -> R.string.chat_request_written
                        RequestEvidence.LOCAL -> R.string.chat_request_local
                        RequestEvidence.UNCONFIRMED -> R.string.chat_request_unconfirmed
                        RequestEvidence.WRITE_SEQUENCE_UNKNOWN -> R.string.chat_request_write_position_unknown
                    }
                    val result = request.responseEnd?.let { end ->
                        val status = resources.getString(when (end.result) {
                            ProviderResult.COMPLETED -> R.string.recorded_completed
                            ProviderResult.FAILED -> R.string.recorded_failed
                            ProviderResult.INCOMPLETE -> R.string.recorded_incomplete
                        })
                        resources.getString(R.string.recorded_by_provider, listOfNotNull(status, end.reason).joinToString(" · "))
                    } ?: if ((request.evidence == RequestEvidence.WRITTEN || request.evidence == RequestEvidence.ENQUEUED) &&
                        terminals[head.generation]?.outcome == Outcome.INTERRUPTED.name)
                        resources.getString(R.string.chat_request_unknown_result) else null
                    val summary = listOfNotNull(
                        request.enqueuedToolSlots.takeIf { it.isNotEmpty() }?.let { slots ->
                            resources.getString(R.string.chat_request_queued_results, slots.sorted().joinToString { "#" + (it.toLong() + 1) })
                        },
                        if (deletedInputs > 0) resources.getString(R.string.timeline_deleted_inputs, deletedInputs) else null
                    ).joinToString(" · ")
                    add(CardLine(head.id, head.generation, resources.getString(label), refs.joinToString(", "),
                        requestResult = result, summary = summary, observedAtMs = head.searchTime))
                }
                else -> Unit
            }
        }
    }
    fun time(h: EventHead?) = h?.elapsedMs?.let { ms -> h.clockRun?.let { RailTime(it, ms) } }
    fun timing(id: String?): VersionTiming {
        val start = generations[id]?.takeUnless { it.id in copiedReplies }
        val end = if (id == selectedVersion) display.terminal else terminals[id]
        return VersionTiming(time(start), time(end), end?.outcome?.let(Outcome::valueOf), end?.origin)
    }
    val recordedTime = timing(selectedVersion)
    val alternatives = if (display.candidates.size > 1) display.candidates.associateWith { id ->
        if (id == selectedVersion) recordedTime else timing(id)
    } else emptyMap()
    val stamp = if (turn.observedAtMs < 0 && copies.isNotEmpty()) resources.getString(R.string.chat_fork_local_copy) else turn.startStamp(timestamps)
    return StoredTurnCard(turn, TurnLabels(title, stamp, lines), recordedTime.start, recordedTime.end,
        recordedTime.outcome, recordedTime.origin, display.candidates, selectedVersion, heading?.searchTime, alternatives)
}
