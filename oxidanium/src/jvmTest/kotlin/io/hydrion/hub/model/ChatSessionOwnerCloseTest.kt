package io.hydrion.hub.model

import io.hydrion.hub.timeline.Outcome
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ChatSessionOwnerCloseTest {
    private class Exchange(val request: SessionRequest) : SessionExchange {
        val waiting = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Unit>()
        val terminals = mutableListOf<Pair<Message, Outcome>>()
        val finishes = mutableListOf<Outcome?>()
        var opens = 0
        var writes = 0
        lateinit var recordAnswer: (Message) -> Unit
        val partial = request.reply.copy(status = Generation.Generating, text = "Partial ${request.reply.prompt}",
            thought = "Observed before close", toolCalls = listOf(
                ReplyToolCall("synthetic-running", ToolCallState.Running, slot = 0),
                ReplyToolCall("synthetic-finished", ToolCallState.Completed, slot = 1,
                    result = "Saved ${request.reply.prompt}", delivery = ToolResultDelivery.Unconfirmed)))
        val completed = partial.copy(status = Generation.Completed, text = "Finished ${request.reply.prompt}", toolCalls = emptyList())

        override suspend fun stream(recordAnswer: (Message) -> Unit): Flow<Message> {
            opens++
            this.recordAnswer = recordAnswer
            return flow {
                writes++
                emit(partial)
                waiting.complete(Unit)
                release.await()
                emit(completed)
            }
        }

        override fun terminal(reply: Message, outcome: Outcome) { terminals += reply to outcome }
        override suspend fun finish(outcome: Outcome?) {
            finishes += outcome
            finished.complete(Unit)
        }
    }

    private class Owner(val scope: CoroutineScope) : ChatSession(scope, {}) {
        val exchanges = mutableListOf<Exchange>()
        override fun prepareTurn(request: SessionRequest): SessionExchange = Exchange(request).also(exchanges::add)

        fun sendPrompt(prompt: String): Exchange {
            val model = RemoteModel("fixture", prompt)
            selectModel(Mode.Chat, model)
            setDraft(prompt)
            send(prompt, emptyMap(), null, null, remoteModel = model)
            return exchanges.last()
        }

        fun row(exchange: Exchange) = state.value.history.single { it.id == exchange.request.chat.id }
            .messages.single { it.sourceId == exchange.request.reply.sourceId }

        fun assertStopped(exchange: Exchange, outcome: Outcome) {
            val expected = exchange.partial.copy(status = Generation.Stopped, toolCalls = listOf(
                exchange.partial.toolCalls[0].copy(state = ToolCallState.Incomplete), exchange.partial.toolCalls[1]))
            assertEquals(expected, row(exchange))
            assertEquals(listOf(expected to outcome), exchange.terminals)
            assertEquals(listOf<Outcome?>(outcome), exchange.finishes)
        }
    }

    private fun CoroutineScope.newOwner() = Owner(CoroutineScope(coroutineContext + Job(coroutineContext.job)))

    @Test fun firstSendMovesTheSavedDraftIntoHistoryInOnePublication() = runBlocking {
        for (options in listOf(Draft(), Draft(search = "禁用", imageTool = "禁用"))) {
            val saves = mutableListOf<Pair<SavedWorkspace, HubState>>()
            lateinit var session: ChatSession
            session = object : ChatSession(this, { saves += it to session.state.value }, durableThreads = true) {
                override fun prepareTurn(request: SessionRequest): SessionExchange = Exchange(request)
            }
            try {
                val id = session.state.value.current.id
                val draft = options.copy(text = "Inspect the sample", attachments = listOf(Attachment("sample", "Sample.txt")))
                session.setDraft(draft.text)
                session.addAttachment(draft.attachments.single())
                session.setSearch(draft.search)
                session.setImageTool(draft.imageTool)
                val before = saves.last().first
                assertEquals(id, before.unsent?.id)
                assertEquals(draft, before.drafts[id])

                val count = saves.size
                session.send("fixture", emptyMap(), null, null)
                for ((snapshot, _) in saves) {
                    assertEquals(listOf(id), (snapshot.pending + snapshot.history).map { it.id })
                }
                assertEquals(count + 1, saves.size)
                val (sent, editor) = saves.last()
                assertTrue(sent.pending.isEmpty())
                val chat = sent.history.single()
                assertEquals(chat, editor.current)
                assertEquals(listOf(Role.User, Role.Assistant), chat.messages.map { it.role })
                assertEquals(draft.text, chat.messages.first().text)
                assertEquals(draft.attachments, chat.messages.first().attachments)
                assertEquals(Generation.Sending, chat.messages.last().status)
                assertEquals(options, editor.draft)
                assertEquals(options.takeUnless { it == Draft() }, sent.drafts[id])
            } finally {
                session.close()
            }
        }
    }

    @Test fun acceptingAParkedSendKeepsLaterDraftEditsAndTheSelectedThread() = runBlocking {
        val exchanges = mutableListOf<Exchange>()
        val saves = mutableListOf<SavedWorkspace>()
        val session = object : ChatSession(this, saves::add, durableThreads = true) {
            override fun prepareTurn(request: SessionRequest) = Exchange(request).also(exchanges::add)
        }
        try {
            val other = Conversation(title = "Other thread")
            session.restore(SavedWorkspace(history = listOf(other)))
            val id = session.state.value.current.id
            session.setDraft("Original")
            session.addAttachment(Attachment("sample", "Sample.txt"))
            val clicked = session.state.value.draft
            val before = saves.last()
            val prepared = requireNotNull(session.prepareSend("fixture", emptyMap(), null, null))
            val firstProjection = requireNotNull(session.projectSend(prepared))
            assertEquals(before, session.snapshot())
            assertEquals(before, saves.last())
            assertTrue(exchanges.isEmpty())
            assertFalse(id in firstProjection.drafts)

            // Restoring the picker can return the very same Draft object as the one in the click.
            session.setDraft("Intermediate edit")
            assertTrue(session.restoreModelPickerDraft(id, clicked))
            session.openConversation(other.id)
            session.setDraft("Still working here")
            val projected = requireNotNull(session.projectSend(prepared))
            assertEquals(listOf(prepared.user, prepared.reply), projected.history.single { it.id == id }.messages)
            assertTrue(projected.pending.none { it.id == id })
            assertEquals(clicked, projected.drafts[id])
            assertEquals(other.id, projected.lastThreads[other.assistantId])
            assertTrue(session.acceptSend(prepared))
            assertEquals(projected, session.snapshot())
            assertEquals(projected, saves.last())
            assertEquals(other.id, session.state.value.current.id)
            assertEquals("Still working here", session.state.value.draft.text)
            assertEquals(prepared.reply, exchanges.single().request.reply)
            assertFalse(session.acceptSend(prepared))
            assertEquals(1, exchanges.size)
        } finally { session.close() }
    }

    @Test fun acceptedSendAfterOwnerClosePublishesStoppedWithoutAnExchange() = runBlocking {
        val saves = mutableListOf<SavedWorkspace>()
        val session = object : ChatSession(this, saves::add, durableThreads = true) {
            override fun prepareTurn(request: SessionRequest): SessionExchange = error("Unexpected exchange")
        }
        session.setDraft("Original")
        val prepared = requireNotNull(session.prepareSend("fixture", emptyMap(), null, null))
        val projected = requireNotNull(session.projectSend(prepared))
        session.close()
        assertTrue(session.acceptSend(prepared, start = false))
        val stopped = projected.history.single().copy(messages = listOf(prepared.user, prepared.reply.copy(status = Generation.Stopped)))
        assertEquals(projected.copy(history = listOf(stopped)), saves.last())
        assertFalse(session.acceptSend(prepared))
    }

    @Test fun historyEditAfterCommitKeepsBothTheEditAndTheUnstartedTurn() = runBlocking {
        val session = object : ChatSession(this, {}, durableThreads = true) {
            override fun prepareTurn(request: SessionRequest): SessionExchange = error("Unexpected dispatch after history edit")
        }
        val prior = Message(role = Role.User, text = "Before")
        val thread = Conversation(messages = listOf(prior))
        session.restore(SavedWorkspace(history = listOf(thread)))
        session.openConversation(thread.id)
        session.setDraft("Next turn")
        val prepared = requireNotNull(session.prepareSend("fixture", emptyMap(), null, null))
        requireNotNull(session.projectSend(prepared))
        assertTrue(session.editMessage(prior.id, "After"))
        session.setDraft("Keep this edit")
        val edited = session.state.value.current
        assertEquals(null, session.projectSend(prepared))
        assertTrue(session.acceptSend(prepared))
        val installed = session.snapshot().history.single()
        assertEquals(edited.messages + prepared.user + prepared.reply.copy(status = Generation.Stopped), installed.messages)
        assertEquals(edited.versions, installed.versions)
        assertEquals("Keep this edit", session.state.value.draft.text)
    }

    @Test fun deletingAndReimportingIdenticalHistoryInvalidatesAnOutstandingSend() = runBlocking {
        val session = object : ChatSession(this, {}, durableThreads = true) {
            override fun prepareTurn(request: SessionRequest): SessionExchange = error("Unexpected exchange for a replacement")
        }
        val thread = Conversation(messages = listOf(Message(role = Role.User, text = "Original")))
        session.restore(SavedWorkspace(history = listOf(thread)))
        session.openConversation(thread.id)
        session.setDraft("Next turn")
        val prepared = requireNotNull(session.prepareSend("fixture", emptyMap(), null, null))
        requireNotNull(session.projectSend(prepared))
        session.deleteConversation(thread.id)
        assertFalse(session.acceptSend(prepared))
        session.adoptImportedThread(thread, Draft("Imported draft"))
        assertFalse(session.acceptSend(prepared))
        assertEquals(thread, session.snapshot().history.single())
        assertEquals(Draft("Imported draft"), session.snapshot().drafts[thread.id])
    }

    @Test fun closingAnOwnerInterruptsBothItsThreadsAndLeavesTheOtherOwnerRunning() = runBlocking {
        withTimeout(10_000) {
            val closing = newOwner()
            val other = newOwner()
            try {
                // Identical stored thread IDs belong to different session owners.
                val shared = Conversation(id = "shared-thread")
                for (owner in listOf(closing, other)) {
                    owner.restore(SavedWorkspace(history = listOf(shared)))
                    owner.openConversation(shared.id)
                }
                val first = closing.sendPrompt("first")
                closing.newConversation()
                val second = closing.sendPrompt("second")
                val survivor = other.sendPrompt("survivor")
                for (turn in listOf(first, second, survivor)) turn.waiting.await()
                assertEquals(first.request.chat.id, survivor.request.chat.id)
                assertTrue(second.request.chat.id != first.request.chat.id)
                closing.selectModel(Mode.Chat, RemoteModel("fixture", "another selection"))

                closing.close()
                for (turn in listOf(first, second)) turn.finished.await()
                closing.close()
                closing.stop()
                for (turn in listOf(first, second)) {
                    // A late tool result still has the original row and revision IDs.
                    turn.recordAnswer(turn.completed)
                    closing.assertStopped(turn, Outcome.INTERRUPTED)
                }
                assertEquals(survivor.partial, other.row(survivor))
                assertTrue(survivor.terminals.isEmpty())
                assertFalse(survivor.finished.isCompleted)
                survivor.release.complete(Unit)
                survivor.finished.await()
                assertEquals(survivor.completed, other.row(survivor))
                assertEquals(listOf(survivor.completed to Outcome.COMPLETED), survivor.terminals)
                assertEquals(listOf(first, second), closing.exchanges)
                assertEquals(listOf(survivor), other.exchanges)
                assertTrue((closing.exchanges + other.exchanges).all { it.opens == 1 && it.writes == 1 })
            } finally {
                closing.scope.cancel()
                other.scope.cancel()
            }
        }
    }

    @Test fun scopeCancellationBeforeCloseKeepsOwnerLossAndExplicitStopDistinct() = runBlocking {
        withTimeout(10_000) {
            val owner = newOwner()
            try {
                val stopped = owner.sendPrompt("stopped")
                stopped.waiting.await()
                owner.stop()
                stopped.finished.await()
                owner.newConversation()
                val lost = owner.sendPrompt("lost")
                lost.waiting.await()

                // Let coroutine cleanup finish before the host's explicit owner-close callback.
                owner.scope.coroutineContext.job.cancelAndJoin()
                owner.close()
                owner.close()
                stopped.recordAnswer(stopped.completed)
                lost.recordAnswer(lost.completed)
                owner.assertStopped(stopped, Outcome.CANCELLED)
                owner.assertStopped(lost, Outcome.INTERRUPTED)
                assertEquals(listOf(stopped, lost), owner.exchanges)
                assertTrue(owner.exchanges.all { it.opens == 1 && it.writes == 1 })
            } finally { owner.scope.cancel() }
        }
    }

    @Test fun closingBeforeTransportStartupDoesNotOpenOrDispatchTheQueuedReply() = runBlocking {
        withTimeout(10_000) {
            val owner = newOwner()
            try {
                val queued = owner.sendPrompt("queued")
                assertEquals(Generation.Sending, owner.row(queued).status)
                assertEquals(0, queued.opens)
                owner.close()
                owner.close()
                queued.release.complete(Unit)
                yield()
                owner.scope.coroutineContext.job.children.toList().forEach { it.join() }
                val row = owner.row(queued)
                assertEquals(Generation.Stopped, row.status)
                assertEquals(queued.request.reply.remoteModel, row.remoteModel)
                assertTrue(row.text.isEmpty() && row.toolCalls.isEmpty())
                assertEquals(listOf(queued), owner.exchanges)
                assertEquals(0, queued.opens)
                assertEquals(0, queued.writes)
                assertTrue(queued.terminals.size <= 1 && queued.terminals.all { it == (row to Outcome.INTERRUPTED) })
            } finally { owner.scope.cancel() }
        }
    }
}
