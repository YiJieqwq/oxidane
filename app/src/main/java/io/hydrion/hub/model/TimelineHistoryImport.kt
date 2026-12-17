package io.hydrion.hub.model

import android.database.sqlite.SQLiteDatabase
import io.hydrion.hub.timeline.ThreadDirectory
import io.hydrion.hub.timeline.TimelineSettings
import io.hydrion.hub.timeline.digest
import io.hydrion.hub.timeline.query
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import org.json.JSONObject

/** Imported local snapshots have no implied transport events. The candidate has no authority
 * pointer. Opening it validates the index first and never falls back to an older JSON file. */
internal class TimelineHistoryImport private constructor(private val root: File) {
    companion object {
        /** Blocking IO. Only the caller's app-owned candidate is published, after close and reopen. */
        fun prepare(source: HistoryFile, candidate: File): TimelineHistoryImport = source.withCommittedSnapshot { saved ->
            if (candidate.exists()) {
                return@withCommittedSnapshot TimelineHistoryImport(candidate).also { check(it.read() == saved) }
            }
            val stage = Files.createTempDirectory(requireNotNull(candidate.absoluteFile.parentFile).toPath(), ".history-").toFile()
            try {
                val store = TimelineHistoryImport(stage)
                store.write(saved)
                check(store.read() == saved) { "Thread import did not preserve the committed workspace" }
                Files.move(stage.toPath(), candidate.toPath(), ATOMIC_MOVE)
                TimelineHistoryImport(candidate)
            } finally {
                if (stage.exists()) stage.deleteRecursively()
            }
        }
    }

    private fun folder(id: String) = File(root, digest(id.toByteArray(Charsets.UTF_8)))
    private val index get() = File(root, "index.db")

    private fun write(saved: SavedWorkspace) {
        val entries = saved.history.map { "history" to it } + listOfNotNull(saved.unsent?.let { "unsent" to it }) +
            saved.otherUnsent.map { "parked" to it }
        SQLiteDatabase.openOrCreateDatabase(index, null).use { db ->
            db.beginTransaction()
            try {
                db.execSQL("CREATE TABLE thread(position INTEGER PRIMARY KEY, id TEXT NOT NULL UNIQUE, collection TEXT NOT NULL)")
                db.installParts()
                db.writeJson("workspace", encodeWorkspace(saved.copy(history = emptyList(), drafts = emptyMap(),
                    unsent = null, otherUnsent = emptyList())))
                entries.forEachIndexed { index, (collection, chat) ->
                    db.execSQL("INSERT INTO thread VALUES(?,?,?)", arrayOf<Any>(index, chat.id, collection))
                    writeThread(chat, saved.drafts[chat.id])
                }
                db.version = 1
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }

    private fun writeThread(chat: Conversation, draft: Draft?) {
        val route = chat.modelRoutes?.get(chat.mode)
        val dir = ThreadDirectory.create(root, chat.id,
            TimelineSettings(chat.assistantId, route?.providerId, route?.modelId), folder(chat.id).name)
        openDb(File(dir.root, "timeline.db"), readOnly = false).use { db ->
            db.beginTransaction()
            try {
                dir.verifyDatabase(db)
                db.installParts()
                db.execSQL("""CREATE TABLE saved_message(position INTEGER PRIMARY KEY, id TEXT NOT NULL UNIQUE,
                    turn_number INTEGER NOT NULL, selected INTEGER NOT NULL)""")
                db.execSQL("CREATE INDEX saved_turn ON saved_message(turn_number,position)")
                db.execSQL("""CREATE TABLE saved_revision(source TEXT PRIMARY KEY, position INTEGER NOT NULL
                    REFERENCES saved_message(position), version INTEGER NOT NULL, UNIQUE(position,version))""")
                db.writeJson("thread", writeConversation(chat.copy(messages = emptyList(), versions = emptyMap())))
                draft?.let { db.writeJson("draft", encodeWorkspace(SavedWorkspace(drafts = mapOf(chat.id to it))).getJSONObject("drafts")) }
                var turn = 0L
                chat.messages.forEachIndexed { index, visible ->
                    if (index == 0 || visible.role == Role.User) turn++
                    val versions = chat.versions[visible.id]
                    db.execSQL("INSERT INTO saved_message VALUES(?,?,?,?)",
                        arrayOf<Any>(index, visible.id, turn, versions?.selected ?: 0))
                    val rows = versions?.ordered(visible) ?: listOf(visible)
                    rows.forEachIndexed { version, message ->
                        // Allocated once in the staged transaction. Selecting another version never changes its identity.
                        val source = newId()
                        db.execSQL("INSERT INTO saved_revision VALUES(?,?,?)", arrayOf<Any>(source, index, version))
                        db.writeJson(source, writeMessage(message))
                    }
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }

    fun read(): SavedWorkspace = openDb(index).use { db ->
        check(db.version == 1)
        db.verifyImport()
        val global = decodeWorkspace(db.readJson("workspace"))
        val history = mutableListOf<Conversation>()
        val parked = mutableListOf<Conversation>()
        var unsent: Conversation? = null
        val drafts = mutableMapOf<String, Draft>()
        db.query("SELECT id,collection FROM thread ORDER BY position").use { cursor ->
            while (cursor.moveToNext()) {
                val id = cursor.getString(0)
                val (chat, draft) = readThread(id)
                draft?.let { drafts[id] = it }
                when (cursor.getString(1)) {
                    "history" -> history.add(chat)
                    "parked" -> parked.add(chat)
                    "unsent" -> { check(unsent == null); unsent = chat }
                    else -> error("Unknown thread collection")
                }
            }
        }
        global.copy(history = history, drafts = drafts, unsent = unsent, otherUnsent = parked)
    }

    private fun readThread(id: String): Pair<Conversation, Draft?> {
        val dir = ThreadDirectory.read(folder(id), id)
        return openDb(File(dir.root, "timeline.db")).use { db ->
            dir.verifyDatabase(db)
            db.verifyImport()
            val thread = readConversation(db.readJson("thread"))
            check(thread.id == id)
            val draft = db.readOptionalJson("draft")?.let { decodeWorkspace(JSONObject().put("drafts", it)).drafts.getValue(id) }
            val messages = mutableListOf<Message>()
            val versions = mutableMapOf<String, MessageVersions>()
            val turnIndex = db.rawQuery("PRAGMA index_info('saved_turn')", null).use { columns ->
                buildList { while (columns.moveToNext()) add(columns.getString(2)) }
            }
            check(turnIndex == listOf("turn_number", "position")) { "Missing thread paging index" }
            var turn = 0L
            db.query("SELECT position,id,selected,turn_number FROM saved_message ORDER BY position").use { rows ->
                while (rows.moveToNext()) {
                    check(rows.getInt(0) == messages.size)
                    val messageId = rows.getString(1)
                    val group = mutableListOf<Message>()
                    db.query("SELECT source,version FROM saved_revision WHERE position=? ORDER BY version", rows.getInt(0)).use { revisions ->
                        while (revisions.moveToNext()) {
                            check(revisions.getInt(1) == group.size)
                            group += readMessage(db.readJson(revisions.getString(0))).also { check(it.id == messageId) }
                        }
                    }
                    val selected = rows.getInt(2)
                    val visible = group.removeAt(selected)
                    if (messages.isEmpty() || visible.role == Role.User) turn++
                    check(rows.getLong(3) == turn) { "Incorrect turn boundary" }
                    messages += visible
                    if (group.isNotEmpty()) versions[messageId] = MessageVersions(selected, group)
                }
            }
            thread.copy(messages = messages, versions = versions) to draft
        }
    }
}

private fun SQLiteDatabase.verifyImport() {
    rawQuery("PRAGMA integrity_check", null).use { check(it.moveToFirst() && it.getString(0) == "ok" && !it.moveToNext()) }
    rawQuery("PRAGMA foreign_key_check", null).use { check(!it.moveToFirst()) }
}
