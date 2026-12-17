package io.hydrion.hub.model

/** Client observations measured from starting this generation, on the same monotonic clock. */
data class ReplyTiming(val firstTokenMs: Long?, val firstBodyMs: Long?, val elapsedMs: Long?) {
    fun tokensPerSecond(output: Long?): Double? =
        if (output != null && output >= 0 && elapsedMs != null && elapsedMs > 0) output * 1000.0 / elapsedMs else null
}

/** UTF-16 offset into this revision's body, when the protocol supplied an ordering. */
data class ReplyToolCall(
    val name: String, val state: ToolCallState, val bodyOffset: Int? = null,
    val arguments: String? = null, val result: String? = null, val slot: Int? = null,
    val delivery: ToolResultDelivery? = null
) {
    // A message may be included in diagnostics. Tool contents are only for the local transcript.
    override fun toString() = "ReplyToolCall(slot=$slot, state=$state)"
}
data class ReplyTranslation(val language: String, val text: String)

/** A process-local start observation. Only the measured, finished interval is serialized. */
class LiveStepTime(val startedMs: Long, private val clockMs: () -> Long) {
    fun elapsedMs(): Long? {
        val now = clockMs()
        return if (now < startedMs) null else (now - startedMs).takeIf { it >= 0 }
    }
}

/** Ordered references into this revision. Text offsets are UTF-16, end is exclusive.
 * Tool slots point at the existing record so later status/results never create another step. */
sealed interface ReplyStep {
    val slot: Int
    /** Client-observed interval between two lifecycle events for this specific item. */
    val observedMs: Long?
    val liveTime: LiveStepTime?
    data class Thought(override val slot: Int, val bodyOffset: Int, val start: Int, val end: Int,
        override val observedMs: Long? = null, override val liveTime: LiveStepTime? = null,
        /** Process-local Responses item end, including completion with no measured start. */
        val endObserved: Boolean = false) : ReplyStep
    data class Tool(override val slot: Int, override val observedMs: Long? = null,
        override val liveTime: LiveStepTime? = null) : ReplyStep
}

/** Local monotonic instants for one dispatched request in this reply revision. */
data class RequestTimeline(val number: Int, val startedMs: Long, val firstBodyMs: Long? = null,
    val toolMs: List<Long> = emptyList(), val endedMs: Long? = null)

fun Message.withoutLiveStepTimes(): Message {
    if (replySteps.none { it.liveTime != null || it is ReplyStep.Thought && it.endObserved }) return this
    return copy(replySteps = replySteps.map { step ->
        when (step) {
            is ReplyStep.Thought -> step.copy(liveTime = null, endObserved = false)
            is ReplyStep.Tool -> step.copy(liveTime = null)
        }
    })
}

fun Message.endUnanswered(final: Generation) = withoutLiveStepTimes().copy(status = final, toolCalls = toolCalls.map { call ->
    val state = call.state.afterInterruption()
    if (state == call.state) call else call.copy(state = state)
})
