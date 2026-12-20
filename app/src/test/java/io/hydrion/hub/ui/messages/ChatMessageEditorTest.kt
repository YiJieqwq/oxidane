package io.hydrion.hub.ui.messages

import android.os.Looper
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.text.AnnotatedString
import io.hydrion.hub.R
import io.hydrion.hub.model.*
import io.hydrion.hub.timeline.PlainChatFixture
import io.hydrion.hub.ui.tapInChat
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@Config(sdk = [35], qualifiers = "zh-rCN-w400dp-h869dp-night-xhdpi", shadows = [HeadlessMagnifier::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ChatMessageEditorTest : PlainChatFixture() {
    private val prompt = Message(role = Role.User, text = "When should we leave?")
    private val reply = Message(role = Role.Assistant, replyTo = prompt.id, text = "At noon.")
    private val chat = Conversation(title = "Harbour walk", messages = listOf(prompt, reply))
    private val file = Attachment("map", "route.txt", uri = "content://fixture/route", mimeType = "text/plain")
    private val draft = Draft("Meet at the old pier", attachments = listOf(file))
    private val requests = AtomicInteger()
    private lateinit var vm: HubViewModel

    @Before fun open() {
        val app = isolatedApp()
        val store = ThreadChatStore(AppRestoreStore.current(app).threads(app.filesDir))
        assertTrue(store.write(HistoryChanges().full(SavedWorkspace(history = listOf(chat),
            drafts = mapOf(chat.id to draft), lastThreads = mapOf(chat.assistantId to chat.id)))))
        vm = attach(app, null, ResponsesTransport {
            requests.incrementAndGet()
            error("Editing must not dispatch a request")
        })
        screen.runOnIdle { vm.openConversation(chat.id) }
    }

    @After fun release() = screen.runOnUiThread { owner.viewModelStore.clear() }

    private fun tag(id: String) = screen.onNodeWithTag(id, useUnmergedTree = true)
    private fun label(id: Int) = screen.activity.getString(id)
    private fun action(id: Int) = screen.onNode((hasText(label(id)) or hasContentDescription(label(id))) and hasClickAction())
    private fun SemanticsNodeInteraction.tap() = assertIsDisplayed().assertIsEnabled().performTouchInput { click() }

    private fun edit(message: Message) {
        val assistant = message.role == Role.Assistant
        val entry = if (assistant) R.string.turn_more_reply else R.string.turn_edit
        screen.tapInChat(screen.onNode(hasContentDescription(label(entry)) and
            hasAnyAncestor(hasTestTag("message-turn-${message.id}"))))
        if (assistant) {
            screen.onNode(hasText(label(R.string.turn_edit)) and hasClickAction()).performScrollTo().tap()
            tag("assistant-edit-field").assertIsDisplayed()
        } else {
            tag("user-edit-original").assertIsDisplayed()
            tag("user-edit-field").assertIsDisplayed()
        }
        screen.onNode(hasSetTextAction() and hasText(message.text)).assertIsDisplayed()
    }

    private fun checkReturned(edited: Message? = null, replacement: String = "") {
        tag("assistant-edit-field").assertDoesNotExist()
        tag("user-edit-field").assertDoesNotExist()
        tag("user-edit-original").assertDoesNotExist()
        screen.onNode(hasSetTextAction() and hasText(draft.text)).assertIsDisplayed()
        tag("draftFile:${file.id}").assertIsDisplayed()
        val state = screen.runOnIdle { vm.state.value }
        assertEquals(draft.text, state.draft.text)
        assertEquals(draft.attachments, state.draft.attachments)
        assertEquals(chat.id, state.current.id)
        assertEquals(chat.messages.map { it.id }, state.current.messages.map { it.id })
        assertEquals(chat.messages.map { if (it.id == edited?.id) replacement else it.text },
            state.current.messages.map { it.text })
        if (edited == null) assertTrue(state.current.versions.isEmpty()) else {
            assertEquals(setOf(edited.id), state.current.versions.keys)
            assertEquals(edited.text, state.current.versions.getValue(edited.id).others.single().text)
        }
        assertFalse(state.isGenerating)
        assertEquals(0, requests.get())
    }

    @Test fun replyHandleResizesWithinBoundsAndDismissingKeepsTheOriginal() {
        edit(reply)
        val handle = tag("assistant-edit-handle")
        val root = screen.onNode(isRoot() and hasAnyDescendant(hasTestTag("assistant-edit-handle")), true)
        val window = root.fetchSemanticsNode().boundsInWindow
        fun height() = tag("assistant-edit-panel").assertIsDisplayed().fetchSemanticsNode().boundsInWindow.height
        fun dragTo(fraction: Float) {
            val start = handle.assertIsDisplayed().fetchSemanticsNode().boundsInWindow.center - window.topLeft
            root.performTouchInput { swipe(start, Offset(start.x, window.height * fraction), durationMillis = 450) }
            screen.waitForIdle()
        }
        val original = height()
        dragTo(.02f)
        val high = height()
        assertTrue("Raise from $original to $high in $window",
            high > original && high in window.height * .8f..window.height * .92f)
        dragTo(.9f)
        val low = height()
        assertTrue("Lower from $high to $low in $window",
            low < original && low in window.height * .32f..window.height * .42f)
        dragTo(.9f)
        assertEquals(low, height(), 2 * screen.density.density)

        val long = (1..40).joinToString("\n") { "Harbour stop $it" }
        screen.onNode(hasSetTextAction() and hasText(reply.text)).performTextReplacement(long)
        tag("assistant-edit-field").performTouchInput { swipeUp() }
        assertEquals(low, height(), 2 * screen.density.density)
        screen.onNode(hasSetTextAction() and hasText(long)).assertExists()
        root.performTouchInput { click(Offset(center.x, window.height * .18f)) }
        checkReturned()
    }

    @Test @Config(qualifiers = "en-rUS-w320dp-h640dp-night-xhdpi")
    fun narrowReplySaveCreatesOnlyALocalRevision() {
        edit(reply)
        val revised = "At ten.\nBring the tide table."
        screen.onNode(hasSetTextAction() and hasText(reply.text)).performTextReplacement(revised)
        val send = action(R.string.turn_save_continue).assertIsDisplayed().fetchSemanticsNode().boundsInWindow
        val title = screen.onNodeWithText(label(R.string.turn_edit)).fetchSemanticsNode().boundsInWindow
        val save = action(R.string.settings_save).assertIsDisplayed().fetchSemanticsNode().boundsInWindow
        assertTrue("Distinct edit controls", send.right <= title.left && title.right <= save.left)
        action(R.string.settings_save).tap()
        checkReturned(reply, revised)
    }

    @Test fun onlyEmptyBackdropCancelsWhenTappingAroundTheOriginalAndComposer() {
        edit(prompt)
        val revised = "Board at noon"
        tag("user-edit-field").performTextReplacement(revised)
        screen.onNodeWithText(label(R.string.turn_edit)).performTouchInput { click() }
        tag("user-edit-composer").performTouchInput { click(Offset(center.x, 3f)) }
        tag("user-edit-original").performTouchInput { click() }
        screen.onNode(hasSetTextAction() and hasText(revised)).assertIsDisplayed()
        tag("user-edit-backdrop").performTouchInput { click() }
        checkReturned()
    }

    @Test fun userCancelAndLocalSaveBothRestoreTheOrdinaryDraftAndAttachment() {
        edit(prompt)
        screen.onNode(hasSetTextAction() and hasText(prompt.text)).performTextReplacement("Discard this")
        tag("user-edit-original").assertIsDisplayed()
        action(R.string.settings_cancel).tap()
        checkReturned()

        edit(prompt)
        val revised = "What time does the boat leave?"
        screen.onNode(hasSetTextAction() and hasText(prompt.text)).performTextReplacement(revised)
        action(R.string.settings_save).tap()
        checkReturned(prompt, revised)
    }

    private fun prepareUserSend(revised: String): HubState {
        val before = screen.runOnIdle { vm.state.value }
        assertEquals("demo-chat", vm.providers.catalog.value.selectedEntry(Mode.Chat)?.second?.id)
        assertNull(before.current.messages.last().remoteModel)
        edit(prompt)
        screen.onNode(hasSetTextAction() and hasText(prompt.text)).performTextReplacement(revised)
        tag("user-edit-original").assertIsDisplayed()
        assertEquals(before, screen.runOnIdle { vm.state.value })
        assertEquals(0, requests.get())
        return before
    }

    // Drive the built-in offline generator. The fixture still fails any attempted HTTP request.
    private fun awaitSavedReply(revised: String): SavedWorkspace {
        val store = requireNotNull(vm.threadStore)
        val main = shadowOf(Looper.getMainLooper())
        screen.waitUntil(20_000) {
            main.idleFor(Duration.ofMillis(200))
            val current = vm.state.value.current
            val last = current.messages.last()
            last.prompt == revised && !last.status.isActive &&
                store.load().history.singleOrNull { it.id == current.id }?.messages?.lastOrNull() == last
        }
        tag("user-edit-field").assertDoesNotExist()
        val current = screen.runOnIdle { vm.state.value.current }
        val saved = store.load()
        val persisted = saved.history.single { it.id == current.id }
        assertEquals(current.messages, persisted.messages)
        assertEquals(current.versions, persisted.versions)
        assertEquals(listOf(Role.User, Role.Assistant), current.messages.map { it.role })
        val (question, answer) = current.messages
        assertEquals(revised, question.text)
        assertEquals(revised, answer.prompt)
        assertEquals(question.id, answer.replyTo)
        assertEquals(question.sourceId, answer.promptSourceId)
        assertTrue(question.attachments.isEmpty() && answer.attachments.isEmpty())
        assertEquals(Generation.Completed, answer.status)
        assertTrue(answer.text.contains(revised))
        assertNull(answer.remoteModel)
        assertEquals(0, requests.get())
        return saved
    }

    @Test fun saveAndResendRevisesBothMessagesInPlaceAndRetainsTheUnsentDraft() {
        val revised = "When does the late ferry leave?"
        val before = prepareUserSend(revised)
        action(R.string.turn_save_send).tap()
        val saved = awaitSavedReply(revised)
        val updated = saved.history.single()
        assertEquals(chat.id, updated.id)
        assertEquals(setOf(prompt.id, reply.id), updated.versions.keys)
        for ((previous, active) in before.current.messages.zip(updated.messages)) {
            assertEquals(previous.id, active.id)
            assertNotEquals(previous.sourceId, active.sourceId)
            val versions = updated.versions.getValue(active.id)
            assertEquals(1, versions.selected)
            assertEquals(previous, versions.others.single())
        }
        assertEquals(draft, saved.drafts[chat.id])
        assertEquals(draft, screen.runOnIdle { vm.state.value.draft })
        tag("draftFile:${file.id}").assertIsDisplayed()
    }

    @Test fun branchMenuWaitsForExplicitSendAndKeepsOriginalHistoryAndDraftIsolated() {
        val revised = "Which pier should we use?"
        val before = prepareUserSend(revised)
        tag("user-edit-branch").tap()
        val send = screen.onNode(hasText(label(R.string.turn_send_in_branch)) and hasClickAction())
        send.assertIsDisplayed().assertIsEnabled()
        assertEquals(before, screen.runOnIdle { vm.state.value })
        assertEquals(0, requests.get())
        send.tap()
        val saved = awaitSavedReply(revised)
        val branch = screen.runOnIdle { vm.state.value.current }
        assertNotEquals(chat.id, branch.id)
        assertEquals(before.nextBranchTitle(), branch.title)
        assertTrue(branch.versions.isEmpty())
        assertTrue(branch.messages.none { next -> chat.messages.any { it.id == next.id || it.sourceId == next.sourceId } })
        assertEquals(setOf(chat.id, branch.id), saved.history.map { it.id }.toSet())
        assertEquals(before.current, saved.history.single { it.id == chat.id })
        assertEquals(draft, saved.drafts[chat.id])
        assertEquals(Draft(), screen.runOnIdle { vm.state.value.draft })
        tag("draftFile:${file.id}").assertDoesNotExist()
        screen.runOnIdle { vm.openConversation(chat.id) }
        checkReturned()
    }

    // Fetch both actions first. Separate performTextReplacement / performClick calls would
    // wait for recomposition and never exercise an IME commit arriving in the click's frame.
    private fun commitAndClick(previous: String, latest: String, button: SemanticsNodeInteraction) {
        val commit = screen.onNode(hasSetTextAction() and hasText(previous))
            .fetchSemanticsNode().config[SemanticsActions.SetText].action!!
        val click = button.assertIsDisplayed().assertIsEnabled()
            .fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
        screen.runOnIdle {
            assertTrue(commit(AnnotatedString(latest)))
            assertTrue(click())
        }
    }

    @Test fun userSaveReadsTheLastInputInTheSameFrame() {
        edit(prompt)
        val revised = "When should we leave for the island?"
        commitAndClick(prompt.text, revised, action(R.string.settings_save))
        checkReturned(prompt, revised)
    }

    @Test fun replySaveReadsTheLastInputInTheSameFrame() {
        edit(reply)
        val revised = "At noon, after the tide turns."
        commitAndClick(reply.text, revised, action(R.string.settings_save))
        checkReturned(reply, revised)
    }

    @Test fun resendUsesTheLatestPromptEvenBeforeRecomposition() {
        val penultimate = "Sail on Monday"
        val revised = "Sail on Tuesday"
        prepareUserSend(penultimate)
        commitAndClick(penultimate, revised, action(R.string.turn_save_send))
        assertEquals(revised, screen.runOnIdle { vm.state.value.current.messages.first().text })
        val saved = awaitSavedReply(revised)
        assertEquals(chat.id, saved.history.single().id)
        assertEquals(draft, saved.drafts[chat.id])
    }

    @Test fun clearingBeforeResendCannotSubmitThePreviousNonemptyText() {
        val penultimate = "Discard this question"
        val before = prepareUserSend(penultimate)
        commitAndClick(penultimate, "", action(R.string.turn_save_send))
        tag("user-edit-field").assertIsDisplayed()
        action(R.string.turn_save_send).assertIsNotEnabled()
        assertEquals(before, screen.runOnIdle { vm.state.value })
        action(R.string.settings_cancel).tap()
        checkReturned()
    }

    @Test fun branchMenuUsesTheFinalInputForTheConfirmedRoute() {
        val penultimate = "Sail from the east pier"
        val revised = "Sail from the west pier"
        val before = prepareUserSend(penultimate)
        tag("user-edit-branch").tap()
        val send = screen.onNode(hasText(label(R.string.turn_send_in_branch)) and hasClickAction())
        commitAndClick(penultimate, revised, send)
        val saved = awaitSavedReply(revised)
        assertNotEquals(chat.id, screen.runOnIdle { vm.state.value.current.id })
        assertEquals(before.current, saved.history.single { it.id == chat.id })
        assertEquals(draft, saved.drafts[chat.id])
    }

    @Test fun branchMenuCannotConfirmAnImageRouteAddedInTheClickFrame() {
        val penultimate = "Describe the ferry"
        val revised = "Draw the ferry"
        val before = prepareUserSend(penultimate)
        val edited = before.draft.copy(text = revised, attachments = prompt.attachments)
        assertTrue(selectedTool(Mode.Chat, edited)?.startsWith("图片生成") == true)
        tag("user-edit-branch").tap()
        val send = screen.onNode(hasText(label(R.string.turn_send_in_branch)) and hasClickAction())
        commitAndClick(penultimate, revised, send)
        screen.onNode(hasSetTextAction() and hasText(revised)).assertIsDisplayed()
        assertEquals(before, screen.runOnIdle { vm.state.value })
        action(R.string.settings_cancel).tap()
        checkReturned()
    }
}
