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

    /** Chronological turns, including independent local copies in a branch. The cursor is exclusive and belongs to this open reader. */
    suspend fun page(window: TurnWindow, limit: Int): RecordedTurnPage
}

data class SelectedChatRevision(val messageId: String, val sourceId: String, val version: Int)

enum class RequestEvidence { UNCONFIRMED, LOCAL, WRITTEN, WRITE_SEQUENCE_UNKNOWN, ENQUEUED }

data class TimelineRequest(val id: String, val generation: String?, val evidence: RequestEvidence,
    val enqueuedToolSlots: Set<Int> = emptySet(),
    /** Null means no provider terminal was observed. Never infer this from delivery or the generation. */
    val responseEnd: ProviderResponseEnd? = null)

/** Cursor is an event sequence for ordinary threads and a local ordinal in branches.
 * A surviving copy can have a stable turn ID before there is any local TURN event. */
data class TimelineTurn(val id: String, val cursor: Long, val event: EventHead?)

/** Source deletion is effective for every reader. Its dated deletion event is visible at or after its sequence. */
data class DeletedChatSource(val sourceId: String, val creation: EventHead, val deletion: EventHead?)

data class RecordedChatTurn(
    val turn: TimelineTurn,
    val selected: List<SelectedChatRevision>,
    /** The observed generation for the selected reply, if one was published. */
    val selectedGeneration: String?,
    val requests: List<TimelineRequest>,
    /** Surviving branch-owned copies, identified only within this thread. */
    val copiedSourceIds: List<String>,
    val deletedSources: List<DeletedChatSource>,
)

data class RecordedTurnPage(val turns: List<RecordedChatTurn>) {
    /** A boundary can be used once more at either end and return an empty page. */
    val nextBefore: Long? get() = turns.firstOrNull()?.turn?.cursor
    val nextAfter: Long? get() = turns.lastOrNull()?.turn?.cursor
}

/** Independent copies precede observed generations in display order. An undispatched edit
 * falls back to the last available candidate, just as in the Android card and rail. */
fun selectDisplayGeneration(candidates: Collection<String>, hasCopies: Boolean, selected: Set<String>, recorded: String?): String? {
    val choice = if (hasCopies) candidates.lastOrNull { it.removePrefix("source:") in selected } else recorded
    return choice ?: candidates.lastOrNull()
}
