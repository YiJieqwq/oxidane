package io.hydrion.hub.model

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
class ThreadStorePublicationTest {
    @get:Rule val files = TemporaryFolder()

    @Test fun wholeBackupRequiresThePreviewedWorkspaceAtPreparationAndPublication() {
        val root = files.newFolder("backup")
        val owner = ThreadChatStore(root)
        fun thread(id: String, time: Long) = Conversation(id = id, updatedAt = time,
            messages = listOf(Message(role = Role.User, text = id)))
        val first = thread("original", 100)
        val saved = SavedWorkspace(history = listOf(first))
        val incoming = SavedWorkspace(history = listOf(thread("imported", 300)))
        assertTrue(owner.write(HistoryChanges().full(saved)))
        val preview = owner.load()
        val staleMerge = mergeBackup(preview, incoming)

        val peer = ThreadChatStore(root)
        val peerChanges = HistoryChanges()
        val second = thread("peer", 200)
        val added = peer.load().copy(history = listOf(second, first), drafts = mapOf(second.id to Draft("peer draft")))
        assertTrue(peer.write(peerChanges.full(added)))
        // The normal backup path flushes the opening editor before it compares the preview.
        assertTrue(owner.write(HistoryChanges().full(preview)))
        assertThrows(IllegalStateException::class.java) {
            owner.prepareReplacement(staleMerge, expected = preview).use { it.commit() }
        }
        assertEquals(added, ThreadChatStore(root).load())

        val edited = added.copy(drafts = mapOf(second.id to Draft("edited after preparation")))
        owner.prepareReplacement(mergeBackup(added, incoming), expected = added).use { pending ->
            assertTrue(peer.write(peerChanges.full(edited)))
            assertThrows(IllegalStateException::class.java) {
                pending.commit { fail("Stale preview must not publish a rollback point") }
            }
        }
        assertEquals(edited, ThreadChatStore(root).load())

        val refreshed = owner.load()
        val accepted = mergeBackup(refreshed, incoming)
        owner.prepareReplacement(accepted, expected = refreshed).use { it.commit() }
        assertFalse(peer.write(peerChanges.full(saved)))
        assertEquals(accepted, ThreadChatStore(root).load())
    }

    @Test fun preparationsStayPrivateAndACommittedDecisionIsRolledForwardOnColdOpen() {
        val root = files.newFolder("threads")
        val source = ThreadChatStore(root)
        val a = Conversation(messages = listOf(Message(role = Role.User, text = "first")))
        val b = Conversation(messages = listOf(Message(role = Role.User, text = "second")))
        val saved = SavedWorkspace(history = listOf(a,b))
        val next = saved.copy(history = listOf(b.copy(pinned=true),a.copy(pinned=true)), drafts = mapOf(a.id to Draft("draft")))
        val changes = HistoryChanges()
        assertTrue(source.write(changes.full(saved)))
        source.prepareReplacement(next).use {
            assertEquals(saved,ThreadChatStore(root).load())
        }
        assertFalse(root.walk().any { it.isFile && it.name.startsWith("next-") })
        source.prepareReplacement(next).use { it.commit() }
        assertTrue(File(root,"$sharedStoreFolder/replacement.json").exists())
        assertEquals(next,ThreadChatStore(root).load())
        assertFalse(root.walk().any { it.isFile && (it.name.startsWith("next-") || it.name == "replacement.json") })
        assertEquals(next,ThreadChatStore(root).load())
    }
}
