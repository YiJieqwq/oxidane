package io.hydrion.hub.model

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files

internal class ThreadTransfer(context: Context, private val store: ThreadChatStore) : ThreadDocumentTransfer {
    private val cache = context.cacheDir
    private val media = ThreadBackupMedia(context, GeneratedImageStore(context))

    override suspend fun export(threadId: String, destination: String) = withContext(Dispatchers.IO) {
        val stage = Files.createTempDirectory(cache.toPath(), "thread-export-").toFile()
        try {
            store.stageExport(threadId, stage)
            media.export(stage, threadId)
            currentCoroutineContext().ensureActive()
            ThreadPackage.pack(stage, threadId, File(destination))
        } finally {
            stage.deleteRecursively()
        }
    }

    override suspend fun importThread(source: String, reservedIds: Set<String>,
        validate: (Conversation) -> Unit): Pair<Conversation, Draft?> = withContext(Dispatchers.IO) {
        val stage = Files.createTempDirectory(cache.toPath(), "thread-import-").toFile()
        try {
            val id = ThreadPackage.unpack(File(source), stage)
            store.checkImportId(id, reservedIds)
            media.withRestored(stage, id) { store.publishImported(stage, id, reservedIds, validate) }
        } finally {
            stage.deleteRecursively()
        }
    }
}

internal suspend fun ThreadDocumentTransfer.export(threadId: String, destination: File) = export(threadId, destination.path)
internal suspend fun ThreadDocumentTransfer.importThread(source: File, reservedIds: Set<String> = emptySet(),
    validate: (Conversation) -> Unit = {}) = importThread(source.path, reservedIds, validate)
