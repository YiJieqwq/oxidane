package io.hydrion.hub.model

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseCorruptException
import io.hydrion.hub.timeline.query
import java.io.ByteArrayOutputStream
import java.io.File
import org.json.JSONObject

internal fun openDb(file: File, readOnly: Boolean = true): SQLiteDatabase =
    SQLiteDatabase.openDatabase(file.path, null, if (readOnly) SQLiteDatabase.OPEN_READONLY else SQLiteDatabase.OPEN_READWRITE) {
        throw SQLiteDatabaseCorruptException("Invalid thread database")
    }.apply { if (!readOnly) setForeignKeyConstraintsEnabled(true) }

// Message bodies and draft text may exceed an Android CursorWindow. Read and write bounded rows.
// Content ownership is by source, including when two revisions have byte-identical text.
internal fun SQLiteDatabase.installParts() = execSQL("""CREATE TABLE IF NOT EXISTS saved_part(owner TEXT NOT NULL,
    part INTEGER NOT NULL, bytes BLOB NOT NULL, PRIMARY KEY(owner,part))""")

internal fun SQLiteDatabase.writeJson(owner: String, data: JSONObject) {
    val bytes = data.toString().toByteArray(Charsets.UTF_8)
    for (start in bytes.indices step 65536) {
        val end = minOf(start.toLong() + 65536, bytes.size.toLong()).toInt()
        execSQL("INSERT INTO saved_part VALUES(?,?,?)", arrayOf(owner, start / 65536, bytes.copyOfRange(start, end)))
    }
}

internal fun SQLiteDatabase.readOptionalJson(owner: String): JSONObject? =
    query("SELECT part,bytes FROM saved_part WHERE owner=? ORDER BY part", owner).use { it.readJsonParts() }

internal fun Cursor.readJsonParts(): JSONObject? {
    if (!moveToFirst()) return null
    val output = ByteArrayOutputStream()
    var expected = 0
    do {
        check(getInt(0) == expected++)
        output.write(getBlob(1))
    } while (moveToNext())
    return JSONObject(output.toString(Charsets.UTF_8.name()))
}

internal fun SQLiteDatabase.readJson(owner: String) = requireNotNull(readOptionalJson(owner)) { "Missing stored record" }

internal fun SQLiteDatabase.installChatTables() {
    installParts()
    execSQL("""CREATE TABLE IF NOT EXISTS chat_revision(source TEXT PRIMARY KEY, slot TEXT NOT NULL,
        position INTEGER NOT NULL, version INTEGER NOT NULL, selected INTEGER NOT NULL, turn_id TEXT NOT NULL)""")
    execSQL("CREATE INDEX IF NOT EXISTS chat_layout ON chat_revision(position,version)")
    execSQL("CREATE INDEX IF NOT EXISTS chat_turn ON chat_revision(turn_id,position,version)")
    execSQL("""CREATE TABLE IF NOT EXISTS chat_source(source TEXT PRIMARY KEY, event TEXT UNIQUE NOT NULL REFERENCES evt(eid),
        deleted INTEGER NOT NULL DEFAULT 0)""")
    execSQL("""CREATE TABLE IF NOT EXISTS chat_input_ref(request TEXT NOT NULL REFERENCES evt(eid),
        position INTEGER NOT NULL, source TEXT NOT NULL REFERENCES chat_source(source), PRIMARY KEY(request,position))""")
}

internal fun SQLiteDatabase.installForkIndex() {
    if (enableSharedForkIndex()) return
    execSQL("CREATE TABLE IF NOT EXISTS chat_fork_turn(number INTEGER PRIMARY KEY, turn TEXT NOT NULL UNIQUE)")
    execSQL("CREATE TABLE IF NOT EXISTS chat_fork_source(source TEXT PRIMARY KEY)")
}
