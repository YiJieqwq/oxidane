package io.hydrion.hub.provider

import io.hydrion.hub.model.Attachment
import io.hydrion.hub.model.chatRequestHistory
import io.hydrion.hub.model.Message
import io.hydrion.hub.model.Mode
import io.hydrion.hub.model.Role
import io.hydrion.hub.model.stickerInputText
import org.json.JSONArray
import org.json.JSONObject

/** The caller supplies only the selected transcript through the generation anchor. */
internal fun ModelCatalog.responsesRequest(
    provider: Provider,
    model: ProviderModel,
    history: List<Message>,
    apiKey: String,
    selected: Map<String, String> = parameters(model, provider),
    systemPrompt: String = "",
    allowAssistantTail: Boolean = false,
    stickerParts: Map<String, List<StickerPart>> = emptyMap(),
    attachmentData: (Attachment) -> String = { it.uri.orEmpty() }
): LocalModelRequest {
    val protocol = requireNotNull(provider.chatProtocol()) { "请选择 Responses 协议。" }
    require(protocol == ChatProtocol.ResponsesHttp || protocol == ChatProtocol.ResponsesWebSocket) {
        "请选择 Responses 协议。"
    }
    val url = provider.chatEndpoint()
    require(model.typeFor(provider.mode) == ModelType.Chat) { "请选择聊天模型。" }
    require((model.profile.budget ?: 1) > 0) { "当前模型的请求预算不足。" }
    val deepSeek = provider.usesDeepSeekDialect()
    val headers = chatHeaders(model.profile.headers, apiKey, if (deepSeek) "DeepSeek" else "Responses")
    val options = model.requestParameters(selected, Mode.Chat)
    val body = model.responsesBody(options, deepSeek)
    body.put("model", model.externalModelId)
    if (protocol == ChatProtocol.ResponsesWebSocket) {
        body.remove("stream")
        body.remove("background")
    } else body.put("stream", true)
    body.put("input", chatTranscript(history.chatRequestHistory(allowAssistantTail), model, provider, protocol, attachmentData, systemPrompt, stickerParts))
    return LocalModelRequest(model.name, headers, body, options, url)
}

/** One authorized contribution keyed by the logical user message ID, stable across edits.
 * A caption change or a withdrawal has text only. Artwork is a page, never an individual file. */
internal class StickerPart(val text: String, val artwork: ByteArray? = null)

/** Drop failed exchanges and empty placeholders. A stopped reply's visible text stays in the transcript. */
internal fun chatTranscript(
    history: List<Message>, model: ProviderModel, provider: Provider, protocol: ChatProtocol,
    attachmentData: (Attachment) -> String, systemPrompt: String = "",
    stickerParts: Map<String, List<StickerPart>> = emptyMap()
): JSONArray {
    val deepSeek = provider.usesDeepSeekDialect()
    val completions = protocol == ChatProtocol.ChatCompletionsHttp
    val input = JSONArray()
    fun addMessage(role: String, content: Any) {
        val item = JSONObject().put("role", role).put("content", content)
        if (!completions) item.put("type", "message")
        input.put(item)
    }
    if (systemPrompt.isNotBlank()) addMessage("system", systemPrompt)
    val lastReply = history.lastOrNull { it.role == Role.Assistant }
    var remaining = responsesImageBudget()
    var imageCount = 0
    for (message in history) {
        if (message.role == Role.Assistant) {
            // Assistant.attachments mirrors the user's input for editing and retry. Only imageKeys are generated images.
            require(message.replayableAssistantOutput) {
                "历史消息含有工具结果或生成的图像，当前聊天协议无法回放。请新建对话。"
            }
            val replay = when (model.profile.reasoningReplay) {
                "none" -> false
                "last" -> message == lastReply
                else -> true
            }
            if (!completions && provider.id == DEEPSEEK_PROVIDER_ID && replay &&
                message.remoteModel?.providerId == provider.id && message.thought.isNotBlank()) {
                val parts = JSONArray().put(JSONObject().put("type", "reasoning_text").put("text", message.thought))
                input.put(JSONObject().put("type", "reasoning").put("content", parts))
            }
            addMessage("assistant", message.text)
            continue
        }
        val updates = stickerParts[message.id].orEmpty()
        val text = message.stickerInputText()
        require(text.isNotBlank() || message.attachments.isNotEmpty()) { "请输入消息或添加图片。" }
        require((text.isBlank() && updates.isEmpty()) || "text" in model.profile.input) { "当前模型没有启用文本输入。" }
        val content: Any = if (message.attachments.isEmpty() && updates.isEmpty()) text else {
            val images = message.attachments.size + updates.count { it.artwork != null }
            imageCount += images
            require(imageCount <= provider.responsesImageLimit) { "每次请求最多可包含 ${provider.responsesImageLimit} 张图片。" }
            require(images == 0 || ((!deepSeek || model.externalModelId != "deepseek-v4-pro") && "image" in model.profile.input)) {
                "当前模型仅支持文本输入，请选择支持图像输入的聊天模型。"
            }
            val parts = JSONArray()
            fun addText(value: String) {
                if (value.isNotBlank()) parts.put(JSONObject()
                    .put("type", if (completions) "text" else "input_text").put("text", value))
            }
            fun addImage(source: String) {
                require(source.length <= remaining) { "图片总量过大，无法组装本轮请求。" }
                remaining -= source.length
                val part = if (completions) JSONObject().put("type", "image_url")
                    .put("image_url", JSONObject().put("url", source).put("detail", "auto"))
                else JSONObject().put("type", "input_image").put("image_url", source).put("detail", "auto")
                parts.put(part)
            }
            addText(text)
            for (file in message.attachments) {
                val source = attachmentData(file)
                validateResponsesImage(file, source, model.profile.imageLinks)
                addImage(source)
            }
            for (update in updates) {
                update.artwork?.let { bytes ->
                    require(22L + ((bytes.size + 2L) / 3) * 4 <= remaining) { "图片总量过大，无法组装本轮请求。" }
                    addImage("data:image/png;base64," + kotlin.io.encoding.Base64.encode(bytes))
                }
                addText(update.text)
            }
            parts
        }
        addMessage("user", content)
    }
    return input
}

internal val Message.replayableAssistantOutput: Boolean get() = imageKeys.isEmpty() && tool.isNullOrBlank()

internal fun ModelProfile.chatTemplate(): JSONObject =
    if (requestBody.isBlank()) JSONObject() else {
        JSONObject(RequestTemplate.preview(requestBody, null).getOrElse {
            throw IllegalArgumentException("模型的自定义请求体须为有效的 JSON 对象。")
        })
    }

internal val JSONObject.usesServerConversation: Boolean
    get() = !isNull("previous_response_id") || !isNull("conversation")

internal fun ProviderModel.chatBaseBody(deepSeek: Boolean): JSONObject {
    val body = profile.chatTemplate()
    require(!profile.codeInterpreter && (!body.has("tools") || body.optJSONArray("tools")?.length() == 0) &&
        (!body.has("tool_choice") || body.optString("tool_choice") in setOf("auto", "none"))) {
        "当前接入仅支持对话与推理，请关闭模型的工具配置。"
    }
    require(!body.usesServerConversation) {
        "当前使用本机会话历史，请移除自定义请求体中的服务端会话参数。"
    }
    require(body.isNull("background") || body.opt("background") == false) { "请关闭后台生成。" }
    require(body.isNull("prompt")) { "当前使用本机会话历史，请移除托管提示词。" }
    if (deepSeek) body.remove("store") else body.put("store", false)
    if (profile.sampling == "never/strip") {
        body.remove("temperature")
        body.remove("top_p")
    }
    return body
}

internal fun reasoningEffort(options: Map<String, String>, deepSeek: Boolean): String? =
    when (val level = options["effort"]?.lowercase()) {
        "auto", null -> if (deepSeek && options["reasoning_enabled"] == "false") "none" else null
        "off", "none" -> "none"
        "minimal" -> if (deepSeek) "low" else "minimal"
        "medium" -> if (deepSeek) "high" else "medium"
        "extra high", "xhigh" -> if (deepSeek) "high" else "xhigh"
        "low", "high", "max" -> level
        else -> throw IllegalArgumentException("不支持当前推理档位。")
    }

private fun ProviderModel.responsesBody(options: Map<String, String>, deepSeek: Boolean): JSONObject {
    val body = chatBaseBody(deepSeek)
    val effort = reasoningEffort(options, deepSeek)
    val reasoning = body.optJSONObject("reasoning") ?: JSONObject()
    if (effort != null) reasoning.put("effort", effort)
    if (!deepSeek && "reasoning" in profile.abilities && reasoning.optString("effort") != "none" &&
        !reasoning.has("summary")) reasoning.put("summary", "auto")
    if (reasoning.length() > 0) body.put("reasoning", reasoning)
    return body
}

private val reservedHeaders = setOf("host", "content-length", "transfer-encoding", "connection", "upgrade", "proxy-authorization")

internal fun chatHeaders(custom: Map<String, String>, apiKey: String, service: String): Map<String, String> {
    val headers = mutableMapOf("Content-Type" to "application/json", "Accept" to "text/event-stream")
    for ((name, value) in custom) {
        if (value.isEmpty()) continue // Persisted header names have no values after restarting the app.
        require(headerName.matches(name) && value.all { it.code in 32..126 || it == '\t' }) { "模型请求头含有无效字符。" }
        if (value.isBlank()) continue
        require(name.lowercase() !in reservedHeaders) { "此请求头由网络客户端管理。" }
        if (name.equals("Accept", true) || name.equals("Content-Type", true)) continue
        require(headers.keys.none { it.equals(name, true) }) { "模型请求头名称重复。" }
        headers[name] = value.trim()
    }
    if (headers.keys.none { it.equals("Authorization", true) }) {
        require(apiKey.isNotBlank()) { "请在 $service 供应商设置中填写 API Key。" }
        require(apiKey.trim().all { it.code in 33..126 } && apiKey.none { it == '\r' || it == '\n' }) { "API Key 含有无效字符。" }
        headers["Authorization"] = "Bearer ${apiKey.trim()}"
    }
    return headers
}
