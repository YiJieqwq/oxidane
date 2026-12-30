package io.hydrion.hub.stickers

import android.content.Context
import io.hydrion.hub.model.writeSynced
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import org.json.JSONObject

// The library snapshot must not race a second window publishing artwork or editing a note.
internal val stickerShelfLock = Any()

internal data class StickerNote(val caption: String = "", val favorite: Boolean = false) {
    fun json() = JSONObject().put("caption", caption).put("favorite", favorite)
}

/**
 * Personal annotations live beside the installed original, outside item.json.
 * Removing that directory also removes the note. Original and pack exports omit
 * notes. An explicit atlas export includes only the selected stickers' captions.
 */
internal class StickerNotes(context: Context) {
    private val root = File(context.noBackupFilesDir, "sticker-shelf")
    private val publication by lazy { StickerPublication(root, stickerIndex(context)) }

    private companion object {
        val keyPattern = Regex("[a-f0-9]{64}")
    }

    private fun file(key: String): File {
        require(keyPattern.matches(key))
        return File(File(root, key), "note.json")
    }

    private fun read(file: File): StickerNote {
        if (!Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) return StickerNote()
        if (!Files.isRegularFile(file.toPath().resolveSibling("item.json"), NOFOLLOW_LINKS)) return StickerNote()
        val data = JSONObject(file.readText())
        return StickerNote(data.optString("caption"), data.optBoolean("favorite"))
    }

    fun get(key: String): StickerNote = synchronized(stickerShelfLock) {
        // A missing or damaged note must not prevent loading the original.
        try { read(file(key)) } catch (_: Exception) { StickerNote() }
    }

    fun caption(key: String) = get(key).caption

    fun setCaption(key: String, value: String) = update(key) { it.copy(caption = value) }

    fun toggleFavorite(key: String) = update(key) { it.copy(favorite = !it.favorite) }

    // Merge edits against the latest committed record, including edits by a second window.
    private fun update(key: String, change: (StickerNote) -> StickerNote): StickerNote = synchronized(stickerShelfLock) {
        val target = file(key)
        publication.requireEditable(key)
        val directory = requireNotNull(target.parentFile)
        check(Files.isDirectory(directory.toPath(), NOFOLLOW_LINKS) && File(directory, "item.json").isFile)
        val current = read(target)
        val next = change(current)
        if (current == next) return@synchronized next
        // StickerStore sorts by the installation directory's modification time.
        val installed = directory.lastModified()
        try {
            if (next == StickerNote()) {
                Files.deleteIfExists(target.toPath())
            } else {
                val temp = Files.createTempFile(directory.toPath(), ".note-", ".tmp")
                try {
                    val json = next.json()
                    temp.toFile().writeSynced(json.toString().toByteArray())
                    Files.move(temp, target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
                } finally {
                    Files.deleteIfExists(temp)
                }
            }
        } finally {
            directory.setLastModified(installed)
        }
        next
    }
}
