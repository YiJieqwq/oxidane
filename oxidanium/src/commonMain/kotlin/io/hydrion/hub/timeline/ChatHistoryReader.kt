package io.hydrion.hub.timeline

import io.hydrion.hub.model.Conversation

/** Read access to the published chat store. Reading a conversation never resumes a generation. */
interface ChatHistoryReader {
    /** Discover published conversations in persisted history order. */
    suspend fun threadIds(): List<String>

    /** Current saved conversation, including its selected and alternative reply versions. */
    suspend fun readChat(threadId: String): Conversation?

    /** Capture the catalog order, selection and event sequence together for one thread. */
    suspend fun openRecordedThread(threadId: String): RecordedThreadReader?
}

interface RecordedThreadReader : AutoCloseable {
    val threadId: String
    /** Published history order; unsent and parked drafts are outside this list. */
    val threadOrder: List<String>
    val watermark: Long

    /** Chronological TURN events. The cursor is exclusive and belongs to this open reader. */
    suspend fun page(window: TurnWindow, limit: Int): RecordedTurnPage
}

data class SelectedChatRevision(val messageId: String, val sourceId: String, val version: Int)

enum class RequestEvidence { UNCONFIRMED, LOCAL, WRITTEN, WRITE_SEQUENCE_UNKNOWN }

data class TimelineRequest(val id: String, val generation: String?, val evidence: RequestEvidence)

data class RecordedChatTurn(
    val turn: EventHead,
    val selected: List<SelectedChatRevision>,
    /** The observed generation for the selected reply, if one was published. */
    val selectedGeneration: String?,
    val requests: List<TimelineRequest>,
)

data class RecordedTurnPage(val turns: List<RecordedChatTurn>) {
    /** A boundary can be used once more at either end and return an empty page. */
    val nextBefore: Long? get() = turns.firstOrNull()?.turn?.seq
    val nextAfter: Long? get() = turns.lastOrNull()?.turn?.seq
}
