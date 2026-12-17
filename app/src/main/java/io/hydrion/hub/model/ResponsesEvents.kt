package io.hydrion.hub.model

import io.hydrion.hub.R
import io.hydrion.hub.timeline.PlainChatTurn
import io.hydrion.hub.timeline.ProviderResponseEnd
import io.hydrion.hub.timeline.ProviderResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.BufferedReader
import java.io.IOException
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

internal suspend fun readResponsesEvents(
    reader: BufferedReader,
    request: Message,
    privacy: ToolRecordText = ToolRecordText(),
    questions: AskWireRound? = null,
    requestId: String? = null,
    emit: suspend (Message) -> Unit
) {
    val turn = ResponsesEventAccumulator(request, privacy, questions)
    val capture = currentCoroutineContext()[PlainChatTurn]
    val visibleText: (String) -> String? = { id -> synchronized(turn) { turn.visibleText(id) } }
    emit(turn.message)
    for ((eventName, data) in reader.sseEvents()) {
        if (data.trim() == "[DONE]") break
        val event = parseResponseEvent(data)
        val type = (event.opt("type") as? String).orEmpty().ifEmpty { eventName }
        val update = if (capture == null) turn.accept(event, type) else synchronized(turn) { turn.accept(event, type) }
        capture?.frame(type, event, visibleText, questions?.calls?.isNotEmpty() == true, update.responseEnd)
        if (update.deliver(requestId, emit)) return
    }
    throw IOException("连接在收到 Responses 结束事件前中断。")
}

internal fun parseResponseEvent(data: String): JSONObject = try { JSONObject(data) } catch (_: JSONException) {
    throw IOException("服务端返回了无效的 Responses 流式事件。")
}

/** An explicit response.failed frame for this response, as distinct from a lost stream. */
internal class ReportedResponseFailure(detail: String) : IOException(detail)

/** Carry only the classified frame. A database exception may contain private SQL or paths. */
internal class ResponseEndSaveFailure(val end: ProviderResponseEnd) : IOException("Could not save the request outcome locally.")

internal data class ResponsesUpdate(val snapshot: Message? = null, val failure: IOException? = null,
    val responseEnd: ProviderResponseEnd? = null) {
    suspend fun deliver(requestId: String?, emit: suspend (Message) -> Unit): Boolean {
        if (requestId != null && responseEnd != null) {
            val context = currentCoroutineContext()
            try {
                context[ChatDispatch]?.recordResponseEnd(requestId, responseEnd)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                context.ensureActive()
                // The terminal frame may contain the only copy of the final text. Deliver
                // it as progress, so a completed frame cannot start a tool continuation.
                snapshot?.let { emit(it.copy(status = Generation.Generating)) }
                throw ResponseEndSaveFailure(responseEnd)
            }
        }
        return deliver(emit)
    }

    suspend fun deliver(emit: suspend (Message) -> Unit): Boolean {
        snapshot?.let { emit(it) }
        failure?.let { throw it }
        return snapshot?.status == Generation.Completed
    }
}

/** Each collected turn owns its own reducer, regardless of the framing transport. */
internal class ResponsesEventAccumulator(request: Message, privacy: ToolRecordText = ToolRecordText(),
    private val questions: AskWireRound? = null, clockMs: () -> Long = { System.nanoTime() / 1_000_000L }) {
    var message = request.copy(status = Generation.Generating, tool = null, totalTokens = null, usage = null)
        private set
    private val parts = ResponseParts(privacy, clockMs)

    fun accept(data: String, eventName: String): ResponsesUpdate {
        val event = parseResponseEvent(data)
        return accept(event, (event.opt("type") as? String).orEmpty().ifEmpty { eventName })
    }

    fun visibleText(id: String): String? = parts.visibleText(id)

    fun accept(event: JSONObject, type: String): ResponsesUpdate {
        try {
            if (type.isBlank()) throw IOException("Responses 流式事件缺少类型。")
            val before = message
            when (type) {
                "response.completed", "response.failed", "response.incomplete" -> {
                    val response = event.getJSONObject("response")
                    val declared = response.opt("status") as? String
                    val end = ProviderResponseEnd.fromFrame(type, declared,
                        response.optJSONObject("incomplete_details")?.opt("reason") as? String)
                    val status = if (type == "response.completed" && declared != null) declared else type.substringAfter('.')
                    val failure = when (status) {
                        "completed" -> null
                        "incomplete" -> responseProblem("响应未完成", response.optJSONObject("incomplete_details"), "reason")
                        "failed" -> responseProblem("响应失败", response.optJSONObject("error"), "message")
                        else -> "响应未完成（$status）。"
                    }
                    response.optJSONArray("output")?.let { parts.reconcile(it, preservePartial = failure != null) }
                    val usage = response.optJSONObject("usage")?.tokenUsage()
                    message = parts.applyTo(message).copy(usage = usage, totalTokens = usage?.contextTokens)
                    if (failure == null) {
                        message = message.withoutLiveStepTimes()
                        val asks = message.toolCalls.filter { it.name == ASK_USER }
                        if (asks.isNotEmpty()) {
                            val wire = questions ?: throw AskUserFailure(R.string.ask_disabled)
                            if (asks.any { it.state != ToolCallState.Requested || it.result != null }) throw AskUserFailure(R.string.ask_invalid)
                            wire.responses(response.optJSONArray("output"), parts::slotFor, asks.size)
                        }
                        return ResponsesUpdate(message.copy(status = Generation.Completed), responseEnd = end)
                    }
                    val problem = if (end?.result == ProviderResult.FAILED) ReportedResponseFailure(failure) else IOException(failure)
                    return ResponsesUpdate(message.takeIf { it != before }, problem, end)
                }
                "error" -> return ResponsesUpdate(failure = IOException(
                    responseProblem("响应失败", event.optJSONObject("error") ?: event, "message")
                ))
                else -> {
                    if (questions != null && (type == "response.output_item.added" || type == "response.output_item.done")) {
                        val item = event.optJSONObject("item")
                        if (item?.opt("type") == "function_call") (item.opt("call_id") as? String)?.let(questions::checkCallId)
                    }
                    if (parts.update(type, event)) {
                        message = parts.applyTo(message)
                        if (message != before) return ResponsesUpdate(message)
                    }
                }
            }
        } catch (_: JSONException) {
            throw IOException("服务端返回了无效的 Responses 流式事件。")
        }
        return ResponsesUpdate()
    }
}

private fun responseProblem(label: String, fields: JSONObject?, key: String): String {
    val detail = fields?.opt(key) as? String ?: fields?.opt("code") as? String
    return if (detail.isNullOrBlank()) "$label。" else "$label · $detail"
}

internal fun BufferedReader.sseEvents(): Sequence<Pair<String, String>> = sequence {
    var event = ""
    var firstLine = true
    val data = mutableListOf<String>()
    while (true) {
        val raw = readLine() ?: break
        val line = if (firstLine) raw.removePrefix("\uFEFF") else raw
        firstLine = false
        when {
            line.startsWith("event:") -> event = line.substring(6).removePrefix(" ")
            line.startsWith("data:") -> data += line.substring(5).removePrefix(" ")
            line.isEmpty() -> {
                if (data.isNotEmpty()) yield(event to data.joinToString("\n"))
                event = ""
                data.clear()
            }
        }
    }
}

private fun JSONObject.tokenUsage(): TokenUsage? {
    fun JSONObject.count(key: String) = opt(key)?.toString()?.toLongOrNull()?.takeIf { it >= 0L }
    return TokenUsage(
        inputTokens = count("input_tokens"), outputTokens = count("output_tokens"), totalTokens = count("total_tokens"),
        cachedInputTokens = optJSONObject("input_tokens_details")?.count("cached_tokens"),
        reasoningTokens = optJSONObject("output_tokens_details")?.count("reasoning_tokens")
    ).takeUnless { it == TokenUsage() }
}

/** Full .done parts and output snapshots replace deltas at the same indices. */
private class ResponseParts(private val privacy: ToolRecordText, private val clockMs: () -> Long) {
    private class Item {
        var tool: ReplyToolCall? = null
        var fragments: ToolArgumentFragments? = null
        val answer = sortedMapOf<Int, StringBuilder>()
        val reasoning = sortedMapOf<Int, StringBuilder>()
        val summary = sortedMapOf<Int, StringBuilder>()
        var liveTime: LiveStepTime? = null
            private set
        var ended = false
            private set
        var observedMs: Long? = null
            private set

        // A completion-only snapshot, repeated start or replayed final must never manufacture a duration.
        fun observe(running: Boolean, clock: () -> Long) {
            if (ended) return
            if (running) {
                if (liveTime == null) liveTime = LiveStepTime(clock(), clock)
            } else {
                ended = true
                observedMs = liveTime?.elapsedMs()
                liveTime = null
            }
        }

        fun observeTool(state: ToolCallState?, clock: () -> Long) {
            when (state) {
                ToolCallState.Running -> observe(true, clock)
                ToolCallState.Completed, ToolCallState.Failed, ToolCallState.Incomplete -> observe(false, clock)
                else -> Unit
            }
        }

        fun thought(): String {
            val publicSummary = summary.values.filter { it.isNotEmpty() }.joinToString("\n\n")
            return publicSummary.ifEmpty { reasoning.values.joinToString("") }
        }
    }

    private val items = sortedMapOf<Int, Item>()
    private val indicesById = mutableMapOf<String, Int>()
    // A function output is a separate item and can precede its call in a received snapshot.
    private val callsById = mutableMapOf<String, Int>()
    private val pendingResults = mutableMapOf<String, Pair<String?, ToolCallState>>()

    fun slotFor(callId: String): Int? = callsById[callId]
    fun visibleText(id: String): String? = indicesById[id]?.let { items[it]?.answer?.values?.joinToString("") }

    fun applyTo(message: Message): Message {
        val body = StringBuilder()
        val thought = StringBuilder()
        val calls = mutableListOf<ReplyToolCall>()
        val steps = mutableListOf<ReplyStep>()
        for ((index, item) in items) {
            val detail = item.thought()
            if (detail.isNotEmpty()) {
                if (thought.isNotEmpty()) thought.append("\n\n")
                val start = thought.length
                thought.append(detail)
                steps += ReplyStep.Thought(index, body.length, start, thought.length, item.observedMs, item.liveTime, endObserved = item.ended && item.observedMs == null)
            }
            item.tool?.let {
                steps += ReplyStep.Tool(index, item.observedMs, item.liveTime)
                calls += it.copy(bodyOffset = body.length)
            }
            for (part in item.answer.values) body.append(part)
        }
        return message.copy(text = body.toString(), thought = thought.toString(), toolCalls = calls, replySteps = steps)
    }

    fun update(type: String, event: JSONObject): Boolean {
        if (!isResponsePartEvent(type)) return false
        val itemId = event.opt("item_id") as? String ?: event.optJSONObject("item")?.opt("id") as? String
        val identified = event.has("output_index") || !itemId.isNullOrBlank()
        val index = if (event.has("output_index")) event.getInt("output_index") else indicesById[itemId]
            ?: if (itemId == null || items.isEmpty()) 0 else (items.lastKey() + 1)
        if (index < 0) throw JSONException("output_index")
        (event.opt("item_id") as? String)?.let { indicesById[it] = index }
        val item = items.getOrPut(index) { Item() }
        val part = event.optInt("content_index")
        val summary = event.optInt("summary_index")
        when (type) {
            "response.output_text.delta", "response.refusal.delta" -> item.answer.append(part, event.getString("delta"))
            "response.output_text.done" -> item.answer.replace(part, event.getString("text"))
            "response.refusal.done" -> item.answer.replace(part, event.getString("refusal"))
            "response.reasoning_text.delta" -> item.reasoning.append(part, event.getString("delta"))
            "response.reasoning_text.done" -> item.reasoning.replace(part, event.getString("text"))
            "response.reasoning_summary_text.delta" -> item.summary.append(summary, event.getString("delta"))
            "response.reasoning_summary_text.done" -> item.summary.replace(summary, event.getString("text"))
            "response.reasoning_summary_part.added", "response.reasoning_summary_part.done" ->
                item.content(summary, event.getJSONObject("part"))
            "response.function_call_arguments.delta", "response.function_call_arguments.done",
            "response.mcp_call_arguments.delta", "response.mcp_call_arguments.done" -> {
                val call = item.tool ?: ReplyToolCall("", ToolCallState.Requested, slot = index)
                val name = (event.opt("name") as? String)?.let(privacy::name) ?: call.name
                val fragments = item.fragments ?: ToolArgumentFragments().also { item.fragments = it }
                if (type.endsWith(".delta")) {
                    fragments.append(event.getString("delta"))
                    item.tool = call.copy(name = name)
                } else {
                    val args = privacy.arguments(event.opt("arguments")) ?: fragments.finish(privacy)
                    item.tool = call.copy(name = name, arguments = args ?: call.arguments)
                    item.fragments = null
                }
            }
            "response.content_part.added", "response.content_part.done" -> item.content(part, event.getJSONObject("part"))
            "response.output_item.added", "response.output_item.done" ->
                output(index, event.getJSONObject("item"), final = type.endsWith(".done"), identified = identified)
            else -> {
                val kind = type.removePrefix("response.").substringBefore('.')
                if (kind !in hostedToolTypes) return false
                val state = toolState(type.substringAfterLast('.')) ?: return false
                if (identified) item.observeTool(state, clockMs)
                item.tool = (item.tool ?: ReplyToolCall(kind, state, slot = index)).copy(state = state)
            }
        }
        return true
    }

    fun reconcile(outputs: JSONArray, preservePartial: Boolean) {
        for (i in 0 until outputs.length()) {
            val item = outputs.getJSONObject(i)
            val index = indicesById[item.optString("id")] ?: callsById[item.optString("call_id")]?.takeIf {
                item.optString("type") in clientToolTypes } ?: i
            output(index, item, preservePartial, final = true)
        }
    }

    private fun output(index: Int, json: JSONObject, preservePartial: Boolean = false, final: Boolean = false,
        identified: Boolean = true) {
        (json.opt("id") as? String)?.let { indicesById[it] = index }
        val item = items.getOrPut(index) { Item() }
        val kind = json.optString("type")
        if (identified && kind == "reasoning") {
            val status = toolState(json.optString("status"))
            item.observe(!final && (status == null || status == ToolCallState.Running), clockMs)
        }
        val callId = (json.opt("call_id") as? String)?.takeIf(String::isNotBlank)
        if (kind == "function_call_output" || kind == "custom_tool_call_output") {
            if (callId == null) return
            val result = json.opt("output")?.takeUnless { it == "" && !final }?.let(privacy::display)
            val state = toolState(json.optString("status")) ?: if (final && result != null) ToolCallState.Completed else return
            val owner = callsById[callId]?.let(items::get)
            if (owner?.tool != null) owner.tool = owner.tool?.copy(result = result ?: owner.tool?.result, state = state)
            else pendingResults[callId] = result to state
            return
        }
        if (kind in clientToolTypes || kind in hostedToolTypes) {
            val previous = item.tool ?: ReplyToolCall(kind, ToolCallState.Requested, slot = index)
            val name = (json.opt("name") as? String)?.let(privacy::name) ?: previous.name
            // An assembled client request alone is never evidence of execution.
            val recordedState = toolState(json.optString("status")).takeIf { kind in hostedToolTypes }
            if (identified && (!final || recordedState != ToolCallState.Running)) item.observeTool(recordedState, clockMs)
            val state = recordedState ?: previous.state
            val args = when (kind) {
                "web_search_call" -> json.optJSONObject("action")?.let { action ->
                    val params = JSONObject()
                    for (key in action.keys()) if (key != "sources") params.put(key, action.get(key))
                    privacy.display(params)
                }
                "file_search_call" -> privacy.display(json.optJSONArray("queries"))
                "code_interpreter_call" -> privacy.display(json.opt("code"))
                "custom_tool_call" -> privacy.display(json.opt("input"))
                else -> privacy.arguments(json.opt("arguments"))
            } ?: if (final) item.fragments?.finish(privacy) else null
            if (final) item.fragments = null
            val result = when (kind) {
                "web_search_call" -> privacy.display(json.optJSONObject("action")?.optJSONArray("sources"))
                "file_search_call" -> privacy.display(json.opt("results"))
                "mcp_call" -> privacy.display(if (json.isNull("output")) json.opt("error") else json.opt("output"))
                "code_interpreter_call" -> privacy.display(json.optJSONArray("outputs")?.let { outputs ->
                    JSONArray().apply { for (i in 0 until outputs.length()) {
                        val field = outputs.optJSONObject(i)
                        if (field?.optString("type") == "logs") put(field.opt("logs"))
                    } }.takeIf { it.length() > 0 }
                })
                else -> null
            }
            item.tool = previous.copy(name = name, state = state, arguments = args ?: previous.arguments,
                result = result ?: previous.result)
            if (callId != null && kind in clientToolTypes) {
                callsById[callId] = index
                pendingResults.remove(callId)?.let { (text, status) ->
                    item.tool = item.tool?.copy(result = text ?: item.tool?.result, state = status)
                }
            }
            return
        }
        json.optJSONArray("content")?.let { parts ->
            for (i in 0 until parts.length()) item.content(i, parts.getJSONObject(i), preservePartial)
        }
        json.optJSONArray("summary")?.let { parts ->
            for (i in 0 until parts.length()) item.content(i, parts.getJSONObject(i), preservePartial)
        }
    }

    private fun Item.content(index: Int, part: JSONObject, preservePartial: Boolean = false) {
        when (part.optString("type")) {
            "output_text" -> answer.replace(index, part.getString("text"), preservePartial)
            "refusal" -> answer.replace(index, part.getString("refusal"), preservePartial)
            "reasoning_text" -> reasoning.replace(index, part.getString("text"), preservePartial)
            "summary_text" -> summary.replace(index, part.getString("text"), preservePartial)
        }
    }

    private fun MutableMap<Int, StringBuilder>.append(index: Int, delta: String) {
        getOrPut(index) { StringBuilder() }.append(delta)
    }

    private fun MutableMap<Int, StringBuilder>.replace(index: Int, full: String, preservePartial: Boolean = false) {
        val current = this[index]
        if (preservePartial && current != null && current.startsWith(full)) return
        this[index] = StringBuilder(full)
    }
}

// These types are observations. Receiving them never dispatches a tool.
private val clientToolTypes = setOf("function_call", "custom_tool_call", "computer_call", "local_shell_call")
private val hostedToolTypes = setOf("web_search_call", "file_search_call", "code_interpreter_call", "image_generation_call",
    "mcp_call")

private fun toolState(status: String): ToolCallState? = when (status) {
    "in_progress", "searching", "interpreting", "generating", "calling" -> ToolCallState.Running
    "completed" -> ToolCallState.Completed
    "failed" -> ToolCallState.Failed
    "incomplete" -> ToolCallState.Incomplete
    else -> null
}

/** The WebSocket ownership check must cover every event consumed by ResponseParts.update. */
internal fun isResponsePartEvent(type: String) = type in partEvents ||
    (type.removePrefix("response.").substringBefore('.') in hostedToolTypes && toolState(type.substringAfterLast('.')) != null)

private val partEvents = setOf("response.output_text.delta", "response.output_text.done", "response.refusal.delta",
    "response.refusal.done", "response.reasoning_text.delta", "response.reasoning_text.done",
    "response.reasoning_summary_text.delta", "response.reasoning_summary_text.done", "response.reasoning_summary_part.added",
    "response.reasoning_summary_part.done", "response.content_part.added", "response.content_part.done",
    "response.output_item.added", "response.output_item.done", "response.function_call_arguments.delta",
    "response.function_call_arguments.done", "response.mcp_call_arguments.delta", "response.mcp_call_arguments.done")
