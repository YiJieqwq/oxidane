package io.hydrion.hub.model

import io.hydrion.hub.provider.ChatProtocol

const val CHAT_PROTOCOL_PARAMETER = "chat_protocol"

/** An assistant continuation carries its own route, including a local (null) route. */
fun retryChatModel(user: Message, reply: Message?): RemoteModel? =
    if (reply?.continuesAssistant == true) reply.remoteModel else reply?.remoteModel ?: user.remoteModel

enum class ChatRouteIssue { UnknownHistory, ModelUnavailable, ProtocolUnavailable, ProtocolChanged, ExternalModelChanged }

/** Only the provider/model identity, transport and on-wire model name identify a recorded route. */
data class ChatRoute(val model: RemoteModel, val protocol: ChatProtocol?, val externalModelId: String?) {
    companion object {
        fun recorded(model: RemoteModel, parameters: Map<String, String>): ChatRoute =
            ChatRoute(model, ChatProtocol.entries.find { it.name == parameters[CHAT_PROTOCOL_PARAMETER] }, parameters["model"])
    }

    /** A fresh send may acquire the configured protocol. A retry must already know the original. */
    fun issueFor(candidate: ChatRoute?, retry: Boolean): ChatRouteIssue? = when {
        retry && (protocol == null || externalModelId.isNullOrBlank()) -> ChatRouteIssue.UnknownHistory
        candidate == null || candidate.model != model -> ChatRouteIssue.ModelUnavailable
        candidate.protocol == null -> ChatRouteIssue.ProtocolUnavailable
        retry && protocol != candidate.protocol -> ChatRouteIssue.ProtocolChanged
        externalModelId != null && externalModelId != candidate.externalModelId -> ChatRouteIssue.ExternalModelChanged
        else -> null
    }
}
