package io.hydrion.hub.timeline

import android.os.Looper
import android.view.View
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import io.hydrion.hub.MainActivity
import io.hydrion.hub.R
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import io.hydrion.hub.ui.composer.timelineCompletions
import io.hydrion.hub.model.*
import io.hydrion.hub.ui.openConversationTimeline
import io.hydrion.hub.ui.returnFromTimeline
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@Config(qualifiers = "en-rUS-w407dp-h904dp-night-mdpi")
class TimelineFilterInteractionTest : PlainChatFixture(createAndroidComposeRule<MainActivity>()) {
    private fun tag(id: String) = screen.onNodeWithTag(id, true)
    private val editor get() = tag("page-search-editor")

    private fun await(id: String, text: String? = null) {
        val matcher = if (text == null) hasTestTag(id) else hasTestTag(id) and hasText(text)
        screen.waitUntil(15_000) {
            shadowOf(Looper.getMainLooper()).idle()
            screen.onAllNodes(matcher, true).fetchSemanticsNodes().any { !it.boundsInRoot.isEmpty }
        }
        screen.onNode(matcher, true).assertIsDisplayed()
    }

    private fun checkEditor(expected: String) {
        assertEquals(expected, editor.assertIsFocused().fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
    }

    @Test fun completionsKeepFocusAndExpandOnlyTheChosenValue() = withTimeline(3) {
        editor.performTouchInput { click() }
        screen.runOnUiThread {
            val view = screen.activity.findViewById<View>(android.R.id.content)
            val ime = WindowInsetsCompat.Type.ime()
            ViewCompat.dispatchApplyWindowInsets(view, WindowInsetsCompat.Builder(ViewCompat.getRootWindowInsets(view)
                ?: WindowInsetsCompat.CONSUMED).setInsets(ime, Insets.of(0, 0, 0, 240)).setVisible(ime, true).build())
        }
        editor.performTextInput("from:as")
        await("timeline-complete:from:assistant")
        checkEditor("from:as")
        tag("timeline-complete:from:assistant").performClick()
        checkEditor("from:assistant ")
        await("page-search-count", "1/4") // Three replies and the second version of the first reply.
        editor.performTextReplacement("from:asst")
        await("page-search-count", "1/4")
        checkEditor("from:asst")
        tag("timeline-suggestions").assertDoesNotExist()
        tag("timeline-query-problem").assertDoesNotExist()

        editor.performTextClearance()
        tag("timeline-filter").assertIsEnabled().performClick()
        await("timeline-complete:is:")
        tag("timeline-complete:is:").performClick()
        await("timeline-complete:is:turn")
        checkEditor("is:")
        tag("timeline-complete:is:turn").performClick()
        await("page-search-count", "1/3")
        checkEditor("is:turn ")
        tag("timeline-query-problem").assertDoesNotExist()
        editor.performTextReplacement("turn:3")
        tag("timeline-filter").performClick()
        await("timeline-complete:from:")
        tag("timeline-complete:from:").performClick()
        await("timeline-complete:from:assistant")
        tag("timeline-complete:from:assistant").performClick()
        checkEditor("turn:3 from:assistant ")
        await("page-search-count", "1/1")
    }

    @Test fun addingAFilterDoesNotAttachItToATrailingHyphenInsideAWord() {
        for ((start, expected) in listOf(
            "keyword:ABC-" to "keyword:ABC- from:assistant ",
            "blue-" to "blue- from:assistant ",
            "blue -" to "blue -from:assistant ",
            "(-" to "(-from:assistant ",
            "-" to "-from:assistant ",
        )) {
            val value = TextFieldValue(start, TextRange(start.length))
            val field = timelineCompletions(value, manual = true).single { it.key == "from" }.apply(value)
            val suggestion = timelineCompletions(field, manual = false).single { it.value == "assistant" }
            assertEquals(expected, suggestion.apply(field).text)
        }
    }

    @Test fun manualFilterPreservesQuotesAndExistingTermsAtAnyCursor() {
        for (text in listOf("turn:3", "from:asst", "keyword:\"hello world\"", "from:\"hello world\"")) {
            for (position in 0..text.length) {
                val value = TextFieldValue(text, TextRange(position))
                val option = timelineCompletions(value, manual = true).single { it.key == "is" }
                assertEquals(text + " is:", option.apply(value).text)
                if ('"' in text) assertTrue(timelineCompletions(value, manual = false).isEmpty())
            }
        }
    }

    @Test fun datesFromEnglishHintsCanBeEnteredVerbatim() = checkDateExamples()

    @Config(qualifiers = "zh-rCN-w407dp-h904dp-night-mdpi")
    @Test fun datesFromChineseHintsCanBeEnteredVerbatim() = checkDateExamples()

    private fun checkDateExamples() = withTimeline(3) {
        editor.performTouchInput { click() }
        val problem = tag("timeline-query-problem")
        val day = """[0-9]{4}-[0-9]{2}-[0-9]{2}"""
        val sample = Regex("""$day(?:\.\.$day)?""")
        fun copyExamples(input: String, count: Int) {
            editor.performTextReplacement("date:$input")
            await("timeline-query-problem")
            val text = problem.fetchSemanticsNode().config[SemanticsProperties.Text].single().text
            val examples = sample.findAll(text).map { it.value }.toList()
            assertEquals(text, count, examples.size)
            assertTrue(text, ".." in examples.last())
            for (example in examples) {
                editor.performTextReplacement("date:$example")
                checkEditor("date:$example")
                problem.assertDoesNotExist()
                tag("page-search-total").assertTextEquals("3")
            }
        }
        copyExamples("2026-02-29", 2)
        copyExamples("2026-01-10..2026-01-01", 1)
        editor.performTextReplacement("date:2026-01-10..2026-01-10")
        problem.assertDoesNotExist()
    }

    @Test fun moreMovesOnlyTheRailAndPreservesTheExpandedSearchHit() = withTimeline(6) { chat ->
        fun menu() = tag("header-more").performTouchInput { click() }
        fun item(id: Int) = screen.onNodeWithText(screen.activity.getString(id))
        fun bounds(id: String) = tag(id).fetchSemanticsNode().boundsInRoot
        val query = "is:turn id:1 OR is:turn id:6"
        val id = chat.messages.first().chatTurnId()
        val card = "preview-card:$id"
        editor.performTouchInput { click() }.performTextReplacement(query)
        await("page-search-count", "1/2")
        await("page-match:$id")
        val toggle = tag("preview-toggle:$id")
        val expanded = hasStateDescription(screen.activity.getString(R.string.turn_expanded))
        toggle.performTouchInput { click() }.assert(expanded)
        val original = bounds(card)
        val rail = bounds("timeline-rail")
        val width = bounds("thread-timeline").width
        assertEquals(24f, rail.center.x, 1f)
        menu()
        item(R.string.timeline_rail_move_left).assertDoesNotExist()
        val right = item(R.string.timeline_rail_move_right).assertIsDisplayed()
        screen.mainClock.autoAdvance = false
        try {
            right.performTouchInput { click() }
            screen.mainClock.advanceTimeBy(96)
            val midway = bounds(card)
            assertTrue("Expected a partial slide: $original -> $midway",
                midway.left < original.left && midway.left > original.left - 24)
            assertEquals(original.width, midway.width, 0f)
            assertEquals(original.top, midway.top, 0f)
        } finally { screen.mainClock.autoAdvance = true }
        val moved = bounds(card)
        assertEquals(original.left - 24, moved.left, 0f)
        assertEquals(original.width, moved.width, 0f)
        assertEquals(original.top, moved.top, 0f)
        assertEquals(width - 24, bounds("timeline-rail").center.x, 1f)
        toggle.assert(expanded)
        editor.assertTextContains(query)
        tag("page-search-count").assertTextEquals("1/2")
        tag("page-match:$id").assertIsDisplayed()
        screen.returnFromTimeline()
        menu()
        item(R.string.timeline_rail_move_left).assertDoesNotExist()
        item(R.string.timeline_rail_move_right).assertDoesNotExist()
        item(R.string.conversation_timeline).performTouchInput { click() }
        await("timeline-rail")
        assertEquals(width - 24, bounds("timeline-rail").center.x, 1f)
        menu()
        item(R.string.timeline_rail_move_left).assertIsDisplayed().performTouchInput { click() }
        assertEquals(rail.center.x, bounds("timeline-rail").center.x, 0f)
    }

    @Test fun timelineSidebarKeepsTheQuerySelectedHitAndPositionWhenDismissed() = withTimeline(33) { chat ->
        val query = "is:turn id:1 OR is:turn id:33"
        val hit = "page-match:" + chat.messages[chat.messages.lastIndex - 1].chatTurnId()
        editor.performTouchInput { click() }
        editor.performTextReplacement(query)
        await("page-search-count", "1/2")
        screen.onNodeWithContentDescription(screen.activity.getString(R.string.page_search_next)).performClick()
        await("page-search-count", "2/2")
        await(hit)
        val y = tag(hit).fetchSemanticsNode().boundsInRoot.top
        fun roundTrip(dismiss: () -> Unit) {
            screen.onNodeWithContentDescription(screen.activity.getString(R.string.header_sidebar))
                .assertHasClickAction().performTouchInput { click() }
            tag("drawer-settings").assertIsDisplayed()
            dismiss()
            tag("drawer-sheet").assertIsNotDisplayed()
            tag("thread-timeline").assertIsDisplayed()
            editor.assertTextContains(query)
            tag("page-search-count").assertTextEquals("2/2")
            assertEquals(y, tag(hit).assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top, 1f)
        }
        roundTrip { screen.runOnUiThread { screen.activity.onBackPressedDispatcher.onBackPressed() } }
        roundTrip { screen.onRoot().performTouchInput { click(percentOffset(.94f, .5f)) } }
        roundTrip { screen.onRoot().performTouchInput { swipeLeft() } }
    }

    @Test fun openingTheCurrentThreadsMessageFromTheTimelineDrawerLandsOnTheChatHit() = withTimeline(33) { chat ->
        tag("header-drawer-capsule").performTouchInput { click() }
        screen.onNodeWithContentDescription(screen.activity.getString(R.string.drawer_switch_global)).performClick()
        val field = screen.onNode(hasSetTextAction() and hasContentDescription(screen.activity.getString(R.string.drawer_global_search)))
        field.performClick().performTextInput("Prompt")
        field.performImeAction()
        val result = hasText("Prompt 1") and hasClickAction() and hasAnyAncestor(hasTestTag("drawer-conversation-list"))
        screen.waitUntil(15_000) {
            shadowOf(Looper.getMainLooper()).idle()
            screen.onAllNodes(result).fetchSemanticsNodes().isNotEmpty()
        }
        screen.onNode(result).performClick()
        await("chat-find-editor")
        tag("chat-find-editor").assertTextContains("Prompt")
        tag("thread-timeline").assertDoesNotExist()
        await("message-turn-" + chat.messages.first().id)
        screen.runOnUiThread { screen.activity.onBackPressedDispatcher.onBackPressed() }
        tag("chat-find-editor").assertDoesNotExist()
        screen.openConversationTimeline()
    }

    @Test fun searchMovesBetweenWindowsWithoutSelectingAChatVersionOrReplacingTheDraft() = withTimeline(33) { chat ->
        val first = chat.messages.first().chatTurnId()
        val last = chat.messages[chat.messages.lastIndex - 1].chatTurnId()
        val previous = screen.onNodeWithContentDescription(screen.activity.getString(R.string.page_search_previous))
        val next = screen.onNodeWithContentDescription(screen.activity.getString(R.string.page_search_next))
        fun hit(id: String, count: String) {
            await("page-search-count", count)
            await("page-match:$id")
            tag("page-search-total").assertTextEquals("33")
            tag("timeline-query-problem").assertDoesNotExist()
        }

        await("preview-card:$last")
        tag("preview-card:$first").assertDoesNotExist()
        editor.performTouchInput { click() }
        // This number is literal text on the last prompt, far outside the range of turn IDs.
        editor.performTextReplacement("73095341")
        hit(last, "1/1")
        editor.performTextReplacement("is:turn id:73095341")
        await("page-search-count", "0/0")
        tag("timeline-query-problem").assertDoesNotExist()
        editor.performTextReplacement("is:turn id:1 OR")
        await("timeline-query-problem")
        await("page-search-count", "0/0")
        previous.assertIsNotEnabled()
        next.assertIsNotEnabled()
        tag("preview-card:$last").assertIsDisplayed()
        tag("preview-card:$first").assertDoesNotExist()

        editor.performTextReplacement("is:turn id:1")
        hit(first, "1/1")
        editor.performTextReplacement("is:turn id:1 OR is:turn id:33")
        hit(first, "1/2")
        next.assertIsEnabled().performClick()
        hit(last, "2/2")
        previous.assertIsEnabled().performClick()
        hit(first, "1/2")

        // The timeline may reveal an alternate generation, but the chat keeps version 1.
        val other = chat.versions.getValue(chat.messages[1].id).others.single()
        editor.performTextReplacement("is:generation turn:1 id:2")
        hit("source:" + other.sourceId, "1/1")
    }

    private fun withTimeline(count: Int, verify: (Conversation) -> Unit) {
        val app = isolatedApp()
        val store = ThreadChatStore(AppRestoreStore.current(app).threads(app.filesDir))
        val pairs = (1..count).map { n ->
            val user = Message(role = Role.User, text = if (n == count) "Reference 73095341" else "Prompt $n")
            user to Message(role = Role.Assistant, text = "Reply $n", replyTo = user.id)
        }
        val (prompt, original) = pairs.first()
        val chat = Conversation(messages = pairs.flatMap { listOf(it.first, it.second) })
            .appendEdit(original, "Alternate reply", original.sourceCreatedAt + 1).withVersion(original.id, 0)
        val other = chat.versions.getValue(original.id).others.single()
        val draft = Draft(text = "Keep this draft")
        assertTrue(store.write(HistoryChanges().full(SavedWorkspace(history = listOf(chat), drafts = mapOf(chat.id to draft)))))
        runBlocking {
            for ((user, reply) in pairs + (prompt to other)) {
                val dispatch = ChatDispatch(store, chat.id, reply) { true }
                dispatch.inputs = listOf(user)
                dispatch.beforeWrite(local = true)
                dispatch.finish(Outcome.COMPLETED)
            }
        }
        val vm = attach(app, null, ResponsesTransport { error("Searching opened a transport") })
        try {
            screen.runOnIdle { vm.openConversation(chat.id) }
            screen.onNodeWithTag("message-timeline").performScrollToKey(chat.messages.last().id)
            screen.openConversationTimeline()
            await("page-search-total", count.toString())
            verify(chat)
            screen.returnFromTimeline()
            tag("thread-timeline").assertDoesNotExist()
            assertEquals(draft.text, vm.state.value.draft.text)
            assertEquals(original.sourceId, vm.state.value.current.messages[1].sourceId)
            val saved = ThreadChatStore(store.root).load()
            assertEquals(draft.text, saved.drafts[chat.id]?.text)
            val persisted = saved.history.single { it.id == chat.id }
            assertEquals(original.sourceId, persisted.messages[1].sourceId)
            assertEquals(0, persisted.versions.getValue(original.id).selected)
        } finally {
            screen.runOnIdle { owner.viewModelStore.clear() }
        }
    }
}
