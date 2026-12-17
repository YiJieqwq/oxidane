package io.hydrion.hub.model

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class ChatDraftWriteTest {
    @get:Rule val files = TemporaryFolder()

    private val question = Message(id = "question-S", role = Role.User, text = "Question S", createdAt = 1)
    private val s = Conversation(id = "S", title = "Independent", updatedAt = 3, messages = listOf(question))
    private val t = Conversation(id = "T", title = "Shared draft", updatedAt = 2,
        messages = listOf(Message(id = "question-T", role = Role.User, text = "Question T", createdAt = 1)))
    private val original = Draft("Original T draft")
    private val peerDraft = Draft("Peer T draft")
    private val localDraft = Draft("Local T draft")
    private val independent = Draft("Local S draft")
    private val base = SavedWorkspace(history = listOf(s, t), drafts = mapOf(t.id to original))
    private val clean = ChatWriteResult.Committed(emptySet())
    private val conflict = ChatWriteResult.Committed(setOf(t.id))
    private val changes = HistoryChanges()
    private lateinit var editor: ThreadChatStore
    private lateinit var peer: ThreadChatStore

    private fun open(initial: SavedWorkspace = base) {
        val root = files.newFolder()
        assertTrue(ThreadChatStore(root).write(HistoryChanges().full(initial)))
        editor = ThreadChatStore(root)
        peer = ThreadChatStore(root)
        assertEquals(initial, editor.load())
        assertEquals(initial, peer.load())
    }

    private fun disk() = ThreadChatStore(editor.root).load()

    private fun changePeerDraft(draft: Draft?) {
        val seen = peer.load()
        val drafts = if (draft == null) seen.drafts - t.id else seen.drafts + (t.id to draft)
        assertTrue(peer.write(HistoryChanges().full(seen.copy(drafts = drafts))))
    }

    @Test fun strictWriteRollsBackTheOtherThreadWhenOneDraftConflicts() {
        open()
        changePeerDraft(peerDraft)
        val attempt = base.copy(history = listOf(s.copy(pinned = true), t),
            drafts = mapOf(s.id to independent, t.id to localDraft))
        assertThrows(IllegalStateException::class.java) { editor.write(changes.full(attempt)) }
        assertEquals(base.copy(drafts = mapOf(t.id to peerDraft)), disk())
    }

    @Test fun ordinaryWriteReportsTheConflictThroughReplayAndCheckpointWhileOtherEditsCommit() {
        val reply = question.pendingReply({ 2L }, { null })
        val active = s.copy(messages = s.messages + reply)
        val initial = base.copy(history = listOf(active, t))
        open(initial)
        changePeerDraft(peerDraft)
        val older = changes.full(initial)
        val renamed = t.copy(title = "Independent T rename")
        val proposed = initial.copy(history = listOf(active, renamed), drafts = mapOf(
            s.id to independent, t.id to localDraft.copy(imageTool = "禁用")))
        val batch = changes.full(proposed)
        val expected = proposed.copy(drafts = mapOf(s.id to independent, t.id to peerDraft))
        assertEquals(conflict, editor.writeChat(batch))
        assertEquals(expected, disk())
        assertEquals(conflict, editor.writeChat(batch))
        assertThrows(IllegalStateException::class.java) { editor.write(batch) }

        val partial = reply.copy(text = "Progress in S", status = Generation.Generating)
        val checkpoint = checkNotNull(changes.checkpoint(s.id, partial))
        assertEquals(conflict, editor.writeChat(checkpoint))
        assertEquals(conflict, editor.writeChat(checkpoint))
        assertEquals(ChatWriteResult.Superseded, editor.writeChat(batch))
        assertEquals(ChatWriteResult.Superseded, editor.writeChat(older))
        val saved = expected.copy(history = listOf(active.copy(messages = listOf(question, partial)), renamed))
        assertEquals(saved, disk())

        // A new full snapshot rechecks T's actual value; an older checkpoint cannot reintroduce its conflict.
        assertEquals(clean, editor.writeChat(changes.full(proposed.copy(drafts = expected.drafts))))
        assertEquals(ChatWriteResult.Superseded, editor.writeChat(checkpoint))
        assertEquals(saved, disk())
    }

    @Test fun equalTextAndDisjointAttachmentAndToolEditsMerge() {
        open()
        val fromPeer = original.copy(text = "Agreed T draft", search = "禁用")
        val fromEditor = original.copy(text = fromPeer.text, imageTool = "禁用",
            attachments = listOf(Attachment("attachment-T", "notes.txt")))
        changePeerDraft(fromPeer)
        assertEquals(clean, editor.writeChat(changes.full(base.copy(drafts = mapOf(t.id to fromEditor)))))
        assertEquals(base.copy(drafts = mapOf(t.id to fromEditor.copy(search = fromPeer.search))), disk())
    }

    @Test fun revertingTheConflictedTextWhileAddingAnAttachmentStillRequiresAgreement() {
        open()
        val fromPeer = peerDraft.copy(imageTool = "禁用")
        changePeerDraft(fromPeer)
        fun save(draft: Draft) = editor.writeChat(changes.full(base.copy(drafts = mapOf(t.id to draft))))
        assertEquals(conflict, save(localDraft))
        val reverted = original.copy(attachments = listOf(Attachment("attachment-T", "notes.txt")), search = "禁用")
        assertEquals(conflict, save(reverted))
        assertEquals(base.copy(drafts = mapOf(t.id to fromPeer)), disk())
        val agreed = reverted.copy(text = fromPeer.text)
        assertEquals(clean, save(agreed))
        assertEquals(base.copy(drafts = mapOf(t.id to agreed.copy(imageTool = fromPeer.imageTool))), disk())
    }

    @Test fun clearingAndRecreatingADraftBothRequireAgreementWithThePeer() {
        open()
        changePeerDraft(peerDraft)
        val cleared = base.copy(drafts = emptyMap())
        assertEquals(conflict, editor.writeChat(changes.full(cleared)))
        assertEquals(peerDraft, disk().drafts[t.id])
        changePeerDraft(null)
        assertEquals(conflict, editor.writeChat(changes.full(base.copy(drafts = mapOf(t.id to localDraft)))))
        assertEquals(cleared, disk())
        assertEquals(clean, editor.writeChat(changes.full(cleared)))
        assertEquals(cleared, disk())
    }

    @Test fun unresolvedDraftSurvivesDeletionAndReimportUntilTheOldEditorDiscardsIt() = runBlocking {
        open()
        val oldInstance = checkNotNull(editor.editorInstance(t.id))
        changePeerDraft(peerDraft)
        val mine = base.copy(drafts = mapOf(t.id to localDraft))
        assertEquals(conflict, editor.writeChat(changes.full(mine)))

        val transfer = ThreadTransfer(RuntimeEnvironment.getApplication(), peer)
        val zip = files.newFile("T.zip")
        transfer.export(t.id, zip)
        val removed = base.copy(history = listOf(s), drafts = emptyMap())
        assertTrue(peer.write(HistoryChanges().full(removed)))
        val whileRemoved = mine.copy(drafts = mine.drafts + (s.id to independent))
        assertEquals(conflict, editor.writeChat(changes.full(whileRemoved)))
        assertEquals(removed.copy(drafts = mapOf(s.id to independent)), disk())

        assertEquals(t to peerDraft, transfer.importThread(zip))
        val newInstance = checkNotNull(peer.editorInstance(t.id))
        assertNotEquals(oldInstance, newInstance)
        val nextS = Draft("S after reimport")
        val stale = mine.copy(history = listOf(s, t.copy(title = "Stale title")), drafts = mine.drafts + (s.id to nextS))
        assertEquals(conflict, editor.writeChat(changes.full(stale)))
        val expected = base.copy(drafts = mapOf(s.id to nextS, t.id to peerDraft))
        assertEquals(expected, disk())

        val discarded = removed.copy(drafts = mapOf(s.id to nextS))
        assertEquals(clean, editor.writeChat(changes.full(discarded)))
        assertEquals(expected, disk())
        peer.database(t.id).use { assertEquals(newInstance, it.threadInstance(t.id)) }
    }

    @Test fun sendingFromAStaleDraftCannotPublishTheTurnOrConsumeThePeerDraft() =
        checkConflictingSend(original, peerDraft)

    @Test fun sendingWithSavedToolOptionsCannotClearTextAPeerJustAttachedAFileTo() {
        val mine = original.copy(search = "禁用")
        checkConflictingSend(mine, mine.copy(attachments = listOf(Attachment("peer-file", "attachment.txt"))))
    }

    private fun checkConflictingSend(mine: Draft, theirs: Draft) {
        val initial = base.copy(drafts = mapOf(t.id to mine))
        open(initial)
        changePeerDraft(theirs)
        val turn = checkNotNull(OutgoingTurn.prepare(mine, "Fixture", emptyMap(), null, null, { 4L }, { null }))
        val sent = t.copy(messages = t.messages + turn.user + turn.reply)
        val cleared = mine.copy(text = "", attachments = emptyList())
        val drafts = if (cleared == Draft()) mapOf(s.id to independent) else mapOf(s.id to independent, t.id to cleared)
        val proposed = initial.copy(history = listOf(s, sent), drafts = drafts,
            lastThreads = mapOf(sent.assistantId to sent.id))
        val batch = changes.full(proposed)
        repeat(2) {
            assertThrows(IllegalStateException::class.java) { editor.writeChat(batch) }
            assertEquals(initial.copy(drafts = mapOf(t.id to theirs)), disk())
            editor.database(t.id).use { db ->
                db.rawQuery("SELECT 1 FROM chat_source WHERE source IN (?,?)",
                    arrayOf(turn.user.sourceId, turn.reply.sourceId)).use { assertFalse(it.moveToFirst()) }
            }
        }
        // A pre-commit failure did not consume this exact batch or its prompt.
        changePeerDraft(mine)
        assertEquals(clean, editor.writeChat(batch))
        assertEquals(proposed, disk())
    }

    @Test fun onlyAPublishedWholeBackupReplacesTheOldEditorRegardlessOfItsWriteOrder() {
        open()
        val older = changes.full(base.copy(drafts = mapOf(t.id to localDraft)))
        assertEquals(clean, editor.writeChat(changes.full(base)))
        val incoming = SavedWorkspace(history = listOf(Conversation(id = "from-backup", updatedAt = 4)))
        val initialMerge = mergeBackup(base, incoming)
        peer.prepareReplacement(initialMerge, expected = base).close()
        assertThrows(IllegalStateException::class.java) {
            peer.prepareReplacement(initialMerge, expected = base).use { it.commit { error("Cancelled before decision") } }
        }
        assertFalse(editor.editorIsReplaced)
        assertEquals(ChatWriteResult.Superseded, editor.writeChat(older))
        val before = base.copy(drafts = mapOf(s.id to independent, t.id to original))
        assertEquals(clean, editor.writeChat(changes.full(before)))
        assertEquals(before, disk())
        val queued = changes.full(before.copy(drafts = emptyMap()))
        val applied = mergeBackup(before, incoming)
        peer.prepareReplacement(applied, expected = before).use { it.commit() }
        assertTrue(editor.editorIsReplaced)
        assertFalse(peer.editorIsReplaced)
        assertEquals(ChatWriteResult.Replaced, editor.writeChat(older))
        assertEquals(ChatWriteResult.Replaced, editor.writeChat(queued))
        assertEquals(ChatWriteResult.Replaced, editor.writeChat(changes.full(base)))
        assertEquals(applied, disk())
    }

    @Test fun aValidatedThreadPackageCannotPublishIfTheWorkspaceWasReplacedAfterPreflight() {
        open()
        val blank = Conversation(id = newId(), title = "Empty portable thread", updatedAt = 1)
        val source = ThreadChatStore(files.newFolder())
        assertTrue(source.write(HistoryChanges().full(SavedWorkspace(history = listOf(blank)))))
        val exported = files.newFolder()
        source.stageExport(blank.id, exported)
        val zip = files.newFile("empty-thread.zip")
        ThreadPackage.pack(exported, blank.id, zip)
        val stage = files.newFolder()
        assertEquals(blank.id, ThreadPackage.unpack(zip, stage))
        editor.checkImportId(blank.id, emptySet())

        val applied = mergeBackup(base, SavedWorkspace(history = listOf(Conversation(id = "backup", updatedAt = 4))))
        peer.prepareReplacement(applied, expected = base).use { it.commit() }
        assertEquals(applied, disk())
        assertThrows(IllegalStateException::class.java) { editor.publishImported(stage, blank.id, emptySet()) {} }
        assertEquals(applied, disk())
        // The same staged files are valid and the id is free in the replacement workspace.
        assertEquals(blank to null, peer.publishImported(stage, blank.id, emptySet()) {})
        assertEquals(applied.copy(history = applied.history + blank), disk())
    }
}
