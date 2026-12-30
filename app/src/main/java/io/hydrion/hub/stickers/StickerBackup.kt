package io.hydrion.hub.stickers

import android.content.Context
import android.content.Intent
import android.net.Uri
import io.hydrion.hub.model.copyLimited
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

internal class StickerBackupConflict : Exception()

internal data class PreviewStickerPack(val item: Sticker, val shortId: String?)

internal class StickerBackupPreview(
    val token: String, val manifest: StickerManifest, val conflict: Boolean,
) {
    // Unnumbered items belong to their source pack. Keep separately issued editions
    // (origin/2, origin/3, ...) distinct, even if all display titles are identical.
    val packs: List<PreviewStickerPack> = run {
        val origins = manifest.entries.distinctBy { it.address?.pack?.origin ?: it.item.pack }
        val sources = origins.map { it.item.pack }.distinct().sorted()
        val prefixes = sources.mapIndexed { i, key ->
            val previous = key.commonPrefixWith(sources.getOrNull(i - 1).orEmpty()).length
            val next = key.commonPrefixWith(sources.getOrNull(i + 1).orEmpty()).length
            key to key.take(maxOf(8, previous + 1, next + 1))
        }.toMap()
        origins.map { (item, _, _, _, address) ->
            val suffix = address?.pack?.origin?.removePrefix(item.pack).orEmpty()
            PreviewStickerPack(item, if (item.pack == LOCAL_STICKER_PACK) null else prefixes.getValue(item.pack) + suffix)
        }
    }
    val editions = packs.any { it.shortId?.contains('/') == true }
    val favorites = manifest.entries.count { it.note.favorite }
    val captions = manifest.entries.count { it.note.caption.isNotEmpty() }
}

/** All provider I/O is outside the shelf lock. Confirm only installs from the private, verified snapshot. */
internal class StickerBackup(private val app: Context, private val book: ChatStickerStore) {
    private val store = StickerStore(app)
    private val cache = File(app.cacheDir, "sticker-transfer")

    companion object {
        // Already open sticker panels in this process must rescan their saved artwork and annotations.
        val revision = MutableStateFlow(0L)
    }

    private fun snapshot(token: String): File {
        require(UUID.fromString(token).toString() == token)
        return cache.resolve("$token.zip")
    }

    private fun create(token: String): File {
        Files.createDirectories(cache.toPath())
        require(Files.isDirectory(cache.toPath(), NOFOLLOW_LINKS))
        val cutoff = System.currentTimeMillis() - 86_400_000L
        cache.listFiles().orEmpty().filter { it.extension == "zip" && it.lastModified() in 1 until cutoff &&
            Files.isRegularFile(it.toPath(), NOFOLLOW_LINKS) }.forEach(File::delete)
        return Files.createFile(snapshot(token).toPath()).toFile()
    }

    fun discard(token: String) {
        if (Files.isDirectory(cache.toPath(), NOFOLLOW_LINKS)) snapshot(token).delete()
    }

    fun prepareExport(token: String) {
        store.packLibrary(create(token), book)
    }

    fun export(token: String, uri: Uri) {
        val file = snapshot(token)
        require(Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) && file.length() in 1..MAX_STICKER_ZIP)
        file.inputStream().use { source ->
            store.openExportDocument(uri).use { out -> check(source.copyLimited(out, MAX_STICKER_ZIP) == file.length()) }
        }
    }

    private fun vacant(entries: List<BackupSticker>): Boolean {
        store.publication.settle()
        if (Files.notExists(store.root.toPath(), NOFOLLOW_LINKS)) return true
        return Files.isDirectory(store.root.toPath(), NOFOLLOW_LINKS) && entries.all {
            Files.notExists(store.root.resolve(it.item.key).toPath(), NOFOLLOW_LINKS)
        }
    }

    fun preview(token: String, uri: Uri): StickerBackupPreview {
        store.checkDocument(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val file = create(token)
        requireNotNull(app.contentResolver.openInputStream(uri)).use { source ->
            file.outputStream().use { source.copyLimited(it, MAX_STICKER_ZIP) }
        }
        val manifest = store.unpackLibrary(file)
        val fits = synchronized(stickerShelfLock) {
            vacant(manifest.entries) && book.readAddresses { it.addressesFit(manifest.entries) }
        }
        return StickerBackupPreview(token, manifest, !fits)
    }

    fun restore(preview: StickerBackupPreview) {
        if (preview.conflict) throw StickerBackupConflict()
        val stage = Files.createTempDirectory(app.noBackupFilesDir.toPath(), ".sticker-import-").toFile()
        try {
            val entries = store.unpackLibrary(snapshot(preview.token), preview.manifest.sha, stage).entries
            synchronized(stickerShelfLock) {
                if (!vacant(entries)) throw StickerBackupConflict()
                val batch = store.publication
                val receipt = batch.begin(stage, entries, book)
                try {
                    book.restoreAddresses(entries, receipt) {
                        for (entry in entries) batch.moveOriginal(entry.item.key)
                    }
                } catch (failure: Throwable) {
                    try { batch.settle() } catch (rollback: Exception) { failure.addSuppressed(rollback) }
                    throw failure
                }
                batch.settle()
                revision.update { it + 1 }
            }
        } finally {
            stage.deleteRecursively()
        }
    }
}
