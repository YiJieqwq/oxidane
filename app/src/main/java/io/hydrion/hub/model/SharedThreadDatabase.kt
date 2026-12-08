package io.hydrion.hub.model

import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseCorruptException
import io.hydrion.hub.timeline.checkId
import io.hydrion.hub.timeline.query
import java.io.File
import java.util.UUID

/**
 * One durable SQLite file; event, revision and attachment IDs are local to a thread.
 * Existing trusted chat/projection SQL sees the logical tables through connection-local views.
 * Each handle has a private in-memory main database and one ATTACH. Android cannot enable a
 * WAL connection pool on this handle, so the scope never changes underneath a query.
 * These handles are an internal repository implementation detail, not a sandbox for user SQL.
 */
internal class SharedThreadDatabase(val file: File) {
    private companion object {
        const val FORMAT = 1
        const val APPLICATION_ID = 0x4854544c // HTTL
    }

    fun initialize() {
        val parent = file.absoluteFile.parentFile!!
        check(parent.isDirectory || parent.mkdirs())
        SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.CREATE_IF_NECESSARY) {
            throw SQLiteDatabaseCorruptException("Invalid shared chat database")
        }.use { db ->
            db.setForeignKeyConstraintsEnabled(true)
            db.transaction {
                if (db.version == 0) {
                    check(!db.query("SELECT 1 FROM sqlite_master WHERE name NOT LIKE 'sqlite_%' AND name!='android_metadata' LIMIT 1")
                        .use { it.moveToFirst() }) { "Unexpected shared database contents" }
                    db.execSQL("""CREATE TABLE thread_registry(thread_id TEXT PRIMARY KEY NOT NULL, initial_settings TEXT NOT NULL,
                        instance TEXT NOT NULL, has_fork INTEGER NOT NULL DEFAULT 0 CHECK(has_fork IN (0,1)))""")
                    tables.forEach { it.install(db) }
                    indexes.forEach { (name, definition) -> db.execSQL("CREATE INDEX $name ON $definition") }
                    db.execSQL("""CREATE UNIQUE INDEX numbered ON s_evt(thread_id,kind,ifnull(parent,''),ordinal)
                        WHERE ordinal IS NOT NULL""")
                    db.execSQL("PRAGMA application_id=$APPLICATION_ID")
                    db.version = FORMAT
                }
                check(db.version == FORMAT && db.longPragma("application_id") == APPLICATION_ID.toLong()) {
                    "Unsupported shared chat database"
                }
            }
        }
    }

    /** The coordinator can publish the thread catalog and several scoped writes in this transaction. */
    fun admin(): SQLiteDatabase {
        check(file.isFile) { "Shared chat database has not been initialized" }
        val db = SQLiteDatabase.openDatabase(":memory:", null, SQLiteDatabase.CREATE_IF_NECESSARY) {
            throw SQLiteDatabaseCorruptException("Cannot access shared chat database")
        }
        try {
            db.setForeignKeyConstraintsEnabled(true)
            db.execSQL("ATTACH DATABASE ? AS hub", arrayOf(file.absolutePath))
            check(db.longPragma("hub.user_version") == FORMAT.toLong() && db.longPragma("hub.application_id") == APPLICATION_ID.toLong())
            check(db.longPragma("hub.secure_delete=ON") == 1L)
            return db
        } catch (e: Throwable) {
            db.close()
            throw e
        }
    }

    fun createThread(id: String, initialSettings: String) = admin().use { createThread(it, id, initialSettings) }
    fun createThread(db: SQLiteDatabase, id: String, initialSettings: String) {
        checkId(id)
        require(initialSettings.matches(Regex("[a-f0-9]{64}")))
        db.execSQL("INSERT INTO hub.thread_registry(thread_id,initial_settings,instance) VALUES(?,?,?)",
            arrayOf(id, initialSettings, UUID.randomUUID().toString()))
    }

    fun contains(id: String): Boolean = file.isFile && admin().use { contains(it, id) }
    fun contains(db: SQLiteDatabase, id: String): Boolean =
        db.query("SELECT 1 FROM hub.thread_registry WHERE thread_id=?", id).use { it.moveToFirst() }

    /** The catalog writer reads current metadata inside its transaction without remounting the thread views. */
    fun threadMetadata(db: SQLiteDatabase, id: String): Conversation =
        db.query("SELECT part, bytes FROM hub.s_saved_part WHERE thread_id=? AND owner='thread' ORDER BY part", id)
            .use { readConversation(checkNotNull(it.readJsonParts()) { "Missing thread metadata" }) }

    fun removeThread(id: String) = admin().use { removeThread(it, id) }
    fun removeThread(db: SQLiteDatabase, id: String) {
        db.execSQL("DELETE FROM hub.thread_registry WHERE thread_id=?", arrayOf(id))
    }

    fun database(id: String, readOnly: Boolean = false): SQLiteDatabase {
        val db = admin()
        try {
            scope(db, id, readOnly)
            return db
        } catch (e: Throwable) {
            db.close()
            throw e
        }
    }

    /** The caller owns the handle and must finish any old cursors before changing scope. */
    fun scope(db: SQLiteDatabase, id: String, readOnly: Boolean = false) {
        val incarnation = db.query("SELECT instance FROM hub.thread_registry WHERE thread_id=?", id).use {
            check(it.moveToFirst()) { "Unknown thread" }
            it.getString(0)
        }
        val thread = DatabaseUtils.sqlEscapeString(id)
        val instance = DatabaseUtils.sqlEscapeString(incarnation)
        val session = "thread_id=$thread AND instance=$instance"
        if (db.hasScopedThread()) {
            tables.forEach { db.execSQL("DROP VIEW temp.${it.name}") }
            db.execSQL("DROP VIEW temp.thread_meta")
            db.execSQL("DROP VIEW temp.thread_scope")
        }
        db.execSQL("CREATE TEMP VIEW thread_meta AS SELECT thread_id AS thread,initial_settings FROM hub.thread_registry WHERE $session")
        db.execSQL("CREATE TEMP VIEW thread_scope AS SELECT thread_id,instance,has_fork FROM hub.thread_registry WHERE $session")
        if (!readOnly) db.execSQL("""CREATE TEMP TRIGGER enable_fork INSTEAD OF UPDATE OF has_fork ON thread_scope
            BEGIN UPDATE thread_registry SET has_fork=1 WHERE $session; END""")
        tables.forEach { it.mount(db, thread, readOnly) }
        if (readOnly) db.execSQL("PRAGMA query_only=ON")
    }
}

private fun SQLiteDatabase.longPragma(statement: String): Long =
    rawQuery("PRAGMA $statement", null).use { check(it.moveToFirst()); it.getLong(0) }

private fun SQLiteDatabase.hasScopedThread(): Boolean =
    query("SELECT 1 FROM sqlite_temp_master WHERE type='view' AND name='thread_scope'").use { it.moveToFirst() }

/** Null for the standalone foundation and portable staging schemas. */
internal fun SQLiteDatabase.hasSharedForkIndex(): Boolean? =
    if (!hasScopedThread()) null else query("SELECT has_fork FROM thread_scope").use { it.moveToFirst() && it.getInt(0) == 1 }

internal fun SQLiteDatabase.enableSharedForkIndex(): Boolean {
    if (!hasScopedThread()) return false
    execSQL("UPDATE thread_scope SET has_fork=1")
    return true
}

private data class ScopedTable(
    val name: String,
    val fields: String,
    val key: String,
    val constraints: String = "",
    val nextNumber: String? = null,
) {
    private val columns = fields.split(',').map { it.trim().substringBefore(' ') }
    private val keys = key.split(',')
    private val physical = "s_$name"

    fun install(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE $physical(thread_id TEXT NOT NULL REFERENCES thread_registry(thread_id) ON DELETE CASCADE," +
            "$fields,PRIMARY KEY(thread_id,$key)$constraints) WITHOUT ROWID")
    }

    fun mount(db: SQLiteDatabase, thread: String, readOnly: Boolean) {
        // The indexed predicate is a literal on this private connection. The additional one-row
        // check invalidates cached handles after deletion, even if the same thread ID is imported again.
        val live = "EXISTS(SELECT 1 FROM thread_scope)"
        db.execSQL("CREATE TEMP VIEW $name AS SELECT ${columns.joinToString()} FROM hub.$physical WHERE thread_id=$thread AND $live")
        if (readOnly) return
        val values = columns.joinToString { col -> when {
            col == nextNumber -> "coalesce(NEW.$col,(SELECT coalesce(max($col),0)+1 FROM $physical WHERE thread_id=$thread))"
            col == "deleted" -> "coalesce(NEW.deleted,0)"
            else -> "NEW.$col"
        } }
        val row = keys.joinToString(" AND ") { "$it=OLD.$it" }
        val set = columns.joinToString { "$it=NEW.$it" }
        db.execSQL("""CREATE TEMP TRIGGER insert_$name INSTEAD OF INSERT ON $name BEGIN
            SELECT CASE WHEN NOT $live THEN RAISE(ABORT,'Stale thread') END;
            INSERT INTO $physical VALUES($thread,$values); END""")
        db.execSQL("""CREATE TEMP TRIGGER update_$name INSTEAD OF UPDATE ON $name BEGIN
            UPDATE $physical SET $set WHERE thread_id=$thread AND $row; END""")
        db.execSQL("""CREATE TEMP TRIGGER delete_$name INSTEAD OF DELETE ON $name BEGIN
            DELETE FROM $physical WHERE thread_id=$thread AND $row; END""")
    }
}

private fun reference(child: String, table: String, parent: String, cascade: Boolean = false) =
    ",FOREIGN KEY(thread_id,$child) REFERENCES s_$table(thread_id,$parent)" + if (cascade) " ON DELETE CASCADE" else ""

private val tables = listOf(
    ScopedTable("text_body", "hash TEXT NOT NULL", "hash"),
    ScopedTable("text_chunk", "hash TEXT NOT NULL,part INTEGER NOT NULL,bytes BLOB NOT NULL", "hash,part",
        reference("hash", "text_body", "hash")),
    ScopedTable("provider_body", "hash TEXT NOT NULL,body BLOB NOT NULL", "hash"),
    ScopedTable("evt", "seq INTEGER NOT NULL,eid TEXT NOT NULL,kind TEXT NOT NULL,turn TEXT NOT NULL,gen TEXT,parent TEXT," +
        "subject TEXT,ordinal INTEGER,observed INTEGER NOT NULL,origin TEXT NOT NULL,clock_run TEXT,elapsed INTEGER,source_event TEXT,data TEXT NOT NULL",
        "kind,seq", ",UNIQUE(thread_id,seq),UNIQUE(thread_id,eid),CHECK(typeof(seq)='integer' AND seq>0)" + reference("parent", "evt", "eid"), nextNumber = "seq"),
    ScopedTable("sent_ref", "dispatch TEXT NOT NULL,pos INTEGER NOT NULL,event_id TEXT NOT NULL,text_hash TEXT,opaque_hash TEXT,asset_hash TEXT",
        "dispatch,pos", reference("dispatch", "evt", "eid") + reference("event_id", "evt", "eid") +
            reference("text_hash", "text_body", "hash") + reference("opaque_hash", "provider_body", "hash") +
            ",CHECK ((text_hash IS NOT NULL)+(opaque_hash IS NOT NULL)+(asset_hash IS NOT NULL)=1)"),
    ScopedTable("evt_alias", "alias TEXT NOT NULL,canonical TEXT NOT NULL", "alias", reference("canonical", "evt", "eid")),
    ScopedTable("delivery_key", "response TEXT NOT NULL,source_key TEXT NOT NULL,canonical TEXT NOT NULL", "response,source_key",
        reference("response", "evt", "eid") + reference("canonical", "evt", "eid")),
    ScopedTable("saved_part", "owner TEXT NOT NULL,part INTEGER NOT NULL,bytes BLOB NOT NULL", "owner,part"),
    ScopedTable("chat_revision", "source TEXT NOT NULL,slot TEXT NOT NULL,position INTEGER NOT NULL,version INTEGER NOT NULL," +
        "selected INTEGER NOT NULL,turn_id TEXT NOT NULL", "source"),
    ScopedTable("chat_source", "source TEXT NOT NULL,event TEXT NOT NULL,deleted INTEGER NOT NULL DEFAULT 0", "source",
        ",UNIQUE(thread_id,event)" + reference("event", "evt", "eid")),
    ScopedTable("chat_input_ref", "request TEXT NOT NULL,position INTEGER NOT NULL,source TEXT NOT NULL", "request,position",
        reference("request", "evt", "eid") + reference("source", "chat_source", "source")),
    ScopedTable("chat_fork_turn", "number INTEGER NOT NULL,turn TEXT NOT NULL", "number",
        ",UNIQUE(thread_id,turn),CHECK(typeof(number)='integer' AND number>0)", nextNumber = "number"),
    ScopedTable("chat_fork_source", "source TEXT NOT NULL", "source"),
    ScopedTable("capture_owner", "turn TEXT NOT NULL,pid INTEGER NOT NULL,incarnation TEXT NOT NULL", "turn", reference("turn", "evt", "eid")),
    ScopedTable("capture_piece", "seq INTEGER NOT NULL,turn TEXT NOT NULL,item TEXT NOT NULL,bytes BLOB NOT NULL", "seq",
        reference("turn", "capture_owner", "turn", cascade = true), nextNumber = "seq"),
)

private val indexes = mapOf(
    "sent_event" to "s_sent_ref(thread_id,dispatch,event_id)",
    "by_turn" to "s_evt(thread_id,turn,seq)",
    "by_generation" to "s_evt(thread_id,gen,seq)",
    "by_parent" to "s_evt(thread_id,kind,parent,subject,seq)",
    "response_alias" to "s_evt(thread_id,gen,subject,seq) WHERE kind='RESPONSE'",
    "generation_state" to "s_evt(thread_id,gen,kind,seq)",
    "output_changes" to "s_evt(thread_id,parent,seq) WHERE kind='TOOL_OUTPUT'",
    "chat_page" to "s_evt(thread_id,gen,seq) WHERE kind IN ('INPUT','ITEM_BEGIN')",
    "chat_layout" to "s_chat_revision(thread_id,position,version)",
    "chat_turn" to "s_chat_revision(thread_id,turn_id,position,version)",
    "capture_by_item" to "s_capture_piece(thread_id,turn,item,seq)",
)
