package io.hydrion.hub.model

import io.hydrion.hub.timeline.Outcome
import io.hydrion.hub.timeline.PlainChatTimeline
import io.hydrion.hub.timeline.ProviderResult
import java.io.Closeable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlin.coroutines.EmptyCoroutineContext

/** Connects the shared session to Android's transport, question inbox and thread recorder. */
internal class ConversationSession(
    scope: CoroutineScope,
    private val repository: GenerationRepository,
    persist: (SavedWorkspace) -> Unit,
    now: () -> Long = System::currentTimeMillis,
    newRoutes: () -> Map<Mode, RemoteModel>? = { null },
    showRoutes: (Map<Mode, RemoteModel>?, RemoteModel?) -> Unit = { _, _ -> },
    allowSearch: () -> Boolean = { true },
    private val monotonicMs: () -> Long = { System.nanoTime() / 1_000_000L },
    onGenerationError: (conversationId: String, detail: String) -> Unit = { _, _ -> },
    private val describeAskFailure: (AskUserFailure) -> String = { it.message.orEmpty() },
    checkpoint: ((String, Message) -> Unit)? = null,
    private val commitAnswers: suspend (String) -> Boolean = { true },
    private val textTimeline: PlainChatTimeline? = null,
    private val threadStore: ThreadChatStore? = null,
    private val recordTerminal: (ChatTerminal) -> Unit = {},
    private val timelineSaveFailedMessage: () -> String = { "The timeline update could not be saved." },
    private val contextChangedMessage: () -> String = { "Reload the conversation to use its current context." },
    private val sockets: ResponsesSocketSession = ResponsesSocketSession(scope),
    private val stickers: (() -> StickerMessenger)? = null,
) : ChatSession(scope, persist, now, newRoutes, { routes, model ->
    sockets.reset()
    showRoutes(routes, model)
}, allowSearch, onGenerationError, checkpoint,
    durableThreads = threadStore != null, stageFork = { threadStore?.stageFork(it) }) {
    val questions = AskUserInbox({ state.value.current.id }) { turn -> permitsQuestions(turn.chatId, turn.replyId) }
    private val inputMeters = mutableMapOf<String, RequestInputMeter>()
    fun inputReading(chatId: String, row: Message?) = inputMeters[chatId]?.takeIf { it.matches(row) }?.reading

    override fun permissionsChanged() = questions.revokeUnavailable()
    override fun forgetReading(threadId: String) { inputMeters.remove(threadId) }
    override fun clearReadings() {
        sockets.reset()
        inputMeters.clear()
    }
    fun closeIdleSocket() = sockets.reset()
    override fun errorMessage(failure: Exception) = failure.localizedMessage
    override fun describeFailure(failure: Exception): SessionFailure {
        if (failure is StickerSendFailure) return SessionFailure(failure.message.orEmpty(),
            restoreUnsentInput = failure.beforeFirstRequest)
        if (failure is ChangedChatContext) return SessionFailure(contextChangedMessage(), restoreUnsentInput = failure.beforeFirstRequest)
        if (failure is ResponseEndSaveFailure) {
            val detail = listOfNotNull(timelineSaveFailedMessage(), failure.end.reason).joinToString(" · ")
            return SessionFailure(detail, reported = failure.end.result == ProviderResult.FAILED)
        }
        val detail = if (failure is AskUserFailure) describeAskFailure(failure) else super.describeFailure(failure).detail
        return SessionFailure(detail, reported = failure is ReportedResponseFailure)
    }

    // acceptSend prepares the exchange synchronously. Do not keep the grant snapshot
    // on the conversation, where it might be inherited by a retry or a second user turn.
    private var accepting: Pair<String, Map<String, Long>>? = null

    // Direct send() has no registration check. Never let it consume a sticker draft.
    override fun canAcceptStickerDraft(send: PreparedChatSend): Boolean =
        accepting?.let { (source, grants) -> source == send.reply.sourceId && grants.isNotEmpty() } == true

    fun acceptChecked(send: PreparedChatSend, start: Boolean, grants: Map<String, Long>): Boolean {
        accepting = send.reply.sourceId to grants
        return try { acceptSend(send, start) } finally { accepting = null }
    }

    override fun prepareTurn(request: SessionRequest): SessionExchange {
        val chat = request.chat
        val reply = request.reply
        val profile = request.profile
        val stickerTurn = stickers?.invoke()?.turn(request, accepting?.takeIf { it.first == reply.sourceId }?.second)
        val measure = chat.mode == Mode.Chat && reply.remoteModel != null && reply.imageInvocation == null
        val meter = if (measure) RequestInputMeter(reply, monotonicMs) else null
        if (meter != null) inputMeters[chat.id] = meter else inputMeters.remove(chat.id)
        val capture = if (request.freshSend && profile != null && profile.systemPrompt.isBlank())
            textTimeline?.turn(chat, reply, request.history) else null
        val flush: suspend () -> Boolean = { commitAnswers(chat.id) }
        // A fork starts a separate thread. Retries and edited continuations reuse this thread's history.
        val existingHistory = request.freshSend || request.retry || reply.continuesAssistant
        val context = if (existingHistory && chat.mode == Mode.Chat && reply.imageInvocation == null)
            ChatDispatch.RequestContext(chat.contextStart) else null
        val dispatch = threadStore?.let {
            ChatDispatch(it, chat.id, reply, context, sockets.begin(request, it.editorInstance(chat.id)), flush)
        }
        return object : SessionExchange {
            private var observation: ReplyObservation? = null
            private var activeReply: Closeable? = null
            override fun scheduled() {
                if (measure) observation = ReplyObservation(monotonicMs)
                activeReply = threadStore?.registerActiveReply(chat.id, reply.sourceId)
            }

            private fun releaseReply() {
                activeReply?.close()
                activeReply = null
            }

            override val context = (dispatch ?: EmptyCoroutineContext) + (meter ?: EmptyCoroutineContext) +
                (capture ?: EmptyCoroutineContext) + (stickerTurn ?: EmptyCoroutineContext)

            override suspend fun stream(recordAnswer: (Message) -> Unit): Flow<Message> {
                capture?.begin()
                if (dispatch != null && reply.remoteModel == null) {
                    dispatch.inputs = listOfNotNull(request.history.lastOrNull { it.sourceId == reply.promptSourceId })
                    if (reply.imageInvocation?.remoteModel == null) dispatch.beforeWrite(local = true)
                }
                val prompt = profile?.systemPrompt.orEmpty()
                return if (request.questionsAllowed) repository.chatWithQuestions(reply, request.retry, request.history, prompt,
                    AskUserTurn(chat.id, reply.id, questions, recordAnswer = recordAnswer, commitAnswers = flush))
                else repository.generate(chat.mode, reply, request.retry, request.history, prompt)
            }

            override fun observe(snapshot: Message, fromStream: Boolean): Message {
                val observed = observation?.record(snapshot, fromStream) ?: snapshot
                val timeline = if (observed.status.isActive) meter?.reading?.value?.timeline else meter?.finishTimeline()
                return if (timeline.isNullOrEmpty()) observed else observed.copy(requestTimeline = timeline)
            }

            override fun terminal(reply: Message, outcome: Outcome) {
                meter?.finished(reply)
                dispatch?.observeTerminal(outcome)?.let(recordTerminal)
                releaseReply()
            }

            override fun ownerClosed(reply: Message): Boolean {
                meter?.finished(reply)
                // Ordinary SQLite commits just this revision. The isolated recorder keeps its
                // last committed checkpoint on teardown and finishes capture in finish().
                dispatch?.ownerClosed(reply)
                releaseReply()
                return true
            }

            override suspend fun checkpoint() { capture?.checkpoint() }
            override fun discard() {
                dispatch?.socketTurn?.finish()
                dispatch?.close()
                releaseReply()
            }
            override suspend fun finish(outcome: Outcome?) {
                discard()
                capture?.finish(outcome)
            }
        }
    }
}
