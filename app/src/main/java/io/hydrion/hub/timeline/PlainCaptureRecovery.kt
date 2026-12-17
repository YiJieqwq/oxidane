package io.hydrion.hub.timeline

import android.database.sqlite.SQLiteDatabase
import android.os.Process
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.ByteArrayOutputStream
import java.util.UUID
import io.hydrion.hub.timeline.TimelineFact as F

/** One incarnation per Android process, shared by every ViewModel and recorder. */
internal class PlainChatProcess(val pid: Int, val incarnation: String, private val absent: (Int) -> Boolean) {
    fun hasExited(previousPid: Int, previousIncarnation: String): Boolean {
        if (previousPid <= 0 || previousIncarnation.isBlank()) return false
        return if (previousPid == pid) previousIncarnation != incarnation else absent(previousPid)
    }

    companion object {
        val current by lazy {
            PlainChatProcess(Process.myPid(), UUID.randomUUID().toString()) { previous ->
                // Signal zero checks existence only. A permission error or a reused foreign PID is inconclusive.
                try { Os.kill(previous, 0); false } catch (e: ErrnoException) { e.errno == OsConstants.ESRCH }
            }
        }
    }
}

internal fun SQLiteDatabase.installCaptureJournal() {
    execSQL("""CREATE TABLE IF NOT EXISTS capture_owner(turn TEXT PRIMARY KEY REFERENCES evt(eid),
        pid INTEGER NOT NULL, incarnation TEXT NOT NULL)""")
    execSQL("""CREATE TABLE IF NOT EXISTS capture_piece(seq INTEGER PRIMARY KEY,
        turn TEXT NOT NULL REFERENCES capture_owner(turn) ON DELETE CASCADE, item TEXT NOT NULL, bytes BLOB NOT NULL)""")
    execSQL("CREATE INDEX IF NOT EXISTS capture_by_item ON capture_piece(turn,item,seq)")
}

internal fun SQLiteDatabase.deadCaptures(process: PlainChatProcess): List<String> {
    if (!query("SELECT 1 FROM sqlite_master WHERE type='table' AND name='capture_owner'").use { it.moveToFirst() })
        return emptyList()
    return query("SELECT turn,pid,incarnation FROM capture_owner").use { rows ->
        buildList { while (rows.moveToNext()) if (process.hasExited(rows.getInt(1), rows.getString(2))) add(rows.getString(0)) }
    }
}

internal fun SQLiteDatabase.stageText(turn: String, item: String, previous: String?, current: String) {
    if (previous == current) return
    // A content_part.done may correct a prefix. Replace its staging pieces atomically.
    val append = previous != null && current.startsWith(previous) && previous.lastOrNull()?.isHighSurrogate() != true
    if (!append) delete("capture_piece", "turn=? AND item=?", arrayOf(turn, item))
    val bytes = (if (append) current.substring(requireNotNull(previous).length) else current).toByteArray()
    if (bytes.isEmpty()) {
        execSQL("INSERT INTO capture_piece(turn,item,bytes) VALUES(?,?,?)", arrayOf(turn, item, bytes))
    }
    for (offset in bytes.indices step 32768) {
        execSQL("INSERT INTO capture_piece(turn,item,bytes) VALUES(?,?,?)",
            arrayOf(turn, item, bytes.copyOfRange(offset, offset + minOf(32768, bytes.size - offset))))
    }
}

/** Called under the writer transaction. The observation time is discovery time, with no endpoint or elapsed clock. */
internal fun SQLiteDatabase.recoverDeadCaptures(dir: ThreadDirectory, process: PlainChatProcess) {
    for (turn in deadCaptures(process)) {
        val writer = TimelineWriter(this, dir)
        val noticed = System.currentTimeMillis()
        fun interrupted(id: String, fact: F) {
            writer.append(Observation("recovered:" + digest(id.toByteArray()), fact, noticed, Origin.RECOVERY))
        }
        val alreadyTerminal = query("SELECT 1 FROM evt WHERE kind='ENTITY_END' AND parent=? LIMIT 1", turn)
            .use { it.moveToFirst() }
        if (!alreadyTerminal) {
            val openItems = query("""SELECT e.* FROM evt e WHERE e.turn=? AND e.kind='ITEM_BEGIN'
                AND NOT EXISTS (SELECT 1 FROM evt t WHERE t.kind='ITEM_END' AND t.parent=e.parent AND t.subject=e.subject)
                ORDER BY e.seq""", turn).use { rows -> buildList { while (rows.moveToNext()) add(rows.stored()) } }
            for (begin in openItems) {
                if (begin.data.getString("type") != ItemType.TEXT.name) continue
                val item = requireNotNull(begin.subject)
                // Old single-response captures staged by wire ID. New ones scope pieces to the begin event.
                val partial = query("SELECT bytes FROM capture_piece WHERE turn=? AND item IN (?,?) ORDER BY seq",
                    turn, "\n" + begin.head.id, item).use { chunks ->
                    if (!chunks.moveToFirst()) null else ByteArrayOutputStream().use { out ->
                        do { out.write(chunks.getBlob(0)) } while (chunks.moveToNext())
                        out.toString(Charsets.UTF_8.name())
                    }
                }
                interrupted(begin.head.id, F.ItemEnd(requireNotNull(begin.head.parent), item, Outcome.INTERRUPTED, visibleText = partial))
            }
            val unanswered = query("""SELECT e.eid FROM evt e WHERE e.turn=? AND e.kind='TOOL_EXECUTION'
                AND NOT EXISTS (SELECT 1 FROM evt r WHERE r.kind='TOOL_RESULT' AND r.parent=e.eid)""", turn)
                .use { rows -> buildList { while (rows.moveToNext()) add(rows.getString(0)) } }
            for (id in unanswered) interrupted(id, F.ToolResult(id, ToolOutcome.UNKNOWN))
            val openEntities = query("""SELECT e.eid FROM evt e WHERE e.turn=? AND e.kind IN ('RESPONSE','ATTEMPT','GENERATION','TURN')
                AND NOT EXISTS (SELECT 1 FROM evt t WHERE t.kind='ENTITY_END' AND t.parent=e.eid)
                ORDER BY e.seq DESC""", turn).use { rows -> buildList { while (rows.moveToNext()) add(rows.getString(0)) } }
            for (id in openEntities) interrupted(id, F.EntityEnd(id, Outcome.INTERRUPTED))
        }
        delete("capture_owner", "turn=?", arrayOf(turn))
    }
}
