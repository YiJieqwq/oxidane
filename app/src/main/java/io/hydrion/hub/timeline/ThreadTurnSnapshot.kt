package io.hydrion.hub.timeline

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseCorruptException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File

/** Read-only turn navigation for one explicitly supplied thread at one committed event sequence. */
internal class ThreadTurnSnapshot private constructor(
    // The existing card projection reads event details on this same read-only connection.
    internal val readConnection: SQLiteDatabase,
    val at: Long,
    val firstId: String?,
    val lastId: String?,
) : Closeable, TurnPageReader<EventHead> {
    companion object {
        suspend fun open(directory: File, expectedThread: String, readAt: Long? = null): ThreadTurnSnapshot {
            var connection: SQLiteDatabase? = null
            try {
                return withContext(Dispatchers.IO) {
                    val dir = ThreadDirectory.read(directory, expectedThread)
                    val db = SQLiteDatabase.openDatabase(File(dir.root, "timeline.db").path, null, SQLiteDatabase.OPEN_READONLY) {
                        // Prevent Android's default corruption handler from deleting this file on a read.
                        throw SQLiteDatabaseCorruptException("Cannot read the thread timeline")
                    }
                    connection = db
                    check(db.isReadOnly)
                    dir.verifyDatabase(db)
                    fromConnection(db, readAt)
                }
            } catch (error: Throwable) {
                // Includes cancellation while returning the open handle to the calling dispatcher.
                withContext(NonCancellable + Dispatchers.IO) { connection?.close() }
                throw error
            }
        }

        /** Caller transfers ownership of a connection already scoped to the requested thread. */
        internal fun fromConnection(db: SQLiteDatabase, readAt: Long?): ThreadTurnSnapshot {
            val latest = db.query("SELECT ifnull(max(seq),0) FROM evt").use { it.moveToFirst(); it.getLong(0) }
            val at = readAt ?: latest
            require(at in 0..latest) { "Invalid timeline watermark" }
            fun edge(order: String) = db.query("SELECT eid FROM evt WHERE kind='TURN' AND seq<=? ORDER BY seq $order LIMIT 1", at)
                .use { if (it.moveToFirst()) it.getString(0) else null }
            return ThreadTurnSnapshot(db, at, edge("ASC"), edge("DESC"))
        }
    }

    override fun cursorOf(turn: EventHead): Long = turn.seq

    /** Both directions return chronological display order. Cursor sequences are exclusive and local to this snapshot. */
    override suspend fun older(beforeCursor: Long, limit: Int): List<EventHead> = withContext(Dispatchers.IO) {
        readConnection.olderTurns(at, beforeCursor, limit).asReversed()
    }

    override suspend fun newer(afterCursor: Long, limit: Int): List<EventHead> = withContext(Dispatchers.IO) {
        require(limit in 1..128)
        readConnection.turnHeads("SELECT * FROM evt WHERE kind='TURN' AND seq>? AND seq<=? ORDER BY seq LIMIT ?", afterCursor, at, limit)
    }

    /** Bounded window ending at the named turn. A missing or later anchor returns an empty page. */
    override suspend fun windowAt(turnId: String, limit: Int): List<EventHead> = withContext(Dispatchers.IO) {
        require(limit in 1..128)
        val seq = readConnection.query("SELECT seq FROM evt WHERE eid=? AND kind='TURN' AND seq<=?", turnId, at)
            .use { if (it.moveToFirst()) it.getLong(0) else null } ?: return@withContext emptyList()
        readConnection.turnHeads(TURN_PAGE_SQL, seq, limit).asReversed()
    }

    override fun close() = readConnection.close()
}
