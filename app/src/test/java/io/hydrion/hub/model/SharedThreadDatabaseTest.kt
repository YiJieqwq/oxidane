package io.hydrion.hub.model

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import io.hydrion.hub.timeline.TURN_PAGE_SQL
import io.hydrion.hub.timeline.olderTurns
import io.hydrion.hub.timeline.query
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class SharedThreadDatabaseTest {
    @get:Rule val files = TemporaryFolder()
    private val rev = "c".repeat(64)
    private fun workspace() = SharedThreadDatabase(File(files.root, "threads.sqlite")).apply { initialize() }
    private fun SQLiteDatabase.turn(id: String, n: Int) =
        execSQL("INSERT INTO evt(eid,kind,turn,ordinal,observed,origin,data) VALUES(?,'TURN',?,?,17,'CLIENT','{}')",
            arrayOf<Any>(id, id, n))
    private fun SQLiteDatabase.count(sql: String) = query(sql).use { check(it.moveToFirst()); it.getInt(0) }

    @Test fun identityForeignKeysBodiesAndDeletesAreScopedIncludingOldOpenHandles() {
        val shared = workspace()
        val a = "same IDs, owner's thread"
        val b = "second"
        for (thread in listOf(a,b)) {
            shared.createThread(thread, rev)
            shared.database(thread).use { db ->
                db.transaction {
                    db.turn("same", 1)
                    db.execSQL("INSERT OR IGNORE INTO evt(eid,kind,turn,ordinal,observed,origin,data) VALUES('same','TURN','same',1,17,'CLIENT','{}')")
                    db.execSQL("INSERT INTO chat_source(source,event) VALUES('body','same')")
                    db.execSQL("INSERT INTO saved_part VALUES('body:body',0,?)", arrayOf(thread.toByteArray()))
                    db.execSQL("INSERT OR REPLACE INTO saved_part VALUES('body:body',0,?)", arrayOf("new-$thread".toByteArray()))
                }
                assertEquals(1, db.count("SELECT seq FROM evt"))
                assertEquals("new-$thread", db.query("SELECT bytes FROM saved_part").use { it.moveToFirst(); it.getBlob(0).decodeToString() })
            }
        }
        shared.database(a).use { db ->
            db.execSQL("DELETE FROM saved_part WHERE owner='body:body'")
            db.execSQL("UPDATE chat_source SET deleted=1 WHERE source='body'")
            db.turn("only-a", 2)
            assertTrue(db.enableSharedForkIndex())
            assertEquals(true, db.hasSharedForkIndex())
            assertEquals(1L, db.reserveForkTurn("copy:one"))
            assertEquals(1L, db.reserveForkTurn("copy:one"))
        }
        shared.database(b).use { db ->
            assertEquals(false, db.hasSharedForkIndex())
            assertEquals(0, db.count("SELECT deleted FROM chat_source"))
            assertEquals(1, db.count("SELECT count(*) FROM saved_part"))
            assertEquals(0, db.count("SELECT count(*) FROM evt WHERE eid='only-a'"))
            assertThrows(SQLiteException::class.java) {
                db.execSQL("INSERT INTO evt_alias VALUES('bad','only-a')")
            }
        }
        shared.database(a).use { stale ->
            assertEquals(1, stale.count("SELECT deleted FROM chat_source"))
            shared.removeThread(a)
            shared.createThread(a, rev)
            shared.database(a).use { it.turn("unrelated", 1) }
            assertEquals(0, stale.count("SELECT count(*) FROM evt"))
            assertThrows(SQLiteException::class.java) { stale.turn("late", 2) }
        }
        workspace().database(b,true).use { db ->
            assertEquals(1, db.count("SELECT count(*) FROM evt"))
            assertThrows(SQLiteException::class.java) { db.execSQL("DELETE FROM hub.s_evt") }
        }
    }

    @Test fun atomicRescopingAndIndexedPagingAcrossALargeUnrelatedThread() {
        val shared = workspace()
        shared.admin().use { db ->
            assertThrows(IllegalStateException::class.java) {
                db.transaction {
                    shared.createThread(db, "unpublished", rev)
                    shared.scope(db, "unpublished")
                    db.turn("will-rollback", 1)
                    error("Stop before publication")
                }
            }
            assertFalse(shared.contains(db, "unpublished"))
            db.transaction {
                for (id in listOf("old","long")) {
                    shared.createThread(db, id, rev)
                    shared.scope(db, id)
                    val turns = if (id == "old") 250 else 25000
                    db.execSQL("""INSERT INTO evt(eid,kind,turn,ordinal,observed,origin,data)
                        WITH RECURSIVE ns(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM ns WHERE i<?)
                        SELECT 'turn-'||i,'TURN','turn-'||i,i,i,'CLIENT','{}' FROM ns""", arrayOf(turns))
                }
            }
        }
        shared.database("old", true).use { db ->
            val page = db.olderTurns(250, Long.MAX_VALUE, 23)
            assertEquals((250L downTo 228L).toList(), page.map { it.seq })
            assertEquals(227L, db.olderTurns(250, page.last().seq, 2).first().seq)
            val details = db.query("EXPLAIN QUERY PLAN $TURN_PAGE_SQL", 250L, 23).use { c ->
                buildList { while (c.moveToNext()) add(c.getString(3)) }
            }
            assertTrue(details.toString(), details.any { it.contains("PRIMARY KEY") && it.contains("thread_id=?") &&
                it.contains("kind=?") && it.contains("seq<") })
        }
        shared.database("long", true).use { db ->
            assertEquals(25000L, db.olderTurns(25000, Long.MAX_VALUE, 1).single().seq)
        }
    }
}
