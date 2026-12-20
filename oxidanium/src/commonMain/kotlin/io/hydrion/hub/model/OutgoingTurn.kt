package io.hydrion.hub.model

const val CUSTOM_IMAGE_TOOL = "自定义图片生成"

data class Draft(
    val text: String = "",
    val attachments: List<Attachment> = emptyList(),
    val search: String = "模型内置搜索",
    val imageTool: String = CUSTOM_IMAGE_TOOL,
    val stickers: List<MessageSticker> = emptyList(),
) {
    val hasInput: Boolean get() = text.isNotBlank() || attachments.isNotEmpty() || stickers.isNotEmpty()
}

data class OutgoingTurn(val user: Message, val reply: Message) {
    companion object {
        fun prepare(draft: Draft, model: String, parameters: Map<String, String>, image: ImageInvocation?,
                    remoteModel: RemoteModel?, now: () -> Long, localTool: () -> String?): OutgoingTurn? {
            if (model.isBlank() || !draft.hasInput) return null
            val user = Message(role = Role.User, text = draft.text.trim(), attachments = draft.attachments,
                stickers = draft.stickers.map(MessageSticker::snapshot), createdAt = now(),
                model = model, remoteModel = remoteModel, parameters = parameters.toMap(),
                imageInvocation = image?.copy(parameters = image.parameters.toMap()))
            return OutgoingTurn(user, user.pendingReply(now, localTool))
        }
    }
}

/** The reply points to both the visible question and its exact source revision. */
fun Message.pendingReply(now: () -> Long, localTool: () -> String?): Message {
    val image = imageInvocation
    return Message(role = Role.Assistant, status = Generation.Sending, prompt = text, promptSourceId = sourceId,
        model = image?.model ?: model, parameters = image?.parameters ?: parameters,
        replyTo = id, createdAt = now(), remoteModel = remoteModel, imageInvocation = image,
        attachments = attachments, tool = if (remoteModel == null) localTool() else null)
}

fun selectedTool(mode: Mode, draft: Draft, allowSearch: Boolean = true): String? {
    if (mode != Mode.Chat) return null
    val prompt = draft.text.lowercase()
    return when {
        draft.imageTool != "禁用" && listOf("生成图", "画一", "画幅", "draw ", "generate an image").any { it in prompt } ->
            "图片生成 · ${draft.imageTool}"
        allowSearch && draft.search != "禁用" && listOf("搜索", "查找", "search", "查询").any { it in prompt } ->
            "网络搜索 · ${draft.search}"
        else -> null
    }
}
