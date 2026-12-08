package io.hydrion.hub.model

import io.hydrion.hub.timeline.Outcome
import kotlinx.coroutines.flow.Flow
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/** The inputs for one attempt are captured before another editor or reply version can be selected. */
data class SessionRequest(
    val chat: Conversation,
    val reply: Message,
    val history: List<Message>,
    val retry: Boolean,
    val profile: LocalAssistant?,
    val freshSend: Boolean,
) {
    val questionsAllowed: Boolean get() = reply.remoteModel != null && !chat.panelActionsDenied &&
        profile?.manualPanelTools?.contains(ManualPanelTool.AskUser) == true
}

data class SessionFailure(val detail: String, val reported: Boolean = false, val restoreUnsentInput: Boolean = false)

/** Per-attempt host services. Only stream starts work, after the session has published Sending. */
interface SessionExchange {
    val context: CoroutineContext get() = EmptyCoroutineContext
    /** The lazy generation job exists; observers have not yet seen Sending. */
    fun scheduled() {}
    suspend fun stream(recordAnswer: (Message) -> Unit): Flow<Message>
    fun observe(snapshot: Message, fromStream: Boolean): Message = snapshot
    fun terminal(reply: Message, outcome: Outcome) {}
    /** Return true when the host commits this exact revision independently of a workspace save. */
    fun ownerClosed(reply: Message): Boolean {
        terminal(reply, Outcome.INTERRUPTED)
        return false
    }
    suspend fun checkpoint() {}
    fun discard() {}
    suspend fun finish(outcome: Outcome?) {}
}
