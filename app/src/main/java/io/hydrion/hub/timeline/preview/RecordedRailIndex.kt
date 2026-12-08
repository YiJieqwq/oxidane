package io.hydrion.hub.timeline.preview

import io.hydrion.hub.model.FORK_VISIBLE
import io.hydrion.hub.model.ThreadChatStore
import io.hydrion.hub.model.hasForkIndex
import io.hydrion.hub.timeline.Outcome
import io.hydrion.hub.timeline.ThreadTurnSnapshot
import io.hydrion.hub.timeline.query
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal data class RailPoint(val number: Long, val id: String, val time: Long?)

// Read only navigation metadata. The numbered index seeks across an ordinary thread; a branch
// seeks its private ordinal index and skips retired copies. Neither path walks OFFSET rows.
internal class RecordedRailIndex(private val store: ThreadChatStore, private val thread: String) {
    suspend fun point(at: Long, number: Long): RailPoint? = withContext(Dispatchers.IO) {
        store.snapshot(thread, at)?.use { it.readRailPoints(listOf(number)).singleOrNull() }
    }

    suspend fun landmarks(at: Long, numbers: List<Long>): List<RailLandmark> = withContext(Dispatchers.IO) {
        store.snapshot(thread, at)?.use { snapshot ->
            snapshot.readRailPoints(numbers).map { point ->
                ensureActive()
                // An undispatched fork copy has no local terminal. Only the selected, published
                // generation can supply a completed marker. No message or request body is read.
                val complete = snapshot.readConnection.query("""SELECT terminal.data FROM chat_revision r
                    JOIN evt g ON g.eid='source:'||r.source AND g.kind='GENERATION' AND g.seq<=?
                    LEFT JOIN evt terminal ON terminal.kind='ENTITY_END' AND terminal.parent=g.eid AND terminal.seq<=?
                    WHERE r.turn_id=? AND r.selected=1 ORDER BY g.seq DESC,terminal.seq DESC LIMIT 1""",
                    at, at, point.id).use { row ->
                    row.moveToFirst() && !row.isNull(0) && JSONObject(row.getString(0)).optString("outcome") == Outcome.COMPLETED.name
                }
                RailLandmark(point, complete)
            }
        }.orEmpty()
    }
}

internal data class RailLandmark(val point: RailPoint, val complete: Boolean)
internal const val MAX_RAIL_MARKERS = 256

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
