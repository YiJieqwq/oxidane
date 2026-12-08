package io.hydrion.hub.model

import android.database.sqlite.SQLiteDatabase
import io.hydrion.hub.timeline.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal suspend fun ThreadChatStore.openAndroidTimelineView(thread: String, at: Long?): RecordedTimelineView? = withContext(Dispatchers.IO) {
    val (snapshot, selection) = cardSnapshot(thread, at, null) ?: return@withContext null
    snapshot.use { AndroidTimelineView(this@openAndroidTimelineView, thread, it.at, selection) }
}

private class AndroidTimelineView(val store: ThreadChatStore, override val threadId: String, override val watermark: Long,
    val selection: TimelinePageSelection) : RecordedTimelineView {
    private suspend fun <T> read(block: suspend (ThreadTurnSnapshot) -> T) = withContext(Dispatchers.IO) {
        val (reader, _) = checkNotNull(store.cardSnapshot(threadId, watermark, selection))
        reader.use { block(it) }
    }

    override suspend fun cards(window: TurnWindow, limit: Int) = read { reader ->
        require(limit in 1..128)
        val db = reader.readConnection
        val fork = if (db.hasForkIndex()) ForkTurnIndex(db, watermark) else null
        val turns = fork?.turnPage(window, limit) ?: reader.turnPage(window, limit).map { TimelineTurn(it.id, it.seq, it) }
        val first = fork?.first()
        val last = fork?.last()
        fun ordinal(id: String?) = id?.let { db.query("SELECT ordinal FROM evt WHERE eid=?", it).use { row ->
            if (row.moveToFirst()) row.getLong(0) else null
        } }
        val low = first?.cursor ?: ordinal(reader.firstId)
        val high = last?.cursor ?: ordinal(reader.lastId)
        TimelineCardWindow(turns.map { turn ->
            val copies = fork?.copiedSourceIds(turn.id).orEmpty().mapNotNull { db.readOptionalJson("body:$it")?.let(::readMessage) }
            db.facts(turn, copies)
        }, first?.id ?: reader.firstId, last?.id ?: reader.lastId, if (low != null && high != null) low..high else null)
    }

    private fun SQLiteDatabase.facts(turn: TimelineTurn, copies: List<Message>): TimelineCardFacts {
        val events = query("SELECT * FROM evt WHERE turn=? AND seq<=? ORDER BY seq", turn.id, watermark).use { rows ->
            buildList { while (rows.moveToNext()) add(rows.stored()) }
        }
        val writes = RequestWriteSnapshot.at(watermark, events, Stored::head) { it.data.writtenToolSlots(it.head.kind) }
        val recorded = projectRecordedTurn(turn, events, writes, selection.byTurn[turn.id].orEmpty(), copies.map { it.sourceId })
        val deleted = events.filter { it.data.optBoolean("deleted") }.mapTo(mutableSetOf()) { it.head.id }
        val bodies = buildMap {
            for (event in events) {
                val source = event.subject ?: continue
                if (event.head.id !in deleted && (event.head.kind == FactKind.INPUT || event.head.kind == FactKind.GENERATION))
                    readOptionalJson("body:$source")?.let { put(source, readMessage(it)) }
            }
        }
        val references = recorded.requests.associate { request ->
            request.id to query("""SELECT s.event,s.deleted FROM chat_input_ref r JOIN chat_source s ON s.source=r.source
                WHERE r.request=? ORDER BY r.position""", request.id).use { rows ->
                buildList { while (rows.moveToNext()) add(InputReference(rows.getString(0), rows.getInt(1) == 1)) }
            }
        }
        return TimelineCardFacts(displayGeneration(turn.id), recorded, events.map { it.head }, deleted, bodies, copies, writes, references)
    }

    override suspend fun landmarks(numbers: List<Long>) = read { reader ->
        reader.readRailPoints(numbers).map { point ->
            val terminal = reader.readConnection.displayGeneration(point.id).terminal
            RailLandmark(point, terminal?.outcome == Outcome.COMPLETED.name)
        }
    }

    // Keep the card's ordering: independent copied replies precede recorded generations.
    // An edit saved without dispatch has no GENERATION; display the last available candidate.
    private fun SQLiteDatabase.displayGeneration(turn: String): DisplayGeneration {
        val ids = linkedSetOf<String>()
        var hasCopies = false
        if (hasForkIndex()) query("""SELECT r.source,r.slot FROM chat_revision r
            JOIN chat_fork_source c USING(source) WHERE r.turn_id=? ORDER BY r.position,r.version""", turn).use { rows ->
            while (rows.moveToNext()) {
                hasCopies = true
                val source = rows.getString(0)
                if (copiedReply(source, rows.getString(1))) ids.add("source:$source")
            }
        }
        val selected = selection.byTurn[turn].orEmpty().mapTo(mutableSetOf()) { it.sourceId }
        var selectedRecorded: String? = null
        query("SELECT eid,subject FROM evt WHERE turn=? AND kind='GENERATION' AND seq<=? ORDER BY seq", turn, watermark).use { rows ->
            while (rows.moveToNext()) {
                val id = rows.getString(0)
                ids.add(id)
                if (rows.getString(1) in selected) selectedRecorded = id
            }
        }
        val selectedId = if (hasCopies) ids.lastOrNull { it.removePrefix("source:") in selected } else selectedRecorded
        val id = selectedId ?: ids.lastOrNull()
        val terminal = id?.let {
            query("""SELECT * FROM evt WHERE kind='ENTITY_END' AND parent=? AND seq<=?
                ORDER BY seq DESC LIMIT 1""", it, watermark).use { rows -> if (rows.moveToFirst()) rows.head() else null }
        }
        return DisplayGeneration(ids.toList(), id, terminal)
    }

    // An unpublished copy may have no event. The persisted message starts with its ID and
    // role; select only this header, even when its text spans many saved_part chunks.
    private fun SQLiteDatabase.copiedReply(source: String, slot: String): Boolean {
        fun prefix(role: Role) = messageHeader(slot, role).toString().dropLast(1)
        val assistant = prefix(Role.Assistant)
        val user = prefix(Role.User)
        return query("""SELECT CASE
            WHEN substr(bytes,1,?)=CAST(? AS BLOB) THEN 1
            WHEN substr(bytes,1,?)=CAST(? AS BLOB) THEN 0 END
            FROM saved_part WHERE owner=? AND part=0""",
            assistant.toByteArray().size, assistant, user.toByteArray().size, user, "body:$source").use { row ->
            check(row.moveToFirst() && !row.isNull(0)) { "Missing role header for a copied revision" }
            row.getInt(0) == 1
        }
    }
}

internal suspend fun ThreadTurnSnapshot.readRailPoints(numbers: List<Long>): List<RailPoint> = withContext(Dispatchers.IO) {
    require(numbers.size <= MAX_RAIL_MARKERS)
    val db = readConnection
    val fork = db.hasForkIndex()
    if (!fork && lastId == null) return@withContext emptyList()
    numbers.distinct().mapNotNull { n ->
        ensureActive()
        val rows = if (fork) db.query("""SELECT f.number,f.turn,e.observed FROM chat_fork_turn f
            LEFT JOIN evt e ON e.eid=f.turn AND e.seq<=? WHERE f.number>=? AND $FORK_VISIBLE
            ORDER BY f.number LIMIT 1""", at, n)
        else db.query(NUMBERED_RAIL_POINT, n, requireNotNull(lastId), at)
        rows.use {
            if (it.moveToFirst()) RailPoint(it.getLong(0), it.getString(1),
                if (it.isNull(2)) null else it.getLong(2).takeIf { time -> time >= 0 }) else null
        }
    }.distinctBy { it.id }
}

internal const val NUMBERED_RAIL_POINT = """SELECT ordinal,eid,observed FROM evt WHERE kind='TURN' AND ifnull(parent,'')=''
    AND ordinal BETWEEN ? AND (SELECT ordinal FROM evt WHERE eid=?) AND seq<=? ORDER BY ordinal LIMIT 1"""
