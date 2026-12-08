package io.hydrion.hub.model

import android.database.sqlite.SQLiteDatabase
import io.hydrion.hub.timeline.query

// Probe only copied source keys. A thread registry entry may be newer than its derived
// rows even when fork_role already exists. Retired sources have no live revision.
private const val threadsMissingForkRoles = """SELECT t.thread_id FROM hub.thread_registry t
    WHERE t.has_fork=1 AND EXISTS (
        SELECT 1 FROM hub.s_chat_fork_source f
        WHERE f.thread_id=t.thread_id
          AND NOT EXISTS (SELECT 1 FROM hub.fork_role k
              WHERE k.thread_id=t.thread_id AND k.instance=t.instance AND k.source=f.source)
          AND EXISTS (SELECT 1 FROM hub.s_chat_revision r
              WHERE r.thread_id=t.thread_id AND r.source=f.source))"""

internal fun SharedThreadDatabase.ensureForkRoles() = admin().use { db ->
    val installed = db.query("SELECT 1 FROM hub.sqlite_master WHERE type='table' AND name='fork_role'")
        .use { it.moveToFirst() }
    if (installed && !db.query("$threadsMissingForkRoles LIMIT 1").use { it.moveToFirst() }) return@use
    db.transaction {
        if (!installed) db.execSQL("""CREATE TABLE IF NOT EXISTS hub.fork_role(
            thread_id TEXT NOT NULL REFERENCES thread_registry(thread_id) ON DELETE CASCADE,
            instance TEXT NOT NULL, source TEXT NOT NULL, role TEXT NOT NULL CHECK(role IN ('User','Assistant')),
            PRIMARY KEY(thread_id,instance,source)) WITHOUT ROWID""")
        val threads = db.query(threadsMissingForkRoles).use { rows ->
            buildList { while (rows.moveToNext()) add(rows.getString(0)) }
        }
        for (id in threads) {
            scope(db, id)
            db.indexScopedForkRoles()
        }
    }
}

// Called within the writer's transaction. Retired copies have no revision to index.
internal fun SQLiteDatabase.indexScopedForkRoles(imported: Conversation? = null) {
    if (hasSharedForkIndex() != true) return
    val missing = query("""SELECT r.source,r.slot FROM chat_fork_source f JOIN chat_revision r USING(source)
        CROSS JOIN thread_scope t LEFT JOIN hub.fork_role k
        ON k.thread_id=t.thread_id AND k.instance=t.instance AND k.source=r.source
        WHERE k.source IS NULL""").use { rows ->
        buildMap { while (rows.moveToNext()) put(rows.getString(0), rows.getString(1)) }
    }
    val parsed = imported?.allStoredMessages()?.filter { it.sourceId in missing }?.associateBy { it.sourceId }
    for ((source, slot) in missing) {
        val message = if (parsed == null) readMessage(readJson("body:$source")) else parsed.getValue(source)
        check(message.id == slot && message.sourceId == source)
        execSQL("""INSERT INTO hub.fork_role(thread_id,instance,source,role)
            SELECT thread_id,instance,?,? FROM thread_scope""", arrayOf(source, message.role.name))
    }
}
