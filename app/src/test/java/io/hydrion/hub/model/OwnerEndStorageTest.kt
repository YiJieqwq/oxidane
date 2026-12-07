package io.hydrion.hub.model

import android.database.sqlite.SQLiteException
import io.hydrion.hub.timeline.query
import kotlinx.coroutines.runBlocking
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
class OwnerEndStorageTest {
    @get:Rule val temp = TemporaryFolder()
    private val prompt = Message(id = "question", role = Role.User, text = "Fixture question")
    private val prefix = Message(id = "answer", sourceId = "revision", role = Role.Assistant,
        status = Generation.Generating, text = "Prefix", replyTo = prompt.id, promptSourceId = prompt.sourceId)
    private val final = prefix.copy(status = Generation.Stopped, text = "Prefix plus the latest observed text")

    private fun chat(id: String, user: Message = prompt, reply: Message = prefix) =
        Conversation(id = id, messages = listOf(user, reply))

    private suspend fun dispatch(store: ThreadChatStore, chat: Conversation): ChatDispatch {
        val owner = ChatDispatch(store, chat.id, chat.messages.last()) { true }
        owner.inputs = listOf(chat.messages.first())
        owner.written(owner.beforeWrite())
        return owner
    }

    private fun ends(store: ThreadChatStore, id: String): List<Pair<String, String>> = store.database(id).use { db ->
        db.query("SELECT parent,data FROM evt WHERE kind='ENTITY_END' ORDER BY seq").use { rows -> buildList {
            while (rows.moveToNext()) add(rows.getString(0) to JSONObject(rows.getString(1)).getString("outcome"))
        } }
    }

    @Test fun ownerTailSurvivesAnOlderCheckpointAndANewerSaveFromAStaleStoppedProjection() = runBlocking {
        val root = temp.newFolder()
        val a = ThreadChatStore(root, "same-process")
        val b = ThreadChatStore(root, a.processId)
        val first = chat("A")
        val second = chat("B")
        val changes = HistoryChanges()
        assertTrue(a.write(changes.full(SavedWorkspace(history = listOf(first, second)))))
        val recorder = dispatch(a, first)
        val otherRecorder = dispatch(b, second)
        val queued = requireNotNull(changes.checkpoint(first.id, prefix.copy(text = "Prefix plus")))

        // Another editor can load the earlier text and project it as stopped before this handoff.
        val stale = b.load().let { observed ->
            observed.copy(history = observed.history.map { c ->
                if (c.id == first.id) c.copy(messages = listOf(prompt, c.messages.last().endUnanswered(Generation.Stopped))) else c
            })
        }
        assertEquals("Prefix", stale.history.single { it.id == first.id }.messages.last().text)
        recorder.ownerClosed(final)
        fun verify() {
            val rows = ThreadChatStore(root, a.processId).load().history.associateBy { it.id }
            assertEquals(final, rows.getValue(first.id).messages.last())
            assertEquals(listOf("source:revision" to "INTERRUPTED"), ends(a, first.id))
            assertEquals(prefix, rows.getValue(second.id).messages.last())
            assertTrue(ends(b, second.id).isEmpty())
        }
        verify()
        a.write(queued) // The implementation may reject or safely merge this obsolete checkpoint.
        verify()
        val draft = Draft("Another editor's later draft")
        assertTrue(b.write(HistoryChanges().full(stale.copy(drafts = mapOf(second.id to draft)))))
        verify()
        assertEquals(draft, b.load().drafts[second.id])
        otherRecorder.finish(io.hydrion.hub.timeline.Outcome.COMPLETED)
        assertEquals(listOf("source:revision" to "COMPLETED"), ends(b, second.id))
    }

    @Test fun ownerEndRespectsScrubbedPromptAndRetiredSources() = runBlocking {
        for (retireReply in listOf(false, true)) {
            val store = ThreadChatStore(temp.newFolder(), "fixture-process")
            val attachment = Attachment("fixture-file", "example.txt")
            val user = prompt.copy(attachments = listOf(attachment))
            val reply = prefix.copy(prompt = user.text, attachments = user.attachments)
            val chat = chat("A", user, reply)
            fun save(c: Conversation) = check(store.write(HistoryChanges().full(SavedWorkspace(history = listOf(c)))))
            save(chat)
            val recorder = dispatch(store, chat)

            val revised = user.copy(sourceId = "new-question", text = "Another question", attachments = emptyList())
            val remaining = if (retireReply) listOf(revised) else listOf(revised, reply.copy(
                prompt = "", promptSourceId = null, attachments = emptyList()))
            save(chat.copy(messages = remaining))
            recorder.ownerClosed(reply.copy(text = final.text, status = Generation.Stopped))
            val reopened = store.load().history.single()
            assertEquals(revised, reopened.messages.first())
            if (retireReply) {
                assertEquals(1, reopened.messages.size)
                assertTrue(ends(store, chat.id).isEmpty())
            } else {
                val kept = reopened.messages.last()
                assertEquals(final.text, kept.text)
                assertEquals(Generation.Stopped, kept.status)
                assertEquals("", kept.prompt)
                assertNull(kept.promptSourceId)
                assertTrue(kept.attachments.isEmpty())
                assertEquals(listOf("source:revision" to "INTERRUPTED"), ends(store, chat.id))
            }
            val retired = if (retireReply) listOf(user, reply) else listOf(user)
            store.database(chat.id).use { db ->
                for (row in retired) {
                    db.query("SELECT deleted FROM chat_source WHERE source=?", row.sourceId).use {
                        assertTrue(it.moveToFirst()); assertEquals(1, it.getInt(0))
                    }
                    db.query("SELECT 1 FROM saved_part WHERE owner=?", "body:" + row.sourceId).use {
                        assertFalse(it.moveToFirst())
                    }
                }
            }
        }
    }

    @Test fun failedEndInsertRollsBackTheBodyAndTheSameHandoffCanCommitLater() = runBlocking {
        val store = ThreadChatStore(temp.newFolder(), "recording-process")
        val chat = chat("A")
        assertTrue(store.write(HistoryChanges().full(SavedWorkspace(history = listOf(chat)))))
        val recorder = dispatch(store, chat)
        // This reader stays open so inspecting the rollback cannot itself retry the queued handoff.
        store.database(chat.id).use { reader ->
            reader.execSQL("""CREATE TRIGGER hub.reject_fixture_owner_end BEFORE INSERT ON s_evt
                WHEN NEW.thread_id='A' AND NEW.kind='ENTITY_END' AND NEW.parent='source:revision'
                BEGIN SELECT RAISE(ABORT, 'Fixture end failure'); END""")
            try {
                recorder.ownerClosed(final)
                assertThrows(SQLiteException::class.java) { store.load() }
                assertEquals(prefix, readMessage(reader.readJson("body:" + prefix.sourceId)))
                assertFalse(reader.hasGenerationEnd("source:" + prefix.sourceId))
            } finally {
                reader.execSQL("DROP TRIGGER hub.reject_fixture_owner_end")
            }
        }
        // No second ownerClosed call: load retries the original pending body/end pair.
        assertEquals(final, store.load().history.single().messages.last())
        assertEquals(listOf("source:revision" to "INTERRUPTED"), ends(store, chat.id))
    }

    @Test fun closingBeforeDispatchDoesNotInventARequestOrItsEnd() {
        val store = ThreadChatStore(temp.newFolder(), "before-write")
        val chat = chat("unsent", reply = prefix.copy(text = "", status = Generation.Sending))
        assertTrue(store.write(HistoryChanges().full(SavedWorkspace(history = listOf(chat)))))
        val owner = ChatDispatch(store, chat.id, chat.messages.last()) { error("Unsent fixture dispatched") }
        owner.ownerClosed(chat.messages.last().endUnanswered(Generation.Stopped))
        store.load()
        store.database(chat.id).use { db ->
            db.query("SELECT kind FROM evt WHERE kind IN ('GENERATION','REQUEST','REQUEST_WRITTEN','ENTITY_END')").use {
                assertFalse(it.moveToFirst())
            }
        }
    }
}
