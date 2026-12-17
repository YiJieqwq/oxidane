package io.hydrion.hub.model

import org.json.JSONArray
import org.json.JSONObject

/** Local text approximation, independent of the selected model's tokenizer. */
internal fun estimateTextTokens(text: String): Long {
    var tokens = 0L
    var latinRun = 0
    var spaces = 0
    var index = 0
    while (index < text.length) {
        val point = text.codePointAt(index)
        index += Character.charCount(point)
        if (point in 'a'.code..'z'.code || point in 'A'.code..'Z'.code || point in '0'.code..'9'.code) {
            if (latinRun++ % 4 == 0) tokens++
            spaces = 0
        } else if (point == ' '.code) {
            latinRun = 0
            if (++spaces % 4 == 0 || index == 1) tokens++
        } else {
            latinRun = 0
            spaces = 0
            // Count Han, kana and Hangul as individual characters. A supplementary
            // pictograph can span multiple tokens, but never count its UTF-16 halves.
            tokens += if (point in 0x1F000..0x1FAFF) 2 else 1
        }
    }
    return tokens
}

internal fun Message.visibleTextTokens(): Long {
    val tools = if (toolCalls.isEmpty()) estimateTextTokens(tool.orEmpty()) else toolCalls.sumOf { call ->
        estimateTextTokens(call.name) + estimateTextTokens(call.arguments.orEmpty()) + estimateTextTokens(call.result.orEmpty())
    }
    return estimateTextTokens(text) + estimateTextTokens(thought) + tools
}

internal data class RequestInputEstimate(val messages: Long, val system: Long, val tools: Long) {
    val total get() = messages + system + tools
}

/** Read only model input fields of the already assembled request. Never read headers, encode
 * images as text or guess a price for opaque input. Unknown is preferable to a partial total. */
internal fun estimateRequestInput(body: JSONObject, completions: Boolean): RequestInputEstimate? {
    // A custom field (e.g. a hosted prompt, schema, or server conversation) may add
    // model input that is absent from the local transcript. Do not compare a partial sum.
    if (body.length() > 256 || body.keys().asSequence().any { it !in measuredRequestFields && !body.isNull(it) }) return null
    if (!body.isNull(if (completions) "input" else "messages")) return null
    val transcript = body.optJSONArray(if (completions) "messages" else "input") ?: return null
    val counter = WireTextCounter()
    var messages = 0L
    var system = if (body.isNull("instructions")) 0L else {
        val instructions = body.opt("instructions") as? String ?: return null
        counter.count(instructions) ?: return null
    }
    for (i in 0 until transcript.length()) {
        val item = transcript.optJSONObject(i) ?: return null
        if (item.isNull("role") && item.isNull("type")) return null
        val count = counter.count(item, transcript = true) ?: return null
        if ((item.opt("role") as? String) in systemRoles) system += count else messages += count
    }
    val schemas = body.optJSONArray("tools")
    if (schemas == null && !body.isNull("tools")) return null
    if (schemas != null) {
        if (schemas.length() > maxWireNodes) return null
        for (i in 0 until schemas.length()) {
            if (schemas.optJSONObject(i)?.optString("type", "function") != "function") return null
        }
    }
    val tools = if (schemas == null || schemas.length() == 0) 0L else counter.count(schemas) ?: return null
    return RequestInputEstimate(messages, system, tools)
}

private val systemRoles = setOf("system", "developer")
private const val maxWireNodes = 32_768
private val measuredRequestFields = setOf("messages", "input", "instructions", "tools", "model", "stream", "stream_options",
    "store", "background", "metadata", "temperature", "top_p", "max_output_tokens", "max_completion_tokens", "max_tokens",
    "reasoning", "reasoning_effort", "thinking", "include", "tool_choice", "parallel_tool_calls", "n", "stop",
    "frequency_penalty", "presence_penalty", "seed", "service_tier", "user")
private fun JSONObject.hasOpaqueInput(): Boolean {
    if (!isNull("encrypted_content") || !isNull("audio") || !isNull("image_url") || !isNull("file_id") || !isNull("file_data")) return true
    return when (optString("type")) {
        "", "message" -> if (!isNull("role")) {
            opt("content") !is String && optJSONArray("content") == null && optJSONArray("tool_calls") == null
        } else opt("name") !is String || opt("arguments") !is String // Chat Completions function descriptor
        "input_text", "output_text", "text", "summary_text", "reasoning_text" -> opt("text") !is String
        "refusal" -> opt("refusal") !is String
        "reasoning" -> (optJSONArray("content")?.length() ?: 0) == 0 &&
            (!isNull("id") || (optJSONArray("summary")?.length() ?: 0) == 0)
        "function" -> optJSONObject("function") == null
        "function_call" -> opt("arguments") !is String
        "function_call_output" -> opt("output") !is String && optJSONArray("output") == null
        else -> true
    }
}

private class WireTextCounter {
    private var charsLeft = 1_000_000
    private var nodesLeft = maxWireNodes

    fun count(value: Any?, depth: Int = 0, transcript: Boolean = false): Long? {
        if (depth > 32 || --nodesLeft < 0) return null
        return when (value) {
            is String -> {
                if (value.length > charsLeft) return null
                charsLeft -= value.length
                estimateTextTokens(value)
            }
            is JSONArray -> {
                var tokens = 1L
                for (i in 0 until value.length()) tokens += count(value.opt(i), depth + 1, transcript) ?: return null
                tokens
            }
            is JSONObject -> {
                if (transcript && value.hasOpaqueInput()) return null
                var tokens = 1L
                for (name in value.keys()) {
                    tokens += count(name, depth + 1) ?: return null
                    tokens += count(value.opt(name), depth + 1, transcript) ?: return null
                }
                tokens
            }
            else -> 1L
        }
    }
}
