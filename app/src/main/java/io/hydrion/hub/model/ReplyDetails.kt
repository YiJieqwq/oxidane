package io.hydrion.hub.model

internal class ReplyObservation(private val clockMs: () -> Long) {
    private val start = clockMs()
    private var receivedSnapshot = false
    private var firstToken: Long? = null
    private var firstBody: Long? = null

    fun record(reply: Message, fromStream: Boolean): Message {
        if (fromStream) receivedSnapshot = true
        if (!receivedSnapshot) return reply
        val elapsed = (clockMs() - start).coerceAtLeast(0)
        if (firstToken == null && (reply.text.isNotEmpty() || reply.thought.isNotEmpty() || reply.toolCalls.isNotEmpty()))
            firstToken = elapsed
        if (firstBody == null && reply.text.isNotBlank()) firstBody = elapsed
        return reply.copy(timing = ReplyTiming(firstToken, firstBody, elapsed.takeUnless { reply.status.isActive }))
    }
}
