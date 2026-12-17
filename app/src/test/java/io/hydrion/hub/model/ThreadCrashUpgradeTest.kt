package io.hydrion.hub.model

import android.database.sqlite.SQLiteDatabase
import io.hydrion.hub.timeline.ThreadDirectory
import io.hydrion.hub.timeline.TimelineSettings
import io.hydrion.hub.timeline.digest
import io.hydrion.hub.timeline.query
import java.io.File
import java.util.zip.ZipInputStream
import org.json.JSONArray
import org.json.JSONObject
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
class ThreadCrashUpgradeTest {
    @get:Rule val tmp = TemporaryFolder()
    private val id = "synthetic-crash-v65"
    private val nonce = "12345678-0000-4000-8000-000000000065"

    private fun folder(root: File, thread: String = id) = File(root, digest(thread.toByteArray(Charsets.UTF_8)))
    private fun create(root: File, thread: String = id) =
        ThreadDirectory.create(root, thread, TimelineSettings("default", null, null), folder(root, thread).name)

    private fun index(vararg ids: String) = JSONObject().put("settings", encodeWorkspace(SavedWorkspace()))
        .put("threads", JSONArray(ids.map { JSONObject().put("id", it).put("collection", "history") }))

    private fun decision(index: JSONObject, removed: List<String> = emptyList()) = JSONObject()
        .put("transaction", nonce).put("index", index).put("writes", JSONArray(listOf(id))).put("removed", JSONArray(removed))

    private fun prepared(thread: String = id): JSONObject {
        val draft = Message("unsaved", Role.User, text = "prepared only", createdAt = 15)
        val row = JSONObject().put("source", draft.sourceId).put("slot", draft.id).put("position", 0)
            .put("version", 0).put("selected", 1).put("turn", draft.chatTurnId()).put("body", writeMessage(draft))
        return JSONObject().put("transaction", nonce).put("thread", writeConversation(Conversation(id = thread, title = "prepared", updatedAt = 15)))
            .put("changes", JSONArray().put(row)).put("removed", JSONArray()).put("observed", 15)
    }

    // capture.py used real SQLite writers terminated via os._exit(65). The rollback contains
    // flushed, uncommitted main pages. The WAL has a committed transaction and no SHM.
    private fun crashFixture(root: File, capture: String, suffix: String) {
        val target = create(root).root
        val expected = setOf("timeline.db", "timeline.db$suffix")
        val seen = mutableSetOf<String>()
        val input = requireNotNull(javaClass.getResourceAsStream("/thread-upgrade/$capture.zip"))
        ZipInputStream(input).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                require(entry.name in expected && seen.add(entry.name))
                File(target, entry.name).outputStream().use { zip.copyTo(it) }
                zip.closeEntry()
            }
        }
        assertEquals(expected, seen)
        File(root, "index.json").writeText(index(id).toString())
    }

    private fun inventory(root: File): Map<String, String> =
        root.walkTopDown().onEnter { it != File(root, "shared-v1") }.filter { it != root }.associate {
            it.relativeTo(root).invariantSeparatorsPath to if (it.isDirectory) "<directory>" else digest(it.readBytes())
        }

    private fun SQLiteDatabase.values(sql: String): List<String> = query(sql).use { cursor ->
        buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }
    }

    private fun assertFacts(store: ThreadChatStore, title: String, endedAt: Long) {
        val workspace = store.load()
        val thread = workspace.history.single()
        assertEquals(id, thread.id)
        assertEquals(title, thread.title)
        assertEquals(listOf("synthetic prompt", "synthetic answer"), thread.messages.map { it.text })
        assertEquals(mapOf(id to Draft("committed draft")), workspace.drafts)
        store.database(id).use { db ->
            assertEquals(listOf("turn", "source:prompt", "source:answer", "request", "end", "source:removed", "delete"),
                db.values("SELECT eid FROM evt ORDER BY seq"))
            assertEquals(listOf("source:answer"), db.values("SELECT parent FROM evt WHERE kind='REQUEST'"))
            assertEquals(listOf("prompt"), db.values("SELECT source FROM chat_input_ref WHERE request='request'"))
            assertEquals(listOf("source:answer"), db.values("SELECT parent FROM evt WHERE kind='ENTITY_END'"))
            assertEquals(listOf(endedAt.toString()), db.values("SELECT observed FROM evt WHERE eid='end'"))
            assertEquals("COMPLETED", JSONObject(db.values("SELECT data FROM evt WHERE eid='end'").single()).getString("outcome"))
            assertEquals(listOf("source:removed"), db.values("SELECT parent FROM evt WHERE kind='VERSION_DELETED'"))
            assertEquals(listOf("removed"), db.values("SELECT source FROM chat_source WHERE deleted=1"))
            assertNull(db.readOptionalJson("body:removed"))
            assertTrue(db.values("SELECT owner FROM saved_part WHERE owner LIKE 'uncommitted-spill-%'").isEmpty())
        }
    }

    private fun reopen(root: File, check: (ThreadChatStore) -> Unit) {
        val originals = inventory(root)
        repeat(2) {
            check(ThreadChatStore(root, "process-$it"))
            assertEquals(originals, inventory(root))
        }
        // No cache, legacy sidecar or old publication lock is available at this new path.
        val cold = tmp.newFolder()
        assertTrue(File(root, "shared-v1").copyRecursively(File(cold, "shared-v1")))
        check(ThreadChatStore(cold, "cold"))
        assertEquals(originals, inventory(root))
    }

    private fun rejectRepeatedly(root: File) {
        val originals = inventory(root)
        for (path in listOf(root, File(tmp.newFolder(), "cold").also { assertTrue(root.copyRecursively(it)) })) {
            repeat(2) {
                assertTrue(runCatching { ThreadChatStore(path).load() }.isFailure)
                assertFalse(File(path, "shared-v1").exists())
                assertEquals(originals, inventory(path))
            }
        }
    }

    @Test fun hotRollbackRevertsFlushedUncommittedPagesOnCopyAndPreservesAllSourceBytes() {
        val root = tmp.newFolder()
        crashFixture(root, "hot-rollback", "-journal")
        val main = File(folder(root), "timeline.db")
        val journal = File(folder(root), "timeline.db-journal")
        assertArrayEquals(byteArrayOf(0xd9.toByte(), 0xd5.toByte(), 5, 0xf9.toByte(), 0x20, 0xa1.toByte(), 0x63, 0xd7.toByte()),
            journal.readBytes().copyOf(8))
        val missingJournal = File(tmp.newFolder(), "timeline.db")
        main.copyTo(missingJournal)
        // Inspect only a disposable copy. Throwing the journal away must not pass for recovery.
        val unrecovered = runCatching {
            openDb(missingJournal, false).use { it.readChat(id).first.title to it.values("SELECT eid FROM evt WHERE eid='delete'") }
        }.getOrNull()
        assertNotEquals("committed" to listOf("delete"), unrecovered)
        reopen(root) { assertFacts(it, "committed", 50) }
    }

    @Test fun committedWalWithoutShmSurvivesAndNeverCreatesShmInTheOriginal() {
        val root = tmp.newFolder()
        crashFixture(root, "uncheckpointed-wal", "-wal")
        assertFalse(File(folder(root), "timeline.db-shm").exists())
        val missingWal = File(tmp.newFolder(), "timeline.db")
        File(folder(root), "timeline.db").copyTo(missingWal)
        openDb(missingWal, false).use {
            assertEquals("committed", it.readChat(id).first.title)
            assertEquals(listOf("50"), it.values("SELECT observed FROM evt WHERE eid='end'"))
        }
        reopen(root) { assertFacts(it, "committed in WAL", 55) }
        assertFalse(File(folder(root), "timeline.db-shm").exists())
    }

    @Test fun interruptedFirstPrepareCannotPublishADirectoryDeltaOrPartlyWrittenCommit() {
        for (cut in listOf("created", "writing-delta", "prepared", "writing-decision")) {
            val root = tmp.newFolder(cut)
            val dir = create(root).root
            val next = File(dir, "next-$nonce.json")
            when (cut) {
                "writing-delta" -> File(dir, next.name + ".writing").writeText("{")
                "prepared", "writing-decision" -> next.writeText(prepared().toString())
            }
            if (cut == "writing-decision") File(root, "commit.json.writing").writeText(decision(index(id)).toString())
            reopen(root) { assertEquals("cut=$cut", SavedWorkspace(), it.load()) }
        }
    }

    @Test fun alreadyPublishedIndexAndAppliedMarkerCanSurviveInterruptedCleanup() {
        val root = tmp.newFolder()
        crashFixture(root, "hot-rollback", "-journal")
        val dead = "previously-removed"
        create(root, dead)
        val published = index(id)
        // v65 already applied this delta, deleted next and renamed its index; cleanup has yet
        // to remove the retired directory and commit.json.
        openDb(File(folder(root), "timeline.db"), false).use { it.writeJson("applied", JSONObject().put("transaction", nonce)) }
        File(root, "commit.json").writeText(decision(published, listOf(dead)).toString())
        assertFalse(File(folder(root), "next-$nonce.json").exists())
        reopen(root) { store ->
            assertFacts(store, "committed", 50)
            assertNull(store.snapshot(dead))
            store.database(id).use { assertEquals(nonce, it.readJson("applied").getString("transaction")) }
        }
    }

    @Test fun publishedHistoryWithMissingOrCorruptCatalogCannotMasqueradeAsAFirstPrepare() {
        for (damage in listOf("missing", "invalid-index", "incomplete-index", "invalid-decision")) {
            val root = tmp.newFolder(damage)
            crashFixture(root, "hot-rollback", "-journal")
            File(folder(root), "next-$nonce.json").writeText(prepared().toString())
            when (damage) {
                "missing" -> assertTrue(File(root, "index.json").delete())
                "invalid-index" -> File(root, "index.json").writeText("{")
                "incomplete-index" -> File(root, "index.json").writeText(index().toString())
                "invalid-decision" -> File(root, "commit.json").writeText("{")
            }
            rejectRepeatedly(root)
        }
    }
}
