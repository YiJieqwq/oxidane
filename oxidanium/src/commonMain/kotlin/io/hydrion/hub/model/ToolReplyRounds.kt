package io.hydrion.hub.model

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

enum class ToolRoundFailure { InvalidResponse, RequestLimit }

/** One transport exchange. Its adapter validates protocol calls and builds the next request only
 * after all answers are committed. A null next request means the pending interaction was cancelled. */
class ToolExchange<Request : Any>(
    val replies: Flow<Message>,
    val submittedSlots: Set<Int>,
    val hasCalls: () -> Boolean,
    val followUp: suspend (ToolRoundAnswers) -> Request?,
)

/** Serial answer updates in one exchange. Only the display-safe result is kept in the chat row. */
class ToolRoundAnswers internal constructor(
    initial: Message,
    private val firstSlot: Int,
    private val toolName: String,
    private val calls: GenerationToolCalls<Int>,
    private val reject: (ToolRoundFailure) -> Nothing,
    private val publish: suspend (Message) -> Unit,
) {
    internal var reply = initial
        private set
    private var pending: Int? = null

    suspend fun start(relativeSlot: Int): Int {
        val slot = firstSlot + relativeSlot
        if (pending != null || relativeSlot < 0 || slot < firstSlot ||
            reply.toolCalls.singleOrNull { it.slot == slot }?.name != toolName) reject(ToolRoundFailure.InvalidResponse)
        pending = slot
        update(slot, ToolCallState.Running)
        publish(reply)
        return slot
    }

    /** Synchronous so the host can save the receipt even if the suspended waiter is cancelled. */
    fun submitted(slot: Int, safeResult: String?): Message {
        if (pending != slot) reject(ToolRoundFailure.InvalidResponse)
        update(slot, ToolCallState.Completed, safeResult, ToolResultDelivery.Unconfirmed)
        return reply
    }

    suspend fun confirm(callId: String, slot: Int, digest: String) {
        if (pending != slot || reply.toolCalls.single { it.slot == slot }.state != ToolCallState.Completed)
            reject(ToolRoundFailure.InvalidResponse)
        calls.confirm(callId, slot, digest)
        pending = null
        publish(reply)
    }

    private fun update(slot: Int, state: ToolCallState, result: String? = null, delivery: ToolResultDelivery? = null) {
        reply = reply.copy(toolCalls = reply.toolCalls.map {
            if (it.slot == slot) it.copy(state = state, result = result, delivery = delivery) else it
        })
    }
}

/** Successive requests for a single reply version, with generation-local call claims and receipts. */
fun <Request : Any> toolReplyRounds(
    initial: Request,
    toolName: String,
    requestLimit: Int?,
    reject: (ToolRoundFailure) -> Nothing,
    open: suspend (request: Request, calls: GenerationToolCalls<Int>) -> ToolExchange<Request>,
): Flow<Message> = flow {
    val calls = GenerationToolCalls<Int>()
    var request = initial
    var prefix: Message? = null
    var requestCount = 0
    while (true) {
        currentCoroutineContext().ensureActive()
        val exchange = open(request, calls)
        requestCount++
        var base = prefix
        val firstSlot = (base?.toolCalls?.maxOfOrNull { it.slot ?: 0 } ?: -1) + 1
        val firstThought = (base?.replySteps?.filterIsInstance<ReplyStep.Thought>()?.maxOfOrNull { it.slot } ?: -1) + 1
        var awaitingAcknowledgment = base != null
        var terminal: Message? = null
        exchange.replies.collect { part ->
            // A locally emitted empty Generating row is not a provider acknowledgement.
            val observed = part.status == Generation.Completed || part.text.isNotEmpty() ||
                part.thought.isNotEmpty() || part.toolCalls.isNotEmpty() || part.reportedUsage != null
            if (awaitingAcknowledgment && observed) {
                base = base?.let { prior -> prior.copy(toolCalls = prior.toolCalls.map { call ->
                    call.copy(delivery = call.delivery?.afterFollowup(call.slot in exchange.submittedSlots, observed))
                }) }
                awaitingAcknowledgment = false
            }
            val snapshot = base?.let { part.afterPrefix(it, firstSlot, firstThought) } ?: part
            if (snapshot.status == Generation.Completed) terminal = snapshot.withoutLiveStepTimes() else emit(snapshot)
        }
        val completed = terminal ?: reject(ToolRoundFailure.InvalidResponse)
        if (!exchange.hasCalls()) {
            if (completed.toolCalls.drop(base?.toolCalls?.size ?: 0).any { it.name == toolName }) {
                reject(ToolRoundFailure.InvalidResponse)
            }
            emit(completed)
            break
        }

        val live = completed.copy(status = Generation.Generating)
        emit(live)
        if (requestLimit != null && requestCount >= requestLimit) reject(ToolRoundFailure.RequestLimit)
        val answers = ToolRoundAnswers(live, firstSlot, toolName, calls, reject) { emit(it) }
        val next = exchange.followUp(answers)
        if (next == null) {
            emit(answers.reply.endUnanswered(Generation.Stopped))
            break
        }
        prefix = answers.reply
        request = next
    }
}

private fun Message.afterPrefix(prior: Message, firstSlot: Int, firstThought: Int): Message =
    copy(text = prior.text + text, thought = prior.thought + thought,
        toolCalls = prior.toolCalls + toolCalls.mapIndexed { index, call ->
            call.copy(slot = firstSlot + (call.slot ?: index), bodyOffset = call.bodyOffset?.plus(prior.text.length))
        }, replySteps = prior.replySteps + replySteps.map { step ->
            when (step) {
                is ReplyStep.Tool -> step.copy(slot = firstSlot + step.slot)
                is ReplyStep.Thought -> step.copy(slot = firstThought + step.slot, bodyOffset = prior.text.length + step.bodyOffset,
                    start = prior.thought.length + step.start, end = prior.thought.length + step.end)
            }
        })
