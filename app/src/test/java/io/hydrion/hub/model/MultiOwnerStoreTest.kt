package io.hydrion.hub.model

import android.database.sqlite.SQLiteDatabase
import android.os.Looper
import io.hydrion.hub.timeline.Outcome
import io.hydrion.hub.timeline.query
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class MultiOwnerStoreTest {
    @get:Rule val temp = TemporaryFolder()
    private val question = Message(id = "question", role = Role.User, text = "Synthetic question")
    private val answer = Message(id = "reply", sourceId = "source-v1", role = Role.Assistant,
        replyTo = question.id, promptSourceId = question.sourceId, text = "Recorded prefix", status = Generation.Generating)
    private val thread = Conversation(id = "reused-thread", messages = listOf(question, answer))
    private val portable = answer.endUnanswered(Generation.Stopped)
    private val savedDraft = Draft("Draft in the exported thread")
    private val expired = answer.copy(text = "Later text from the deleted instance")

    private inner class Fixture(root: File) {
        val original = ThreadChatStore(root, "one-process")
        val manager = ThreadChatStore(root, original.processId)
        val changes = HistoryChanges()
        var duringFlush: suspend () -> Unit = {}
        val dispatch by lazy {
            ChatDispatch(original, thread.id, answer) { duringFlush(); true }.also { it.inputs = listOf(question) }
        }
        private val managerChanges = HistoryChanges()
        private val transfer = ThreadTransfer(RuntimeEnvironment.getApplication(), manager)
        val archive = File(temp.root, "one.hydrion")
        private lateinit var expectedFacts: List<List<String?>>
        private lateinit var initialInstance: String

        private fun instance(): String = manager.database(thread.id).use { db ->
            db.query("SELECT instance FROM hub.thread_registry WHERE thread_id=?", thread.id).use {
                assertTrue(it.moveToFirst())
                it.getString(0)
            }
        }

        private fun facts(store: ThreadChatStore = manager) = store.database(thread.id).use { db ->
            db.query("SELECT seq,eid,kind,parent,gen,clock_run,origin,data FROM evt ORDER BY seq").use { rows ->
                buildList { while (rows.moveToNext()) add(List(rows.columnCount) { i -> if (rows.isNull(i)) null else rows.getString(i) }) }
            }
        }

        suspend fun prepare(): String {
            val live = SavedWorkspace(history = listOf(thread), drafts = mapOf(thread.id to savedDraft))
            check(original.write(changes.full(live)))
            val request = dispatch.beforeWrite()
            initialInstance = instance()
            expectedFacts = facts()
            assertEquals(listOf(request), expectedFacts.filter { it[2] == "REQUEST" }.map { it[1] })
            assertFalse(expectedFacts.any { it[2] == "REQUEST_WRITTEN" || it[2] == "ENTITY_END" })

            // Preserve the actual generated request ID and process. Only the isolated fixture
            // copy has a stopped projection; the live editor never stops or reopens its source.
            val frozenRoot = temp.newFolder("frozen")
            val src = File(original.root, sharedStoreFolder)
            val dst = File(frozenRoot, sharedStoreFolder).apply { check(mkdir()) }
            check(File(src, "files").copyRecursively(File(dst, "files")))
            SQLiteDatabase.openDatabase(File(src, "threads.sqlite").path, null, SQLiteDatabase.OPEN_READWRITE).use {
                it.execSQL("VACUUM INTO ?", arrayOf(File(dst, "threads.sqlite").absolutePath))
            }
            val frozen = ThreadChatStore(frozenRoot, original.processId)
            frozen.thread(thread.id) { db -> db.replaceRecord("body:" + portable.sourceId, writeMessage(portable)) }
            ThreadTransfer(RuntimeEnvironment.getApplication(), frozen).export(thread.id, archive)
            check(original.write(changes.full(live.copy(drafts = emptyMap()))))
            assertEquals(answer, manager.load().history.single().messages.last())
            assertEquals(initialInstance, instance())
            return request
        }

        suspend fun reinstall() {
            check(manager.write(managerChanges.full(SavedWorkspace())))
            assertTrue(manager.load().history.isEmpty())
            val (restored, draft) = transfer.importThread(archive)
            assertEquals(thread.id, restored.id)
            assertEquals(savedDraft, draft)
            assertNotEquals(initialInstance, instance())
            verifyPortable()
        }

        fun verifyPortable(store: ThreadChatStore = manager) {
            val reopened = store.load()
            assertEquals(listOf(question, portable), reopened.history.single().messages)
            assertEquals(savedDraft, reopened.drafts[thread.id])
            assertEquals(expectedFacts, facts(store))
        }
    }

    @Test fun oldReceiptTerminalAndCheckpointCannotWriteThroughAReimportedLogicalId() = runBlocking {
        val f = Fixture(temp.newFolder())
        val request = f.prepare()
        f.reinstall()

        // The imported REQUEST has the same ID, source and process identity as this old callback.
        f.dispatch.written(request)
        f.verifyPortable()
        f.dispatch.ownerClosed(expired.endUnanswered(Generation.Stopped))
        f.original.flushOwnerEnds()
        f.verifyPortable()

        // This older editor produces the checkpoint *after* the import, so a global sequence
        // comparison alone cannot distinguish its obsolete base from the imported instance.
        f.original.write(requireNotNull(f.changes.checkpoint(thread.id, expired)))
        f.verifyPortable()
    }

    @Test fun reimportingOnTheOriginalEditorRejectsItsQueuedWritesAndAcceptsNewEdits() = runBlocking {
        val f = Fixture(temp.newFolder())
        f.prepare()
        val editor = f.manager
        val oldInstance = checkNotNull(editor.editorInstance(thread.id))
        val other = Conversation(id = "other-thread", messages = listOf(question))
        val changes = HistoryChanges()
        val seen = editor.load().let { it.copy(history = it.history + other, drafts = mapOf(other.id to Draft("Before"))) }
        assertTrue(editor.write(changes.full(seen)))
        val staleFull = changes.full(seen.copy(history = listOf(thread.copy(pinned = true), other)))
        val queued = checkNotNull(changes.checkpoint(thread.id, expired))

        val peer = ThreadChatStore(editor.root, editor.processId)
        val peerDraft = Draft("Peer's newer draft")
        val beforeDelete = peer.load()
        assertTrue(peer.write(HistoryChanges().full(beforeDelete.copy(history = listOf(other), drafts = mapOf(other.id to peerDraft)))))
        val (restored, draft) = ThreadTransfer(RuntimeEnvironment.getApplication(), editor).importThread(f.archive)
        assertNotEquals(oldInstance, checkNotNull(editor.editorInstance(thread.id)))
        assertEquals(listOf(question, portable), restored.messages)
        assertEquals(savedDraft, draft)
        fun verify(expected: Conversation, expectedDraft: Draft) {
            val disk = peer.load()
            assertEquals(2, disk.history.size)
            assertEquals(mapOf(thread.id to expected, other.id to other), disk.history.associateBy { it.id })
            assertEquals(mapOf(thread.id to expectedDraft, other.id to peerDraft), disk.drafts)
        }
        assertFalse(editor.write(staleFull))
        assertFalse(editor.write(queued))
        // Its queue order is new, but this checkpoint still carries the pre-import full base.
        assertFalse(editor.write(checkNotNull(changes.checkpoint(thread.id, expired))))
        verify(restored, savedDraft)

        val renamed = restored.copy(title = "Edited after import")
        val editedDraft = Draft("New replacement draft")
        val merged = seen.copy(history = listOf(renamed, other), drafts = seen.drafts + (thread.id to editedDraft))
        assertTrue(editor.write(changes.full(merged)))
        verify(renamed, editedDraft)
    }

    @Test fun oldExportHandleCannotExportAReimportedThread() = runBlocking {
        val f = Fixture(temp.newFolder())
        f.prepare()
        // Both instances are exportable. The old selection has a different final reply and no draft.
        f.changes.recordTerminal(requireNotNull(f.dispatch.observeTerminal(Outcome.CANCELLED)))
        val oldThread = thread.copy(messages = listOf(question, portable.copy(text = "Stopped in the original window")))
        val oldSelection = SavedWorkspace(history = listOf(oldThread))
        assertTrue(f.original.write(f.changes.full(oldSelection)))
        f.reinstall()

        fun transfer(store: ThreadChatStore) = ThreadTransfer(RuntimeEnvironment.getApplication(), store)
        val rejected = File(temp.root, "stale-export.zip")
        val failure = runCatching { transfer(f.original).export(thread.id, rejected) }.exceptionOrNull()
        assertTrue("Expected an instance conflict for the old export handle, got $failure", failure is IllegalStateException)
        assertFalse(rejected.exists())

        val output = File(temp.root, "current-export.zip")
        transfer(f.manager).export(thread.id, output)
        val reopened = ThreadChatStore(temp.newFolder("roundtrip"), f.manager.processId)
        transfer(reopened).importThread(output)
        f.verifyPortable(reopened)
    }

    @Test fun oldWholeBackupUndoCannotRemoveAnIdenticalReimportWithItsOwnRequestHistory() = runBlocking {
        val f = Fixture(temp.newFolder("package-origin"))
        f.prepare()
        val root = temp.newFolder("backup-workspace")
        val owner = ThreadChatStore(root, f.original.processId)
        val before = owner.load()
        val incoming = SavedWorkspace(history = listOf(thread.copy(messages = listOf(question, portable))),
            drafts = mapOf(thread.id to savedDraft))
        val preview = mergeBackup(before, incoming)
        owner.prepareReplacement(preview, expected = before).use { it.commit() }
        assertEquals(preview, owner.load())
        val oldInstance = checkNotNull(owner.editorInstance(thread.id))
        owner.database(thread.id).use { db ->
            db.query("SELECT 1 FROM evt WHERE kind='REQUEST'").use { assertFalse(it.moveToFirst()) }
        }

        val peer = ThreadChatStore(root, owner.processId)
        assertEquals(preview, peer.load())
        assertTrue(peer.write(HistoryChanges().full(before)))
        ThreadTransfer(RuntimeEnvironment.getApplication(), peer).importThread(f.archive)
        assertNotEquals(oldInstance, peer.editorInstance(thread.id))
        assertEquals(preview, peer.load())
        f.verifyPortable(peer)

        assertTrue(owner.write(HistoryChanges().full(preview)))
        assertThrows(IllegalStateException::class.java) {
            owner.prepareReplacement(before, expected = preview).use { it.commit() }
        }
        f.verifyPortable(ThreadChatStore(root, owner.processId))
    }

    @Test fun independentWritersKeepTheirOwnOrderWhenSavingTwoExistingThreads() {
        val root = temp.newFolder()
        val first = thread.copy(id = "first", messages = listOf(question))
        val second = first.copy(id = "second")
        val seed = ThreadChatStore(root)
        assertTrue(seed.write(HistoryChanges().full(SavedWorkspace(history = listOf(first, second)))))

        val a = ThreadChatStore(root)
        val b = ThreadChatStore(root)
        val seenA = a.load()
        val seenB = b.load()
        val changesA = HistoryChanges()
        val changesB = HistoryChanges()
        fun batch(changes: HistoryChanges, seen: SavedWorkspace, id: String, text: String) =
            changes.full(seen.copy(drafts = mapOf(id to Draft(text))))
        val a1 = batch(changesA, seenA, first.id, "A1")
        val b1 = batch(changesB, seenB, second.id, "B1")
        val b2 = batch(changesB, seenB, second.id, "B2")
        val a2 = batch(changesA, seenA, first.id, "A2")

        assertTrue(b.write(b1))
        assertTrue(a.write(a1)) // Older absolute order from an independent writer still commits.
        assertEquals(mapOf(first.id to Draft("A1"), second.id to Draft("B1")), seed.load().drafts)
        assertTrue(a.write(a2))
        assertTrue(b.write(b2)) // Same interleave in the other direction.
        a.write(a1)
        b.write(b1)
        val disk = seed.load()
        assertEquals(setOf(first.id, second.id), disk.history.map { it.id }.toSet())
        assertEquals(mapOf(first.id to Draft("A2"), second.id to Draft("B2")), disk.drafts)
    }

    @Test fun followupWaitingForItsFlushCannotDispatchAgainstTheReplacementInstance() = runBlocking {
        val f = Fixture(temp.newFolder())
        f.prepare()
        val atFlush = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        f.duringFlush = { atFlush.complete(Unit); release.await() }
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { runCatching { f.dispatch.beforeWrite() } }
        try {
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue("Follow-up must be waiting before its write declaration", atFlush.isCompleted)
            f.reinstall()
        } finally {
            release.complete(Unit)
            shadowOf(Looper.getMainLooper()).idle()
        }
        assertTrue("Giving the sender a request ID would let it send on the obsolete thread", waiting.await().isFailure)
        f.verifyPortable()
    }
}
