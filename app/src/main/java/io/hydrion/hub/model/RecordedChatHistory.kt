package io.hydrion.hub.model

import android.database.sqlite.SQLiteDatabase
import io.hydrion.hub.timeline.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The Android card and the public reader use the same definition of evidence of a local write. */
private fun SQLiteDatabase.requestEvidence(event: Stored, writes: RequestWriteSnapshot): RequestEvidence {
    if (writes.enqueuedSlots(event.head.id) != null) return RequestEvidence.ENQUEUED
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
    turn: TimelineTurn, events: List<Stored>, writes: RequestWriteSnapshot, selected: List<SelectedChatRevision>,
    copiedSourceIds: List<String>,
): RecordedChatTurn {
    val sources = selected.mapTo(mutableSetOf()) { it.sourceId }
    val generation = events.lastOrNull { it.head.kind == FactKind.GENERATION && it.subject in sources }
    val ends = events.asSequence().map { it.head }.filter { it.kind == FactKind.ENTITY_END && it.origin == Origin.PROVIDER }
        .associateBy { it.parent }
    val requests = events.filter { it.head.kind == FactKind.REQUEST }.map { request ->
        val head = request.head
        TimelineRequest(head.id, head.generation, requestEvidence(request, writes), writes.enqueuedSlots(head.id).orEmpty(),
            ends[head.id]?.takeIf { it.generation == head.generation }?.let { ProviderResponseEnd.recorded(it) })
    }
    val deletions = events.filter { it.head.kind == FactKind.VERSION_DELETED }.associateBy { it.head.parent }
    val deletedSources = events.filter { it.data.optBoolean("deleted") &&
        (it.head.kind == FactKind.INPUT || it.head.kind == FactKind.GENERATION) }.map {
        DeletedChatSource(requireNotNull(it.subject), it.head, deletions[it.head.id]?.head)
    }
    return RecordedChatTurn(turn, selected, generation?.head?.id, requests, copiedSourceIds, deletedSources)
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

    private val fork = if (reader.readConnection.hasForkIndex()) ForkTurnIndex(reader.readConnection, watermark) else null

    override suspend fun page(window: TurnWindow, limit: Int): RecordedTurnPage = withContext(Dispatchers.IO) {
        val db = reader.readConnection
        val turns = fork?.turnPage(window, limit) ?: reader.turnPage(window, limit).map { TimelineTurn(it.id, it.seq, it) }
        RecordedTurnPage(turns.map { turn ->
            val facts = db.query("""SELECT * FROM evt WHERE turn=? AND seq<=?
                AND kind IN ('INPUT','GENERATION','REQUEST','REQUEST_WRITTEN','TOOL_RESULTS_WRITTEN','REQUEST_ENQUEUED','ENTITY_END','VERSION_DELETED') ORDER BY seq""", turn.id, watermark).use { rows ->
                buildList { while (rows.moveToNext()) add(rows.stored()) }
            }
            val writes = RequestWriteSnapshot.at(watermark, facts, Stored::head) { it.data.writtenToolSlots(it.head.kind) }
            db.projectRecordedTurn(turn, facts, writes, selected[turn.id].orEmpty(), fork?.copiedSourceIds(turn.id).orEmpty())
        })
    }

    override fun close() = reader.close()
}
