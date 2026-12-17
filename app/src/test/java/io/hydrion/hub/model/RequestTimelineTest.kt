package io.hydrion.hub.model

import io.hydrion.hub.provider.ChatProtocol
import io.hydrion.hub.provider.LocalModelRequest
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.SequenceInputStream
import java.net.HttpURLConnection
import java.util.Collections
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RequestTimelineTest {
    private val reply = Message(role = Role.Assistant, status = Generation.Sending)
    private val protocol = ChatProtocol.ChatCompletionsHttp
    private val request = LocalModelRequest("fixture", emptyMap(), JSONObject().put("model", "fixture")
        .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", "Choose a label"))),
        emptyMap(), "https://fixture.invalid/")

    private fun chunk(delta: JSONObject, finish: String? = null) = JSONObject().put("choices", JSONArray().put(
        JSONObject().put("index", 0).put("delta", delta).put("finish_reason", finish))).toString()

    // Expose one SSE frame per read, with its own client observation time. No socket is opened.
    private fun frames(clock: AtomicLong, data: List<Pair<Long, String>>) = SequenceInputStream(Collections.enumeration(
        data.map { (time, frame) ->
            object : ByteArrayInputStream("data: $frame\n\n".toByteArray()) {
                override fun read(b: ByteArray, off: Int, len: Int) =
                    super.read(b, off, len).also { if (it > 0) clock.set(time) }
            }
        }))

    @Test fun actualDispatchReasoningToolAndVisibleTextStayWithTheirWireOrdinals() = runBlocking {
        val clock = AtomicLong(10)
        val meter = RequestInputMeter(reply, clock::get)
        val inbox = AskUserInbox({ "chat" }) { true }
        val turn = AskUserTurn("chat", reply.id, inbox)
        val asks = JSONObject().put("name", ASK_USER).put("arguments", """{"questions":[{"id":"q","question":"Label?"}]}""")
        val call = JSONObject().put("index", 0).put("id", "call").put("type", "function").put("function", asks)
        val first = listOf(
            150L to chunk(JSONObject().put("reasoning_content", "Thinking")),
            210L to chunk(JSONObject().put("tool_calls", JSONArray().put(call))),
            240L to chunk(JSONObject(), "tool_calls"), 250L to "[DONE]")
        val second = listOf(1000L to chunk(JSONObject().put("content", " ")),
            1100L to chunk(JSONObject().put("content", "Visible"), "stop"),
            1140L to """{"choices":[],"usage":{"prompt_tokens":17}}""", 1150L to "[DONE]")
        val bodies = mutableListOf<ByteArrayOutputStream>()
        val transport = ResponsesTransport { url ->
            val round = bodies.size + 1
            val bytes = ByteArrayOutputStream().also(bodies::add)
            val start = if (round == 1) 100L else 900L
            object : HttpURLConnection(url) {
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy() = false
                override fun setFixedLengthStreamingMode(length: Int) {
                    super.setFixedLengthStreamingMode(length)
                    val reading = requireNotNull(meter.reading.value)
                    assertEquals(round, reading.number)
                    assertNotNull(reading.estimate)
                    assertFalse(reading.timeline.any { it.number == round })
                    clock.set(start)
                }
                override fun getOutputStream(): ByteArrayOutputStream {
                    assertEquals(start, meter.reading.value!!.timeline.last().startedMs)
                    return bytes
                }
                override fun getResponseCode() = 200
                override fun getContentType() = "text/event-stream"
                override fun getInputStream() = frames(clock, if (round == 1) first else second)
            }
        }
        val stream: ChatStream = { _, prepared, pending -> transport.streamChatCompletions(prepared, pending) }
        val result = async(meter) { questionRounds(protocol, request, reply, turn, null, stream.withInputMeter()).toList() }
        val ticket = withTimeout(5_000) { inbox.pending.first { it.isNotEmpty() }.keys.single() }
        val toolOnly = RequestTimeline(1, 100, toolMs = listOf(210), endedMs = 250)
        assertEquals(listOf(toolOnly), meter.reading.value!!.timeline)
        clock.set(700)
        inbox.type(ticket, "q", "Blue")
        inbox.submit(ticket)
        val finished = withTimeout(5_000) { result.await() }.last()
        assertEquals("Thinking", finished.thought)
        assertEquals(" Visible", finished.text)
        val reading = requireNotNull(meter.reading.value)
        val visible = reading.timeline.last()
        assertEquals(listOf(toolOnly, RequestTimeline(2, 900, 1100, endedMs = 1150)), reading.timeline)
        assertEquals(200L, visible.firstBodyMs!! - visible.startedMs)
        assertEquals(visible.number, reading.number)
        assertEquals(17L, reading.reported?.inputTokens)
        assertTrue(bodies.none { it.toString("UTF-8").contains("requestTimeline") })
        val saved = encodeWorkspace(SavedWorkspace(listOf(Conversation(messages = listOf(finished.copy(requestTimeline = reading.timeline))))))
        val times = saved.getJSONArray("history").getJSONObject(0).getJSONArray("messages").getJSONObject(0).getJSONArray("requestTimeline")
        assertEquals(setOf("number", "start", "tools", "end"), times.getJSONObject(0).keys().asSequence().toSet())
        assertEquals(setOf("number", "start", "body", "end"), times.getJSONObject(1).keys().asSequence().toSet())
        assertEquals(reading.timeline, decodeWorkspace(saved).history.single().messages.single().requestTimeline)
    }

    @Test fun failureBeforeDispatchStaysEmptyAndFailureAfterDispatchHasOnlyObservedTimes() = runBlocking {
        val clock = AtomicLong(20)
        val meter = RequestInputMeter(reply, clock::get)
        val transport = ResponsesTransport { url ->
            if (meter.reading.value!!.number == 1) throw IOException("fixture unavailable")
            object : HttpURLConnection(url) {
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy() = false
                override fun getOutputStream() = ByteArrayOutputStream()
                override fun getResponseCode() = 403.also { clock.set(30) }
            }
        }
        val stream: ChatStream = { _, prepared, pending -> transport.stream(prepared, pending) }
        withContext(meter) {
            repeat(2) { attempt ->
                val failure = runCatching { stream.withInputMeter()(ChatProtocol.ResponsesHttp, request, reply).toList() }.exceptionOrNull()
                assertTrue(failure is IOException)
                if (attempt == 0) assertTrue(meter.reading.value!!.timeline.isEmpty())
            }
        }
        assertEquals(listOf(RequestTimeline(2, 20, endedMs = 30)), meter.finishTimeline())
    }
}
