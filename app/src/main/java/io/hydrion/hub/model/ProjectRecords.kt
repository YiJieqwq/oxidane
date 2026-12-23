package io.hydrion.hub.model

import android.database.sqlite.SQLiteDatabase
import io.hydrion.hub.project.ProjectAttachment
import io.hydrion.hub.project.ProjectBinding
import io.hydrion.hub.project.ProjectOutcome
import io.hydrion.hub.project.ProjectReceipt
import io.hydrion.hub.timeline.query

/** Local, not part of a portable thread. Keep detached project files when their grant disappears. */
internal fun SharedThreadDatabase.ensureFileProjects() = admin().use { db ->
    db.transaction {
        db.execSQL("""CREATE TABLE IF NOT EXISTS hub.file_project(
            owner TEXT PRIMARY KEY NOT NULL, project TEXT UNIQUE NOT NULL,
            generation INTEGER NOT NULL CHECK(generation > 0), enabled INTEGER NOT NULL DEFAULT 1)""")
        db.execSQL("""CREATE TABLE IF NOT EXISTS hub.project_copy(
            op TEXT PRIMARY KEY NOT NULL, project TEXT NOT NULL REFERENCES file_project(project),
            generation INTEGER NOT NULL, source TEXT NOT NULL, name TEXT NOT NULL,
            bytes INTEGER NOT NULL, digest TEXT NOT NULL, saved INTEGER NOT NULL, keep_both INTEGER NOT NULL,
            state TEXT NOT NULL CHECK(state IN ('Pending','Saved','Cancelled','Unknown')))""")
        db.execSQL("""CREATE UNIQUE INDEX IF NOT EXISTS hub.project_dest
            ON project_copy(project,name) WHERE state!='Cancelled'""")
    }
}

internal fun SQLiteDatabase.allocateProject(instance: String) {
    execSQL("INSERT INTO hub.file_project(owner,project,generation) VALUES(?,?,1)", arrayOf(instance, newId()))
}

internal fun SQLiteDatabase.changeProjectGeneration(instance: String, enabled: Boolean? = null) {
    execSQL("UPDATE hub.file_project SET generation=generation+1,enabled=coalesce(?,enabled) WHERE owner=?",
        arrayOf<Any?>(enabled?.let { if (it) 1 else 0 }, instance))
}

internal fun SQLiteDatabase.fileBinding(id: String): ProjectBinding? =
    query("""SELECT r.instance,p.project,p.generation,p.enabled FROM hub.thread_registry r
        JOIN hub.file_project p ON p.owner=r.instance WHERE r.thread_id=?""", id).use {
        if (it.moveToFirst()) ProjectBinding(id, it.getString(0), it.getString(1), it.getLong(2), it.getInt(3) == 1) else null
    }

internal fun SQLiteDatabase.requireAttachment(binding: ProjectBinding, selected: ProjectAttachment) {
    val body = query("""SELECT b.part,b.bytes FROM hub.s_chat_revision r JOIN hub.s_saved_part b
        ON b.thread_id=r.thread_id AND b.owner='body:'||r.source
        WHERE r.thread_id=? AND r.source=? AND r.slot=? AND r.selected=1 ORDER BY b.part""",
        binding.threadId, selected.revision, selected.slot).use { it.readJsonParts() }
    if (body == null || !selected.matches(readMessage(body))) throw ProjectSourceChanged()
}

internal data class ProjectRecord(val receipt: ProjectReceipt, val state: ProjectOutcome, val keepBoth: Boolean)

internal fun SQLiteDatabase.copyRecords(project: String, operation: String? = null): List<ProjectRecord> {
    val sql = """SELECT op,project,generation,source,name,bytes,digest,saved,state,keep_both
        FROM hub.project_copy WHERE project=?"""
    val cursor = if (operation == null) query("$sql AND state!='Cancelled' ORDER BY saved DESC,op", project)
        else query("$sql AND op=?", project, operation)
    return cursor.use { row ->
        buildList {
            while (row.moveToNext()) add(ProjectRecord(ProjectReceipt(
                row.getString(0), row.getString(1), row.getLong(2), row.getString(3), row.getString(4),
                row.getLong(5), row.getString(6), row.getLong(7)), ProjectOutcome.valueOf(row.getString(8)), row.getInt(9) == 1))
        }
    }
}

internal fun SQLiteDatabase.reserveCopy(receipt: ProjectReceipt, keepBoth: Boolean) = with(receipt) {
    execSQL("""INSERT INTO hub.project_copy(op,project,generation,source,name,bytes,digest,saved,keep_both,state)
        VALUES(?,?,?,?,?,?,?,?,?,'Pending')""",
        arrayOf<Any>(operationId, environmentId, generation, sourceRef, name, bytes, digest, savedAt, if (keepBoth) 1 else 0))
}

internal fun SQLiteDatabase.finishCopy(receipt: ProjectReceipt, outcome: ProjectOutcome) {
    val changed = compileStatement("""UPDATE hub.project_copy SET state=? WHERE op=? AND project=? AND state='Pending'""").use {
        it.bindString(1, outcome.name)
        it.bindString(2, receipt.operationId)
        it.bindString(3, receipt.environmentId)
        it.executeUpdateDelete()
    }
    check(changed == 1)
}
