package io.hydrion.hub.model

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.*

class MessageStickerTest {
    // A synthetic, single-colour 2 x 2 WebP.
    private val webp = "UklGRjQAAABXRUJQVlA4ICgAAACQAQCdASoCAAIAAgA0JZgCdLoAA5gA/u8VB9qYJIzC390X2oq3YAAA"
    private val first = MessageSticker(newId(), newId(), "01-001", "🦊", webp)
    private val output = MessageSticker(newId(), newId(), "02-123", "", webp)
    private val requests = mutableListOf<SessionRequest>()
    private var saved = SavedWorkspace()

    private fun CoroutineScope.editor() = object : ChatSession(this, { saved = it }, durableThreads = true) {
        override fun prepareTurn(request: SessionRequest): SessionExchange {
            requests += request
            return object : SessionExchange {
                override suspend fun stream(recordAnswer: (Message) -> Unit) =
                    flowOf(request.reply.copy(status = Generation.Completed, text = "[sticker:02-123]", stickers = listOf(output)))
            }
        }
    }.also { it.restore(saved) }

    private suspend fun ChatSession.settled() = withTimeout(5_000) { state.first { !it.isGenerating } }

    @Test fun snapshotHasNoPathAndDoesNotPrintItsBytes() {
        assertFalse(first.toString().contains(webp))
        assertFalse(Draft(stickers = listOf(first)).toString().contains(webp))
        assertFailsWith<IllegalArgumentException> { first.copy(id = "file:///untrusted") }
        assertFailsWith<IllegalArgumentException> { first.copy(stickerId = "asset") }
        assertFailsWith<IllegalArgumentException> { first.copy(code = "01-001] private") }
        assertFailsWith<IllegalArgumentException> { first.copy(emoji = "content://fixture") }
        for (invalid in listOf("", "A".repeat(131_076), "A".repeat(80), webp.dropLast(4), webp.dropLast(1) + "-")) {
            assertFailsWith<IllegalArgumentException> { first.copy(preview = invalid) }
        }
    }

    @Test fun distinctOccurrencesSurviveReopenAndOnlyTheClickedOccurrenceIsRemoved() = runBlocking {
        val a = editor()
        val pending = a.state.value.current.id
        a.setMode(Mode.Image)
        a.addSticker(first)
        assertFalse(a.hasDraft(pending))
        a.setMode(Mode.Chat)
        val repeat = first.copy(id = newId())
        a.addSticker(first)
        a.addSticker(first)
        a.addSticker(repeat)
        a.setMode(Mode.Image)
        assertTrue(a.hasDraft(pending))
        val restored = editor()
        assertEquals(pending, restored.state.value.current.id)
        assertEquals(Mode.Chat, restored.state.value.current.mode)
        assertEquals(listOf(first, repeat), restored.state.value.draft.stickers)
        restored.removeSticker(first.id)
        assertEquals(listOf(repeat), saved.drafts.getValue(pending).stickers)
        restored.newConversation()
        assertTrue(saved.drafts.isEmpty())
        assertNotEquals(pending, editor().state.value.current.id)
    }

    @Test fun stickerOnlySendAndRetryKeepInputsOnTheQuestionAndOutputsOnTheAnswer() = runBlocking {
        val session = editor()
        session.addSticker(first)
        session.send("fixture", emptyMap(), null, null)
        val state = session.settled()
        assertEquals(first.emoji, state.current.title)
        assertEquals(Draft(), state.draft)
        assertFalse(session.hasDraft(state.current.id))
        val (question, answer) = state.current.messages
        assertEquals("", question.text)
        assertEquals(listOf(first), question.stickers)
        assertEquals(listOf(output), answer.stickers)
        assertEquals("[sticker:02-123]", answer.text)
        assertTrue(question.attachments.isEmpty() && answer.attachments.isEmpty())
        session.regenerate(answer.id)
        session.settled()
        assertEquals(2, requests.size)
        assertTrue(requests.all { it.history.single() == question && it.reply.stickers.isEmpty() })
        assertTrue(requests.last().retry)
        session.preparePrompt(answer.id)
        val restored = session.state.value.draft.stickers.single()
        assertNotEquals(first.id, restored.id)
        assertEquals(first, restored.copy(id = first.id))
        assertTrue(session.editMessage(answer.id, "revised answer"))
        assertTrue(session.state.value.current.messages.last().stickers.isEmpty())
        session.chooseMessageVersion(answer.id, 0)
        assertEquals(listOf(output), session.state.value.current.messages.last().stickers)
        session.newConversation()
        session.addSticker(output)
        val turn = assertNotNull(session.prepareSend("fixture", emptyMap(), null, null))
        assertEquals(output.code, turn.chat.title)
    }

    @Test fun draftChangesDuringAdmissionAndReimportCannotBeClearedByAnOldReceipt() = runBlocking {
        val session = editor()
        session.addSticker(first)
        val turn = assertNotNull(session.prepareSend("fixture", emptyMap(), null, null))
        session.removeSticker(first.id)
        session.addSticker(output)
        val expected = Draft(stickers = listOf(output))
        assertEquals(expected, session.projectSend(turn)?.drafts?.get(turn.before.id))
        assertTrue(session.acceptSend(turn, start = false))
        assertEquals(expected, session.state.value.draft)
        val stale = assertNotNull(session.prepareSend("fixture", emptyMap(), null, null))
        session.adoptImportedThread(Conversation(id = turn.before.id), Draft("replacement"))
        assertNull(session.projectSend(stale))
        assertFalse(session.acceptSend(stale))
        assertEquals(Draft("replacement"), session.state.value.draft)
        assertTrue(requests.isEmpty())
    }

    @Test fun promptUsesTheExactRetainedRevisionAndNeverReconstructsDeletedInput() = runBlocking {
        val original = Message(role = Role.User, stickers = listOf(first))
        val answer = original.pendingReply({ 10 }) { null }.copy(status = Generation.Completed,
            text = "[sticker:02-123]", stickers = listOf(output))
        val edited = original.copy(sourceId = newId(), stickers = emptyList(), text = "next")
        val chat = Conversation(messages = listOf(original, answer)).appendVersion(original, edited)
        saved = SavedWorkspace(history = listOf(chat))
        val session = editor()
        session.openConversation(chat.id)
        session.preparePrompt(answer.id)
        assertEquals(first.stickerId, session.state.value.draft.stickers.single().stickerId)
        session.deleteChatVersion(original.id, otherVersions = true)
        session.preparePrompt(answer.id)
        assertTrue(session.state.value.draft.stickers.isEmpty())
        assertNull(session.state.value.current.messages.last().promptSourceId)
        assertEquals(listOf(output), session.state.value.current.messages.last().stickers)
    }

    @Test fun editingAndBranchingRetainOnlyTheTargetsStickerAndLeaveTheEditorsDraftAlone() = runBlocking {
        val session = editor()
        session.addSticker(first)
        session.setDraft("question")
        session.send("fixture", emptyMap(), null, null)
        val chat = session.settled().current
        val id = chat.messages.first().id
        session.addSticker(output)
        assertTrue(session.editMessage(id, ""))
        assertTrue(session.forkEditedMessage(chat.id, id, "", "branch", "fixture", emptyMap(), null, null))
        assertEquals(listOf(first), session.settled().current.messages.first().stickers)
        assertEquals(listOf(first), requests.last().history.single().stickers)
        session.openConversation(chat.id)
        assertEquals(listOf(output), session.state.value.draft.stickers)
        session.deleteSelectedVersions(chat.id, chat.messages.map { it.id }.toSet(), allVersions = true)
        assertTrue(session.state.value.current.allStoredMessages().none())
        assertEquals(listOf(output), session.state.value.draft.stickers)
    }
}
