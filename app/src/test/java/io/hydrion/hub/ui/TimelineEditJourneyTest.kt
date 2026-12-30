package io.hydrion.hub.ui

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.TextRange
import androidx.lifecycle.*
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import io.hydrion.hub.MainActivity
import io.hydrion.hub.R
import io.hydrion.hub.model.*
import io.hydrion.hub.provider.*
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.flow.flowOf
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-h915dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TimelineEditJourneyTest {
    @get:Rule val screen = createAndroidComposeRule<MainActivity>()
    private val owner = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }
    private lateinit var vm: HubViewModel
    private lateinit var db: ThreadChatStore
    private val requests = CopyOnWriteArrayList<String>()
    private val model = ProviderModel("reviewer", "Review", profile = ModelProfile(externalId = "review-wire"))
    private val provider = Provider("fixture", Mode.Chat, "Fixture", ChatProtocol.ResponsesHttp.label,
        "https://fixture.invalid/v1", listOf(model))
    private val note = "Review summary with one open issue"
    private val next = Message(id = "q3", role = Role.User, text = "What remains?")
    private val review = "Review notes " + "detail ".repeat(140) + "End."
    private val draft = "Unsent draft"
    private val user = Message(id = "q", role = Role.User, text = "Review this synthetic example")
    private val calls = listOf(ReplyToolCall("review", ToolCallState.Completed, arguments = "{}", result = "local-only",
        slot = 0, delivery = ToolResultDelivery.Acknowledged))
    private val source = Message(id = "a", role = Role.Assistant, text = review, replyTo = user.id, toolCalls = calls,
        replySteps = listOf(ReplyStep.Tool(0)))
    private val answer = Message(id = "a2", role = Role.Assistant, replyTo = "q2", text = "Keep first then replace here then last")

    private fun waitFor(condition: () -> Boolean) = screen.waitUntil(15_000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }

    private fun open(initial: Conversation? = null) {
        val host = screen.activity
        val directory = Files.createTempDirectory(host.cacheDir.toPath(), "timeline-edit-").toFile()
        val app = object : Application() {
            init { attachBaseContext(host.applicationContext) }
            override fun getApplicationContext(): Context = this
            override fun getFilesDir() = directory
            override fun getSharedPreferences(name: String, mode: Int) = baseContext.getSharedPreferences(directory.name + name, mode)
        }
        val chat = initial ?: Conversation(id = "source", title = "Synthetic review", contextStart = user.id,
            modelRoutes = mapOf(Mode.Chat to RemoteModel(provider.id, model.id)),
            messages = listOf(user, source, Message(id = "q2", role = Role.User, text = "Next?"), answer))
        db = ThreadChatStore(AppRestoreStore.current(app).threads(app.filesDir))
        assertTrue(db.write(HistoryChanges().full(SavedWorkspace(listOf(chat), drafts = mapOf(chat.id to Draft(text = draft))))))
        screen.runOnIdle {
            val factory = object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = HubViewModel(app) { _, request, pending ->
                    requests.add(request.body.toString())
                    flowOf(pending.copy(status = Generation.Completed, text = "Fixture response"))
                } as T
            }
            vm = ViewModelProvider(owner, factory)[HubViewModel::class.java]
        }
        waitFor { vm.workspaceLoad.value != WorkspaceLoad.Reading }
        assertEquals(WorkspaceLoad.Ready, vm.workspaceLoad.value)
        screen.activityRule.scenario.onActivity { activity ->
            vm.providers.save(provider, "offline-fixture", model.id)
            vm.openConversation(chat.id)
            activity.setContent { CompositionLocalProvider(LocalViewModelStoreOwner provides owner) { HydrionApp() } }
        }
        openEditor()
    }

    private fun openEditor() {
        screen.openConversationTimeline()
        screen.onNodeWithTag("header-more").performClick()
        screen.onNode(hasText(screen.activity.getString(R.string.timeline_edit_context)) and hasClickAction()).performClick()
        screen.onNodeWithTag("timeline-edit-list").assertIsDisplayed()
        screen.onNodeWithTag("timeline-select-0").assertDoesNotExist()
        screen.onNodeWithTag("timeline-select-2").assertDoesNotExist()
    }

    @After fun close() = screen.runOnIdle { owner.viewModelStore.clear() }
    private val chat get() = vm.state.value.current
    private fun wire(protocol: ChatProtocol) = chatTranscript((chat.messages + next).chatRequestHistory(),
        model, provider.copy(protocol = protocol.label), protocol, { error("no attachment access") }).toString()
    private fun tap(tag: String) = screen.onNodeWithTag(tag).performScrollTo().assertIsEnabled().performClick()

    private fun openMiddleVersion() {
        val reply = Message(id = "a", role = Role.Assistant, replyTo = user.id, promptSourceId = user.sourceId,
            text = "Keep north and south intact", sourceId = "middle", sourceCreatedAt = 1700000002000L)
        val first = reply.copy(text = "First edition", sourceId = "first", sourceCreatedAt = 1700000001000L)
        val last = reply.copy(text = "Third edition", sourceId = "last", sourceCreatedAt = 1700000003000L)
        open(Conversation(id = "source", title = "Edit passages", messages = listOf(user, reply),
            versions = mapOf(reply.id to MessageVersions(1, listOf(first, last))),
            modelRoutes = mapOf(Mode.Chat to RemoteModel(provider.id, model.id))))
        assertEquals(1, chat.versions.getValue(reply.id).selected)
        tap("timeline-select-1")
    }

    private fun pin(word: String) {
        val start = chat.messages[1].text.indexOf(word)
        assertTrue(start >= 0)
        screen.onNodeWithTag("timeline-original").performTextInputSelection(TextRange(start, start + word.length))
        tap("timeline-use-selection")
    }

    @Test fun reselectDiscardsTheOldReplacementButRevisingKeepsTheCurrentOne() {
        openMiddleVersion()
        val original = chat
        val field = screen.onNodeWithTag("timeline-replacement")
        fun text() = field.fetchSemanticsNode().config[SemanticsProperties.EditableText].text
        fun action(id: Int) = screen.onNode(hasText(screen.activity.getString(id)) and hasClickAction())
            .performScrollTo().performClick()
        pin("north")
        field.performTextReplacement("north-only")
        screen.onNodeWithTag("timeline-preview").assertIsEnabled()
        action(R.string.timeline_edit_reselect)
        pin("south")
        assertEquals("", text())
        screen.onNodeWithTag("timeline-preview").assertIsNotEnabled()
        field.performTextReplacement("delta")
        tap("timeline-preview")
        screen.onNodeWithTag("timeline-preview-text").assertTextEquals("Keep north and delta intact")
        action(R.string.timeline_edit_revise)
        assertEquals("delta", text())
        assertEquals(original.messages, chat.messages)
        assertEquals(original.versions, chat.versions)
        assertEquals(draft, vm.state.value.draft.text)
        assertTrue(requests.isEmpty())
    }

    private fun verifyVersionChange(alreadyPreviewing: Boolean) {
        openMiddleVersion()
        val original = chat
        pin("south")
        screen.onNodeWithTag("timeline-replacement").performTextReplacement("delta")
        screen.onNodeWithTag("timeline-preview").assertIsEnabled()
        if (alreadyPreviewing) {
            tap("timeline-preview")
            screen.onNodeWithTag("timeline-preview-text").assertTextEquals("Keep north and delta intact")
            screen.onNodeWithTag("timeline-save").assertIsEnabled()
        }
        fun assertDiscarded() {
            screen.onNodeWithText(screen.activity.getString(R.string.timeline_edit_changed)).assertIsDisplayed()
            listOf("timeline-replacement", "timeline-preview", "timeline-preview-text", "timeline-impact", "timeline-save")
                .forEach { screen.onNodeWithTag(it).assertDoesNotExist() }
        }
        screen.runOnIdle { vm.chooseMessageVersion("a", 0) }
        assertDiscarded()
        assertEquals("First edition", chat.messages[1].text)
        screen.runOnIdle { vm.chooseMessageVersion("a", 1) }
        assertDiscarded()
        assertEquals(original.messages, chat.messages)
        assertEquals(original.versions, chat.versions)
        assertEquals(draft, vm.state.value.draft.text)
        assertTrue(requests.isEmpty())
    }

    @Test fun changingVersionBeforePreviewInvalidatesTheProposal() = verifyVersionChange(false)

    @Config(qualifiers = "zh-rCN-w320dp-h730dp")
    @Test fun changingVersionWithPreviewOpenHidesTheStalePreview() = verifyVersionChange(true)

    private fun previewWhole() {
        tap("timeline-select-1")
        screen.onNodeWithTag("timeline-use-selection").assertDoesNotExist()
        tap("timeline-use-whole")
        screen.onNodeWithTag("timeline-preview").assertIsNotEnabled()
        screen.onNodeWithTag("timeline-replacement").performTextReplacement(note)
        tap("timeline-preview")
        screen.onNodeWithTag("timeline-preview-text").assertTextEquals(note)
        assertEquals(review, chat.messages[1].text)
    }

    private fun expectImpact(id: Int) {
        val expected = screen.activity.getString(id)
        waitFor { screen.onAllNodes(hasTestTag("timeline-impact") and hasText(expected)).fetchSemanticsNodes().size == 1 }
    }

    private fun replaceWhole() {
        previewWhole()
        expectImpact(R.string.context_preview_included)
        tap("timeline-save")
        assertEquals(note, chat.messages[1].text)
        assertTrue(requests.isEmpty())
    }

    @Test fun originalAndUndoAreIdenticalAndOnlyTheNextExplicitSendUsesTheEditedReply() {
        open()
        val original = chat.messages
        val protocols = listOf(ChatProtocol.ResponsesHttp, ChatProtocol.ChatCompletionsHttp)
        val before = protocols.associateWith(::wire)
        val oldTarget = requireNotNull(vm.timelineTarget(original[1]))
        replaceWhole()
        assertEquals(original[1], chat.versions.getValue("a").others.single())
        assertEquals(original[0], chat.messages[0])
        assertEquals(original[3], chat.messages[3])
        assertTrue(chat.messages[1].toolCalls.isEmpty())
        assertNotEquals(original[1].sourceId, chat.messages[1].sourceId)
        assertEquals(draft, vm.state.value.draft.text)
        screen.runOnIdle { assertNull(vm.applyTimelineEdit(oldTarget, 0, review.length, "stale")) }
        for (protocol in protocols) {
            val edited = wire(protocol)
            val old = before.getValue(protocol)
            assertTrue(old.contains(review) && !old.contains("local-only"))
            assertTrue(edited.contains(note) && !edited.contains(review))
            assertTrue(edited.length < old.length)
            println("preview protocol=" + protocol + " beforeBytes=" + old.toByteArray().size +
                " afterBytes=" + edited.toByteArray().size)
        }
        waitFor { db.load().history.single().messages[1].text == note }
        assertEquals(calls, db.load().history.single().versions.getValue("a").others.single().toolCalls)
        tap("timeline-undo")
        assertEquals(original, chat.messages)
        assertEquals(before, protocols.associateWith(::wire))
        waitFor { db.load().history.single().messages[1].text == review }
        assertEquals(calls, db.load().history.single().messages[1].toolCalls)
        assertTrue(requests.isEmpty())
        replaceWhole()
        screen.onNodeWithContentDescription(screen.activity.getString(R.string.settings_back)).performClick()
        screen.returnFromTimeline()
        screen.onNodeWithTag("chat-draft-editor").performClick().performTextReplacement(next.text)
        screen.onNodeWithContentDescription("发送消息").assertIsEnabled().performClick()
        waitFor { requests.size == 1 && !vm.state.value.isGenerating }
        val input = JSONObject(requests.single()).getJSONArray("input")
        assertEquals(5, input.length())
        assertTrue(input.toString().contains(note))
        assertFalse(input.toString().contains(review))
        assertFalse(input.toString().contains("local-only"))
        assertEquals("assistant", input.getJSONObject(1).getString("role"))
        assertEquals(next.text, input.getJSONObject(4).getString("content"))
        println("explicit requests=" + requests.size + " original restored with real local tool pair")
    }

    @Config(qualifiers = "zh-rCN-w320dp-h730dp")
    @Test fun chineseNarrowScreenSelectionKeepsBothSidesAndCanBeUndone() {
        open()
        tap("timeline-select-3")
        val start = answer.text.indexOf("replace here")
        screen.onNodeWithTag("timeline-original").performTextInputSelection(TextRange(start, start + "replace here".length))
        tap("timeline-use-selection")
        screen.onNodeWithTag("timeline-replacement").performTextReplacement("摘要")
        tap("timeline-preview")
        val replacement = "Keep first then 摘要 then last"
        screen.onNodeWithTag("timeline-preview-text").assertTextEquals(replacement)
        tap("timeline-save")
        assertEquals(replacement, chat.messages[3].text)
        tap("timeline-undo")
        assertEquals(answer.text, chat.messages[3].text)
        assertTrue(requests.isEmpty())
    }

    @Test fun editionInAUserForkNeverChangesTheSourceThreadOrItsDraft() {
        open()
        val parent = chat
        val parentBody = wire(ChatProtocol.ResponsesHttp)
        val originalTarget = requireNotNull(vm.timelineTarget(parent.messages[1]))
        screen.onNodeWithContentDescription(screen.activity.getString(R.string.settings_back)).performClick()
        screen.returnFromTimeline()
        screen.onNodeWithTag("message-timeline").performScrollToKey("a2")
        screen.onNode(hasContentDescription(screen.activity.getString(R.string.turn_more_reply)) and
            hasAnyAncestor(hasTestTag("message-turn-a2"))).performScrollTo().performClick()
        screen.onNode(hasText(screen.activity.getString(R.string.turn_fork)) and hasClickAction())
            .performScrollTo().assertIsDisplayed().performClick()
        val branch = chat.id
        assertNotEquals(parent.id, branch)
        assertNull(chat.environmentId)
        waitFor { db.load().history.any { it.id == branch } }
        screen.runOnIdle { assertNull(vm.applyTimelineEdit(originalTarget, 0, review.length, "wrong thread")) }
        openEditor()
        replaceWhole()
        assertTrue(wire(ChatProtocol.ResponsesHttp).contains(note))
        waitFor { db.load().history.single { it.id == branch }.messages[1].text == note }
        screen.onNodeWithContentDescription(screen.activity.getString(R.string.settings_back)).performClick()
        screen.runOnIdle { vm.openConversation(parent.id) }
        assertEquals(parentBody, wire(ChatProtocol.ResponsesHttp))
        assertEquals(parent.messages, chat.messages)
        assertEquals(draft, vm.state.value.draft.text)
        assertTrue(requests.isEmpty())
        println("fork selection independent, source messages and draft unchanged, requests=0")
    }

    @Test fun previewDistinguishesAnEarlierReplyOutsideTheActiveContextWithoutSending() {
        open()
        screen.runOnIdle { vm.setContextStart("q2") }
        val original = chat.messages
        previewWhole()
        expectImpact(R.string.context_preview_before_start)
        screen.onNodeWithContentDescription(screen.activity.getString(R.string.settings_back)).performClick()
        assertEquals(original, chat.messages)
        assertEquals("q2", chat.contextStart)
        assertTrue(chat.versions.isEmpty())
        assertTrue(requests.isEmpty())
        assertEquals(draft, vm.state.value.draft.text)
    }
}
