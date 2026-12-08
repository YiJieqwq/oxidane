package io.hydrion.hub.model

import android.database.sqlite.SQLiteDatabase
import io.hydrion.hub.timeline.query

// Only the live database owns this derived table. Its existence commits atomically with
// the complete backfill. Dropping it while offline makes the next open rebuild it.
internal fun SharedThreadDatabase.ensureForkRoles() = admin().use { db ->
    fun installed() = db.query("SELECT 1 FROM hub.sqlite_master WHERE type='table' AND name='fork_role'")
        .use { it.moveToFirst() }
    if (!installed()) db.transaction {
        if (!installed()) {
            db.execSQL("""CREATE TABLE hub.fork_role(
                thread_id TEXT NOT NULL REFERENCES thread_registry(thread_id) ON DELETE CASCADE,
                instance TEXT NOT NULL, source TEXT NOT NULL, role TEXT NOT NULL CHECK(role IN ('User','Assistant')),
                PRIMARY KEY(thread_id,instance,source)) WITHOUT ROWID""")
            val threads = db.query("SELECT thread_id FROM hub.thread_registry WHERE has_fork=1").use { rows ->
                buildList { while (rows.moveToNext()) add(rows.getString(0)) }
            }
            for (id in threads) {
                scope(db, id)
                db.indexScopedForkRoles()
            }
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
