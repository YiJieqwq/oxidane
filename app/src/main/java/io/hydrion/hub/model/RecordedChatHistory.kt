package io.hydrion.hub.model

import android.database.sqlite.SQLiteDatabase
import io.hydrion.hub.timeline.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The Android card and the public reader use the same definition of evidence of a local write. */
private fun SQLiteDatabase.requestEvidence(event: Stored, writes: RequestWriteSnapshot): RequestEvidence {
    if (writes.wasRequestWritten(event.head.id)) return RequestEvidence.WRITTEN
    return when (event.data.optString("delivery")) {
        "local" -> RequestEvidence.LOCAL
        "written" -> {
            // v73 could update the request in place. A later sequenced receipt dates its write.
            val dated = query("SELECT 1 FROM evt WHERE kind='TOOL_RESULTS_WRITTEN' AND parent=? LIMIT 1",
                event.head.id).use { it.moveToFirst() }
            if (dated) RequestEvidence.UNCONFIRMED else RequestEvidence.WRITE_SEQUENCE_UNKNOWN
        }
        else -> RequestEvidence.UNCONFIRMED
    }
}

internal fun SQLiteDatabase.projectRecordedTurn(
    turn: EventHead, events: List<Stored>, writes: RequestWriteSnapshot, selected: List<SelectedChatRevision>,
): RecordedChatTurn {
    val sources = selected.mapTo(mutableSetOf()) { it.sourceId }
    val generation = events.lastOrNull { it.head.kind == FactKind.GENERATION && it.subject in sources }
    val requests = events.filter { it.head.kind == FactKind.REQUEST }.map {
        TimelineRequest(it.head.id, it.head.generation, requestEvidence(it, writes))
    }
    return RecordedChatTurn(turn, selected, generation?.head?.id, requests)
}

// Selection in format 1 is mutable and has no event sequence. Capture only layout IDs for
// this thread, never message bodies or attachments. Turn and request history stays paged.
internal fun SQLiteDatabase.selectedRevisionsByTurn(): Map<String, List<SelectedChatRevision>> = query(
    "SELECT turn_id,slot,source,version FROM chat_revision WHERE selected=1 ORDER BY position"
).use { rows ->
    buildMap<String, MutableList<SelectedChatRevision>> {
        while (rows.moveToNext()) {
            val revisions = getOrPut(rows.getString(0)) { mutableListOf() }
            revisions.add(SelectedChatRevision(rows.getString(1), rows.getString(2), rows.getInt(3)))
        }
    }
}

internal class TimelinePageSelection(
    val thread: String,
    val instance: String,
    val byTurn: Map<String, List<SelectedChatRevision>>,
)

internal class RecordedChatHistory(
    override val threadId: String,
    override val threadOrder: List<String>,
    private val reader: ThreadTurnSnapshot,
) : RecordedThreadReader {
    override val watermark get() = reader.at
    private val selected = reader.readConnection.selectedRevisionsByTurn()

    override suspend fun page(window: TurnWindow, limit: Int): RecordedTurnPage = withContext(Dispatchers.IO) {
        val db = reader.readConnection
        RecordedTurnPage(reader.turnPage(window, limit).map { turn ->
            val facts = db.query("""SELECT * FROM evt WHERE turn=? AND seq<=?
                AND kind IN ('GENERATION','REQUEST','REQUEST_WRITTEN','TOOL_RESULTS_WRITTEN') ORDER BY seq""", turn.id, watermark).use { rows ->
                buildList { while (rows.moveToNext()) add(rows.stored()) }
            }
            val writes = RequestWriteSnapshot.at(watermark, facts, Stored::head) { it.data.writtenToolSlots(it.head.kind) }
            db.projectRecordedTurn(turn, facts, writes, selected[turn.id].orEmpty())
        })
    }

    override fun close() = reader.close()
}
