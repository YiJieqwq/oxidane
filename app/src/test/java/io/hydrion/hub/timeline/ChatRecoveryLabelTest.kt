package io.hydrion.hub.timeline

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.hydrion.hub.R
import io.hydrion.hub.model.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ChatRecoveryLabelTest : PlainChatFixture() {
    @Test fun recoveredAndStoppedVersionsKeepTheirOwnLabelsAcrossThreadsAndForks() {
        val app = isolatedApp()
        val old = ThreadChatStore(AppRestoreStore.current(app).threads(app.filesDir), "previous-recorder")
        val prompt = Message(id = "question", role = Role.User, text = "Synthetic question")
        val interrupted = Message(id = "answer", sourceId = "source-A", role = Role.Assistant,
            replyTo = prompt.id, status = Generation.Stopped, text = "Identical saved response")
        val stopped = interrupted.copy(sourceId = "source-B")
        val first = Conversation(title = "First", messages = listOf(prompt, interrupted),
            versions = mapOf(interrupted.id to MessageVersions(0, listOf(stopped))))
        val other = Conversation(title = "Second", messages = listOf(prompt, interrupted))
        assertTrue(old.write(HistoryChanges().full(SavedWorkspace(history = listOf(first, other)))))
        runBlocking {
            suspend fun dispatch(chat: Conversation, row: Message, stop: Boolean) {
                val request = ChatDispatch(old, chat.id, row) { true }.also { it.inputs = listOf(prompt) }
                request.written(request.beforeWrite())
                if (stop) request.finish(Outcome.CANCELLED)
            }
            dispatch(first, interrupted, stop = false)
            dispatch(first, stopped, stop = true)
            dispatch(other, interrupted, stop = true)
        }

        val vm = attach(app, null, ResponsesTransport { error("Reading a saved label must not transmit a request") })
        fun label(res: Int) = screen.onNodeWithText(screen.activity.getString(res))
        fun checkLabel(recovered: Boolean) {
            label(if (recovered) R.string.recorded_interrupted else R.string.turn_stopped).assertIsDisplayed()
            label(if (recovered) R.string.turn_stopped else R.string.recorded_interrupted).assertDoesNotExist()
        }
        try {
            screen.runOnIdle { vm.openConversation(first.id) }
            checkLabel(true)
            val saved = screen.runOnIdle { vm.state.value.current }
            assertEquals(setOf(interrupted.sourceId), saved.recoveredInterruptedSources)
            // Saved message/config JSON remains identical; only a real SQLite receipt can restore the label.
            assertEquals(writeConversation(saved.copy(recoveredInterruptedSources = emptySet())).toString(),
                writeConversation(saved).toString())
            assertTrue(readConversation(writeConversation(saved)).recoveredInterruptedSources.isEmpty())

            screen.onNodeWithContentDescription(screen.activity.getString(R.string.turn_next)).performClick()
            checkLabel(false)
            screen.onNodeWithContentDescription(screen.activity.getString(R.string.turn_previous)).performClick()
            checkLabel(true)
            screen.runOnIdle { vm.openConversation(other.id) }
            checkLabel(false)

            screen.runOnIdle { vm.openConversation(first.id); assertTrue(vm.forkMessage(interrupted.id)) }
            checkLabel(false)
            val branch = screen.runOnIdle { vm.state.value.current }
            assertNotEquals(first.id, branch.id)
            assertNotEquals(interrupted.sourceId, branch.messages.last().sourceId)
            assertTrue(branch.recoveredInterruptedSources.isEmpty())

            screen.runOnIdle {
                vm.openConversation(first.id)
                assertTrue(vm.editMessage(interrupted.id, "Independent revision"))
                val edited = vm.state.value.current
                assertFalse(edited.messages.last().sourceId in edited.recoveredInterruptedSources)
            }
            label(R.string.recorded_interrupted).assertDoesNotExist()
        } finally {
            screen.runOnUiThread { owner.viewModelStore.clear() }
        }
    }
}
