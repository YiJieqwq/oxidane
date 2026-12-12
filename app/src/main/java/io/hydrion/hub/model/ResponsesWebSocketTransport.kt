package io.hydrion.hub.model

import io.hydrion.hub.provider.LocalModelRequest
import java.io.IOException
import java.net.URI
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Authenticator
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject

private const val OFFICIAL_WS = "wss://api.openai.com/v1/responses"

private val responseIdPattern = Regex("[A-Za-z0-9_-]{1,512}")

private val officialClient by lazy {
    OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS) // HTTP upgrade
        .writeTimeout(30, TimeUnit.SECONDS)
        .pingInterval(30, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .authenticator(Authenticator.NONE)
        .proxyAuthenticator(Authenticator.NONE)
        .build()
}

/**
 * OkHttp 4.12 can follow a 503 Retry-After: 0 even with connection retries disabled.
 * Its WebSocket path skips network interceptors. The bridge asks the cookie jar before
 * writing each HTTP request, including follow-ups. Each new socket gets one allowance.
 */
internal class SingleHandshake : CookieJar {
    private val used = AtomicBoolean()

    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        if (!used.compareAndSet(false, true)) throw IOException("已阻止重复的 WebSocket 握手。")
        return emptyList()
    }

    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) = Unit
}

/** A listener outlives one turn only when it has received an unambiguous completion.
 * Each send supplies a fresh inbox. Idle traffic is never buffered for the next caller. */
internal class ResponsesConnection(handshake: Request, open: (Request, WebSocketListener) -> WebSocket) : WebSocketListener() {
    val opened = CompletableDeferred<Unit>()
    @Volatile var healthy = true
        private set
    @Volatile private var inbox: Channel<String>? = null
    val socket = open(handshake, this)

    @Synchronized fun attach(incoming: Channel<String>): Boolean {
        if (!healthy || inbox != null) return false
        inbox = incoming
        return true
    }

    @Synchronized fun detach(): Boolean {
        val prior = inbox ?: return false
        inbox = null
        return healthy && prior.tryReceive().isFailure
    }

    @Synchronized private fun fail(error: IOException) {
        healthy = false
        opened.completeExceptionally(error)
        inbox?.close(error)
    }

    fun close(completed: Boolean = true) {
        healthy = false
        opened.cancel()
        if (!completed || !socket.close(1000, null)) socket.cancel()
    }

    override fun onOpen(webSocket: WebSocket, response: Response) {
        if (response.code != 101 || response.header("Sec-WebSocket-Protocol") != null) {
            fail(IOException("OpenAI WebSocket 握手协议不匹配。"))
            webSocket.cancel()
        } else {
            opened.complete(Unit)
        }
    }

    override fun onMessage(webSocket: WebSocket, text: String) {
        val target = inbox
        if (text.length > 4 * 1024 * 1024) {
            fail(IOException("WebSocket 事件超过大小限制。"))
            webSocket.cancel()
        } else if (target == null || target.trySendBlocking(text).isFailure) {
            fail(IOException("WebSocket 收到请求范围外的事件。"))
            webSocket.cancel()
        }
    }

    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
        fail(IOException("Responses WebSocket 返回了二进制事件。"))
        webSocket.cancel()
    }

    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = closedEarly(code)
    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = closedEarly(code)

    private fun closedEarly(code: Int) = fail(IOException("在收到 Responses 结束事件前连接已关闭（$code）。"))

    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
        val detail = response?.let { "OpenAI WebSocket 握手失败（HTTP ${it.code}）。" }
            ?: "OpenAI WebSocket 连接失败。"
        fail(IOException(detail))
    }
}

/** Correlate explicit identifiers before reducing a frame or writing a request outcome. */
private class SocketResponse(private val previous: String?) {
    private var observed: String? = null
    class Next(val responseId: String, val prefix: String)
    var next: Next? = null
        private set

    fun check(event: JSONObject) {
        val response = event.optJSONObject("response")
        if (response != null && !response.isNull("previous_response_id") && response.opt("previous_response_id") != previous)
            throw IOException("WebSocket 响应与当前请求的上文不匹配。")
        match(response?.opt("id") as? String)
        match(event.opt("response_id") as? String)
    }

    private fun match(id: String?) {
        if (id == null) return
        if (id == previous || observed != null && observed != id)
            throw IOException("WebSocket 响应与当前请求不匹配。")
        observed = id
    }

    fun completed(event: JSONObject, turn: ResponsesSocketSession.Turn?, reply: Message) {
        // Only an ID on the successful terminal itself can authorize continuation.
        val id = event.optJSONObject("response")?.opt("id") as? String ?: return
        if (responseIdPattern.matches(id)) next = Next(id, turn?.completedPrefix(reply) ?: return)
    }
}

internal class ResponsesWebSocketTransport(
    private val open: (Request, WebSocketListener) -> WebSocket = { request, listener ->
        officialClient.newBuilder().cookieJar(SingleHandshake()).build().newWebSocket(request, listener)
    },
    private val handshakeTimeoutMs: Long = 20_000,
    private val idleTimeoutMs: Long = 180_000
) {
    fun stream(prepared: LocalModelRequest, request: Message): Flow<Message> = flow {
        val handshake = handshakeRequest(prepared)
        val frame = withContext(Dispatchers.Default) { createPayload(prepared.body) }
        // Backpressure the reader instead of dropping deltas or buffering unbounded snapshots.
        val incoming = Channel<String>(8)
        val turn = ResponsesEventAccumulator(request, ToolRecordText(prepared.headers))
        emit(turn.message)
        currentCoroutineContext().ensureActive()
        val wire = currentCoroutineContext()[RequestInputMeter]?.wire
        val dispatch = currentCoroutineContext()[ChatDispatch]
        dispatch?.verifyTransportContext()
        val continuation = dispatch?.socketTurn
        val prior = continuation?.take(handshake)
        val connection = prior?.connection ?: ResponsesConnection(handshake, open)
        var completed = false
        var retained = false
        try {
            withTimeoutOrNull(handshakeTimeoutMs) { connection.opened.await() } ?: throw IOException("OpenAI WebSocket 握手超时。")
            currentCoroutineContext().ensureActive()
            val requestId = withContext(Dispatchers.IO) {
                // Queue acceptance alone is not evidence of network delivery.
                val context = currentCoroutineContext()
                if (prior != null) {
                    val input = frame.getJSONArray("input")
                    frame.put("input", JSONArray().put(input.getJSONObject(input.length() - 1)))
                    frame.put("previous_response_id", prior.responseId)
                }
                val payload = frame.toString()
                val requestId = dispatch?.beforeWrite()
                val resultSlots = prepared.questions?.takeIf { requestId != null && it.hasSubmittedAnswers }
                    ?.matchingResultSlots(JSONObject(payload), completions = false).orEmpty()
                fun send(): Boolean {
                    context.ensureActive()
                    return connection.attach(incoming) && connection.socket.send(payload)
                }
                fun enqueue(): Boolean = if (dispatch == null) send()
                    else dispatch.enqueueWebSocket(checkNotNull(requestId), ::send)
                val accepted = wire?.enqueue(::enqueue) ?: enqueue()
                if (!accepted) throw IOException("未能发送 WebSocket 对话请求。")
                if (requestId != null) dispatch.enqueued(requestId, resultSlots)
                requestId
            }
            val identity = SocketResponse(prior?.responseId)
            while (true) {
                val data = withTimeoutOrNull(idleTimeoutMs) { incoming.receive() }
                    ?: throw IOException("等待 OpenAI WebSocket 事件超时。")
                val update = withContext(Dispatchers.Default) {
                    val event = parseResponseEvent(data)
                    val type = (event.opt("type") as? String).orEmpty()
                    identity.check(event)
                    turn.accept(event, type).also { result ->
                        if (type == "response.completed" && result.snapshot?.status == Generation.Completed) {
                            identity.completed(event, continuation, result.snapshot)
                        }
                    }
                }
                val failure = update.failure
                val safe = if (failure == null) update else update.copy(
                    failure = failure.redactedForChat(prepared.headers, "")
                )
                if (safe.deliver(requestId) {
                    wire?.observe(it)
                    emit(it)
                }) {
                    completed = true
                    val next = identity.next
                    if (continuation != null && next != null && connection.detach()) {
                        retained = continuation.keep(connection, next.responseId, next.prefix, idleTimeoutMs)
                    }
                    break
                }
            }
        } finally {
            wire?.end()
            incoming.cancel()
            if (!retained) connection.close(completed)
        }
    }

    private fun handshakeRequest(prepared: LocalModelRequest): Request {
        val uri = runCatching { URI(prepared.url) }.getOrNull()
        require(uri != null && (uri.scheme.equals("wss", true) || uri.scheme.equals("https", true)) &&
            (uri.rawAuthority.equals("api.openai.com", true) || uri.rawAuthority.equals("api.openai.com:443", true)) &&
            uri.rawPath == "/v1/responses" && uri.rawQuery == null && uri.rawFragment == null) {
            "Responses WebSocket 仅支持 OpenAI 官方 /v1/responses 地址。"
        }
        val builder = Request.Builder().url(OFFICIAL_WS)
        val allowed = setOf("authorization", "openai-organization", "openai-project", "x-client-request-id")
        val seen = mutableSetOf<String>()
        for ((name, value) in prepared.headers) {
            val key = name.lowercase()
            if (key == "accept" || key == "content-type") continue
            require(key in allowed && seen.add(key)) { "WebSocket 握手不支持此自定义请求头。" }
            require(value.isNotBlank() && value.all { it.code in 32..126 }) { "WebSocket 请求头含有无效字符。" }
            if (key == "authorization") {
                require(Regex("(?i)Bearer [!-~]+").matches(value)) { "OpenAI WebSocket 需要 Bearer 授权。" }
            }
            builder.header(name, value)
        }
        require("authorization" in seen) { "OpenAI WebSocket 需要 Bearer 授权。" }
        return builder.build()
    }

    private fun createPayload(body: JSONObject): JSONObject {
        require((body.opt("model") as? String)?.isNotBlank() == true && (body.optJSONArray("input")?.length() ?: 0) > 0) {
            "WebSocket 请求缺少模型或完整对话历史。"
        }
        require(body.isNull("previous_response_id") && body.isNull("conversation") &&
            (body.isNull("background") || body.opt("background") == false) &&
            !body.has("stream_id") && !body.has("generate") && !body.has("type")) {
            "WebSocket 续接由应用管理，请移除服务端会话或流控制字段。"
        }
        val frame = JSONObject()
        val httpFields = setOf("stream", "background", "previous_response_id", "conversation", "stream_options")
        body.keys().forEach { key -> if (key !in httpFields) frame.put(key, body.get(key)) }
        return frame.put("type", "response.create").put("store", false)
    }
}
