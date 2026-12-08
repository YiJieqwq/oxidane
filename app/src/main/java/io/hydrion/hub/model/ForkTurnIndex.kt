package io.hydrion.hub.model

import android.database.sqlite.SQLiteDatabase
import io.hydrion.hub.timeline.*

/** The event join is watermark-bounded; independent copies are visible until locally removed. */
internal const val FORK_VISIBLE = """(e.eid IS NOT NULL OR EXISTS(
    SELECT 1 FROM chat_revision r JOIN chat_fork_source c USING(source) WHERE r.turn_id=f.turn))"""

internal class ForkTurnIndex(private val db: SQLiteDatabase, private val at: Long) : TurnPageReader<TimelineTurn> {
    private fun turns(bound: Long, limit: Int, ascending: Boolean = false, inclusive: Boolean = false): List<TimelineTurn> {
        val order = if (ascending) "ASC" else "DESC"
        val comparison = if (ascending) ">" else if (inclusive) "<=" else "<"
        return db.query("""SELECT f.number AS fork_number,f.turn AS fork_id,e.* FROM chat_fork_turn f
            LEFT JOIN evt e ON e.eid=f.turn AND e.seq<=? WHERE f.number $comparison ? AND $FORK_VISIBLE
            ORDER BY f.number $order LIMIT ?""", at, bound, limit).use { rows ->
            buildList {
                while (rows.moveToNext()) add(TimelineTurn(rows.getString(1), rows.getLong(0),
                    if (rows.string("eid") == null) null else rows.head()))
            }
        }
    }

    override fun cursorOf(turn: TimelineTurn) = turn.cursor
    override suspend fun older(beforeCursor: Long, limit: Int) = turns(beforeCursor, limit).asReversed()
    override suspend fun newer(afterCursor: Long, limit: Int) = turns(afterCursor, limit, ascending = true)
    override suspend fun windowAt(turnId: String, limit: Int): List<TimelineTurn> {
        val number = db.query("SELECT number FROM chat_fork_turn WHERE turn=?", turnId).use {
            if (it.moveToFirst()) it.getLong(0) else null
        } ?: return emptyList()
        return turns(number, limit, inclusive = true).asReversed().takeIf { it.lastOrNull()?.id == turnId }.orEmpty()
    }

    fun first() = turns(0, 1, ascending = true).firstOrNull()
    fun last() = turns(Long.MAX_VALUE, 1, inclusive = true).firstOrNull()

    fun copiedSourceIds(turn: String): List<String> = db.query("""SELECT r.source FROM chat_revision r
        JOIN chat_fork_source c USING(source) WHERE r.turn_id=? ORDER BY r.position,r.version""", turn).use { rows ->
        buildList { while (rows.moveToNext()) add(rows.getString(0)) }
    }
}
