package io.hydrion.hub.model

import io.hydrion.hub.provider.Provider
import io.hydrion.hub.provider.ProviderModel
import io.hydrion.hub.provider.chatProtocol
import io.hydrion.hub.provider.chatProtocolIssue
import io.hydrion.hub.provider.chatTemplate
import io.hydrion.hub.provider.replayableAssistantOutput
import io.hydrion.hub.provider.usesServerConversation
import org.json.JSONException

internal enum class PreviewScope { LocalHistory, CurrentMessageOnly, NoModel, Busy, Hosted, InvalidConfig, InvalidHistory }
internal enum class PreviewDisposition { Included, BeforeStart, OutsideLimit, FilteredExchange, ChatOnly }

/** Only metadata that identifies a visible timeline row may cross into the preview UI. */
internal data class PreviewRow(
    val id: String, val role: Role, val createdAt: Long, val disposition: PreviewDisposition,
    val version: Int?, val versionCount: Int,
)

internal data class ContextPreview(
    val scope: PreviewScope,
    val rows: List<PreviewRow> = emptyList(),
    val uncheckedAttachments: Boolean = false,
    val customInput: Boolean = false,
) {
    val included = rows.count { it.disposition == PreviewDisposition.Included }
    val candidatesOnly get() = uncheckedAttachments || customInput
}

/** Predict existing messages for an ordinary new question. Never prepare a request or inspect a draft or key. */
internal fun nextContextPreview(
    messages: List<Message>, versions: Map<String, MessageVersions>, anchor: String?, limit: Int?,
    selected: Pair<ProviderModel, Provider>?, busy: Boolean,
): ContextPreview {
    if (busy) return ContextPreview(PreviewScope.Busy)
    val (model, provider) = selected ?: return ContextPreview(PreviewScope.NoModel)
    if (provider.chatProtocolIssue() != null) return ContextPreview(PreviewScope.InvalidConfig)
    fun Message.row(disposition: PreviewDisposition): PreviewRow {
        val group = versions[id]
        return PreviewRow(id, role, createdAt, disposition, group?.selected?.plus(1), (group?.others?.size ?: 0) + 1)
    }
    if (provider.chatProtocol() == null) {
        return ContextPreview(PreviewScope.CurrentMessageOnly, messages.map { it.row(PreviewDisposition.ChatOnly) })
    }
    val template = try {
        model.profile.chatTemplate()
    } catch (_: IllegalArgumentException) {
        return ContextPreview(PreviewScope.InvalidConfig)
    } catch (_: JSONException) {
        return ContextPreview(PreviewScope.InvalidConfig)
    }
    if (template.usesServerConversation || !template.isNull("prompt")) return ContextPreview(PreviewScope.Hosted)
    if (model.profile.codeInterpreter || (model.profile.budget ?: 1) <= 0) return ContextPreview(PreviewScope.InvalidConfig)

    // This unsaved marker occupies the new question's slot. It is never serialized or shown.
    val next = Message(role = Role.User, createdAt = 0L)
    val candidates = (messages + next).withinChatContext(anchor, limit)
    if (candidates.lastOrNull() !== next) return ContextPreview(PreviewScope.InvalidHistory)
    val selectedHistory = candidates.chatRequestHistory().dropLast(1)
    if (selectedHistory.any { row ->
            when (row.role) {
                Role.Assistant -> !row.replayableAssistantOutput
                Role.User -> (row.text.isBlank() && row.attachments.isEmpty() && row.stickers.isEmpty()) ||
                    ((row.text.isNotBlank() || row.stickers.isNotEmpty()) && "text" !in model.profile.input)
            }
        }) return ContextPreview(PreviewScope.InvalidHistory)

    val sentIds = selectedHistory.mapTo(HashSet()) { it.id }
    val candidateStart = messages.size + 1 - candidates.size
    val anchorIndex = if (anchor == null) 0 else messages.indexOfFirst { it.id == anchor }
    val rows = messages.mapIndexed { index, message ->
        message.row(when {
            index < anchorIndex -> PreviewDisposition.BeforeStart
            index < candidateStart -> PreviewDisposition.OutsideLimit
            message.id !in sentIds -> PreviewDisposition.FilteredExchange
            else -> PreviewDisposition.Included
        })
    }
    return ContextPreview(PreviewScope.LocalHistory, rows,
        uncheckedAttachments = selectedHistory.any { it.role == Role.User && it.attachments.isNotEmpty() },
        customInput = template.length() > 0)
}
