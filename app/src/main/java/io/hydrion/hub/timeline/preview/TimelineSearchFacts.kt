package io.hydrion.hub.timeline.preview

import android.content.res.Resources
import io.hydrion.hub.model.ReplyToolCall
import io.hydrion.hub.model.ToolCallState
import io.hydrion.hub.model.isActive
import io.hydrion.hub.timeline.*
import io.hydrion.hub.timeline.FactKind.*
import io.hydrion.hub.timeline.query.TimelineRecord
import io.hydrion.hub.ui.PageSearchItem
import io.hydrion.hub.ui.messages.shellPreview
import io.hydrion.hub.ui.messages.toolSlots

internal val EventHead.searchTime get() = observedAtMs.takeIf { it >= 0 && origin != Origin.RECOVERY }

private fun String?.terminalState() = when (this) {
    Outcome.COMPLETED.name, ToolOutcome.SUCCEEDED.name -> "completed"
    Outcome.INTERRUPTED.name -> "interrupted"
    Outcome.CANCELLED.name -> "stopped"
    Outcome.FAILED.name -> "failed"
    else -> null
}

// Format 1 encodes a provider's incomplete result with the same outcome as a
// locally interrupted generation. They are different observations.
private fun ProviderResult.searchState() = when (this) {
    ProviderResult.COMPLETED -> "completed"
    ProviderResult.FAILED -> "failed"
    ProviderResult.INCOMPLETE -> null
}

internal fun ToolCallState.searchState() = when (this) {
    ToolCallState.Running -> "running"
    ToolCallState.Completed -> "completed"
    ToolCallState.Failed -> "failed"
    ToolCallState.Requested, ToolCallState.Incomplete -> null
}

/**
 * A search predicate applies to one fact, even when several facts share a visible row.
 * Keep UI targets and public ordinals separate. A body slice or a tool slot has no item
 * ordinal in the normal chat store, and a local fork can have no events at all.
 */
internal fun TimelineCardFacts.searchFacts(card: StoredTurnCard, resources: Resources): List<PageSearchItem> = buildList {
    val turn = card.turn
    val lines = card.labels.lines.associateBy { it.id }
    val heads = events.associateBy { it.id }
    val ends = events.filter { it.kind == ENTITY_END }.associateBy { it.parent }
    val requests = recorded.requests.associateBy { it.id }
    val versions = card.generations.withIndex().associate { it.value to it.index + 1L }
    val removed = deleted + recorded.deletedSources.map { it.creation.id } +
        events.mapNotNull { if (it.kind == VERSION_DELETED) it.parent else null }
    fun emit(target: String, fact: TimelineRecord, text: String = "") {
        add(PageSearchItem(target, text, turn.id, fact))
    }
    fun state(id: String): String? {
        ends[id]?.let { return it.outcome.terminalState() }
        val subject = heads[id]?.subject
        return "running".takeIf { id !in removed && bodies[subject]?.status?.isActive == true }
    }

    val (headingInput, user) = turnHeading()
    // Only saved input contributes keywords. Keep the turn number and clock in their own fields.
    val heading = if (headingInput?.id in removed) "" else user?.timelineInputLabel().orEmpty()
    emit(turn.id, TimelineRecord("turn", turn.number, turn.number,
        state = ends[turn.id]?.outcome.terminalState() ?: card.outcome?.name.terminalState()
            ?: card.recordedGeneration?.let(::state), timeMs = turn.searchTime, seq = turn.seq.takeIf { it > 0 }),
        heading)
    if (user != null && heading.isNotBlank()) {
        emit(turn.id, TimelineRecord("item", null, turn.number, from = "user",
            type = if (user.text.isBlank()) "input" else "text", timeMs = headingInput?.searchTime), heading)
    }

    // The version switcher displays branch copies before locally recorded generations.
    val calls = mutableMapOf<String, ReplyToolCall>()
    for ((id, number) in versions) {
        val head = heads[id]
        emit(id, TimelineRecord("generation", number, turn.number, number,
            state = state(id), timeMs = head?.searchTime, seq = head?.seq))
        if (id in removed) continue
        for ((slot, call) in bodies[head?.subject]?.toolSlots().orEmpty()) {
            calls["$id:tool:$slot"] = call
        }
    }

    // Request rows include internal source references and generated slot numbers.
    // Only the provider terminal owns the end label printed on its parent's row.
    for (head in events) {
        if (head.seq <= 0 || head.kind == OPAQUE) continue
        val line = lines[head.id]
        val parent = heads[head.parent]
        val generationId = head.generation
        val generation = versions[generationId]
        val target = when {
            line != null || head.id in versions -> head.id
            head.kind == INPUT -> turn.id
            parent != null && (parent.id in lines || parent.id in versions) -> parent.id
            generationId != null && generation != null -> generationId
            else -> turn.id
        }
        val providerEnd = if (head.kind == ENTITY_END && head.origin == Origin.PROVIDER &&
            parent?.kind == REQUEST && parent.generation == generationId) {
            requests[parent.id]?.takeIf { it.generation == generationId }?.responseEnd?.takeIf {
                it.result.format1Outcome.name == head.outcome && it.reason == head.subject
            }
        } else null
        val text = when {
            head.id in removed -> ""
            providerEnd != null -> lines[head.parent]?.requestResult.orEmpty()
            head == headingInput -> heading
            head.kind == INPUT -> line?.body.orEmpty()
            else -> ""
        }
        val attempt = when {
            head.kind == ATTEMPT -> head.number
            parent?.kind == ATTEMPT -> parent.number
            else -> null
        }
        if (head.kind == ATTEMPT && attempt != null) {
            emit(target, TimelineRecord("attempt", attempt, turn.number, generation, attempt,
                state = ends[head.id]?.outcome.terminalState(), timeMs = head.searchTime, seq = head.seq))
        }
        val requestEnd = head.kind == ENTITY_END && parent?.kind == REQUEST
        val event = TimelineRecord("event", head.seq, turn.number, generation, attempt,
            timeMs = head.searchTime, seq = head.seq,
            state = if (requestEnd) providerEnd?.result?.searchState() else head.outcome.terminalState())
        emit(target, when (head.kind) {
            TURN, GENERATION, ATTEMPT, ITEM_BEGIN -> event.copy(evt = "begin")
            REQUEST -> event.copy(type = "request", evt = "begin")
            REQUEST_WRITTEN, REQUEST_ENQUEUED, TOOL_RESULTS_WRITTEN -> event.copy(type = "request")
            RESPONSE -> event.copy(type = "response", evt = "begin")
            ENTITY_END -> event.copy(evt = "end",
                type = if (providerEnd != null || parent?.kind == RESPONSE) "response" else null)
            ITEM_END -> event.copy(evt = "end")
            INPUT -> event.copy(type = "input", from = "user")
            REQUEST_CONTEXT -> if (head.subject == ContextPart.SYSTEM.name) event.copy(from = "system") else event
            TOOL_PROPOSED -> event.copy(type = "function_call", from = "assistant", evt = "begin")
            TOOL_RESULT -> event.copy(type = "function_call_output", from = "tool", evt = "end")
            COMPACTION_PRODUCED, COMPACTION_APPLIED -> event.copy(type = "compaction")
            STEER_ACCEPTED, STEER_APPLIED -> event.copy(type = "steer")
            else -> event
        }, text)
        if (head.kind == INPUT && head != headingInput && line != null && head.id !in removed) {
            val input = bodies[head.subject] ?: continue
            emit(target, TimelineRecord("item", null, turn.number, generation, from = "user",
                type = if (input.text.isBlank()) "input" else "text", timeMs = head.searchTime), text)
        }
    }

    for (line in card.labels.lines) {
        if (line.id in removed || line.generation in removed) continue
        // Body fragments and tools in the normal chat store share the generation's
        // recorded date. A branch copy without a generation stays undated.
        val time = heads[line.id]?.takeIf { it.generation == line.generation }?.searchTime
            ?: heads[line.generation]?.takeIf { it.kind == GENERATION }?.searchTime
        val item = TimelineRecord("item", null, turn.number, versions[line.generation], from = "assistant", timeMs = time)
        when (line.stepInk) {
            PhaseInk.TEXT -> emit(line.id, item.copy(type = "text", state = line.outcome?.name.terminalState()), line.searchBody)
            PhaseInk.REASONING -> emit(line.id, item.copy(type = "reasoning"), line.searchBody)
            PhaseInk.TOOL -> {
                val call = calls[line.id] ?: continue
                val status = call.state.searchState()
                emit(line.id, item.copy(type = "function_call", state = status), line.body)
                if (call.result != null) {
                    emit(line.id, item.copy(type = "function_call_output", from = "tool",
                        state = status, exit = call.shellPreview()?.exitCode))
                }
            }
            else -> Unit
        }
    }
}
