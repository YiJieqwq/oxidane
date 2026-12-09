package io.hydrion.hub.ui.composer

import io.hydrion.hub.model.ASK_USER
import io.hydrion.hub.model.ResponsesTransport
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.util.concurrent.CopyOnWriteArrayList
import org.json.JSONArray
import org.json.JSONObject

/** A byte-level HTTP fixture behind both production SSE readers. Both peers deliberately reuse the same call id. */
internal class QuestionPeer(
    private val secondResponsesCallId: String? = null,
    private val options: List<String> = listOf("Blue", "Green"),
    private val receipt: (Exchange) -> JSONObject? = { null },
) {
    data class Exchange(val host: String, val prompt: String, val body: JSONObject, val answer: JSONObject?)
    val sent = CopyOnWriteArrayList<Exchange>()
    val transport = ResponsesTransport { url ->
        check(url.host in setOf("questions-a.invalid", "questions-b.invalid"))
        object : HttpURLConnection(url) {
            val bytes = ByteArrayOutputStream()
            override fun connect() = Unit
            override fun disconnect() = Unit
            override fun usingProxy() = false
            override fun getOutputStream() = bytes
            override fun getResponseCode() = 200
            override fun getContentType() = "text/event-stream"
            override fun getInputStream() = response(url.host, JSONObject(bytes.toString("UTF-8"))).byteInputStream()
        }
    }

    internal fun response(host: String, body: JSONObject): String {
        val completions = body.has("messages")
        val data = body.getJSONArray(if (completions) "messages" else "input")
        val items = List(data.length()) { data.getJSONObject(it) }
        val prompt = items.last { it.optString("role") == "user" }.getString("content")
        val returned = items.last().takeIf { it.optString("role") == "tool" || it.optString("type") == "function_call_output" }
        val answer = returned?.let { JSONObject(it.getString(if (completions) "content" else "output")) }
        val exchange = Exchange(host, prompt, body, answer)
        sent += exchange
        val q = JSONObject().put("id", "pick").put("question", "Choose for $prompt")
            .put("options", JSONArray(options))
        val arguments = JSONObject().put("questions", JSONArray().put(q)).toString()
        val text = "Finished $prompt"
        fun frame(value: JSONObject) = "data: " + value + "\n\n"
        val usage = receipt(exchange)
        if (completions) {
            fun delta(chunk: JSONObject, reason: String? = null) = frame(JSONObject().put("choices", JSONArray().put(
                JSONObject().put("index", 0).put("delta", chunk).put("finish_reason", reason ?: JSONObject.NULL))))
            val thought = delta(JSONObject().put("reasoning_content", if (answer == null) "Before" else "After"))
            val end = (usage?.let { frame(JSONObject().put("choices", JSONArray()).put("usage", it)) }.orEmpty()) + "data: [DONE]\n\n"
            if (answer != null) return thought + delta(JSONObject().put("content", text), "stop") + end
            fun call(function: JSONObject, start: Boolean) = JSONObject().put("index", 0).put("function", function).apply {
                if (start) put("id", "shared-call").put("type", "function")
            }
            val head = call(JSONObject().put("name", ASK_USER).put("arguments", arguments.take(8)), true)
            val tail = call(JSONObject().put("arguments", arguments.drop(8)), false)
            return thought + delta(JSONObject().put("tool_calls", JSONArray().put(head))) +
                delta(JSONObject().put("tool_calls", JSONArray().put(tail)), "tool_calls") + end
        }
        val secondQuestion = secondResponsesCallId != null && items.count { it.optString("type") == "function_call_output" } == 1
        val asking = answer == null || secondQuestion
        val item = if (asking) JSONObject().put("type", "function_call").put("id", if (secondQuestion) "second-item" else "function-item")
            .put("name", ASK_USER).put("call_id", if (secondQuestion) secondResponsesCallId else "shared-call").put("arguments", arguments)
        else JSONObject().put("type", "message").put("role", "assistant")
            .put("content", JSONArray().put(JSONObject().put("type", "output_text").put("text", text)))
        val output = JSONArray()
        if (!asking) output.put(JSONObject().put("type", "reasoning").put("summary",
            JSONArray().put(JSONObject().put("type", "summary_text").put("text", "After"))))
        output.put(item)
        if (prompt == "Chat A" && answer == null) {
            for (note in listOf("Labels", "Shades")) output.put(JSONObject().put("type", "reasoning").put("summary",
                JSONArray().put(JSONObject().put("type", "summary_text").put("text", note))))
        }
        val proposal = if (secondResponsesCallId != null && asking) frame(JSONObject().put("type", "response.output_item.added")
            .put("output_index", 0).put("item", item)) else ""
        return proposal.repeat(2) + frame(JSONObject().put("type", "response.completed").put("response",
            JSONObject().put("status", "completed").put("output", output).put("usage", usage)))
    }
}
