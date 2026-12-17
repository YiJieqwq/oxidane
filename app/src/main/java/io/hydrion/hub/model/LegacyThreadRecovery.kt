package io.hydrion.hub.model

import android.database.sqlite.SQLiteDatabase
import io.hydrion.hub.timeline.ThreadDirectory
import io.hydrion.hub.timeline.checkId
import io.hydrion.hub.timeline.digest
import io.hydrion.hub.timeline.query
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.StandardOpenOption.READ
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.util.UUID
import org.json.JSONObject

internal fun legacyRecord(file: File): JSONObject? {
    if (Files.notExists(file.toPath(), NOFOLLOW_LINKS)) return null
    check(Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) { "Invalid legacy storage file" }
    return JSONObject(file.readText())
}

private const val timeline = "timeline.db"
private val recoveryFiles = listOf(timeline, "$timeline-wal", "$timeline-journal")
private val threadFolderName = Regex("[a-f0-9]{64}")
private data class FileStamp(val size: Long, val modified: FileTime, val key: Any?)

internal fun readLegacyThread(folder: File, expected: String? = null): ThreadDirectory {
    check(Files.isDirectory(folder.toPath(), NOFOLLOW_LINKS))
    check(listOf("settings","assets").all { Files.isDirectory(File(folder,it).toPath(), NOFOLLOW_LINKS) })
    val manifest = requireNotNull(legacyRecord(File(folder, "manifest.json")))
    val revision = manifest.getString("initialSettings")
    check(threadFolderName.matches(revision) && Files.isRegularFile(File(folder, "settings/$revision.json").toPath(), NOFOLLOW_LINKS))
    return ThreadDirectory.read(folder, expected).also {
        checkId(it.id)
        check(folder.name == digest(it.id.toByteArray(Charsets.UTF_8)))
    }
}

private fun recoveryStamps(dir: File): Map<String, FileStamp> = buildMap {
    for (name in recoveryFiles) {
        val attrs = try {
            Files.readAttributes(File(dir, name).toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) { continue }
        check(attrs.isRegularFile) { "Invalid legacy database file" }
        put(name, FileStamp(attrs.size(), attrs.lastModifiedTime(), attrs.fileKey()))
    }
    check(containsKey(timeline)) { "Missing legacy database" }
}

/** v65 commits one SQLite file at a time. Do not let a foreign super-journal name direct recovery outside the copy. */
private fun requireSingleDatabaseJournal(file: File) {
    if (file.length() < 16) return
    RandomAccessFile(file, "r").use { journal ->
        val trailer = journal.length() - 16
        journal.seek(trailer)
        val nameLength = journal.readInt().toLong() and 0xffffffffL
        journal.readInt() // name checksum
        val magic = journal.readLong()
        check(magic != 0xd9d505f920a163d7uL.toLong() || nameLength !in 1..trailer) {
            "Unsupported multi-database legacy journal"
        }
    }
}

/** A read-only SQLite connection can still touch the source WAL index. Only open a private, writable copy. */
internal fun <T> withRecoveredLegacyDatabase(source: ThreadDirectory, stage: File, read: (SQLiteDatabase) -> T): T {
    val image = Files.createTempDirectory(stage.toPath(), ".legacy-db-").toFile()
    try {
        val before = recoveryStamps(source.root)
        for ((name, stamp) in before) {
            val copied = File(image, name)
            Files.newInputStream(File(source.root, name).toPath(), READ, NOFOLLOW_LINKS).use { input ->
                copied.outputStream().use { output -> check(input.copyTo(output) == stamp.size) }
            }
        }
        check(recoveryStamps(source.root) == before) { "Legacy database changed during migration" }
        requireSingleDatabaseJournal(File(image, "$timeline-journal"))
        // SHM contains transient locks and an index. SQLite reconstructs that index from the copied WAL.
        return openDb(File(image, timeline), readOnly = false).use { db ->
            source.verifyDatabase(db)
            check(db.rawQuery("PRAGMA quick_check", null).use { it.moveToFirst() && it.getString(0) == "ok" && !it.moveToNext() })
            check(db.rawQuery("PRAGMA foreign_key_check", null).use { !it.moveToFirst() })
            read(db)
        }
    } finally { check(image.deleteRecursively()) { "Cannot discard legacy recovery copy" } }
}

private val freshTables = setOf("text_body", "text_chunk", "provider_body", "evt", "sent_ref", "evt_alias", "delivery_key")
private val prepared = Regex("""next-([0-9a-f-]{36})\.json(\.writing)?""")

/** On a first v65 prepare, create publishes only the foundation DB, then next-UUID, then the commit decision. */
internal fun verifyUncataloguedThreads(root: File, stage: File, decidedIds: Set<String>) {
    val decided = decidedIds.mapTo(mutableSetOf()) { digest(it.toByteArray(Charsets.UTF_8)) }
    for (folder in requireNotNull(root.listFiles())) {
        if (!threadFolderName.matches(folder.name) || folder.name in decided) continue
        val dir = readLegacyThread(folder)
        check(File(folder, "settings").list()?.toSet() == setOf(dir.initialSettings + ".json"))
        check(File(folder, "assets").list()?.isEmpty() == true)
        val fixed = setOf("manifest.json", "settings", "assets", "$timeline-shm") + recoveryFiles
        for (file in requireNotNull(folder.listFiles())) {
            if (file.name in fixed) continue
            val match = requireNotNull(prepared.matchEntire(file.name)) { "Unrecognized uncatalogued thread file" }
            val nonce = match.groupValues[1]
            check(UUID.fromString(nonce).toString() == nonce && Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS))
            if (match.groups[2] == null) {
                val delta = JSONObject(file.readText())
                check(delta.getString("transaction") == nonce && readConversation(delta.getJSONObject("thread")).id == dir.id)
                delta.getJSONArray("changes")
                check(delta.getJSONArray("removed").length() == 0)
                delta.getLong("observed")
            }
        }
        withRecoveredLegacyDatabase(dir, stage) { db ->
            val tables = db.query("SELECT name FROM sqlite_master WHERE type='table' AND name<>'android_metadata'").use { rows ->
                buildSet { while (rows.moveToNext()) add(rows.getString(0)) }
            }
            check(tables == freshTables + "thread_meta") { "Uncatalogued thread has a published schema" }
            for (table in freshTables) {
                check(!db.query("SELECT 1 FROM $table LIMIT 1").use { it.moveToFirst() }) {
                    "Uncatalogued thread contains committed records"
                }
            }
        }
    }
}
