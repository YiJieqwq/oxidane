package io.hydrion.hub.stickers

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseCorruptException
import io.hydrion.hub.model.writeSynced
import io.hydrion.hub.timeline.digest
import io.hydrion.hub.timeline.query
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.UUID

// A sticker requires item.json. Until the transaction commits, its metadata instead has
// a fresh private name, so even a cold scan cannot mistake an uncommitted move for an install.
internal class StickerPublication(private val shelf: File, private val index: File) {
    private val pending = File(shelf.parentFile, ".sticker-publish-v1")
    private val plan = pending.resolve("plan")
    val active get() = !Files.notExists(pending.toPath(), NOFOLLOW_LINKS)

    // Called under stickerShelfLock. A plan is generated here, never extracted from a ZIP.
    fun begin(stage: File, entries: List<BackupSticker>, book: ChatStickerStore): String {
        check(!active)
        Files.createDirectories(shelf.toPath())
        check(Files.isDirectory(shelf.toPath(), NOFOLLOW_LINKS))
        val token = UUID.randomUUID().toString()
        val bytes = buildString {
            appendLine(token)
            for (entry in entries) {
                val key = entry.item.key
                val dir = stage.resolve(key)
                val time = dir.lastModified()
                Files.move(dir.resolve("item.json").toPath(), dir.resolve(".item-" + token).toPath())
                appendLine(key + " " + time + " " + fingerprint(dir, entry))
            }
        }.toByteArray()
        val receipt = digest(bytes)
        stage.resolve("plan").writeSynced(bytes)
        book.prepareRestore(receipt)
        Files.move(stage.toPath(), pending.toPath())
        return receipt
    }

    fun moveOriginal(key: String) {
        require(storageKey.matches(key))
        // Both directories live under noBackupFilesDir. Never replace an existing entry.
        Files.move(pending.resolve(key).toPath(), shelf.resolve(key).toPath())
    }

    // Reopening read-write lets SQLite resolve its own interrupted journal first. Absence,
    // an unknown receipt or an unreadable database is never interpreted as a rollback.
    private fun committed(receipt: String): Boolean {
        check(Files.isRegularFile(index.toPath(), NOFOLLOW_LINKS))
        return SQLiteDatabase.openDatabase(index.path, null, SQLiteDatabase.OPEN_READWRITE) {
            throw SQLiteDatabaseCorruptException("Invalid sticker index")
        }.use { db ->
            check(db.version == 5)
            db.query("SELECT committed FROM sticker_import WHERE singleton=1 AND receipt=?", receipt).use {
                check(it.moveToFirst() && it.getInt(0) in 0..1)
                it.getInt(0) == 1
            }
        }
    }

    // Only staging can reuse the archive decoder's hashes. Recovery re-reads every file.
    private fun fingerprint(dir: File, staged: BackupSticker? = null, publishedName: String? = null): String {
        check(Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS))
        fun nameOf(file: File) = if (file.name == "item.json" && publishedName != null) publishedName else file.name
        val files = checkNotNull(dir.listFiles()).sortedBy(::nameOf)
        check(files.size in 2..4)
        return digest(files.joinToString("\n") { file ->
            check(Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS))
            val hash = when {
                staged != null && file.name == staged.original -> staged.sha
                file.name == "poster.webp" -> staged?.posterSha
                else -> null
            } ?: file.inputStream().use { digest(it.readStickerBytes(MAX_STICKER_BYTES)) }
            nameOf(file) + " " + hash
        }.toByteArray())
    }

    private data class Entry(val dir: File, val marker: File, val time: Long, val hash: String) {
        val item = dir.resolve("item.json")
    }

    private data class Batch(val token: String, val receipt: String, val entries: Map<String, Entry>)

    private fun pendingBatch(): Batch? {
        if (!active) return null
        check(Files.isDirectory(pending.toPath(), NOFOLLOW_LINKS) &&
            Files.isDirectory(shelf.toPath(), NOFOLLOW_LINKS))
        check(Files.isRegularFile(plan.toPath(), NOFOLLOW_LINKS))
        val bytes = plan.inputStream().use { it.readStickerBytes(1024 * 1024) }
        val lines = bytes.decodeToString().trimEnd().lines()
        val token = lines.first()
        check(UUID.fromString(token).toString() == token)
        val entries = linkedMapOf<String, Entry>()
        for (line in lines.drop(1)) {
            val (key, time, hash) = line.split(' ')
            check(storageKey.matches(key) && key !in entries)
            val dir = shelf.resolve(key)
            entries[key] = Entry(dir, dir.resolve(".item-" + token), time.toLong(), hash)
        }
        check(entries.isNotEmpty())
        return Batch(token, digest(bytes), entries)
    }

    // Runs under stickerShelfLock. A rename is not a visibility boundary. If even the
    // last rename fails, withhold all known members, including already named entries.
    fun settleForRead(): Set<String> {
        val batch = try { pendingBatch() } catch (_: Exception) {
            // An unreadable plan cannot identify members. Keep existing files readable;
            // all edits and imports still require a readable, matching receipt.
            return emptySet()
        } ?: return emptySet()
        return try {
            settle(batch)
            emptySet()
        } catch (_: Exception) { batch.entries.keys }
    }

    // An editor may still hold a key from an earlier scan. Do not mutate its fingerprint.
    fun requireEditable(key: String) {
        val batch = pendingBatch() ?: return
        check(key !in batch.entries)
        committed(batch.receipt) // require a matching receipt before trusting non-membership
    }

    fun settle() {
        pendingBatch()?.let { settle(it) }
    }

    private fun settle(batch: Batch) {
        if (committed(batch.receipt)) {
            check(checkNotNull(pending.list()).toSet() == setOf("plan"))
            // Verify the complete batch before changing even one name or timestamp.
            // A previous attempt can have stopped on either side of each rename.
            val privateEntries = mutableListOf<Entry>()
            for (entry in batch.entries.values) {
                val item = entry.item.toPath()
                val marker = entry.marker.toPath()
                if (Files.notExists(item, NOFOLLOW_LINKS)) {
                    check(Files.isRegularFile(marker, NOFOLLOW_LINKS))
                    privateEntries.add(entry)
                } else {
                    check(Files.notExists(marker, NOFOLLOW_LINKS) && Files.isRegularFile(item, NOFOLLOW_LINKS))
                }
                check(fingerprint(entry.dir, publishedName = entry.marker.name) == entry.hash)
            }
            for (entry in privateEntries) Files.move(entry.marker.toPath(), entry.item.toPath())
            for (entry in batch.entries.values) {
                if (entry.dir.lastModified() != entry.time) check(entry.dir.setLastModified(entry.time))
            }
        } else {
            for ((key, entry) in batch.entries) {
                val staged = pending.resolve(key)
                val (dir, marker, _, hash) = entry
                val item = entry.item
                if (Files.notExists(staged.toPath(), NOFOLLOW_LINKS)) {
                    // Only reclaim this exact batch's unpublished folder. Never infer ownership
                    // from a matching key or from the absence of a database address.
                    check(Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS) &&
                        Files.isRegularFile(marker.toPath(), NOFOLLOW_LINKS) &&
                        Files.notExists(item.toPath(), NOFOLLOW_LINKS) && fingerprint(dir) == hash)
                    Files.move(dir.toPath(), staged.toPath())
                } else check(fingerprint(staged) == hash)
            }
            check(checkNotNull(pending.list()).toSet() == batch.entries.keys + "plan")
        }
        // Retire by rename before cleaning private staging. Never recursively clean the shelf.
        val retired = File(shelf.parentFile, ".sticker-finished-" + batch.token)
        Files.move(pending.toPath(), retired.toPath())
        retired.deleteRecursively()
    }
}
