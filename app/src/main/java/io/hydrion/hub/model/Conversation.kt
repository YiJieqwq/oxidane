package io.hydrion.hub.model

import java.util.UUID

enum class Mode { Chat, Image }

internal fun newId(): String = UUID.randomUUID().toString()

/** Assistant-scoped panel choices. Only AskUser can be offered to a model, and its answer requires submission. */
enum class ManualPanelTool { Time, CreateEvent, ViewCalendar, Browser, AskUser }

data class LocalAssistant(
    val id: String, val name: String, val sidebarGroup: String? = null,
    val systemPrompt: String = "", val chatModel: RemoteModel? = null, val avatarText: String = "",
    val contextLimit: Int? = null,
    val manualPanelTools: Set<ManualPanelTool> = emptySet(),
) {
    companion object {
        val Default = LocalAssistant("default", "HydrionHub")
        val ContextLimits = 1..4096
        const val PromptLimit = 16_384
        fun validPrompt(value: String) = value.length <= PromptLimit && value.none { it.isISOControl() && it !in "\r\n\t" }
        fun validAvatar(value: String) = value.codePointCount(0, value.length) <= 8 && value.none(Char::isISOControl)
        fun validName(name: String) = name.isNotBlank() && name.length <= 64 && name.none(Char::isISOControl)
    }
}

data class Conversation(
    val id: String = newId(),
    val title: String = "新会话",
    val mode: Mode = Mode.Chat,
    val pinned: Boolean = false,
    val updatedAt: Long = System.currentTimeMillis(),
    val messages: List<Message> = emptyList(),
    val environmentId: String? = null,
    val assistantId: String = LocalAssistant.Default.id,
    val modelRoutes: Map<Mode, RemoteModel>? = null,
    val contextStart: String? = null,
    val versions: Map<String, MessageVersions> = emptyMap(),
    val archived: Boolean = false,
    val panelActionsDenied: Boolean = false,
    val titleSourceId: String? = null,
    // Read-only projection from this thread’s durable recovery receipts. Never serialized into chat data.
    val recoveredInterruptedSources: Set<String> = emptySet(),
) {
    internal val hasToolPanelSettings get() = environmentId != null || panelActionsDenied
}

data class HubState(
    val current: Conversation = Conversation(),
    val history: List<Conversation> = emptyList(),
    val draft: Draft = Draft(),
    val assistants: List<LocalAssistant> = listOf(LocalAssistant.Default)
) {
    // History membership survives deleting the last message and makes the mode lock durable.
    val modeLocked: Boolean get() = history.any { it.id == current.id }
    val isGenerating: Boolean get() = current.messages.any { it.status.isActive }
}

internal data class SavedWorkspace(
    val history: List<Conversation> = emptyList(),
    val drafts: Map<String, Draft> = emptyMap(),
    val unsent: Conversation? = null,
    val assistants: List<LocalAssistant> = listOf(LocalAssistant.Default),
    val selectedAssistant: String = LocalAssistant.Default.id,
    val otherUnsent: List<Conversation> = emptyList(),
    val lastThreads: Map<String, String> = emptyMap(),
) {
    val pending: List<Conversation> get() = listOfNotNull(unsent) + otherUnsent
}

/** Older histories used one global selection. Snapshot it once before a new default can change it. */
internal fun SavedWorkspace.withLegacyModelRoutes(routes: Map<Mode, RemoteModel>): SavedWorkspace {
    fun pin(chat: Conversation) = if (chat.modelRoutes == null) chat.copy(modelRoutes = routes) else chat
    return copy(history = history.map(::pin), unsent = unsent?.let(::pin), otherUnsent = otherUnsent.map(::pin))
}
