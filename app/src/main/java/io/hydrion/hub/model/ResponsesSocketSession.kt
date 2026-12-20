package io.hydrion.hub.model

import io.hydrion.hub.provider.LocalModelRequest
import io.hydrion.hub.provider.Provider
import io.hydrion.hub.provider.ProviderModel
import io.hydrion.hub.provider.StickerPart
import io.hydrion.hub.timeline.digest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

/** One editor owns at most one idle connection. Never move an active exchange to another request. */
internal class ResponsesSocketSession(private val scope: CoroutineScope) {
    private var serial = 0L
    private var idle: Idle? = null
    private var expiry: Job? = null

    class Idle(val connection: ResponsesConnection, val responseId: String, val prefix: String, val serial: Long)

    fun reset() {
        serial++
        expiry?.cancel()
        expiry = null
        idle?.connection?.close()
        idle = null
    }

    // Do not capture the Turn (and its transcript) in the expiry job.
    private fun expireAfter(ticket: Long, timeoutMs: Long) = scope.launch {
        delay(timeoutMs)
        if (idle?.serial == ticket) reset()
    }

    fun begin(request: SessionRequest, instance: String?): Turn? {
        if (instance == null || !request.freshSend || request.retry || request.reply.continuesAssistant ||
            request.reply.remoteModel == null || request.reply.imageInvocation != null || request.chat.mode != Mode.Chat) {
            reset()
            return null
        }
        return Turn(++serial, request, instance)
    }

    inner class Turn(private val ticket: Long, private val request: SessionRequest, private val instance: String) {
        private var prefix: String? = null
        private var throughPrompt: String? = null

        // Called off the UI thread on the exact filtered transcript used by the request builder.
        // Only a digest survives between turns. Compare authentication against the live handshake.
        fun prepare(provider: Provider, model: ProviderModel, prepared: LocalModelRequest,
            transcript: List<Message>, systemPrompt: String,
            stickerParts: Map<String, List<StickerPart>> = emptyMap()) {
            if (prepared.questions != null || model.profile.headers.any { (name, value) ->
                    name.equals("Authorization", true) && value.isNotBlank()
                } || prepared.headers.keys.any { it.equals("X-Client-Request-Id", true) } ||
                transcript.any { !it.plainText() } || transcript.lastOrNull()?.role != Role.User) return
            val chat = request.chat
            val settings = JSONObject()
            prepared.body.keys().forEach { if (it != "input") settings.put(it, prepared.body.get(it)) }
            val seed = JSONArray().put(chat.id).put(instance).put(chat.assistantId).put(chat.contextStart)
                .put(request.profile?.contextLimit).put(provider.id).put(provider.baseUrl).put(model.id)
                .put(settings).put(JSONObject(prepared.parameters)).put(systemPrompt)
            var history = digest(seed.toString().toByteArray())
            // Content added to an old prompt (e.g. a revoked grant) invalidates the
            // server prefix. Newly appended pages on this turn still travel just once.
            fun extend(message: Message) = append(history, message, stickerParts[message.id].orEmpty())
            for (i in 0 until transcript.lastIndex) history = extend(transcript[i])
            prefix = history
            throughPrompt = extend(transcript.last())
        }

        fun take(handshake: Request): Idle? {
            if (ticket != serial) return null
            val prior = idle ?: return null
            idle = null
            expiry?.cancel()
            if (prior.serial + 1 == ticket && prior.prefix == prefix &&
                prior.connection.socket.request().headers == handshake.headers && prior.connection.healthy) return prior
            prior.connection.close()
            return null
        }

        fun completedPrefix(reply: Message): String? {
            val prompt = throughPrompt ?: return null
            if (!reply.plainText() || reply.text.isBlank()) return null
            return append(prompt, reply)
        }

        fun keep(connection: ResponsesConnection, responseId: String, completedPrefix: String, timeoutMs: Long): Boolean {
            if (ticket != serial || !connection.healthy) return false
            idle = Idle(connection, responseId, completedPrefix, ticket)
            expiry = expireAfter(ticket, timeoutMs)
            return true
        }

        fun finish() {
            // A failed preparation or a different transport may never reach take().
            if (ticket == serial && idle?.serial != ticket) reset()
        }
    }
}

private fun Message.plainText() = attachments.isEmpty() && imageKeys.isEmpty() && toolCalls.isEmpty() &&
    tool.isNullOrBlank() && imageInvocation == null && !continuesAssistant

private fun append(prefix: String, message: Message, parts: List<StickerPart> = emptyList()): String {
    val input = JSONArray().put(prefix).put(message.role.name).put(message.id)
        .put(message.sourceId).put(message.stickerInputText())
    for (part in parts) input.put(part.text).put(part.artwork?.let(::digest))
    return digest(input.toString().toByteArray())
}
