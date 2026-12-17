package io.hydrion.hub.model

import io.hydrion.hub.provider.ChatProtocol
import io.hydrion.hub.provider.LocalModelRequest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ContextTokenEstimateTest {
    private fun row(role: String, content: Any) = JSONObject().put("role", role).put("content", content)

    @Test fun historyCountsSelectedTextThinkingAndRecordedToolsOnce() {
        assertEquals(0L, estimateTextTokens(""))
        assertEquals(2L, estimateTextTokens("lamp book"))
        assertEquals(4L, estimateTextTokens("清点台灯"))
        assertEquals(2L, estimateTextTokens("🙂"))
        val reply = Message(role = Role.Assistant, text = "lamp", thought = "清点", prompt = "not another copy of the question",
            toolCalls = listOf(ReplyToolCall("find", ToolCallState.Completed, arguments = "lamp", result = "有")),
            translation = ReplyTranslation("en", "not a second reply"),
            attachments = listOf(Attachment("1", "image.png", uri = "data:image/png;base64,unused")))
        assertEquals(6L, reply.visibleTextTokens())
    }

    @Test fun bothProtocolsCountTheirInputOnlyAndOpaqueOrOversizeInputStaysUnknown() {
        val parts = JSONArray().put(row("system", "check")).put(row("user", "查库存"))
        val tool = JSONArray().put(JSONObject().put("name", "inventory"))
        for (completions in listOf(false, true)) {
            val key = if (completions) "messages" else "input"
            val body = JSONObject().put(key, parts).put("tools", tool).put("model", "fixture")
            val before = body.toString()
            val stats = requireNotNull(estimateRequestInput(body, completions))
            assertTrue(stats.messages > 0 && stats.tools > 0 && stats.system > 0)
            assertEquals(before, body.toString())
            body.put("max_output_tokens", 999999).put("metadata", "not input").put("stream", true)
            assertEquals(stats, estimateRequestInput(body, completions))
            val image = JSONObject().put("type", if (completions) "image_url" else "input_image").put("image_url", "data:image/png;base64,fixture")
            body.put(key, JSONArray().put(row("user", JSONArray().put(image))))
            assertNull(estimateRequestInput(body, completions))
            body.put(key, JSONArray().put(JSONObject().put("type", "reasoning").put("encrypted_content", "opaque")))
            assertNull(estimateRequestInput(body, completions))
            for (item in listOf(JSONObject().put("type", "item_reference").put("id", "item-A"),
                JSONObject().put("type", "reasoning").put("id", "reason-A").put("summary", JSONArray()),
                JSONObject().put("type", "message").put("role", "assistant").put("id", "message-A"),
                row("user", JSONArray().put(JSONObject().put("attachment_reference", "opaque"))),
                row("user", JSONArray().put(JSONObject().put("type", "future_media").put("data", "ref"))))) {
                body.put(key, JSONArray().put(row("user", "visible text")).put(item))
                assertNull(estimateRequestInput(body, completions))
            }
            body.put(key, parts)
            for (field in listOf("previous_response_id", "conversation", "prompt", "custom_context")) {
                body.put(field, "remote-reference")
                assertNull(estimateRequestInput(body, completions))
                body.remove(field)
            }
            body.put(key, JSONArray().put(row("user", "a".repeat(1_000_001))))
            assertNull(estimateRequestInput(body, completions))
        }
    }

    @Test fun estimatesStayWithTheActualRevisionWhenLogicalIdsAndTimesCoincide() {
        val pending = Message(role = Role.Assistant, status = Generation.Sending)
        val meter = RequestInputMeter(pending)
        assertTrue(meter.matches(pending))
        assertFalse(meter.matches(pending.copy()))
        val measured = ReplyTiming(1, 2, 3)
        val final = pending.copy(status = Generation.Completed, timing = measured)
        meter.finished(final)
        assertTrue(meter.matches(final.copy(translation = ReplyTranslation("en", "lamp"))))
        assertFalse(meter.matches(final.copy(timing = measured.copy())))
        assertFalse(meter.matches(final.copy(timing = null)))
        assertFalse(meter.matches(final.copy(id = "another-chat-row")))
    }

    @Test fun aContinuationStartsANewReadingEvenWhenItFailsBeforeAnyReply() = runBlocking {
        val reply = Message(role = Role.Assistant)
        val meter = RequestInputMeter(reply)
        val body = JSONObject().put("model", "fixture").put("messages", JSONArray().put(row("user", "question")))
        val request = LocalModelRequest("fixture", emptyMap(), body, emptyMap(), "https://fixture.invalid/")
        var round = 0
        val transport: ChatStream = { _, _, pending -> flow {
            assertNull(meter.reading.value?.reported)
            if (++round == 2) throw java.io.IOException("offline fixture")
            emit(pending.copy(usage = TokenUsage(73, 9, 82)))
        } }
        val observed = transport.withInputMeter()
        withContext(meter) {
            observed(ChatProtocol.ChatCompletionsHttp, request, reply).toList()
            val first = requireNotNull(meter.reading.value)
            assertEquals(73L, first.reported?.inputTokens)
            assertEquals(1, first.number)
            val previous = meter.reading.value!!.estimate!!.total
            body.getJSONArray("messages").put(row("tool", "submitted answer"))
            try {
                observed(ChatProtocol.ChatCompletionsHttp, request, reply).toList()
                fail("expected the fixture failure")
            } catch (_: java.io.IOException) { }
            assertNull(meter.reading.value?.reported)
            assertTrue(meter.reading.value!!.estimate!!.total > previous)
            meter.record(first)
            assertEquals(2, meter.reading.value!!.number)
            assertNull(meter.reading.value!!.reported)
        }
    }
}
