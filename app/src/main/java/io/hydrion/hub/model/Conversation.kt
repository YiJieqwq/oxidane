package io.hydrion.hub.model

/** Older histories used one global selection. Snapshot it once before a new default can change it. */
internal fun SavedWorkspace.withLegacyModelRoutes(routes: Map<Mode, RemoteModel>): SavedWorkspace {
    fun pin(chat: Conversation) = if (chat.modelRoutes == null) chat.copy(modelRoutes = routes) else chat
    return copy(history = history.map(::pin), unsent = unsent?.let(::pin), otherUnsent = otherUnsent.map(::pin))
}
