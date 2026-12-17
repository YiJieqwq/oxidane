package io.hydrion.hub.model

internal class ThreadExportActive : Exception("The thread is still generating a response")
internal class ThreadIdConflict : Exception("A thread with this identity already exists")

/** Locations identify private staging documents. The platform adapter owns picker access. */
internal interface ThreadDocumentTransfer {
    suspend fun export(threadId: String, destination: String)
    suspend fun importThread(source: String, reservedIds: Set<String> = emptySet(),
        validate: (Conversation) -> Unit = {}): Pair<Conversation, Draft?>
}
