package io.hydrion.hub.model

import kotlin.time.Clock
import kotlin.uuid.Uuid

enum class Role { User, Assistant }

data class Attachment(
    val id: String,
    val name: String,
    val uri: String? = null,
    val imageKey: String? = null,
    val mimeType: String? = null,
    val width: Int? = null,
    val height: Int? = null
)

data class ImageInvocation(
    val model: String,
    val parameters: Map<String, String>,
    val remoteModel: RemoteModel? = null
)

data class RemoteModel(val providerId: String, val modelId: String)

/** Counts reported for a single response. Cached and reasoning tokens are subsets of input and output. */
data class TokenUsage(
    val inputTokens: Long? = null,
    val outputTokens: Long? = null,
    val totalTokens: Long? = null,
    val cachedInputTokens: Long? = null,
    val reasoningTokens: Long? = null
) {
    val contextTokens: Long? get() {
        totalTokens?.takeIf { it >= 0 }?.let { return it }
        val input = inputTokens ?: return null
        val output = outputTokens ?: return null
        return if (input >= 0 && output >= 0 && input <= Long.MAX_VALUE - output) input + output else null
    }
}

data class Message(
    val id: String = Uuid.random().toString(),
    val role: Role,
    val text: String = "",
    val status: Generation = Generation.Completed,
    val createdAt: Long = Clock.System.now().toEpochMilliseconds(),
    val model: String = "",
    val parameters: Map<String, String> = emptyMap(),
    val attachments: List<Attachment> = emptyList(),
    val prompt: String = "",
    val thought: String = "",
    val tool: String? = null,
    val imageKeys: List<String> = emptyList(),
    val error: String? = null,
    val replyTo: String? = null,
    val imageInvocation: ImageInvocation? = null,
    val remoteModel: RemoteModel? = null,
    val totalTokens: Long? = null,
    val usage: TokenUsage? = null,
    val timing: ReplyTiming? = null,
    val toolCalls: List<ReplyToolCall> = emptyList(),
    val translation: ReplyTranslation? = null,
    // A separate reply following an edited assistant turn. replyTo still identifies its user prompt.
    val continuesAssistant: Boolean = false,
    val replySteps: List<ReplyStep> = emptyList(),
    val requestTimeline: List<RequestTimeline> = emptyList(),
    val sourceId: String = id,
    val sourceCreatedAt: Long = createdAt,
    val promptSourceId: String? = null,
    val stickers: List<MessageSticker> = emptyList(),
) {
    val reportedUsage: TokenUsage? get() = usage ?: totalTokens?.let { TokenUsage(totalTokens = it) }
}
