package io.hydrion.hub.model

import io.hydrion.hub.provider.ChatProtocol
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ChatRouteTest {
    private val identity = RemoteModel("source", "shared-catalog-id")
    private val original = ChatRoute(identity, ChatProtocol.ResponsesHttp, "wire-model")

    @Test
    fun selectedReplyAndLocalContinuationKeepTheirOwnRoute() {
        val other = RemoteModel("other-provider", identity.modelId)
        val user = Message(role = Role.User, remoteModel = other)
        val reply = Message(role = Role.Assistant, remoteModel = identity)
        assertEquals(identity, retryChatModel(user, reply))
        assertEquals(identity, retryChatModel(user, reply.copy(continuesAssistant = true)))
        assertEquals(other, retryChatModel(user, reply.copy(remoteModel = null)))
        assertEquals(other, retryChatModel(user, null))
        assertNull(retryChatModel(user, reply.copy(continuesAssistant = true, remoteModel = null)))
    }

    @Test
    fun retriesRequireCompleteRecordedProvenanceBeforeUsingAnyCandidate() {
        val parameters = mapOf(CHAT_PROTOCOL_PARAMETER to "ResponsesHttp", "model" to "wire-model")
        val recorded = ChatRoute.recorded(identity, parameters)
        assertNull(recorded.issueFor(original, retry = true))
        for (partial in listOf(parameters - "model", parameters - CHAT_PROTOCOL_PARAMETER,
                parameters + ("model" to " "), parameters + (CHAT_PROTOCOL_PARAMETER to "responseshttp"))) {
            val unknown = ChatRoute.recorded(identity, partial)
            assertEquals(ChatRouteIssue.UnknownHistory, unknown.issueFor(original, retry = true))
            assertEquals(ChatRouteIssue.UnknownHistory, unknown.issueFor(null, retry = true))
        }
        assertEquals(ChatRouteIssue.ModelUnavailable, recorded.issueFor(null, retry = true))
        assertEquals(ChatRouteIssue.ModelUnavailable, recorded.issueFor(
            original.copy(model = identity.copy(providerId = "other")), retry = true))
        assertEquals(ChatRouteIssue.ProtocolUnavailable, recorded.issueFor(original.copy(protocol = null), retry = true))
        assertEquals(ChatRouteIssue.ProtocolChanged, recorded.issueFor(
            original.copy(protocol = ChatProtocol.ResponsesWebSocket), retry = true))
        assertEquals(ChatRouteIssue.ExternalModelChanged, recorded.issueFor(
            original.copy(externalModelId = "Wire-Model"), retry = true))
    }

    @Test
    fun freshSendsAcquireCurrentProtocolAndStillHonorAnExplicitWireModel() {
        assertNull(ChatRoute.recorded(identity, emptyMap()).issueFor(original, retry = false))
        val oldProtocol = mapOf(CHAT_PROTOCOL_PARAMETER to "ChatCompletionsHttp", "model" to "wire-model")
        assertNull(ChatRoute.recorded(identity, oldProtocol).issueFor(original, retry = false))
        assertEquals(ChatRouteIssue.ExternalModelChanged,
            ChatRoute.recorded(identity, mapOf("model" to "different")).issueFor(original, retry = false))
    }
}
