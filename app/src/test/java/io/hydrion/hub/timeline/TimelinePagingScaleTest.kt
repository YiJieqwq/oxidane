package io.hydrion.hub.timeline

import io.hydrion.hub.model.readRailPoints
import io.hydrion.hub.model.NUMBERED_RAIL_POINT
import android.database.sqlite.SQLiteDatabase
import io.hydrion.hub.timeline.TimelineFact as F
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class TimelinePagingScaleTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun emptyAndExtremeBoundsPreserveTheExclusiveCursorAndInclusiveWatermark() = runBlocking<Unit> {
        val root = File(temp.root, "edges")
        ThreadTimeline.create(temp.root, "edges", TimelineSettings("assistant", "fixture", "model")).use { store ->
            store.append(listOf(Observation("first", F.Turn, 0), Observation("second", F.Turn, 0)))
        }
        // Seed valid but impractical sequence numbers without appending billions of events.
        SQLiteDatabase.openDatabase(File(root, "timeline.db").path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            for (seq in listOf(Long.MAX_VALUE - 1, Long.MAX_VALUE)) {
                val id = "turn-$seq"
                db.execSQL("""INSERT INTO evt(seq,eid,kind,turn,ordinal,observed,origin,data)
                    VALUES(?,?,'TURN',?,?,0,'CLIENT','{}')""", arrayOf<Any>(seq, id, id, seq))
            }
        }
        ThreadTimeline.open(root).use { store ->
            for (watermark in listOf(Long.MIN_VALUE, -1L, 0L)) assertTrue(store.turns(watermark).isEmpty())
            for (cursor in listOf(Long.MIN_VALUE, -1L, 0L, 1L)) assertTrue(store.turns(Long.MAX_VALUE, cursor).isEmpty())
            assertEquals(listOf(1L), store.turns(at = 1, beforeSeq = 3).map { it.seq })
            assertEquals(listOf(1L), store.turns(at = 2, beforeSeq = 2).map { it.seq })
            assertEquals(listOf(2L, 1L), store.turns(at = Long.MAX_VALUE, beforeSeq = Long.MAX_VALUE - 1).map { it.seq })
            assertEquals(Long.MAX_VALUE - 1, store.turns(Long.MAX_VALUE, limit = 1).single().seq)
        }
    }

    @Test fun readOnlySnapshotsCheckTheThreadAndNeverCreateOrRepairAStore() = runBlocking<Unit> {
        val settings = TimelineSettings("assistant", "fixture", "model")
        val a = File(temp.root, "a")
        val b = File(temp.root, "b")
        val missing = File(temp.root, "missing")
        assertThrows(java.io.IOException::class.java) { runBlocking { ThreadTurnSnapshot.open(missing, "missing") } }
        assertFalse(missing.exists())

        ThreadTimeline.create(temp.root, "b", settings).use {
            it.append(listOf(Observation("shared-id", F.Turn, 200)))
        }
        ThreadTimeline.create(temp.root, "a", settings).use { writer ->
            ThreadTurnSnapshot.open(a, "a").use { empty ->
                assertTrue(empty.readConnection.isReadOnly)
                assertNull(empty.firstId)
                assertNull(empty.lastId)
                writer.append(listOf(Observation("shared-id", F.Turn, 100)))
                assertTrue(empty.newer(0, 10).isEmpty())
            }
        }
        ThreadTurnSnapshot.open(a, "a").use { first ->
            ThreadTurnSnapshot.open(b, "b").use { second ->
                assertEquals(100L, first.windowAt("shared-id", 1).single().observedAtMs)
                assertEquals(200L, second.windowAt("shared-id", 1).single().observedAtMs)
            }
        }
        assertThrows(IllegalArgumentException::class.java) { runBlocking { ThreadTurnSnapshot.open(b, "a") } }
        assertThrows(IllegalArgumentException::class.java) { runBlocking { ThreadTurnSnapshot.open(a, "a", 2) } }

        // An unreadable synthetic store remains available for inspection. Opening it must never repair or delete it.
        val file = File(b, "timeline.db")
        val damaged = ByteArray(4096) { 42 }
        file.writeBytes(damaged)
        assertThrows(android.database.sqlite.SQLiteException::class.java) { runBlocking { ThreadTurnSnapshot.open(b, "b") } }
        assertArrayEquals(damaged, file.readBytes())
    }

    // Android's query API does not expose VM-step counts. This optional host probe uses the same
    // committed native SQLite fixture, SQL, string bindings and expected rows as the store reader.
    private fun measureFrozenPage(dbFile: File, at: Long, expected: List<EventHead>): Long? {
        val python = System.getenv("HYDRION_TIMELINE_PYTHON") ?: return null
        val script = requireNotNull(javaClass.getResourceAsStream("/timeline/turn_page_work.py")).bufferedReader().use { it.readText() }
        val process = ProcessBuilder(python, "-c", script, dbFile.absolutePath, TURN_PAGE_SQL, at.toString(),
            expected.joinToString(",") { it.seq.toString() }).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().use { it.readText().trim() }
        assertEquals(output, 0, process.waitFor())
        println(output)
        return output.substringAfter("current_steps=").toLong()
    }

    @Test fun coldPageAndEarlierAnchorOnFiftyThousandMessages() = runBlocking<Unit> {
        assumeTrue("Opt-in native SQLite scale fixture", System.getenv("HYDRION_TIMELINE_SCALE") == "true")
        val root = temp.root
        val config = TimelineSettings("assistant", "fixture", "model")
        val dir = File(root, "scale")
        val dbFile = File(dir, "timeline.db")
        var early = 0L
        lateinit var frozen: List<EventHead>
        var initialSteps: Long? = null
        ThreadTimeline.create(root, "scale", config).use { store ->
            for (batch in 0 until 100) {
                val rows = buildList {
                    for (i in batch * 250 + 1..(batch + 1) * 250) {
                        fun fact(id: String, f: F) = Observation(id, f, i.toLong())
                        add(fact("t$i", F.Turn))
                        add(fact("g$i", F.Generation("t$i")))
                        add(fact("u$i", F.Input("g$i", "Question $i")))
                        add(fact("a$i", F.Attempt("g$i")))
                        add(fact("q$i", F.Request("g$i")))
                        add(fact("s$i", F.Dispatch("q$i", "a$i", store.initialSettings,
                            listOf(InputSlice("u$i", "Question $i")))))
                        add(fact("r$i", F.Response("s$i", "reply-$i")))
                        add(fact("b$i", F.ItemBegin("r$i", "text", "u$i", ItemType.TEXT)))
                        add(fact("e$i", F.ItemEnd("r$i", "text", Outcome.COMPLETED, i.toLong(), "Answer $i")))
                    }
                }
                store.append(rows)
                if (batch == 0) {
                    early = store.watermark()
                    frozen = ThreadTurnSnapshot.open(dir, "scale", early).use { snapshot ->
                        snapshot.turnPage(TurnWindow.Before(Long.MAX_VALUE), 23).asReversed()
                    }
                    assertEquals(store.turns(early, limit = 23), frozen)
                    assertEquals((250L downTo 228L).toList(), frozen.map { it.number })
                    initialSteps = measureFrozenPage(dbFile, early, frozen)
                }
            }
        }
        ThreadTimeline.open(dir).use { reopened ->
            val end = reopened.watermark()
            assertEquals(225_000L, end)
            ThreadTurnSnapshot.open(dir, "scale", end).use { snapshot ->
                val middle = snapshot.turnPage(TurnWindow.Around("t12500"), 23)
                assertEquals((12_500L..12_522L).toList(), middle.map { it.number })
                val points = snapshot.readRailPoints(listOf(1, 12_500, 25_000))
                assertEquals(listOf("t1", "t12500", "t25000"), points.map { it.id })
                assertEquals(listOf(1L, 12_500L, 25_000L), points.map { it.time })
                val plan = snapshot.readConnection.query("EXPLAIN QUERY PLAN " + NUMBERED_RAIL_POINT, 12_500L, "t25000", end).use {
                    check(it.moveToFirst()); it.getString(3)
                }
                assertTrue(plan, "SEARCH" in plan && "numbered" in plan)
            }
            val oldPage = ThreadTurnSnapshot.open(dir, "scale", early).use { snapshot ->
                assertEquals("t1", snapshot.firstId)
                assertEquals("t250", snapshot.lastId)
                assertEquals(listOf("t1", "t250"), snapshot.readRailPoints(listOf(1, 250, 251, 25_000)).map { it.id })
                val page = snapshot.turnPage(TurnWindow.Before(Long.MAX_VALUE), 23)
                assertEquals(page, snapshot.windowAt("t250", 23))
                assertEquals(page, snapshot.turnPage(TurnWindow.Around("t251"), 23))
                val older = snapshot.turnPage(TurnWindow.Before(page.first().seq), 23)
                assertEquals((205L..227L).toList(), older.map { it.number })
                assertEquals(page, snapshot.turnPage(TurnWindow.After(older.last().seq), 23))
                assertTrue(snapshot.windowAt("t251", 23).isEmpty())
                page.asReversed()
            }
            assertEquals(frozen, oldPage)
            val next = reopened.turns(early, beforeSeq = oldPage.last().seq, limit = 23)
            assertEquals((227L downTo 205L).toList(), next.map { it.number })
            assertTrue((oldPage + next).all { it.seq <= early })
            initialSteps?.let { before ->
                val after = requireNotNull(measureFrozenPage(dbFile, early, oldPage))
                assertEquals("Frozen-page VM work changed after appending 24,750 turns", before, after)
            }
            val first = reopened.turns(end, limit = 23)
            assertEquals((25_000L downTo 24_978L).toList(), first.map { it.number })
            val anchor = first.last().seq
            reopened.append(listOf(Observation("new-version", F.Generation("t24978"), end),
                Observation("extra", F.Turn, end)))
            val older = reopened.turns(end, beforeSeq = anchor, limit = 23)
            assertEquals((24_977L downTo 24_955L).toList(), older.map { it.number })
            assertEquals(first, reopened.turns(end, limit = 23))
            assertEquals("t250", reopened.turns(early, limit = 1).single().id)
            assertEquals(listOf("Question 24978", "Answer 24978"), reopened.chat("g24978", end).map { it.text })
            assertEquals("g24978", reopened.selectedGeneration("t24978", end))
            assertEquals("new-version", reopened.selectedGeneration("t24978", reopened.watermark()))
        }
        SQLiteDatabase.openDatabase(File(dir, "timeline.db").path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            fun plan(sql: String, vararg args: Any) = db.query("EXPLAIN QUERY PLAN $sql", *args).use { rows ->
                buildString { while (rows.moveToNext()) appendLine(rows.getString(3)) }
            }
            val turnPlan = plan(TURN_PAGE_SQL, early, 23)
            assertTrue(turnPlan, turnPlan.contains("settings_changes") && turnPlan.contains("seq<"))
            for (detail in listOf(turnPlan, plan(CHAT_PAGE_SQL, "g24978", 0, 225_000, 23))) {
                assertTrue(detail, detail.contains("SEARCH") && detail.contains("INDEX"))
                assertFalse(detail, detail.contains("SCAN evt") || detail.contains("TEMP B-TREE"))
            }
        }
    }
}
