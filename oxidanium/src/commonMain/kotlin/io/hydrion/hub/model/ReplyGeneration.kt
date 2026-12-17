package io.hydrion.hub.model

import io.hydrion.hub.timeline.Outcome
import kotlinx.coroutines.flow.Flow

/** A single reply revision. Its owner serializes commands and stream emissions on the same dispatcher. */
class ReplyGeneration(val threadId: String, initial: Message) {
    var reply: Message = initial
        private set
    var outcome: Outcome? = null
        private set
    private var discarded = false
    private var started = false

    /** Removing the owning thread or revision invalidates pending callbacks. */
    fun discard() { discarded = true }

    /** Opens at most once. A stream ending without a final model event leaves the outcome unknown. */
    suspend fun collect(open: suspend () -> Flow<Message>, publish: (Message) -> Unit) {
        if (started || discarded || !reply.status.isActive) return
        started = true
        val stream = open()
        if (discarded || !reply.status.isActive) return
        stream.collect { snapshot -> receive(snapshot)?.let(publish) }
    }

    fun receive(snapshot: Message): Message? = accept(snapshot, ReplyUpdate.reported(snapshot.status))

    // The host may have added observed timings to the last accepted row.
    fun stop(current: Message = reply): Message? =
        accept(current.endUnanswered(Generation.Stopped), ReplyUpdate.Stopped)

    fun ownerClosed(current: Message = reply): Message? =
        accept(current.endUnanswered(Generation.Stopped), ReplyUpdate.OwnerInterrupted)

    fun interrupt(detail: String, current: Message = reply): Message? =
        accept(current.endUnanswered(Generation.Error).copy(error = detail), ReplyUpdate.TransportInterrupted)

    private fun accept(snapshot: Message, change: ReplyUpdate): Message? {
        if (discarded || snapshot.id != reply.id || snapshot.sourceId != reply.sourceId) return null
        val accepted = change.after(reply.status) ?: return null
        reply = if (snapshot.status == accepted.status) snapshot else snapshot.copy(status = accepted.status)
        outcome = accepted.outcome
        return reply
    }
}

/** Retries end at the original question. A continuation also includes the visible edited answer. */
fun replyHistory(messages: List<Message>, response: Message, anchor: String?, limit: Int?): List<Message> {
    val prefix = if (response.continuesAssistant) messages.takeWhile { it.id != response.id }
        else messages.take(messages.indexOfFirst { it.id == response.replyTo } + 1)
    return prefix.withinChatContext(anchor, limit)
}

/** The anchor is inclusive and the assistant's limit counts individual messages. */
fun List<Message>.withinChatContext(anchor: String?, limit: Int?): List<Message> {
    val context = if (anchor == null) this else dropWhile { it.id != anchor }
    return limit?.let(context::takeLast) ?: context
}

/** Select the replayable exchanges from an already context-bounded chat history. */
fun List<Message>.chatRequestHistory(allowAssistantTail: Boolean = false): List<Message> {
    val current = lastOrNull()
    if (allowAssistantTail) {
        require(current != null && (current.role == Role.User || (current.text.isNotBlank() &&
            (current.status == Generation.Completed || current.status == Generation.Stopped)))) { "缺少可发送的对话上下文。" }
    } else require(current?.role == Role.User) { "缺少本轮用户消息。" }
    val excluded = mutableSetOf<String>()
    forEachIndexed { index, message ->
        if (message.role == Role.Assistant) {
            val empty = message.text.isBlank() && message.imageKeys.isEmpty() && message.tool.isNullOrBlank()
            if (message.status == Generation.Error || empty) {
                excluded.add(message.id)
                val promptId = message.replyTo ?: getOrNull(index - 1)?.takeIf { it.role == Role.User }?.id
                if (!message.continuesAssistant) promptId?.let(excluded::add)
            }
        }
    }
    return filter { it.id !in excluded || it == current }
}
