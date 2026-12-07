package io.hydrion.hub.model

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
class ThreadEditorIndexTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun conflictingUnsentDraftRollsBackAndTheSameWindowCanThenSendAndDeleteItsOwnThread() = runBlocking {
        val root = temp.newFolder()
        fun window(): ConversationSession {
            val store = ThreadChatStore(root)
            val changes = HistoryChanges()
            val session = ConversationSession(this, FakeGenerationRepository {}, { check(store.write(changes.full(it))) },
                threadStore = store)
            return session.also { it.restore(store.load()) }
        }
        fun reopen() = ThreadChatStore(root).load()
        val first = window()
        val second = window()
        val a = first.state.value.current.id
        val b = second.state.value.current.id
        assertNotEquals(a, b)
        first.setDraft("Draft A")
        val conflict = assertThrows(IllegalStateException::class.java) { second.setDraft("Message B") }
        assertTrue(conflict.message.orEmpty().contains("pending drafts"))
        fun assertFirstDraft(saved: SavedWorkspace) {
            assertEquals(a, saved.unsent?.id)
            assertEquals(mapOf(a to Draft("Draft A")), saved.drafts)
        }
        val rolledBack = reopen()
        assertFirstDraft(rolledBack)
        assertTrue(rolledBack.history.isEmpty())
        assertEquals("Message B", second.state.value.draft.text)
        second.send("Fixture", emptyMap(), null, null, remoteModel = RemoteModel("synthetic", "text"))
        withTimeout(5_000) { second.state.first { !it.isGenerating } }
        val sent = reopen()
        assertFirstDraft(sent)
        val chat = sent.history.single()
        assertEquals(b, chat.id)
        assertEquals("Message B", chat.messages.first().text)
        assertEquals(Generation.Completed, chat.messages.last().status)
        assertEquals(b, sent.lastThreads[chat.assistantId])
        second.deleteConversation(b)
        val removed = reopen()
        assertFirstDraft(removed)
        assertTrue(removed.history.isEmpty())
        assertTrue(removed.lastThreads.isEmpty())
    }

    @Test fun independentAssistantDraftsUseTheirActualOwners() {
        val root = temp.newFolder()
        val primary = LocalAssistant.Default
        val other = LocalAssistant("secondary", "Secondary")
        val initial = SavedWorkspace(assistants = listOf(primary, other))
        check(ThreadChatStore(root).write(HistoryChanges().full(initial)))
        val first = ThreadChatStore(root)
        val second = ThreadChatStore(root)
        val a = Conversation(id = "draft-a", assistantId = primary.id)
        val b = Conversation(id = "draft-b", assistantId = other.id)
        val beforeA = first.load()
        val beforeB = second.load()
        check(first.write(HistoryChanges().full(beforeA.copy(unsent = a, drafts = mapOf(a.id to Draft("A"))))))
        check(second.write(HistoryChanges().full(beforeB.copy(unsent = b, drafts = mapOf(b.id to Draft("B")), selectedAssistant = other.id))))
        val saved = ThreadChatStore(root).load()
        assertEquals(other.id, saved.selectedAssistant)
        assertEquals(b.id, saved.unsent?.id)
        assertEquals(a.id, saved.otherUnsent.single().id)
        assertEquals(mapOf(a.id to Draft("A"), b.id to Draft("B")), saved.drafts)
        check(first.write(HistoryChanges().full(beforeA)))
        val cleared = ThreadChatStore(root).load()
        assertEquals(b.id, cleared.unsent?.id)
        assertTrue(cleared.otherUnsent.isEmpty())
        assertEquals(mapOf(b.id to Draft("B")), cleared.drafts)
    }

    @Test fun reorderingVisibleHistoryKeepsForeignSlotsAndAnUnchangedOrderCannotUndoIt() {
        val root = temp.newFolder()
        val (a, b, c, f) = listOf("a", "b", "c", "foreign").map { Conversation(id = it) }
        val local = ThreadChatStore(root)
        val peer = ThreadChatStore(root)
        val localChanges = HistoryChanges()
        val peerChanges = HistoryChanges()
        val base = SavedWorkspace(history = listOf(a, b, c))
        check(local.write(localChanges.full(base)))
        val peerBase = peer.load()
        val published = peerBase.copy(history = listOf(a, f, b, c))
        check(peer.write(peerChanges.full(published)))
        check(local.write(localChanges.full(base.copy(history = listOf(c, a, b)))))
        fun order() = ThreadChatStore(root).load().history.map { it.id }
        assertEquals(listOf(c.id, f.id, a.id, b.id), order())
        check(peer.write(peerChanges.full(published.copy(drafts = mapOf(f.id to Draft("Peer draft"))))))
        assertEquals(listOf(c.id, f.id, a.id, b.id), order())
    }

    @Test fun staleNavigationToAnArchivedThreadKeepsTheLastValidLocation() {
        val root = temp.newFolder()
        val current = Conversation(id = "current")
        val archived = Conversation(id = "to-archive")
        val base = SavedWorkspace(history = listOf(current, archived), lastThreads = mapOf(current.assistantId to current.id))
        val editor = ThreadChatStore(root)
        val peer = ThreadChatStore(root)
        val changes = HistoryChanges()
        check(editor.write(changes.full(base)))
        val snapshot = peer.load()
        check(peer.write(HistoryChanges().full(snapshot.copy(history = listOf(current, archived.copy(archived = true))))))
        check(editor.write(changes.full(base.copy(lastThreads = mapOf(current.assistantId to archived.id)))))
        val saved = ThreadChatStore(root).load()
        assertTrue(saved.history.single { it.id == archived.id }.archived)
        assertEquals(base.lastThreads, saved.lastThreads)
    }

    @Test fun conflictingEditsToOneThreadDraftRollBackAndConvergentRetryKeepsIndependentFields() {
        val root = temp.newFolder()
        val first = ThreadChatStore(root)
        val second = ThreadChatStore(root)
        val firstChanges = HistoryChanges()
        val secondChanges = HistoryChanges()
        val chat = Conversation(id = "shared-thread", title = "Original")
        val originalDraft = Draft("Original draft")
        val base = SavedWorkspace(history = listOf(chat), drafts = mapOf(chat.id to originalDraft))
        check(first.write(firstChanges.full(base)))
        val secondBase = second.load()
        val firstDraft = originalDraft.copy(text = "First writer")
        check(first.write(firstChanges.full(base.copy(history = listOf(chat.copy(title = "Renamed")),
            drafts = mapOf(chat.id to firstDraft)))))

        val pinned = secondBase.copy(history = listOf(secondBase.history.single().copy(pinned = true)))
        assertThrows(IllegalStateException::class.java) {
            second.write(secondChanges.full(pinned.copy(drafts = mapOf(chat.id to originalDraft.copy(text = "Second writer")))))
        }
        fun reopen() = ThreadChatStore(root).load()
        val rolledBack = reopen()
        assertEquals(firstDraft, rolledBack.drafts.getValue(chat.id))
        assertEquals("Renamed", rolledBack.history.single().title)
        assertFalse(rolledBack.history.single().pinned)

        val agreed = firstDraft.copy(attachments = listOf(Attachment("local-attachment", "sample.txt")))
        assertTrue(second.write(secondChanges.full(pinned.copy(drafts = mapOf(chat.id to agreed)))))
        val saved = reopen()
        assertEquals(agreed, saved.drafts.getValue(chat.id))
        assertTrue(saved.history.single().pinned)
        assertEquals("Renamed", saved.history.single().title)
    }
}
