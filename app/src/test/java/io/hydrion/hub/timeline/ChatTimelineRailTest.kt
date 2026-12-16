package io.hydrion.hub.timeline

import android.os.Looper
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import io.hydrion.hub.MainActivity
import io.hydrion.hub.R
import io.hydrion.hub.timeline.preview.page
import io.hydrion.hub.model.*
import io.hydrion.hub.ui.openConversationTimeline
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

// The v1 rule can resume a cross-window seek on the worker that read the cards.
// Queue the continuation on the UI test clock before observing the list and its semantics.
class ChatTimelineRailTest : PlainChatFixture(createAndroidComposeRule<MainActivity>()) {
    private fun recordedThreads(store: ThreadChatStore, count: Int): Pair<Conversation, Conversation> {
        val rows = buildList {
            repeat(count) { i ->
                val input = Message(role = Role.User, text = "Observation $i", createdAt = 1_700_000_000_000 + 1_000L * i)
                add(input)
                add(Message(role = Role.Assistant, text = "Local answer $i", replyTo = input.id))
            }
        }
        val chat = Conversation(title = "Source", messages = rows)
        val fork = chat.copyThrough(rows.lastIndex, "Local fork", chat.updatedAt, false)
        store.stageFork(fork)
        assertTrue(store.write(HistoryChanges().full(SavedWorkspace(history = listOf(chat, fork),
            drafts = mapOf(chat.id to Draft(text = "Saved before reading"))))))
        for ((user, assistant) in rows.chunked(2)) {
            val dispatch = ChatDispatch(store, chat.id, assistant) { true }
            dispatch.inputs = listOf(user)
            runBlocking {
                dispatch.beforeWrite(local = true)
                dispatch.finish(if (assistant == rows.last()) Outcome.INTERRUPTED else Outcome.COMPLETED)
            }
        }
        return chat to fork
    }

    @Test @Config(qualifiers = "en-rUS-w360dp-h720dp-night-mdpi") @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun firstRoundStopPreviewsAndReturnsToTheFirstTurn() = checkRoundStop(first = true)

    @Test @Config(qualifiers = "en-rUS-w360dp-h720dp-night-mdpi") @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun lastRoundStopPreviewsAndReturnsToTheLastTurn() = checkRoundStop(first = false)

    private fun checkRoundStop(first: Boolean) {
        val app = isolatedApp()
        val store = ThreadChatStore(AppRestoreStore.current(app).threads(app.filesDir))
        val count = 241
        val (chat, _) = recordedThreads(store, count)
        val target = if (first) chat.messages.first() else chat.messages[chat.messages.size - 2]
        val vm = attach(app, null, ResponsesTransport { error("Navigation opened a transport") })
        val stamp = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss.SSS", Locale.US).withZone(ZoneId.systemDefault())
        val expected = stamp.format(Instant.ofEpochMilli(target.createdAt))
        val time = screen.onNodeWithTag("timeline-rail-time", true)
        val rail = screen.onNodeWithTag("timeline-rail", true)
        fun await(matcher: SemanticsMatcher) = screen.waitUntil(12_000) {
            shadowOf(Looper.getMainLooper()).idle()
            screen.onAllNodes(matcher, true).fetchSemanticsNodes().isNotEmpty()
        }
        try {
            screen.runOnIdle { vm.openConversation(chat.id) }
            screen.onNodeWithTag("message-timeline").performScrollToKey(chat.messages[200].id)
            screen.openConversationTimeline()
            await(hasTestTag("timeline-rail"))
            fun press(inset: Float) = rail.performTouchInput {
                val offset = inset.dp.toPx()
                down(Offset(centerX, if (first) offset else height - offset))
            }
            press(.5f)
            await(hasTestTag("timeline-rail-time") and hasText(expected))
            rail.performTouchInput { cancel() }
            time.assertDoesNotExist()

            // The dense rail's endpoint centers are 4 dp from the ends, past the first slot.
            val height = rail.getUnclippedBoundsInRoot().let { (it.bottom - it.top).value }
            press(4f)
            await(hasTestTag("timeline-rail-time") and !hasText(app.getString(R.string.panel_loading)))
            val label = time.fetchSemanticsNode().config[SemanticsProperties.Text].single().text
            val preview = chat.messages.first { it.role == Role.User && stamp.format(Instant.ofEpochMilli(it.createdAt)) == label }
            rail.performTouchInput { up() }
            time.assertDoesNotExist()
            await(hasTestTag("preview-card:" + preview.chatTurnId()))
            val node = rail.fetchSemanticsNode()
            val progress = node.config[SemanticsProperties.ProgressBarRangeInfo].current
            val selected = (progress * (count - 1)).roundToInt() + 1
            screen.runOnUiThread { screen.activity.onBackPressedDispatcher.onBackPressed() }
            val shown = screen.onAllNodesWithTag("message-turn-" + target.id).fetchSemanticsNodes().isNotEmpty()
            println("Round stop heightDp=$height first=$first preview=$label turn=$selected targetPresent=$shown")
            assertEquals(if (first) 1 else count, selected)
            assertEquals(expected, label)
            screen.onNodeWithTag("message-turn-" + target.id).assertIsDisplayed()
        } finally {
            screen.runOnIdle { owner.viewModelStore.clear() }
        }
    }

    @Test fun pointerSeeksAcrossWindowsRestoresOnCancelAndReturnsToTheSelectedChatTurn() {
        val app = isolatedApp()
        val store = ThreadChatStore(AppRestoreStore.current(app).threads(app.filesDir))
        val count = 241
        val (chat, fork) = recordedThreads(store, count)
        val rows = chat.messages
        for (source in listOf(chat, fork)) runBlocking {
            val at = requireNotNull(store.snapshot(source.id)).use { it.at }
            val boundaries = requireNotNull(store.openCardView(source.id, at)).landmarks(listOf(1L, count.toLong()))
            assertEquals(listOf(source.messages.first().chatTurnId(), source.messages[source.messages.size - 2].chatTurnId()),
                boundaries.map { it.point.id })
            assertEquals(listOf(source.id == chat.id, false), boundaries.map { it.complete })
            val start = System.nanoTime()
            val first = boundaries.first().point.id
            val window = store.page(source.id, at, Long.MAX_VALUE, app.resources, ZoneId.systemDefault(),
                move = TurnWindow.Around(first))
            assertEquals(first, window.cards.first().turn.id)
            assertEquals(24, window.cards.size)
            println("Rail first-window projection: fork=${source.id == fork.id}, cards=${window.cards.size}, " +
                "elapsedMs=${(System.nanoTime() - start) / 1_000_000}")
        }
        val vm = attach(app, null, ResponsesTransport { error("Navigation opened a transport") })
        fun tag(id: String) = screen.onNodeWithTag(id, true)
        fun awaitTag(id: String) {
            try {
                screen.waitUntil(12_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    screen.onAllNodesWithTag(id, true).fetchSemanticsNodes().isNotEmpty()
                }
            } catch (timeout: ComposeTimeoutException) {
                // Keep the report limited to synthetic fixture ordinals and UI state.
                val tags = screen.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.TestTag), true)
                    .fetchSemanticsNodes().mapNotNull { it.config.getOrNull(SemanticsProperties.TestTag) }.toSet()
                val ordinals = listOf(chat, fork).map { source -> source.messages.chunked(2).mapIndexedNotNull { n, pair ->
                    n.takeIf { "preview-card:" + pair.first().chatTurnId() in tags }
                } }
                val failed = screen.onAllNodesWithText(app.getString(R.string.recorded_unavailable), useUnmergedTree = true)
                    .fetchSemanticsNodes().isNotEmpty()
                throw AssertionError("Visible rail card indices=$ordinals, error=$failed, held=" +
                    ("timeline-full-rail" in tags) + ", localRail=" + ("timeline-rail" in tags), timeout)
            }
            tag(id).assertIsDisplayed()
        }
        fun card(chat: Conversation, n: Int) = "preview-card:" + chat.messages[n * 2].chatTurnId()
        fun home() {
            screen.runOnUiThread { screen.activity.onBackPressedDispatcher.onBackPressed() }
            tag("message-timeline").assertIsDisplayed()
        }
        val rail = tag("timeline-rail")
        val time = tag("timeline-rail-time")
        val stamp = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss.SSS", Locale.US).withZone(ZoneId.systemDefault())
        fun expectTime(n: Int) {
            val label = stamp.format(Instant.ofEpochMilli(rows[n * 2].createdAt))
            screen.waitUntil(12_000) {
                shadowOf(Looper.getMainLooper()).idle()
                screen.onAllNodes(hasTestTag("timeline-rail-time") and hasText(label), true).fetchSemanticsNodes().isNotEmpty()
            }
            time.assertIsDisplayed().assertTextEquals(label)
        }
        try {
            screen.runOnIdle { vm.openConversation(chat.id) }
            tag("message-timeline").performScrollToKey(rows[100 * 2].id)
            screen.openConversationTimeline()
            awaitTag(card(chat, 100))
            val originalY = tag(card(chat, 100)).fetchSemanticsNode().boundsInRoot.top
            rail.performTouchInput { down(center) }
            tag("timeline-full-rail").assertIsDisplayed()
            expectTime(120)
            rail.performTouchInput { moveTo(Offset(centerX, 0f)) }
            expectTime(0)
            awaitTag(card(chat, 0))
            rail.performTouchInput { cancel() }
            time.assertDoesNotExist()
            awaitTag(card(chat, 100))
            assertEquals(originalY, tag(card(chat, 100)).fetchSemanticsNode().boundsInRoot.top, 1f)
            tag("timeline-rail-mode").assertDoesNotExist()

            val search = tag("page-search-editor")
            search.performClick().performTextReplacement("Observation 101")
            tag("page-search-count").assertTextEquals("1/1")
            rail.performTouchInput { down(percentOffset(.5f, .52f)) }
            expectTime(125)
            screen.waitUntil(10_000) {
                screen.onAllNodesWithTag("timeline-rail-date-mark", true).fetchSemanticsNodes().count { it.boundsInRoot.height > 0f } >= 2
            }
            rail.performTouchInput { moveTo(Offset(centerX, height - 1f)) }
            expectTime(count - 1)
            awaitTag(card(chat, count - 1))
            rail.performTouchInput { moveTo(Offset(centerX, 0f)) }
            expectTime(0)
            awaitTag(card(chat, 0))
            rail.performTouchInput { up() }
            time.assertDoesNotExist()
            tag("page-search-count").assertTextEquals("1/1")
            search.assertTextContains("Observation 101")
            home()
            tag("message-turn-" + rows.first().id).assertIsDisplayed()
            assertEquals("Saved before reading", vm.state.value.draft.text)

            screen.onNodeWithContentDescription(app.getString(R.string.conversation_timeline)).performClick()
            awaitTag("timeline-rail")
            screen.onNodeWithContentDescription("Clear search").performClick()
            rail.performTouchInput { down(center); moveTo(Offset(centerX, height - 1f)); up() }
            awaitTag(card(chat, count - 1))
            home()
            tag("message-turn-" + rows[rows.size - 2].id).assertIsDisplayed()

            screen.runOnIdle { vm.openConversation(fork.id) }
            screen.openConversationTimeline()
            awaitTag("timeline-rail")
            rail.performTouchInput { down(center); moveTo(Offset(centerX, 0f)) }
            awaitTag(card(fork, 0))
            time.assertTextEquals(app.getString(R.string.thread_not_recorded))
            rail.performTouchInput { up() }
            val list = tag("thread-timeline-list")
            val before = tag(card(fork, 0)).fetchSemanticsNode().boundsInRoot.top
            // The list draws behind the search field. Start beside the rail, above the dock.
            val area = list.fetchSemanticsNode().boundsInRoot
            val dock = tag("composer-capsule").fetchSemanticsNode().boundsInRoot
            val visibleBottom = minOf(area.bottom, dock.top) - area.top
            list.performTouchInput {
                down(Offset(44.dp.toPx(), visibleBottom * .82f))
                moveTo(Offset(44.dp.toPx(), height * .3f), 400)
            }
            time.assertDoesNotExist()
            list.performTouchInput { up() }
            val first = screen.onAllNodesWithTag(card(fork, 0), true).fetchSemanticsNodes().firstOrNull()
            assertTrue(first == null || first.boundsInRoot.top < before)
            val drawer = screen.onAllNodesWithTag("drawer-sheet", useUnmergedTree = true).fetchSemanticsNodes().singleOrNull()
            val viewport = screen.onRoot().fetchSemanticsNode().boundsInRoot
            if (drawer != null) {
                val left = drawer.positionInRoot.x
                val visible = minOf(viewport.right, left + drawer.size.width) - maxOf(viewport.left, left)
                assertTrue("Scrolling beside the rail must not expose the drawer", visible <= 1f)
            }
            rail.performTouchInput { click(Offset(centerX, height - 1f)) }
            awaitTag(card(fork, count - 1))
            home()
            tag("message-turn-" + fork.messages[fork.messages.size - 2].id).assertIsDisplayed()
        } finally {
            screen.runOnIdle { owner.viewModelStore.clear() }
        }
    }
}
