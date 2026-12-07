package io.hydrion.hub.model

import io.hydrion.hub.R
import io.hydrion.hub.timeline.PlainChatTurn
import io.hydrion.hub.timeline.digest
import io.hydrion.hub.provider.ChatProtocol
import io.hydrion.hub.provider.LocalModelRequest
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.flow
import org.json.JSONObject

/** Each HTTP response finishes before waiting. Only a submitted answer can initiate a follow-up request. */
internal fun questionRounds(protocol: ChatProtocol, initial: LocalModelRequest, request: Message, turn: AskUserTurn,
    budget: Int?, stream: ChatStream) = flow {
    val capture = currentCoroutineContext()[PlainChatTurn]
    val calls = GenerationToolCalls<Int>()
    val privacy = ToolRecordText(initial.headers)
    var body = initial.body
    var prefix: Message? = null
    var requests = 0
    while (true) {
        currentCoroutineContext().ensureActive()
        if (!turn.inbox.permitted(turn)) throw AskUserFailure(R.string.ask_disabled)
        val wire = AskWireRound(calls)
        val sentSlots = wire.matchingResultSlots(body, protocol == ChatProtocol.ChatCompletionsHttp)
        val next = LocalModelRequest(initial.model, initial.headers, body, initial.parameters, initial.url, wire)
        var base = prefix
        var awaitingAcknowledgment = base != null
        val firstSlot = (base?.toolCalls?.maxOfOrNull { it.slot ?: 0 } ?: -1) + 1
        val firstThought = (base?.replySteps?.filterIsInstance<ReplyStep.Thought>()?.maxOfOrNull { it.slot } ?: -1) + 1
        var terminal: Message? = null
        requests++
        stream(protocol, next, request).collect { part ->
            // The parsers also emit a local, empty Generating row before reading any SSE frames.
            // Only observed content, usage or successful completion confirms the follow-up.
            val responseObserved = part.status == Generation.Completed || part.text.isNotEmpty() ||
                part.thought.isNotEmpty() || part.toolCalls.isNotEmpty() || part.reportedUsage != null
            if (awaitingAcknowledgment && responseObserved) {
                base = base?.let { prior -> prior.copy(toolCalls = prior.toolCalls.map { call ->
                    call.copy(delivery = call.delivery?.afterFollowup(call.slot in sentSlots, responseObserved))
                }) }
                awaitingAcknowledgment = false
            }
            val accepted = base
            val snapshot = if (accepted == null) part else part.copy(text = accepted.text + part.text, thought = accepted.thought + part.thought,
                toolCalls = accepted.toolCalls + part.toolCalls.mapIndexed { i, call ->
                    call.copy(slot = firstSlot + (call.slot ?: i), bodyOffset = call.bodyOffset?.plus(accepted.text.length))
                }, replySteps = accepted.replySteps + part.replySteps.map { step ->
                    when (step) {
                        is ReplyStep.Tool -> step.copy(slot = firstSlot + step.slot)
                        is ReplyStep.Thought -> step.copy(slot = firstThought + step.slot, bodyOffset = accepted.text.length + step.bodyOffset,
                            start = accepted.thought.length + step.start, end = accepted.thought.length + step.end)
                    }
                })
            if (snapshot.status == Generation.Completed) terminal = snapshot.withoutLiveStepTimes() else emit(snapshot)
        }
        var live = terminal ?: throw AskUserFailure(R.string.ask_invalid)
        if (wire.calls.isEmpty()) {
            if (live.toolCalls.drop(base?.toolCalls?.size ?: 0).any { it.name == ASK_USER }) throw AskUserFailure(R.string.ask_invalid)
            emit(live)
            break
        }
        live = live.copy(status = Generation.Generating)
        emit(live)
        if (budget != null && requests >= budget) throw AskUserFailure(R.string.ask_budget)
        val prompts = wire.calls.map { call ->
            val safe = privacy.arguments(call.arguments) ?: throw AskUserFailure(R.string.ask_invalid)
            val questions = readQuestions(call.arguments)
            if (readQuestions(safe) != questions) throw AskUserFailure(R.string.ask_invalid)
            questions
        }
        val answers = mutableMapOf<String, JSONObject>()
        for ((index, call) in wire.calls.withIndex()) {
            val slot = firstSlot + call.slot
            if (live.toolCalls.singleOrNull { it.slot == slot }?.name != ASK_USER) throw AskUserFailure(R.string.ask_invalid)
            fun update(state: ToolCallState, result: String? = null, delivery: ToolResultDelivery? = null) = live.copy(toolCalls = live.toolCalls.map {
                if (it.slot == slot) it.copy(state = state, result = result, delivery = delivery) else it
            })
            live = update(ToolCallState.Running)
            emit(live)
            var receipt: JSONObject? = null
            var safeReceipt: String? = null
            val answer = try {
                turn.inbox.await(AskTicket(turn, call.id, slot), prompts[index],
                    onOpened = { capture?.toolStarted(call.id) }) { submitted ->
                    receipt = submitted
                    safeReceipt = privacy.display(submitted)
                    live = update(ToolCallState.Completed, safeReceipt, ToolResultDelivery.Unconfirmed)
                    turn.recordAnswer(live)
                }
            } finally {
                // A stop can race the resumed waiter. Preserve a submitted receipt before finalization.
                receipt?.let { capture?.toolAnswered(call.id, it, safeReceipt) }
            }
            if (answer == null) {
                emit(live.endUnanswered(Generation.Stopped))
                return@flow
            }
            if (!turn.inbox.permitted(turn)) throw AskUserFailure(R.string.ask_disabled)
            calls.confirm(call.id, slot, digest(answer.toString().toByteArray()))
            answers[call.id] = answer
            emit(live)
        }
        if (!turn.commitAnswers()) throw AskUserFailure(R.string.ask_receipt_save_failed)
        prefix = live
        body = wire.continueBody(body, answers, protocol == ChatProtocol.ChatCompletionsHttp)
    }
}
