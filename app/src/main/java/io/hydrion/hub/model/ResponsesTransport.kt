package io.hydrion.hub.model

import io.hydrion.hub.provider.LocalModelRequest
import io.hydrion.hub.timeline.PlainChatTurn
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import org.json.JSONException
import org.json.JSONObject

internal class ResponsesTransport(
    private val openConnection: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection }
) {
    fun stream(prepared: LocalModelRequest, request: Message): Flow<Message> =
        streamEvents(prepared, request, "Responses")

    fun streamChatCompletions(prepared: LocalModelRequest, request: Message): Flow<Message> =
        streamEvents(prepared, request, "Chat Completions")

    private fun streamEvents(
        prepared: LocalModelRequest,
        request: Message,
        protocol: String
    ): Flow<Message> = callbackFlow {
        val timeline = if (protocol == "Responses") coroutineContext[PlainChatTurn] else null
        timeline?.connecting(prepared.questions != null, prepared.headers)
        coroutineContext[ChatDispatch]?.verifyTransportContext()
        val connection = try {
            openConnection(URL(prepared.url))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            throw IOException(redactTransportError(failure.message ?: "无法打开 $protocol 连接。", prepared.headers))
        }
        val wire = coroutineContext[RequestInputMeter]?.wire
        val reader = launch {
            try {
                connection.requestMethod = "POST"
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 20_000
                connection.readTimeout = 180_000
                connection.useCaches = false
                connection.doOutput = true
                prepared.headers.forEach(connection::setRequestProperty)
                connection.setRequestProperty("Accept", "text/event-stream")
                val bytes = prepared.body.toString().toByteArray(Charsets.UTF_8)
                connection.setFixedLengthStreamingMode(bytes.size)
                ensureActive()
                val dispatch = coroutineContext[ChatDispatch]
                val requestId = dispatch?.beforeWrite()
                wire?.start()
                connection.outputStream.use {
                    // Acquiring the stream may block on a connection or handshake after arming.
                    dispatch?.verifyTransportContext(requestId)
                    ensureActive()
                    it.write(bytes)
                }
                if (requestId != null) {
                    // Observe the bytes just written; provider acknowledgement comes later.
                    val slots = prepared.questions?.takeIf { it.hasSubmittedAnswers }?.matchingResultSlots(
                        JSONObject(bytes.toString(Charsets.UTF_8)), protocol == "Chat Completions"
                    ).orEmpty()
                    dispatch.written(requestId, slots)
                }
                timeline?.dispatched(prepared.body)
                ensureActive()
                val status = connection.responseCode
                if (status !in 200..299) throw IOException(connection.httpError(status, protocol))
                if (!connection.contentType.orEmpty().substringBefore(';').trim().equals("text/event-stream", true)) {
                    throw IOException("服务端未返回 $protocol 事件流（text/event-stream）。")
                }
                connection.inputStream.bufferedReader(Charsets.UTF_8).use { input ->
                    val privacy = ToolRecordText(prepared.headers)
                    val publish: suspend (Message) -> Unit = {
                        wire?.observe(it)
                        send(it)
                    }
                    if (protocol == "Responses") readResponsesEvents(input, request, privacy, prepared.questions, requestId, publish)
                    else readChatCompletionsEvents(input, request, privacy, prepared.questions, publish)
                }
                close()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (changed: ChangedChatContext) {
                close(changed)
            } catch (revoked: StickerSendFailure) {
                close(revoked)
            } catch (failure: Exception) {
                wire?.end()
                // A platform read can return EOF or an IOException when cancellation closes the socket.
                ensureActive()
                this@callbackFlow.ensureActive()
                close(if (failure is AskUserFailure || failure is ResponseEndSaveFailure) failure
                    else failure.redactedForChat(prepared.headers, "$protocol 连接中断。"))
            } finally {
                wire?.end()
            }
        }
        // Cancellation has to close the socket from outside the coroutine blocked on read.
        awaitClose {
            reader.cancel()
            connection.disconnect()
        }
    }.flowOn(Dispatchers.IO)
}

private fun HttpURLConnection.httpError(status: Int, protocol: String): String {
    val prefix = "$protocol HTTP $status"
    if (status == 401) return "$prefix · API Key 无效或已过期。"
    if (status == 403) return "$prefix · 当前 API Key 没有访问权限。"
    val body = errorStream?.bufferedReader(Charsets.UTF_8)?.use { input ->
        val buffer = CharArray(8_192)
        var size = 0
        while (size < buffer.size) {
            val count = input.read(buffer, size, buffer.size - size)
            if (count <= 0) break
            size += count
        }
        String(buffer, 0, size)
    } ?: return prefix
    val detail = try {
        val json = JSONObject(body)
        val fields = json.optJSONObject("error") ?: json
        fields.opt("message") as? String ?: fields.opt("code") as? String
    } catch (_: JSONException) {
        null
    }
    return if (detail.isNullOrBlank()) prefix else "$prefix · $detail"
}

internal fun Exception.redactedForChat(headers: Map<String, String>, fallback: String): IOException {
    val safe = redactTransportError(message?.takeIf(String::isNotBlank) ?: fallback, headers)
    return if (this is ReportedResponseFailure) ReportedResponseFailure(safe) else IOException(safe)
}

internal fun redactTransportError(detail: String, headers: Map<String, String>): String =
    redactTransportSecrets(detail, headers).take(800)

internal fun redactTransportSecrets(detail: String, headers: Map<String, String>): String {
    var safe = detail
    for ((name, value) in headers) {
        if (value.isBlank() || name.equals("Content-Type", true) || name.equals("Accept", true)) continue
        safe = safe.replace(value, "[redacted]")
        if (name.equals("Authorization", true)) {
            val credential = value.substringAfter(' ').trim()
            if (credential.isNotEmpty()) safe = safe.replace(credential, "[redacted]")
        }
    }
    safe = bearerToken.replace(safe, "Bearer [redacted]")
    safe = apiKey.replace(safe, "[redacted]")
    return safe
}

private val bearerToken = Regex("""(?i)\bBearer\s+[A-Za-z0-9._~+/=-]+""")
private val apiKey = Regex("""\bsk-[A-Za-z0-9_-]+""")
