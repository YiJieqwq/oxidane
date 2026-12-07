package io.hydrion.hub.model

import java.io.File
import java.nio.file.Files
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
class ThreadReplacementOrderTest {
    @get:Rule val files = TemporaryFolder()

    private fun thread(id: String, at: Long) = Conversation(id = id, title = id, updatedAt = at,
        messages = listOf(Message(id = "row-$id", role = Role.User, text = "Record $id", createdAt = at)))
    private val a = thread("A", 20)
    private val b = thread("B", 10)
    private val c = thread("C", 30)
    private val raw = SavedWorkspace(history = listOf(a, b, c))
    private val incoming = SavedWorkspace(history = listOf(thread("D", 40)))

    private fun coldEditor(): ThreadChatStore {
        val seed = ThreadChatStore(files.newFolder("seed"))
        val edits = HistoryChanges()
        assertTrue(seed.write(edits.full(raw.copy(history = listOf(a, b))), fromChat = false))
        assertTrue(seed.write(edits.full(raw), fromChat = false))
        // The files are closed. A new root also starts with no shared in-memory publication.
        val cold = Files.move(seed.root.toPath(), File(files.root, "cold").toPath()).toFile()
        return ThreadChatStore(cold).also { assertEquals(raw, it.load()) }
    }

    private fun chatDraft(snapshot: SavedWorkspace) = snapshot.copy(
        history = snapshot.history.sortedByDescending { it.updatedAt }, drafts = mapOf(a.id to Draft("Local draft")))

    @Test fun coldChatDraftCanMergeAndUndoAgainstItsOriginalPhysicalOrder() {
        val editor = coldEditor()
        val displayed = chatDraft(editor.load())
        assertEquals(listOf(c, a, b), displayed.history)
        val edits = HistoryChanges()
        assertTrue(editor.write(edits.full(displayed), fromChat = true))
        assertEquals(raw.copy(drafts = displayed.drafts), ThreadChatStore(editor.root).load())

        val next = mergeBackup(displayed, incoming)
        assertThrows(IllegalStateException::class.java) {
            editor.prepareReplacement(next, expected = displayed).use { it.commit() }
        }
        editor.prepareReplacement(next, expected = displayed, fromChat = true).use { it.commit() }
        assertEquals(next, editor.load())
        assertTrue(editor.write(edits.full(next), fromChat = true))
        editor.prepareReplacement(displayed, expected = next, fromChat = true).use { it.commit() }
        assertEquals(displayed, ThreadChatStore(editor.root).load())
    }

    @Test fun draftFlushCannotAuthorizeAReplacementAfterAPeerOnlyReorderedTheCatalog() =
        checkPeerReorder(listOf(b, a, c))

    @Test fun aPeerReorderToTheExactDisplayedOrderStillInvalidatesTheChatPreview() =
        checkPeerReorder(listOf(c, a, b))

    private fun checkPeerReorder(peerOrder: List<Conversation>) {
        val editor = coldEditor()
        val displayed = chatDraft(editor.load())
        val peer = ThreadChatStore(editor.root)
        val reordered = peer.load().copy(history = peerOrder)
        assertTrue(peer.write(HistoryChanges().full(reordered), fromChat = false))
        assertEquals(reordered, ThreadChatStore(editor.root).load())
        assertEquals(displayed.history, reordered.history.sortedByDescending { it.updatedAt })

        assertTrue(editor.write(HistoryChanges().full(displayed), fromChat = true))
        val preserved = reordered.copy(drafts = displayed.drafts)
        assertEquals(preserved, ThreadChatStore(editor.root).load())
        val next = mergeBackup(displayed, incoming)
        assertThrows(IllegalStateException::class.java) {
            editor.prepareReplacement(next, expected = displayed, fromChat = true).use { it.commit() }
        }
        assertEquals(preserved, ThreadChatStore(editor.root).load())
        editor.prepareReplacement(next, expected = preserved).use { it.commit() }
        assertEquals(next, ThreadChatStore(editor.root).load())
    }
}
