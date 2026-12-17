package io.hydrion.hub.timeline.preview

import io.hydrion.hub.model.ASK_USER
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.SequenceInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.CountDownLatch
import org.json.JSONArray
import org.json.JSONObject

/** In-memory Responses peer for the isolated launcher and chat-entry tests. */
internal fun timelineFixtureConnection(url: URL) = timelineFixtureConnection(url) {}

internal fun timelineFixtureConnection(url: URL, received: (JSONObject) -> Unit): HttpURLConnection {
    require(url.host == "fixture.invalid")
    return object : HttpURLConnection(url) {
        private val request = ByteArrayOutputStream()
        private val stopped = CountDownLatch(1)
        override fun connect() = Unit
        override fun disconnect() = stopped.countDown()
        override fun usingProxy() = false
        override fun getOutputStream() = request
        override fun getResponseCode() = 200
        override fun getContentType() = "text/event-stream"
        override fun getInputStream(): InputStream {
            val body = JSONObject(request.toString("UTF-8"))
            received(body)
            val inputs = body.getJSONArray("input")
            val last = inputs.getJSONObject(inputs.length() - 1)
            val prompt = last.optString("content")
            val hold = prompt == "hold"
            val ask = prompt == "ask" && body.optJSONArray("tools")?.optJSONObject(0)?.optString("name") == ASK_USER
            val response = JSONObject().put("id", "fixture-" + UUID.randomUUID())
            val sample = prompt in outputFixturePrompts
            val item = if (sample) outputFixtureCall() else if (ask) {
                val question = JSONObject().put("id", "note").put("question", "Enter a sample label")
                JSONObject().put("id", "question-item").put("type", "function_call").put("name", ASK_USER)
                    .put("call_id", "fixture-call").put("arguments", JSONObject().put("questions", JSONArray().put(question)).toString())
            } else JSONObject().put("id", "text").put("type", "message").put("role", "assistant")
            fun frame(type: String, key: String, value: Any) =
                "data: " + JSONObject().put("type", type).put(key, value).put("output_index", 0) + "\n\n"
            val data = buildString {
                append(frame("response.created", "response", response))
                append(frame("response.output_item.added", "item", item))
                if (ask || sample) append(frame("response.output_item.added", "item", item)) // Same call observed twice.
                else {
                    val text = if (hold) "Saved partial text." else "Completed fixture text."
                    append(frame("response.output_text.delta", "delta", text))
                    item.put("content", JSONArray().put(JSONObject().put("type", "output_text").put("text", text)))
                }
                if (!hold) {
                    item.put("status", "completed")
                    append(frame("response.output_item.done", "item", item))
                    append(frame("response.completed", "response", response.put("status", "completed").put("output", JSONArray().put(item))))
                }
            }.byteInputStream()
            if (!hold) return data
            return SequenceInputStream(data, object : InputStream() {
                override fun read(): Int { stopped.await(); return -1 }
            })
        }
    }
}
