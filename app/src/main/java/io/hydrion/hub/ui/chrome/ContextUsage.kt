package io.hydrion.hub.ui.chrome

import io.hydrion.hub.model.ASK_USER
import io.hydrion.hub.model.Conversation
import io.hydrion.hub.model.Generation
import io.hydrion.hub.model.Message
import io.hydrion.hub.model.Mode
import io.hydrion.hub.model.RemoteModel
import io.hydrion.hub.model.RequestInput
import io.hydrion.hub.model.RequestInputEstimate
import io.hydrion.hub.model.RequestTimeline
import io.hydrion.hub.model.Role
import io.hydrion.hub.model.TokenUsage
import io.hydrion.hub.model.isActive
import io.hydrion.hub.provider.CONFIGURED_WINDOW_PARAMETER
import io.hydrion.hub.provider.CONTEXT_WINDOW_PARAMETER
import io.hydrion.hub.provider.DEFAULT_CONTEXT_WINDOW_TOKENS
import io.hydrion.hub.provider.Provider
import io.hydrion.hub.provider.ProviderModel
import io.hydrion.hub.provider.chatProtocol
import io.hydrion.hub.provider.externalModelId
import io.hydrion.hub.provider.knownContextWindowTokens
import io.hydrion.hub.provider.namedContextWindowTokens
import java.util.Locale

internal enum class ContextPart {
    Messages, Tools, Skills, System, Memory, Workspace, Search, Attachments, Cached, Uncached, Unattributed, Free
}

internal data class ContextUsage(val reported: TokenUsage?, val window: Int?, val estimate: RequestInputEstimate? = null,
    val modelName: String? = null, val requestNumber: Int? = null, val timeline: List<RequestTimeline> = emptyList()) {
    init { require(window == null || window > 0) }

    val reportedInput = reported?.inputTokens?.takeIf { it >= 0 }
    val tokens = reportedInput ?: estimate?.total
    val usesEstimate = reportedInput == null && estimate != null
    private val attributed = estimate.takeIf { usesEstimate }
    fun share(count: Long?): Double? = if (count == null || window == null) null else count.toDouble() / window
    val fraction: Float get() = (share(tokens) ?: 0.0).coerceIn(0.0, 1.0).toFloat()
    val high: Boolean get() = tokens != null && window != null && tokens >= (window * 4L + 4) / 5
    val label: String? get() = tokens?.let {
        val compact = if (it >= 1000) String.format(Locale.ROOT, "%.1fk", it / 1000.0) else it.toString()
        if (usesEstimate) "≈$compact" else compact
    }

    // Cached tokens are a subset of the provider input, never an extra contribution.
    private val cached = reported?.cachedInputTokens?.takeIf { reportedInput != null && it in 0L..reportedInput }
    val profileParts: List<ContextPart> get() = when {
        cached != null -> listOf(ContextPart.Cached, ContextPart.Uncached, ContextPart.Free)
        reportedInput != null -> listOf(ContextPart.Unattributed, ContextPart.Free)
        else -> listOf(ContextPart.Messages, ContextPart.Tools, ContextPart.Skills, ContextPart.System,
            ContextPart.Memory, ContextPart.Search, ContextPart.Attachments, ContextPart.Free)
    }

    fun count(part: ContextPart): Long? = when (part) {
        ContextPart.Messages -> attributed?.messages
        ContextPart.System -> attributed?.system
        ContextPart.Tools -> attributed?.tools
        ContextPart.Cached -> cached
        ContextPart.Uncached -> if (reportedInput != null && cached != null) reportedInput - cached else null
        ContextPart.Unattributed -> reportedInput
        ContextPart.Free -> if (tokens != null && window != null) (window - tokens).coerceAtLeast(0) else null
        else -> null
    }
}

internal fun Message.recordedWindow(): Int? {
    val named = namedContextWindowTokens(parameters["model"] ?: model.ifBlank { remoteModel?.modelId.orEmpty() })
    return parameters[CONTEXT_WINDOW_PARAMETER]?.toIntOrNull()?.takeIf {
        it > 0 && (it != DEFAULT_CONTEXT_WINDOW_TOKENS || named != null || parameters[CONFIGURED_WINDOW_PARAMETER] == "true")
    } ?: named
}

// Choose the turn before checking its model or usage. A newer user row, failed attempt or
// different model must never uncover an older receipt. An active retry can be mid-transcript.
internal fun contextTurnIndex(messages: List<Message>): Int? =
    messages.indexOfFirst { it.status.isActive }.takeIf { it >= 0 }
        ?: messages.indices.reversed().maxByOrNull { messages[it].createdAt }

internal fun contextUsage(
    conversation: Conversation, selected: Pair<ProviderModel, Provider>?,
    turn: Message? = contextTurnIndex(conversation.messages)?.let(conversation.messages::get), input: RequestInput? = null,
): ContextUsage {
    if (conversation.mode != Mode.Chat) return ContextUsage(null, null)
    val route = selected?.let { (model, provider) -> RemoteModel(provider.id, model.id) }
        ?: conversation.modelRoutes?.get(Mode.Chat) ?: turn?.remoteModel
    val sameRoute = turn != null && route != null && turn.remoteModel == route
    val window = if (selected != null) selected.first.knownContextWindowTokens else turn?.takeIf { sameRoute }?.recordedWindow()
    val modelName = selected?.first?.name ?: turn?.takeIf { sameRoute }?.model?.takeIf(String::isNotBlank)
    val base = ContextUsage(null, window, modelName = modelName)
    if (turn == null || !sameRoute || turn.role != Role.Assistant || turn.imageInvocation != null) return base
    val wireModel = input?.model ?: turn.parameters["model"] ?: turn.model
    if (selected != null && (selected.second.chatProtocol() == null || selected.first.externalModelId != wireModel))
        return base
    // An interrupted legacy question continuation can contain usage from its previous wire
    // request. Without the live observer the stored record cannot disambiguate those rounds.
    val ambiguous = (turn.status == Generation.Error || turn.status == Generation.Stopped) && turn.toolCalls.any { it.name == ASK_USER }
    // A live meter owns the entire pair, even while waiting for this request's receipt.
    // Stored replies can supply a receipt alone; the original estimate cannot be reconstructed.
    if (input != null) return base.copy(reported = input.reported, estimate = input.estimate,
        requestNumber = input.number, timeline = input.timeline)
    val reported = turn.usage?.takeUnless { ambiguous }
    val recordedNumber = turn.requestTimeline.lastOrNull()?.takeIf {
        turn.status == Generation.Completed && reported != null && it.endedMs != null
    }?.number
    return base.copy(reported = reported, requestNumber = recordedNumber, timeline = turn.requestTimeline)
}
