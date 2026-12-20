package io.hydrion.hub.timeline

import android.graphics.Bitmap
import android.os.Looper
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextLayoutResult
import androidx.core.view.drawToBitmap
import io.hydrion.hub.R
import io.hydrion.hub.model.*
import io.hydrion.hub.timeline.preview.StepMeasure
import io.hydrion.hub.timeline.preview.timelinePage
import io.hydrion.hub.ui.openConversationTimeline
import io.hydrion.hub.ui.returnFromTimeline
import io.hydrion.hub.ui.messages.MessageStyleStore
import io.hydrion.hub.ui.messages.MessageTone
import java.io.File
import java.time.ZoneOffset
import kotlin.math.roundToInt
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

class ChatTimelineReadingTest : PlainChatFixture() {
    @Test @Config(qualifiers = "en-rUS-w393dp-h851dp-night-xhdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun recordedTurnFillIsScopedToEachCardInBothThemes() {
        val app = isolatedApp()
        val store = ThreadChatStore(AppRestoreStore.current(app).threads(app.filesDir))
        val rows = listOf("Basil", "Parsley", "Rosemary").flatMap { herb ->
            val detail = if (herb == "Parsley") " before deciding how much to water this afternoon" else ""
            val question = Message(role = Role.User, text = "Check the $herb bed$detail")
            listOf(question, Message(role = Role.Assistant, text = "$herb is ready to water.", replyTo = question.id))
        }
        val chat = Conversation(title = "Greenhouse journal", messages = rows)
        assertTrue(store.write(HistoryChanges().full(SavedWorkspace(history = listOf(chat)))))
        for ((user, reply) in rows.chunked(2)) runBlocking {
            val dispatch = ChatDispatch(store, chat.id, reply) { true }
            dispatch.inputs = listOf(user)
            dispatch.beforeWrite(local = true)
            dispatch.finish(Outcome.COMPLETED)
        }
        val vm = attach(app, null, ResponsesTransport { error("Displaying recorded cards opened a transport") })
        val styles = MessageStyleStore.shared(screen.activity)
        val original = styles.style.value
        val turns = rows.filter { it.role == Role.User }.map { it.chatTurnId() }
        fun card(id: String) = screen.onNodeWithTag("preview-card:$id", useUnmergedTree = true)
        fun verify(name: String, expected: Int, page: Int) {
            val bounds = turns.map { card(it).assertIsDisplayed().fetchSemanticsNode().boundsInWindow }
            val density = screen.activity.resources.displayMetrics.density
            val bitmap = screen.runOnIdle { screen.activity.window.decorView.drawToBitmap() }
            try {
                for ((index, box) in bounds.withIndex()) {
                    // The right inset is inside the fill and outside all text, icons and corners.
                    val midY = box.center.y.roundToInt()
                    assertEquals("$name turn ${index + 1}", expected,
                        bitmap.getPixel((box.right - 5 * density).roundToInt(), midY))
                    assertEquals("$name gutter beside turn ${index + 1}", page,
                        bitmap.getPixel((box.left - 4 * density).roundToInt(), midY))
                }
                System.getenv("HYDRION_CHAT_STEP_PREVIEW_DIR")?.let { path ->
                    val directory = File(path)
                    check(directory.isDirectory || directory.mkdirs())
                    File(directory, "timeline-$name.png").outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                }
            } finally {
                bitmap.recycle()
            }
        }
        try {
            screen.runOnIdle {
                styles.update { it.copy(tone = MessageTone.Dark) }
                vm.openConversation(chat.id)
            }
            screen.openConversationTimeline()
            screen.waitUntil(15_000) {
                shadowOf(Looper.getMainLooper()).idle()
                turns.all { screen.onAllNodesWithTag("preview-card:$it", true).fetchSemanticsNodes().isNotEmpty() }
            }
            verify("dark-collapsed", 0xff1c2025.toInt(), android.graphics.Color.BLACK)
            screen.onNodeWithTag("preview-toggle:${turns[1]}").performClick()
            screen.onNode(hasText("Parsley is ready to water.", substring = true) and
                hasAnyAncestor(hasTestTag("preview-card:${turns[1]}")), useUnmergedTree = true).assertIsDisplayed()
            verify("dark-expanded", 0xff1c2025.toInt(), android.graphics.Color.BLACK)
            verifyExpandedCardAndHeldRail(turns, rows[2].text)
            screen.runOnIdle { styles.update { it.copy(tone = MessageTone.Light) } }
            verify("light-expanded", android.graphics.Color.WHITE, android.graphics.Color.WHITE)
        } finally {
            screen.runOnUiThread {
                styles.update { original }
                owner.viewModelStore.clear()
            }
        }
    }

    private fun verifyExpandedCardAndHeldRail(turns: List<String>, question: String) {
        val id = turns[1]
        val layouts = mutableListOf<TextLayoutResult>()
        screen.onNode(hasText(question) and hasAnyAncestor(hasTestTag("preview-card:$id")), true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        assertEquals(1, layouts.single().lineCount)
        assertTrue(layouts.single().isLineEllipsized(0))

        fun node(tag: String) = screen.onNodeWithTag(tag, true)
        fun bounds(tag: String) = node(tag).fetchSemanticsNode().boundsInWindow
        val density = screen.activity.resources.displayMetrics.density
        fun px(dp: Int) = (dp * density).roundToInt()
        val card = bounds("preview-card:$id")
        val top = bounds("preview-toggle:$id").bottom.roundToInt()
        val bottom = card.bottom.roundToInt() - px(6)
        val left = card.left.roundToInt() + px(6)
        val right = card.right.roundToInt() - px(6)
        val axis = bounds("timeline-rail")
        val x = axis.center.x.roundToInt()
        // Measure the spine away from the finger, stops and date markers at slot centers.
        fun Bitmap.stroke(y: Float) = (x - px(5) until x + px(5)).count {
            getPixel(it, y.roundToInt()) != android.graphics.Color.BLACK
        }
        val rows = turns.map { bounds("preview-rail:$it") }
        val normal = screen.runOnIdle { screen.activity.window.decorView.drawToBitmap() }
        val widths = try {
            // Three dp into each corner lies outside a 14 dp arc but inside the old 6 dp arc.
            for (y in listOf(top + px(3), bottom - px(3) - 1)) {
                assertNotEquals(0xff1c2025.toInt(), normal.getPixel(left + px(24), y))
                for (edge in listOf(left + px(3), right - px(3) - 1)) {
                    assertEquals(0xff1c2025.toInt(), normal.getPixel(edge, y))
                }
            }
            rows.map { normal.stroke(it.top + it.height * .25f) }
        } finally {
            normal.recycle()
        }
        assertEquals(listOf(px(4), px(6), px(4)), widths)
        val rail = node("timeline-rail")
        rail.performTouchInput { down(center) }
        try {
            node("timeline-full-rail").assertIsDisplayed()
            node("timeline-rail-time").assertIsDisplayed()
            val held = screen.runOnIdle { screen.activity.window.decorView.drawToBitmap() }
            try {
                assertEquals(widths, turns.indices.map { held.stroke(axis.top + axis.height * (it + .25f) / turns.size) })
            } finally {
                held.recycle()
            }
        } finally {
            rail.performTouchInput { cancel() }
        }
        node("timeline-full-rail").assertDoesNotExist()
    }

    @Test fun regularPagesShareTheVisibleTurnAcrossPageWindowsAndForks() {
        val app = isolatedApp()
        val store = ThreadChatStore(AppRestoreStore.current(app).threads(app.filesDir))
        val heading = "Observation"
        val markdown = "## $heading\n**A short answer**\n" + "more text ".repeat(40)
        val rows = buildList {
            repeat(42) { n ->
                val user = Message(role = Role.User, text = "Question $n")
                add(user)
                add(Message(role = Role.Assistant, text = "$markdown hidden-tail-$n", replyTo = user.id, thought = "**Thinking**",
                    replySteps = listOf(ReplyStep.Thought(0, 0, 0, 12, 120)), timing = ReplyTiming(100, 300, 500)))
            }
        }
        val chat = Conversation(title = "Source", messages = rows)
        val fork = chat.copyThrough(rows.lastIndex, "Branch", chat.updatedAt, false)
        store.stageFork(fork)
        assertTrue(store.write(HistoryChanges().full(SavedWorkspace(history = listOf(chat, fork),
            drafts = mapOf(chat.id to Draft(text = "unsubmitted draft"))))))
        // Publish ordinary turns using the same dispatch boundary, without executing or contacting a service.
        for ((user, reply) in rows.chunked(2)) {
            val dispatch = ChatDispatch(store, chat.id, reply) { true }
            dispatch.inputs = listOf(user)
            runBlocking { dispatch.beforeWrite(local = true); dispatch.finish(Outcome.COMPLETED) }
        }
        for (thread in listOf(chat, fork)) runBlocking {
            val anchor = thread.messages[8].chatTurnId()
            val page = store.timelinePage(thread.id, null, TurnWindow.Around(anchor), app.resources, ZoneOffset.UTC, 6)
            assertEquals((4..9).map { thread.messages[it * 2].chatTurnId() }, page.cards.map { it.turn.id })
            if (thread.id == chat.id) {
                val steps = page.cards.first().labels.lines
                assertEquals(StepMeasure(200, .6, 1.0), steps.single { it.id.endsWith(":text:1") }.measure)
                assertEquals(StepMeasure(120, 0.0, .24), steps.single { it.id.endsWith(":reasoning:0") }.measure)
            }
            val after = store.timelinePage(thread.id, page, TurnWindow.After(page.nextAfter!!), app.resources, ZoneOffset.UTC, 6)
            assertEquals(thread.messages[20].chatTurnId(), after.cards.first().turn.id)
            assertEquals(thread.messages[6].chatTurnId(), store.timelinePage(thread.id, page, TurnWindow.Before(page.nextBefore!!),
                app.resources, ZoneOffset.UTC, 6).cards.last().turn.id)
        }
        val vm = attach(app, null, ResponsesTransport { error("Reading opened a transport") })
        fun waitFor(tag: String) = screen.waitUntil(15_000) {
            shadowOf(Looper.getMainLooper()).idle()
            screen.onAllNodesWithTag(tag, true).fetchSemanticsNodes().isNotEmpty()
        }
        fun open(chatId: String) {
            screen.runOnIdle { vm.openConversation(chatId) }
            screen.onNodeWithTag("message-timeline").assertIsDisplayed()
        }
        fun scrollChat(row: Message) {
            screen.onNodeWithTag("message-timeline").performScrollToKey(row.id)
            screen.onNodeWithTag("message-turn-" + row.id).assertIsDisplayed()
        }
        fun expectCard(turn: String) {
            waitFor("preview-card:$turn")
            screen.onNodeWithTag("preview-card:$turn", true).assertIsDisplayed()
        }
        fun systemBack() {
            screen.runOnUiThread { screen.activity.onBackPressedDispatcher.onBackPressed() }
            screen.onNodeWithTag("message-timeline").assertIsDisplayed()
        }
        try {
            open(chat.id)
            val fifthFromEnd = rows[rows.size - 5] // assistant row of the third-last turn
            scrollChat(fifthFromEnd)
            screen.openConversationTimeline()
            expectCard("turn:" + fifthFromEnd.replyTo)
            systemBack()
            screen.onNodeWithTag("message-turn-" + fifthFromEnd.id).assertIsDisplayed()

            val old = rows[8]
            scrollChat(old)
            screen.onNodeWithContentDescription(app.getString(R.string.conversation_timeline)).performClick()
            expectCard(old.chatTurnId())
            screen.onNodeWithTag("preview-toggle:" + old.chatTurnId(), true).performClick()
            val scope = hasAnyAncestor(hasTestTag("preview-card:" + old.chatTurnId()))
            val summary = screen.onNode(scope and hasText("Observation A short answer", substring = true), true)
            val layouts = mutableListOf<TextLayoutResult>()
            summary.assertIsDisplayed().performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            assertEquals(1, layouts.single().lineCount)
            assertFalse(layouts.single().layoutInput.text.text.contains('*'))
            assertTrue(layouts.single().layoutInput.text.text.length <= 73)
            screen.onNode(scope and hasText("Thinking"), true).assertIsDisplayed()
            screen.onAllNodes(scope and hasText("source:", substring = true), true).assertCountEquals(0)
            val replyId = "source:" + rows[9].sourceId
            screen.onNodeWithTag("preview-duration:$replyId:text:1", true).assertExists()
            screen.onNodeWithTag("preview-duration:$replyId:reasoning:0", true).assertExists()
            val list = screen.onNodeWithTag("thread-timeline-list")
            val loadLater = hasText(app.getString(R.string.timeline_newer_turns))
            list.performScrollToNode(loadLater)
            screen.onNode(loadLater).performClick()
            screen.waitUntil(15_000) { screen.onAllNodes(loadLater).fetchSemanticsNodes().isEmpty() }
            list.performScrollToKey(rows.last { it.role == Role.User }.chatTurnId())
            expectCard(rows.last { it.role == Role.User }.chatTurnId())
            val later = rows[26]
            screen.onNodeWithTag("thread-timeline-list").performScrollToKey(later.chatTurnId())
            expectCard(later.chatTurnId())
            val search = screen.onNodeWithTag("page-search-editor")
            search.performClick().performTextReplacement("hidden-tail-13")
            val hit = "page-match:source:" + rows[27].sourceId + ":text:1"
            waitFor(hit)
            screen.onNodeWithTag(hit, true).assertIsDisplayed()
            // The match remains reachable even though its text is beyond the displayed summary.
            screen.returnFromTimeline()
            screen.waitUntil(10_000) {
                shadowOf(Looper.getMainLooper()).idle()
                screen.onAllNodesWithTag("thread-timeline", true).fetchSemanticsNodes().isEmpty()
            }
            screen.onNodeWithTag("message-timeline").assertIsDisplayed()
            screen.onNodeWithTag("message-turn-" + later.id).assertIsDisplayed()
            assertEquals("unsubmitted draft", vm.state.value.draft.text)

            open(fork.id)
            val copy = fork.messages[4]
            scrollChat(copy)
            screen.openConversationTimeline()
            expectCard(copy.chatTurnId())
            screen.onAllNodesWithTag("preview-card:" + old.chatTurnId(), true).assertCountEquals(0)
            screen.onNodeWithTag("preview-toggle:" + copy.chatTurnId(), true).performClick()
            screen.onAllNodesWithTag("preview-duration:source:" + fork.messages[5].sourceId + ":copy", true).assertCountEquals(0)
            systemBack()
            screen.onNodeWithTag("message-turn-" + copy.id).assertIsDisplayed()
        } finally {
            screen.runOnIdle { owner.viewModelStore.clear() }
        }
    }
}
