package io.hydrion.hub.timeline

import android.graphics.Bitmap
import android.os.Looper
import android.view.View
import android.view.WindowInsetsAnimation
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.DpRect
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.drawToBitmap
import io.hydrion.hub.R
import io.hydrion.hub.model.*
import io.hydrion.hub.ui.messages.MessageStyleStore
import io.hydrion.hub.ui.openConversationTimeline
import io.hydrion.hub.ui.returnFromTimeline
import io.hydrion.hub.ui.assertComposerGlassTint
import io.hydrion.hub.ui.withChatFinish
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import kotlin.math.roundToInt
import kotlin.math.abs

@OptIn(ExperimentalTestApi::class)
@Config(sdk = [35], qualifiers = "en-rUS-w393dp-h851dp-night-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ChatTimelineViewportTest : PlainChatFixture() {
    private var hideRequests = 0
    private var showRequests = 0

    @Composable override fun AppContent() {
        val platform = LocalSoftwareKeyboardController.current
        val observed = remember(platform) {
            object : SoftwareKeyboardController {
                override fun show() { showRequests++; platform?.show() }
                override fun hide() { hideRequests++; platform?.hide() }
            }
        }
        CompositionLocalProvider(LocalSoftwareKeyboardController provides observed) { super.AppContent() }
    }

    private val tagDraft = hasSetTextAction() and hasTestTag("chat-draft-editor")
    private fun tag(id: String) = screen.onNodeWithTag(id, true)
    private fun rect(id: String) = tag(id).fetchSemanticsNode().boundsInRoot
    private fun back() = screen.runOnUiThread { screen.activity.onBackPressedDispatcher.onBackPressed() }

    private val content get() = screen.activity.findViewById<View>(android.R.id.content)

    private fun insets(height: Int): WindowInsetsCompat {
        val type = WindowInsetsCompat.Type.ime()
        return WindowInsetsCompat.Builder(ViewCompat.getRootWindowInsets(content) ?: WindowInsetsCompat.CONSUMED)
            .setInsets(type, Insets.of(0, 0, 0, height)).setVisible(type, height > 0).build()
    }

    private fun ime(height: Int) = screen.runOnUiThread { ViewCompat.dispatchApplyWindowInsets(content, insets(height)) }

    private fun closingAnimation(from: Int): WindowInsetsAnimation = screen.runOnUiThread {
        val animation = WindowInsetsAnimation(WindowInsetsCompat.Type.ime(), null, 200)
        content.dispatchWindowInsetsAnimationPrepare(animation)
        ViewCompat.dispatchApplyWindowInsets(content, insets(0))
        content.dispatchWindowInsetsAnimationStart(animation, WindowInsetsAnimation.Bounds(
            android.graphics.Insets.NONE, android.graphics.Insets.of(0, 0, 0, from)))
        animation
    }

    private fun open(draft: String = "Original unsent draft", toolTurns: Set<Int> = emptySet()): List<Message> {
        val app = isolatedApp()
        val store = ThreadChatStore(AppRestoreStore.current(app).threads(app.filesDir))
        val messages = buildList {
            repeat(54) { n ->
                val user = Message(role = Role.User, text = "Observation $n")
                add(user)
                val calls = if (n in toolTurns) List(16) { slot ->
                    ReplyToolCall("bed_${slot}_", ToolCallState.Completed, bodyOffset = 0, slot = slot)
                } else emptyList()
                add(Message(role = Role.Assistant, text = "An extended response for paragraph $n. ".repeat(45),
                    replyTo = user.id, toolCalls = calls, replySteps = calls.indices.map { ReplyStep.Tool(it) }))
            }
        }
        val chat = Conversation(title = "Viewport", messages = messages)
        assertTrue(store.write(HistoryChanges().full(SavedWorkspace(history = listOf(chat),
            drafts = mapOf(chat.id to Draft(text = draft))))))
        for ((user, reply) in messages.chunked(2)) runBlocking {
            val dispatch = ChatDispatch(store, chat.id, reply) { true }
            dispatch.inputs = listOf(user)
            dispatch.beforeWrite(local = true)
            dispatch.finish(Outcome.COMPLETED)
        }
        val vm = attach(app, null, ResponsesTransport { error("Navigation opened a transport") })
        screen.runOnIdle { vm.openConversation(chat.id) }
        return messages
    }

    @After fun close() = screen.runOnUiThread { owner.viewModelStore.clear() }

    private fun rail() {
        screen.waitUntil(12_000) {
            shadowOf(Looper.getMainLooper()).idle()
            screen.onAllNodesWithTag("timeline-rail", true).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private data class ToolHit(val prompt: Message, val id: String, val query: String)

    private fun offscreenToolHit(imeHeight: Int): ToolHit {
        val n = 35
        val messages = open(toolTurns = setOf(n))
        val prompt = messages[n * 2]
        val source = "source:" + messages[n * 2 + 1].sourceId + ":tool:"
        screen.openConversationTimeline()
        rail()
        tag("preview-card:" + prompt.chatTurnId()).assertDoesNotExist()
        tag("page-search-editor").performClick()
        if (imeHeight != 0) ime(imeHeight)
        fun select(slot: Int): ToolHit {
            val result = ToolHit(prompt, "page-match:$source$slot", "bed_${slot}_")
            tag("page-search-editor").performTextReplacement(result.query)
            awaitTimelineSearch("1/1", hasTestTag(result.id))
            awaitHitInReadingArea(result.id)
            tag("page-search-count").assertTextEquals("1/1")
            return result
        }
        select(0)
        // Choose a readable row close to the single-line editor. Either kind of resize must cover its old position.
        val rail = tag("timeline-rail").getUnclippedBoundsInRoot()
        val slot = (1..15).last { index ->
            val step = "preview-step:$source$index"
            if (screen.onAllNodesWithTag(step, true).fetchSemanticsNodes().isEmpty()) false else {
                val row = tag(step).getUnclippedBoundsInRoot()
                row.top >= rail.top && row.bottom.value <= rail.bottom.value - 10f
            }
        }
        return select(slot)
    }

    private fun matchBounds(hit: String) = if (screen.onAllNodesWithTag(hit, true).fetchSemanticsNodes().isEmpty())
        null else tag(hit).getUnclippedBoundsInRoot()

    private fun awaitHitInReadingArea(hit: String) {
        val region = tag("timeline-rail").getUnclippedBoundsInRoot()
        var row: DpRect? = null
        try {
            screen.waitUntil(12_000) {
                shadowOf(Looper.getMainLooper()).idle()
                row = matchBounds(hit)
                row?.let { (it.bottom - it.top).value > 20f && it.top >= region.top && it.bottom <= region.bottom } == true
            }
        } catch (timeout: ComposeTimeoutException) {
            throw AssertionError("Selected tool, row=$row, reading area=$region, composer=${rect("composer-capsule")}", timeout)
        }
    }

    private fun assertHitInReadingArea(hit: String) {
        // assertIsDisplayed alone accepts a row behind the floating search bar or a clipped sliver.
        val region = tag("timeline-rail").getUnclippedBoundsInRoot()
        val row = matchBounds(hit)
        assertTrue("Match $row must fit within reading area $region", row != null && (row.bottom - row.top).value > 20f &&
            row.top.value >= region.top.value - 1f && row.bottom.value <= region.bottom.value + 1f)
        tag(hit).assertIsDisplayed()
    }

    @Test fun searchHitStaysReadableWhenOnlyTheImeChanges() {
        val (prompt, hit) = offscreenToolHit(imeHeight = 0)
        val before = rect(hit)
        ime(300)
        println("IME resize: match before=$before after=${matchBounds(hit)}, composer top=${rect("composer-capsule").top}")
        assertTrue("The IME covers the hit's old position", before.bottom > rect("composer-capsule").top)
        assertHitInReadingArea(hit)
        val revealed = rect(hit)
        ime(250)
        assertEquals("Gaining space must leave the selected row in place", revealed.top, rect(hit).top, 1f)
        ime(275)
        assertHitInReadingArea(hit)
        assertEquals("Still-visible hit should not move", revealed.top, rect(hit).top, 1f)
        screen.returnFromTimeline()
        tag("message-turn-" + prompt.id).assertIsDisplayed()
        screen.onNode(tagDraft).assertTextContains("Original unsent draft")
    }

    @Test fun searchHitStaysReadableWhenOnlyTheComposerGrows() {
        val (_, hit, typed) = offscreenToolHit(imeHeight = 240)
        val editor = tag("page-search-editor")
        val originalComposer = rect("composer-capsule")
        val originalList = rect("thread-timeline-list")
        val oldHit = rect(hit)
        // Trailing whitespace wraps the editor while preserving the trimmed query and exact match.
        editor.performTextReplacement(typed + "\n ".repeat(4))
        awaitTimelineSearch("1/1", hasTestTag(hit))
        println("Search wrap: match before=$oldHit after=${matchBounds(hit)}, composer top ${originalComposer.top} to ${rect("composer-capsule").top}")
        assertEquals("IME viewport must stay put", originalList.bottom, rect("thread-timeline-list").bottom, 1f)
        assertTrue("Search grew independently of IME", rect("composer-capsule").height > originalComposer.height + 40f)
        assertTrue("The grown editor covers the hit's old position", oldHit.bottom > rect("composer-capsule").top)
        tag("page-search-count").assertTextEquals("1/1")
        assertHitInReadingArea(hit)

        val list = tag("thread-timeline-list")
        repeat(4) {
            val region = rect("timeline-rail")
            list.performTouchInput {
                swipe(Offset(width * .7f, region.bottom - 24f), Offset(width * .7f, region.top + 32f), 400)
            }
        }
        tag(hit).assertIsNotDisplayed()
        editor.performTextReplacement(typed)
        awaitTimelineSearch("1/1")
        assertEquals("Collapsed back to one line", originalComposer.height, rect("composer-capsule").height, 1f)
        editor.performTextReplacement(typed + "\n ".repeat(4))
        awaitTimelineSearch("1/1")
        tag("page-search-count").assertTextEquals("1/1")
        tag(hit).assertIsNotDisplayed()
    }

    @Test fun searchHitReleasesAfterAccessibilityScrollAndNextCanReacquireIt() {
        val (_, hit, query) = offscreenToolHit(imeHeight = 240)
        val list = tag("thread-timeline-list")
        val distance = rect("timeline-rail").height * 2
        list.performSemanticsAction(SemanticsActions.ScrollBy) { scroll -> assertTrue(scroll(0f, distance)) }
        tag(hit).assertIsNotDisplayed()
        tag("page-search-editor").performTextReplacement(query + "\n ".repeat(4))
        awaitTimelineSearch("1/1")
        tag("page-search-count").assertTextEquals("1/1")
        tag(hit).assertIsNotDisplayed()
        screen.onNodeWithContentDescription(screen.activity.getString(R.string.page_search_next)).performClick()
        awaitHitInReadingArea(hit)
    }

    @Test fun whitespaceOnlyEditsKeepTheSecondSearchHitAndItsChatTurn() {
        val messages = open(toolTurns = setOf(34, 39))
        val firstPrompt = messages[34 * 2]
        val secondPrompt = messages[39 * 2]
        fun hit(prompt: Message) = "page-match:source:" + messages.single { it.replyTo == prompt.id }.sourceId + ":tool:0"
        val first = hit(firstPrompt)
        val second = hit(secondPrompt)
        screen.openConversationTimeline()
        rail()
        val editor = tag("page-search-editor")
        val count = tag("page-search-count")
        val next = screen.onNodeWithContentDescription(screen.activity.getString(R.string.page_search_next))
        editor.performClick()
        ime(240)
        editor.performTextReplacement("bed_0_")
        awaitTimelineSearch("1/2", hasTestTag(first))
        count.assertTextEquals("1/2")
        awaitHitInReadingArea(first)
        next.performClick()
        awaitTimelineSearch("2/2", hasTestTag(second))
        count.assertTextEquals("2/2")
        awaitHitInReadingArea(second)

        // The new effective query still matches both tools. A true edit starts from its first result.
        editor.performTextReplacement("ed_0_")
        awaitTimelineSearch("1/2", hasTestTag(first))
        count.assertTextEquals("1/2")
        awaitHitInReadingArea(first)
        next.performClick()
        awaitTimelineSearch("2/2", hasTestTag(second))
        count.assertTextEquals("2/2")
        awaitHitInReadingArea(second)

        val oneLine = rect("composer-capsule")
        val raw = "ed_0_" + "\n ".repeat(4)
        editor.performTextReplacement(raw)
        awaitTimelineSearch("2/2", hasTestTag(second))
        assertEquals(raw, editor.fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        assertTrue("Trailing newlines should grow the editor", rect("composer-capsule").height > oneLine.height)
        count.assertTextEquals("2/2")
        awaitHitInReadingArea(second)
        tag(second).assertIsSelected()
        tag(first).assertDoesNotExist()
        screen.returnFromTimeline()
        tag("message-turn-" + secondPrompt.id).assertIsDisplayed()
        tag("message-turn-" + firstPrompt.id).assertDoesNotExist()
        screen.onNode(tagDraft).assertTextContains("Original unsent draft")
    }

    @Test fun swipingWithAnOpenKeyboardTransfersFocusAndRestoresTheDraftAndEditorDock() = swipingWithAnOpenKeyboard(glass = true)
    @Test fun swipingWithAnOpenKeyboardWithNeutralFinish() = swipingWithAnOpenKeyboard(glass = false)

    private fun swipingWithAnOpenKeyboard(glass: Boolean) = screen.withChatFinish(glass) {
        open()
        val draft = screen.onNode(tagDraft)
        val originalDock = rect("composer-capsule")
        val originalViewport = rect("message-timeline")
        draft.performClick()
        ime(260)
        draft.performTextInputSelection(TextRange(2, 8))
        assertEquals(TextRange(2, 8), draft.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
        val before = rect("composer-capsule")
        val hidesBeforeSwipe = hideRequests
        screen.openConversationTimeline()
        rail()
        val search = tag("page-search-editor")
        val timelineHint = screen.activity.getString(R.string.timeline_search_hint)
        val hintLayouts = mutableListOf<TextLayoutResult>()
        screen.onNodeWithText(timelineHint, useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(hintLayouts) }
        assertEquals("Timeline shares its hint ink with the chat editor",
            0xFFAFAFAF.toInt(), hintLayouts.single().layoutInput.style.color.toArgb())
        search.assertIsFocused().performTextReplacement("Observation")
        val highlighted = SemanticsMatcher("Highlighted Timeline search result") {
            it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("page-match:") == true
        }
        awaitTimelineSearch("1/54", highlighted)
        val selectedMatch = screen.onNode(highlighted, true).fetchSemanticsNode().config[SemanticsProperties.TestTag]
        assertTrue(rect("composer-capsule").bottom <= before.bottom + 1)
        screen.returnFromTimeline()
        draft.assertIsFocused().assertTextContains("Original unsent draft")
        assertEquals(TextRange(2, 8), draft.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
        assertEquals(before, rect("composer-capsule"))
        assertEquals("Page handoff hid the open IME", hidesBeforeSwipe, hideRequests)

        screen.openConversationTimeline()
        rail()
        search.assertIsFocused().assertTextContains("Observation")
        awaitTimelineSearch("1/54", hasTestTag(selectedMatch))
        tag(selectedMatch).assertIsDisplayed()
        back()
        ime(144)
        ime(0)
        search.assertIsNotFocused().assertTextContains("Observation")
        val showsAfterDismiss = showRequests
        val page = tag("conversation-pages")
        page.performTouchInput {
            down(percentOffset(.18f, .31f))
            moveTo(percentOffset(.52f, .31f), 300)
        }
        val timeline = rect("thread-timeline-list")
        val chat = rect("message-timeline")
        assertTrue("Expected both pages to be visible: $chat $timeline", chat.width > 0 && timeline.width > 0)
        assertEquals(chat.right, timeline.left, 1f)
        assertEquals(originalViewport.bottom, chat.bottom, 1f)
        assertEquals(chat.bottom, timeline.bottom, 1f)
        val pageBounds = rect("conversation-pages")
        val position = 1f - (rect("thread-timeline").left - pageBounds.left) / pageBounds.width
        checkFinish((position * 2f - .5f).coerceIn(0f, 1f))
        page.performTouchInput { moveTo(percentOffset(.91f, .31f), 200); up() }
        draft.assertIsNotFocused()
        assertEquals(originalDock, rect("composer-capsule"))
        assertEquals("Returning home reopened the IME", showsAfterDismiss, showRequests)
        screen.openConversationTimeline()
        search.assertIsNotFocused().assertTextContains("Observation")
        screen.returnFromTimeline()
        draft.assertIsNotFocused()
        assertEquals(originalDock, rect("composer-capsule"))
    }

    @Test fun measuredImeMovesTheListRailAndSearchOnceAndReleasesTheHomeDock() {
        open()
        val home = rect("composer-capsule")
        screen.openConversationTimeline()
        rail()
        val search = tag("page-search-editor")
        search.performClick()
        val parked = rect("composer-capsule")
        val list = rect("thread-timeline-list")
        var closing: WindowInsetsAnimation? = null
        var paintedBehindSearch = false
        for (inset in listOf(96, 260, 144)) {
            if (inset == 144) {
                closing = closingAnimation(260)
                screen.runOnUiThread {
                    content.dispatchWindowInsetsAnimationProgress(requireNotNull(insets(inset).toWindowInsets()),
                        listOf(requireNotNull(closing)))
                }
            } else ime(inset)
            val bar = rect("composer-capsule")
            val rows = rect("thread-timeline-list")
            val axis = rect("timeline-rail")
            val lag = if (inset == 144) ((260 - inset) * inset / 260f * .28f).toInt() else 0
            assertEquals(list.bottom - inset, rows.bottom, 1f)
            assertEquals(rect("composer-capsule").top - lag, axis.bottom, 1f)
            assertEquals(list.top, rows.top, 1f)
            // Search shares the parked draft’s 35dp inset and the 41dp indicator gap.
            assertEquals(35f, home.left, .51f)
            assertEquals(home.width, parked.width, 0f)
            val opened = if (inset == 144) 2f * inset / 260f - 1f else 1f
            val gap = 41f + (12.25f - 41f) * opened
            assertEquals("The second row follows the IME", 48f + (94.25f - 48f) * opened, bar.height, 1f)
            assertEquals(41f, list.bottom - parked.bottom, 1f)
            assertEquals(35f + (12f - 35f) * opened, bar.left, .51f)
            assertEquals("IME inset $inset", list.bottom - inset - gap, bar.bottom, 1.5f)
            if (checkFinish()) paintedBehindSearch = true
        }
        assertTrue("Timeline content should be visible through the fade above the search capsule", paintedBehindSearch)
        screen.runOnUiThread { content.dispatchWindowInsetsAnimationEnd(requireNotNull(closing)) }
        search.assertIsNotFocused()
        assertEquals(parked, rect("composer-capsule"))
        checkFinish()
        back()
        screen.onNode(tagDraft).assertIsNotFocused()
        assertEquals(home, rect("composer-capsule"))
    }

    private fun frame(name: String) {
        val dir = System.getenv("HYDRION_NAV_PREVIEW_DIR") ?: return
        screen.runOnIdle {
            val bitmap = screen.activity.window.decorView.drawToBitmap()
            try {
                File(dir, "$name.png").outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            } finally { bitmap.recycle() }
        }
    }

    @Test fun heldSwipeReversesAcrossHalfAndFortyPercentReleaseStillTurnsThePage() {
        open()
        val clock = screen.mainClock
        val root = screen.onRoot()
        val width = rect("conversation-pages").width
        val left = rect("header-drawer-capsule")
        val title = rect("header-identity")
        val right = rect("header-actions-capsule")
        val initialMore = rect("header-more-icon").center
        val dock = rect("composer-capsule")
        frame("parked-00")
        val y = rect("conversation-pages").height * .32f
        val start = width * .96f
        var x = start
        fun position() = 1f - rect("thread-timeline").left / width
        fun move(target: Float) {
            x -= (target - position()) * width
            root.performTouchInput { moveTo(Offset(x, y), 180) }
            clock.advanceTimeBy(32)
            assertEquals("actual page at $target", target, position(), .009f)
        }
        fun checkChrome(p: Float) {
            val f = when {
                p <= .25f -> 0f
                p >= .75f -> 1f
                else -> (p - .25f) / .5f
            }
            val l = rect("header-drawer-capsule")
            val r = rect("header-actions-capsule")
            val h = rect("composer-capsule")
            assertEquals("Sidebar stays fixed throughout the swipe", left, l)
            assertEquals("More stays in the same place on both pages", right, r)
            assertEquals(initialMore, rect("header-more-icon").center)
            tag("header-data-icon").assertDoesNotExist()
            tag("header-new-icon").assertDoesNotExist()
            assertEquals("Identity stays put throughout the swipe", title, rect("header-identity"))
            assertEquals(left.right + 6f * screen.density.density, title.left, 1f)
            assertEquals(width / 2f, rect("thread-indicator").center.x, 1f)
            assertEquals(dock.width, h.width, 0f)
            assertEquals(dock.bottom, h.bottom, 0f)
            assertEquals(dock.height + (48f - dock.height) * f, h.height, 1f)
        }
        fun checkLocked() {
            // Merged semantics expose the same available actions as the accessibility tree.
            for (id in listOf("conversation-chip", "composer-capsule", "message-timeline", "thread-timeline-list")) {
                screen.onNodeWithTag(id).assertDoesNotExist()
            }
        }
        clock.autoAdvance = false
        try {
            root.performTouchInput {
                down(Offset(start, y))
                x -= 42f
                moveTo(Offset(x, y), 150)
            }
            clock.advanceTimeBy(32)
            for ((n, target) in listOf(.18f, .25f, .375f, .50f, .55f, .625f, .75f, .84f, .90f, .75f, .50f, .25f, .40f).withIndex()) {
                move(target)
                checkChrome(position())
                checkLocked()
                if (n == 0) screen.waitUntil(8_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    clock.advanceTimeByFrame()
                    screen.onAllNodesWithTag("timeline-rail", true).fetchSemanticsNodes().isNotEmpty()
                }
                frame("parked-${n + 1}-${(target * 100).roundToInt()}")
                if (target == .75f) {
                    // The preview count belongs to the entire conversation, not the current card window.
                    tag("page-search-total").assertTextEquals("54")
                    tag("page-search-editor").assertDoesNotExist()
                }
                if (target == .84f) {
                    val moreCenter = rect("header-more-icon").center
                    root.performTouchInput { down(1, moreCenter); up(1) }
                    clock.advanceTimeByFrame()
                    screen.onNodeWithText(screen.activity.getString(R.string.thread_export_current)).assertDoesNotExist()
                }
                if (target == .55f) {
                    val card = screen.onAllNodes(SemanticsMatcher("Visible turn toggle") {
                        it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("preview-toggle:") == true &&
                            it.boundsInRoot.width > 16 && it.boundsInRoot.center.y in 200f..500f
                    }, true).fetchSemanticsNodes().first().boundsInRoot
                    val attach = rect("chat-composer-attach").center
                    for (point in listOf(title.center, attach, card.center)) {
                        root.performTouchInput { down(1, point); up(1) }
                    }
                    clock.advanceTimeByFrame()
                    tag("context-window").assertDoesNotExist()
                    tag("chat-attachments-page").assertDoesNotExist()
                    screen.onAllNodes(SemanticsMatcher("Expanded turn step") {
                        it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("preview-step:") == true
                    }, true).assertCountEquals(0)
                    checkChrome(position())
                }
            }
            root.performTouchInput { up() }
            checkLocked()
            root.performTouchInput { click(title.center) }
            var beforeHalf = false
            var afterHalf = false
            repeat(45) {
                clock.advanceTimeByFrame()
                val p = position()
                if (p < .99f) {
                    checkChrome(p)
                    checkLocked()
                    if (p <= .5f) beforeHalf = true else afterHalf = true
                }
            }
            assertTrue("40% release must animate across the midpoint", beforeHalf && afterHalf)
        } finally { clock.autoAdvance = true }
        rail()
        assertEquals("", tag("page-search-editor").fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        tag("context-window").assertDoesNotExist()
        screen.onNodeWithContentDescription(screen.activity.getString(R.string.header_actions)).assertIsEnabled().assertHasClickAction()
        assertEquals(initialMore, rect("header-more-icon").center)
        tag("header-new-icon").assertDoesNotExist()
        frame("parked-settled")
        tag("conversation-chip").performSemanticsAction(SemanticsActions.OnLongClick)
        tag("context-window").assertIsDisplayed()
        back()
        tag("context-window").assertDoesNotExist()
        // Start a fresh gesture from a settled Timeline. The search editor owns
        // input here, unlike the reversal of the still-held Home gesture above.
        clock.autoAdvance = false
        try {
            x = width * .16f
            root.performTouchInput {
                down(Offset(x, y))
                x += width * .12f
                moveTo(Offset(x, y), 150)
            }
            clock.advanceTimeBy(32)
            for (target in listOf(.82f, .75f, .625f, .50f, .375f, .25f, .22f)) {
                move(target)
                checkChrome(position())
                checkLocked()
            }
            root.performTouchInput { up() }
            clock.advanceTimeBy(800)
        } finally { clock.autoAdvance = true }
        tag("thread-timeline").assertDoesNotExist()
        screen.onNode(tagDraft).assertTextContains("Original unsent draft")
        assertEquals(dock, rect("composer-capsule"))
        // Same short distance as a rebounding drag, but fast enough to commit.
        root.performTouchInput { swipe(Offset(start, y), Offset(start - width * .24f, y), 70) }
        rail()
        tag("header-drawer-capsule").assertIsDisplayed()
        tag("header-actions-capsule").performTouchInput { click() }
        screen.onNodeWithText(screen.activity.getString(R.string.thread_export_current)).assertIsDisplayed()
    }

    @Test fun foldedHintAndRaisedSearchKeepTheirRowHeightsWithGlass() = foldedHintAndOpenEditor(glass = true)
    @Test fun foldedHintAndOpenEditorWithNeutralFinish() = foldedHintAndOpenEditor(glass = false)

    private fun foldedHintAndOpenEditor(glass: Boolean) = screen.withChatFinish(glass) {
        open(draft = "")
        val root = screen.onRoot()
        val clock = screen.mainClock
        val width = rect("conversation-pages").width
        val folded = rect("composer-capsule")
        val promptX = rect("composer-editable-text").left - folded.left
        for (raised in listOf(false, true)) {
            if (raised) {
                screen.onNode(tagDraft).performClick()
                ime(260)
            }
            val dock = rect("composer-capsule")
            checkFinish(0f)
            val hides = hideRequests
            val y = rect("conversation-pages").height * .36f
            val start = width * .96f
            fun pos() = 1f - rect("thread-timeline").left / width
            clock.autoAdvance = false
            try {
                // A slow release just below the existing commit distance rebounds to Home.
                root.performTouchInput { down(Offset(start, y)); moveTo(Offset(start - width * .22f, y), 240) }
                clock.advanceTimeBy(32)
                assertTrue(pos() in .1f.. .29f)
                root.performTouchInput { up() }
                val center = rect("conversation-chip").center
                root.performTouchInput { click(center) }
                // Let the platform measure and draw each pager frame while the test clock advances.
                repeat(50) {
                    clock.advanceTimeByFrame()
                    screen.waitForIdle()
                }
                tag("context-window").assertDoesNotExist()
                tag("thread-profile").assertDoesNotExist()
                tag("thread-timeline").assertDoesNotExist()
                assertEquals(dock, rect("composer-capsule"))

                root.performTouchInput { down(Offset(start, y)); moveTo(Offset(start - width * .45f, y), 190) }
                clock.advanceTimeBy(32)
                assertTrue(pos() in .3f.. .5f)
                assertEquals(dock, rect("composer-capsule"))
                root.performTouchInput { moveTo(Offset(start - width * .82f, y), 120) }
                clock.advanceTimeBy(32)
                val progress = pos()
                val middle = rect("composer-capsule")
                assertEquals(dock.width, middle.width, 0f)
                assertEquals(dock.bottom, middle.bottom, 0f)
                assertTrue("Inspect the second half of the transition", progress > .5f)
                assertEquals("Home and Timeline share the same row heights", dock.height, middle.height, 1f)
                if (raised) assertEquals("Raised search keeps both rows", 94.25f, middle.height, 1f)
                else assertEquals(dock, middle)
                frame(if (raised) "raised-in-motion" else "folded-in-motion")
                root.performTouchInput { up() }
                clock.advanceTimeBy(800)
            } finally { clock.autoAdvance = true }
            val search = tag("page-search-editor")
            assertEquals(dock.width, rect("composer-capsule").width, 0f)
            assertEquals(if (raised) 15f else promptX, rect("page-search-editor").left - rect("composer-capsule").left, 1f)
            if (raised) search.assertIsFocused() else search.assertIsNotFocused()
            assertEquals(hides, hideRequests)
            screen.returnFromTimeline()
            assertEquals(dock, rect("composer-capsule"))
        }
    }

    private fun checkFinish(timelineFraction: Float = 1f): Boolean {
        val glass = MessageStyleStore.shared(screen.activity).style.value.blueGlassHeader
        val r = tag("composer-capsule").fetchSemanticsNode().boundsInWindow
        tag("composer-environment").assertDoesNotExist()
        val header = tag("header-identity").fetchSemanticsNode().boundsInWindow
        val gutter = if (glass && timelineFraction > 0f && timelineFraction < 1f)
            tag("thread-timeline").fetchSemanticsNode().boundsInWindow.left.roundToInt() + 8 else null
        return screen.runOnIdle {
            val bitmap = screen.activity.window.decorView.drawToBitmap()
            try {
                val x = r.center.x.roundToInt()
                val y = r.top.roundToInt()
                val outline = Color(0xFF393E44)
                val fill = Color(0xFF282C31) // M3E dark surfaceContainerHigh
                fun sample(expected: Color, row: Int, column: Int = x) {
                    val pixel = bitmap.getPixel(column, row)
                    if (timelineFraction == 1f || timelineFraction == 0f) assertEquals(expected.toArgb(), pixel)
                    else {
                        // Bounds round to pixels while the pager animates in fractional coordinates.
                        val actual = Color(pixel)
                        assertTrue(abs(actual.red - expected.red) <= .008f && abs(actual.green - expected.green) <= .008f &&
                            abs(actual.blue - expected.blue) <= .008f)
                    }
                }
                if (!glass) {
                    sample(fill, y)
                    sample(fill, y + 1)
                    sample(fill, y + 4)
                } else {
                    // The M3 editor stays frosted across both pages.
                    val face = bitmap.getPixel(x, y + 5)
                    // The same single-colour stroke frames a card, a gap or a moving page.
                    sample(outline, y)
                    sample(outline, r.bottom.roundToInt() - 1)
                    if (gutter == null && timelineFraction == 0f) assertComposerGlassTint(face, "Chat dock")
                    else {
                        // A blue-gray Timeline card shows through at the centre. Average eight
                        // pixels to avoid a dither spike, then check the neutral gutter too.
                        fun tint(column: Int): Float {
                            val pixel = Color(bitmap.getPixel(column, y + 5))
                            return (pixel.blue - pixel.red) * 255f
                        }
                        val expected = 9f
                        val centre = (x - 4 until x + 4).map(::tint).average().toFloat()
                        // After the IME retracts the same area can be over the black gap.
                        // The card contributes at most 9 levels before saturation and transmission.
                        // The list's edge fade and blur attenuate it, including over the text rows.
                        val behind = Color(bitmap.getPixel(x, y - 6))
                        val visibleCard = (behind.blue - behind.red) * 255f > 4f
                        if (visibleCard) {
                            val cardTint = 9f * 2f * .4f
                            assertTrue("Transmitted card tint at $timelineFraction, B-R=$centre",
                                centre - expected in cardTint / 2..cardTint + 2f)
                        } else assertEquals("Neutral gap under glass", expected, centre, 2f)
                        if (gutter != null) assertEquals("Glass over the page gutter", expected, tint(gutter), 2f)
                    }
                }
                val headerX = header.center.x.roundToInt()
                val headerEdge = header.bottom.roundToInt() - 1
                if (glass) {
                    for (column in headerX - 18..headerX + 18) {
                        sample(outline, header.top.roundToInt(), column)
                        sample(outline, headerEdge, column)
                    }
                } else {
                    sample(fill, headerEdge, headerX)
                    sample(fill, headerEdge - 3, headerX)
                }
                bitmap.getPixel(x, y - 6) != android.graphics.Color.BLACK
            } finally { bitmap.recycle() }
        }
    }

    @Test fun noScrollRoundTripKeepsTheSameMessageOffsetAndScrollingUsesTheFirstWholeTurn() {
        val messages = open()
        val id = messages[37].id // in the middle of a long assistant reply
        val list = tag("message-timeline")
        list.performScrollToKey(id).performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 110f) }
        val before = rect("message-turn-$id")
        screen.openConversationTimeline()
        rail()
        back()
        assertEquals("Read position on Back", before, rect("message-turn-$id"))
        screen.openConversationTimeline()
        rail()
        tag("conversation-pages").performTouchInput { swipeRight() }
        assertEquals("Read position on swipe", before, rect("message-turn-$id"))

        screen.openConversationTimeline()
        rail()
        val timeline = tag("thread-timeline-list")
        val n = 24
        val turn = messages[n * 2].chatTurnId()
        timeline.performScrollToKey(turn)
        timeline.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 55f) }
        val following = messages[(n + 1) * 2]
        val card = rect("preview-card:" + following.chatTurnId())
        assertTrue("Expected a complete next card: $card", card.top > rect("thread-timeline-list").top &&
            card.bottom <= rect("thread-timeline-list").bottom)
        back()
        val target = rect("message-turn-" + following.id)
        val previous = screen.onAllNodesWithTag("message-turn-" + messages[n * 2 + 1].id, true).fetchSemanticsNodes().firstOrNull()
        val header = rect("floating-header").bottom
        assertTrue("Previous turn still exposed: $previous", previous == null || previous.boundsInRoot.bottom <= header + 12)
        assertTrue("Target should start at reading edge: $target / $header", target.top in header..header + 25)
    }
}
