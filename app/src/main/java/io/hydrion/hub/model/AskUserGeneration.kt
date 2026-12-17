package io.hydrion.hub.model

import io.hydrion.hub.R
import io.hydrion.hub.provider.ChatProtocol
import io.hydrion.hub.provider.LocalModelRequest
import io.hydrion.hub.timeline.PlainChatTurn
import io.hydrion.hub.timeline.digest
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import org.json.JSONObject

/** Only a submitted and saved answer can initiate the next transport exchange. */
internal fun questionRounds(protocol: ChatProtocol, initial: LocalModelRequest, request: Message, turn: AskUserTurn,
    budget: Int?, stream: ChatStream) = flow {
    val capture = currentCoroutineContext()[PlainChatTurn]
    val privacy = ToolRecordText(initial.headers)
    val completions = protocol == ChatProtocol.ChatCompletionsHttp
    val replies = toolReplyRounds(initial.body, ASK_USER, budget, reject = { reason ->
        throw AskUserFailure(when (reason) {
            ToolRoundFailure.InvalidResponse -> R.string.ask_invalid
            ToolRoundFailure.RequestLimit -> R.string.ask_budget
        })
    }) { body, calls ->
        if (!turn.inbox.permitted(turn)) throw AskUserFailure(R.string.ask_disabled)
        val wire = AskWireRound(calls)
        val sentSlots = wire.matchingResultSlots(body, completions)
        val next = LocalModelRequest(initial.model, initial.headers, body, initial.parameters, initial.url, wire)
        ToolExchange(stream(protocol, next, request), sentSlots, hasCalls = { wire.calls.isNotEmpty() }) { progress ->
            val prompts = wire.calls.map { call ->
                val safe = privacy.arguments(call.arguments) ?: throw AskUserFailure(R.string.ask_invalid)
                val questions = readQuestions(call.arguments)
                if (readQuestions(safe) != questions) throw AskUserFailure(R.string.ask_invalid)
                questions
            }
            val answers = mutableMapOf<String, JSONObject>()
            for ((index, call) in wire.calls.withIndex()) {
                val slot = progress.start(call.slot)
                var receipt: JSONObject? = null
                var safeReceipt: String? = null
                val answer = try {
                    turn.inbox.await(AskTicket(turn, call.id, slot), prompts[index],
                        onOpened = { capture?.toolStarted(call.id) }) { submitted ->
                        receipt = submitted
                        safeReceipt = privacy.display(submitted)
                        turn.recordAnswer(progress.submitted(slot, safeReceipt))
                    }
                } finally {
                    // A stop can race the resumed waiter. Preserve a submitted receipt before finalization.
                    receipt?.let { capture?.toolAnswered(call.id, it, safeReceipt) }
                } ?: return@ToolExchange null
                if (!turn.inbox.permitted(turn)) throw AskUserFailure(R.string.ask_disabled)
                progress.confirm(call.id, slot, digest(answer.toString().toByteArray()))
                answers[call.id] = answer
            }
            if (!turn.commitAnswers()) throw AskUserFailure(R.string.ask_receipt_save_failed)
            wire.continueBody(body, answers, completions)
        }
    }
    emitAll(replies)
}
