package io.hydrion.hub.model

import io.hydrion.hub.provider.ChatProtocol
import io.hydrion.hub.provider.LocalModelRequest
import io.hydrion.hub.provider.ModelCatalog
import io.hydrion.hub.provider.Provider
import io.hydrion.hub.provider.ProviderModel
import io.hydrion.hub.provider.externalModelId
import io.hydrion.hub.provider.chatCompletionsRequest
import io.hydrion.hub.provider.chatProtocolIssue
import io.hydrion.hub.provider.chatProtocol
import io.hydrion.hub.provider.responsesRequest
import io.hydrion.hub.provider.route
import io.hydrion.hub.provider.usesDeepSeekDialect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext

internal typealias ChatStream = (ChatProtocol, LocalModelRequest, Message) -> Flow<Message>

internal class ChatGenerationRepository(
    private val currentCatalog: () -> ModelCatalog,
    private val sessionKey: (Provider) -> String,
    private val attachmentSources: suspend (List<Attachment>, Provider) -> Map<Attachment, String>,
    stream: ChatStream = ChatTransports::stream
) : GenerationRepository {
    private val local = FakeGenerationRepository()
    private val stream = stream.withInputMeter()

    override fun generate(mode: Mode, request: Message, retry: Boolean, history: List<Message>, systemPrompt: String) =
        generate(mode, request, retry, history, systemPrompt, null)

    override fun chatWithQuestions(request: Message, retry: Boolean, history: List<Message>, systemPrompt: String, turn: AskUserTurn) =
        generate(Mode.Chat, request, retry, history, systemPrompt, turn)

    private fun generate(mode: Mode, request: Message, retry: Boolean, history: List<Message>, systemPrompt: String, turn: AskUserTurn?): Flow<Message> {
        val route = request.remoteModel ?: return flow {
            val stickers = kotlinx.coroutines.currentCoroutineContext()[StickerTurn]
            if (stickers != null) withContext(Dispatchers.IO) { stickers.prepare(history) }
            val replies = local.generate(mode, request, retry, history)
            emitAll(stickers?.decorate(replies) ?: replies)
        }
        return flow {
            require(mode == Mode.Chat) { "请选择聊天模型。" }
            val catalog = currentCatalog()
            val (model, provider, protocol) = catalog.chatDestination(route, request.parameters, retry)
            // Capture the resolved destination on a fresh send even for callers without composer metadata.
            // Never fill in missing provenance on a retry.
            val recorded = if (retry) request else request.copy(parameters = request.parameters + mapOf(
                CHAT_PROTOCOL_PARAMETER to protocol.name, "model" to model.externalModelId))
            val key = sessionKey(provider)
            provider.chatKeyIssue(model, key)?.let { error(it) }
            val transcript = history.chatRequestHistory(request.continuesAssistant)
            val dispatch = kotlinx.coroutines.currentCoroutineContext()[ChatDispatch]
            dispatch?.inputs = transcript
            val stickers = kotlinx.coroutines.currentCoroutineContext()[StickerTurn]
            val prepared = withContext(Dispatchers.IO) {
                val replay = stickers?.prepare(transcript, model, provider)
                val parts = replay?.parts.orEmpty()
                val attachments = transcript.filter { it.role == Role.User }.flatMap { it.attachments }
                val sources = attachmentSources(attachments, provider)
                if (replay != null) stickers.checkBudget(replay, attachments, sources, provider)
                val options = catalog.parameters(model, request.parameters)
                when (protocol) {
                    ChatProtocol.ChatCompletionsHttp ->
                        catalog.chatCompletionsRequest(provider, model, transcript, key, options, systemPrompt, request.continuesAssistant, parts, sources::getValue)
                    ChatProtocol.ResponsesHttp, ChatProtocol.ResponsesWebSocket ->
                        catalog.responsesRequest(provider, model, transcript, key, options, systemPrompt, request.continuesAssistant, parts, sources::getValue)
                }.also { prepared ->
                    if (protocol == ChatProtocol.ResponsesWebSocket && key.isNotBlank())
                        dispatch?.socketTurn?.prepare(provider, model, prepared, transcript, systemPrompt, parts)
                    if (replay != null) stickers.arm(transcript, replay, dispatch)
                }
            }
            val replies = if (turn != null && turn.inbox.permitted(turn) && model.canAskUser(provider)) {
                val completions = protocol == ChatProtocol.ChatCompletionsHttp
                val deepSeek = provider.usesDeepSeekDialect()
                prepared.body.offerQuestions(completions, encryptedReasoning = !completions && !deepSeek && "reasoning" in model.profile.abilities)
                if (deepSeek && completions && model.profile.reasoningReplay != "none") {
                    val messages = prepared.body.getJSONArray("messages")
                    val historyReplies = transcript.filter { it.role == Role.Assistant }
                    val replies = historyReplies.iterator()
                    for (i in 0 until messages.length()) {
                        val entry = messages.getJSONObject(i)
                        if (entry.optString("role") == "assistant" && replies.hasNext()) {
                            val previous = replies.next()
                            val replay = model.profile.reasoningReplay != "last" || previous == historyReplies.lastOrNull()
                            if (replay && previous.remoteModel == route && previous.thought.isNotEmpty())
                                entry.put("reasoning_content", previous.thought)
                        }
                    }
                }
                questionRounds(protocol, prepared, recorded, turn, model.profile.budget, stream)
            } else stream(protocol, prepared, recorded)
            emitAll(stickers?.decorate(replies) ?: replies)
        }
    }
}

private data class ChatDestination(val model: ProviderModel, val provider: Provider, val protocol: ChatProtocol)

private fun ModelCatalog.chatDestination(route: RemoteModel, parameters: Map<String, String>, retry: Boolean): ChatDestination {
    val entry = entries(Mode.Chat).find { it.route == route }
    val candidate = entry?.let { ChatRoute(it.route, it.second.chatProtocol(), it.first.externalModelId) }
    ChatRoute.recorded(route, parameters).issueFor(candidate, retry)?.let { issue ->
        throw IllegalArgumentException(when (issue) {
            ChatRouteIssue.UnknownHistory -> UNKNOWN_CHAT_RETRY_ROUTE
            ChatRouteIssue.ModelUnavailable -> "请在供应商设置中恢复并启用此回复使用的聊天模型。"
            ChatRouteIssue.ProtocolUnavailable -> "此回复使用的供应商已不再配置在线聊天协议。"
            ChatRouteIssue.ProtocolChanged -> "此回复使用的 API 协议已更改，请恢复原协议后重试。"
            ChatRouteIssue.ExternalModelChanged -> "此回复使用的模型 ID 已更改，请恢复原模型 ID 后重试。"
        })
    }
    val (model, provider) = checkNotNull(entry)
    provider.chatProtocolIssue()?.let { throw IllegalArgumentException(it) }
    return ChatDestination(model, provider, checkNotNull(candidate?.protocol))
}

internal fun ModelCatalog.retryChatRouteIssue(user: Message, original: Message?): String? {
    if (original?.continuesAssistant != true && user.retriesImage(Mode.Chat, original)) return null
    val route = retryChatModel(user, original) ?: return null
    return try {
        chatDestination(route, original?.parameters ?: user.parameters, retry = true)
        null
    } catch (invalid: IllegalArgumentException) {
        invalid.message
    }
}

internal const val UNKNOWN_CHAT_RETRY_ROUTE = "无法确认这条回复的原始协议或模型 ID。仍可阅读历史；若要重新提问，请选择模型并发送新消息。"

internal object ChatTransports {
    private val http = ResponsesTransport()
    private val socket by lazy { ResponsesWebSocketTransport() }

    fun stream(protocol: ChatProtocol, request: LocalModelRequest, message: Message): Flow<Message> = when (protocol) {
        ChatProtocol.ChatCompletionsHttp -> http.streamChatCompletions(request, message)
        ChatProtocol.ResponsesHttp -> http.stream(request, message)
        ChatProtocol.ResponsesWebSocket -> socket.stream(request, message)
    }
}

internal fun Provider.chatKeyIssue(model: ProviderModel, key: String): String? {
    val hasHeader = model.profile.headers.any { (name, value) -> name.equals("Authorization", true) && value.isNotBlank() }
    return if (key.isBlank() && !hasHeader) "请在「$name」供应商设置中填写本次运行使用的 API Key 并保存。" else null
}
