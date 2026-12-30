package io.hydrion.hub.timeline

import android.view.View
import android.view.WindowInsetsAnimation
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import io.hydrion.hub.model.*
import io.hydrion.hub.ui.messages.MessageStyleStore
import io.hydrion.hub.ui.messages.MessageTone
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@Config(sdk = [35], qualifiers = "en-rUS-w407dp-h904dp-night-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StickerKeyboardHandoffTest : PlainChatFixture() {
    @After fun close() = screen.runOnUiThread { owner.viewModelStore.clear() }

    private fun tag(id: String) = screen.onNodeWithTag(id, true)
    private fun top(id: String) = tag(id).fetchSemanticsNode().boundsInRoot.top.toInt()
    private val content get() = screen.activity.findViewById<View>(android.R.id.content)
    private val ime = WindowInsetsCompat.Type.ime()
    private val nav = WindowInsetsCompat.Type.navigationBars()

    private fun insets(height: Int, navigation: Int): WindowInsetsCompat =
        WindowInsetsCompat.Builder(ViewCompat.getRootWindowInsets(content) ?: WindowInsetsCompat.CONSUMED)
            .setInsets(ime, Insets.of(0, 0, 0, height)).setVisible(ime, height > 0)
            .setInsets(nav, Insets.of(0, 0, 0, navigation)).setVisible(nav, navigation > 0).build()

    @Test fun closingImeDoesNotNudgeLastReplyWhenPanelReplacesIt() =
        handoff("tail", "A draft with a selection", middle = false)

    @Test fun closingImeDoesNotMoveTheMiddleOfHistory() =
        handoff("middle", "A draft with a selection", middle = true)

    @Test fun instantaneousKeyboardHideReservesTheWholeDockOnTheFirstFrame() =
        handoff("instant", "", middle = false, immediate = true)

    @Test fun navlessImeStillHandsOverToStickersWithoutMovingTheLastTurn() =
        handoff("navless", "", middle = false, navigation = 0)

    @Test fun returningToTheKeyboardWhileTheSystemStillReportsClosingKeepsTheTailStill() =
        handoff("reverse", "A draft with a selection", middle = false, reverse = true)

    @Config(qualifiers = "en-rUS-w407dp-h906dp-night-xxhdpi")
    @Test fun stationaryPanelSamplesTheNewlyRevealedTranscriptAfterImeExit() {
        val app = isolatedApp()
        val chat = Conversation(messages = listOf(
            // Keep a uniform bubble behind the panel, including the last partial row at 1/4 scale.
            Message(role = Role.User, text = "A wide message under the panel." + "\n".repeat(60) + "End."),
            Message(role = Role.Assistant, text = "End of conversation.")))
        val store = ThreadChatStore(AppRestoreStore.current(app).threads(app.filesDir))
        assertTrue(store.write(HistoryChanges().full(SavedWorkspace(history = listOf(chat)))))
        val vm = attach(app, null, ResponsesTransport { error("Unexpected model request") })
        val styles = MessageStyleStore.shared(screen.activity)
        val original = styles.style.value
        fun tint(color: String) = screen.runOnIdle {
            styles.update {
                val dark = it.dark.copy(user = it.dark.user.copy(background = color))
                it.copy(tone = MessageTone.Dark, blueGlassHeader = true, dark = dark)
            }
        }
        try {
            screen.runOnIdle { vm.openConversation(chat.id) }
            tint("#2FC8E7")
            tag("message-timeline").performTouchInput {
                swipe(percentOffset(.5f, .28f), percentOffset(.5f, .54f), 400)
            }.performScrollToIndex(0)
            fun keyboard(px: Int) = screen.runOnUiThread {
                ViewCompat.dispatchApplyWindowInsets(content, insets(px, 60))
            }
            keyboard(0)
            screen.mainClock.advanceTimeBy(450)
            val folded = tag("message-timeline").fetchSemanticsNode().boundsInRoot.bottom.toInt() - top("composer-capsule")
            screen.onNode(hasSetTextAction() and hasTestTag("chat-draft-editor")).performClick()
            keyboard(1055)
            tag("chat-sticker-button").performTouchInput { click() }
            val panel = tag("sticker-panel").assertIsDisplayed()
            // Draw the first panel frame before the keyboard moves. Layout alone does
            // not populate the backdrop layer on a deferred renderer.
            screen.mainClock.advanceTimeBy(450)
            val initial = panel.captureToImage()
            val dock = panel.fetchSemanticsNode().boundsInRoot
            assertEquals(dock.height.toInt(), initial.height)
            assertEquals(dock.top, tag("message-timeline").fetchSemanticsNode().boundsInRoot.bottom, 1f)
            // Keep the dock fixed while only its source grows, just as during IME dismissal.
            for (height in listOf(850, 400, 0)) {
                keyboard(height)
                screen.waitForIdle()
                assertEquals(dock, panel.fetchSemanticsNode().boundsInRoot)
            }
            assertEquals(dock.bottom, tag("message-timeline").fetchSemanticsNode().boundsInRoot.bottom, 1f)
            val cool = panel.captureToImage().toPixelMap()
            tint("#EB5466")
            val warm = panel.captureToImage().toPixelMap()
            // Compare the colour between keys. At footer height, exclude its own tinted pills.
            val tabs = tag("sticker-tab-Chat").fetchSemanticsNode().boundsInRoot.translate(-dock.topLeft)
            val action = tag("sticker-corner").fetchSemanticsNode().boundsInRoot.translate(-dock.topLeft)
            fun transmission(y: Int, current: PixelMap = warm): Float {
                val row = if (y >= tabs.top && y < tabs.bottom) tabs.right.toInt() until action.left.toInt()
                    else cool.width / 2 until cool.width * 6 / 7
                val changes = row.map { x ->
                    minOf(cool[x, y].blue - current[x, y].blue, current[x, y].red - cool[x, y].red)
                }.sorted()
                return changes[changes.size * 3 / 4]
            }
            val grid = transmission(cool.height * 30 / 100)
            assertTrue("Insufficient colour beneath the grid: $grid", grid > .08f)
            // Use the empty, folded composer measured before opening the IME. The raised editor
            // and the panel itself must not lengthen this fade, even as the source grows.
            fun check(distance: Int, fraction: Float) {
                assertEquals("Transmission at $distance px from bottom", grid * fraction,
                    transmission(cool.height - distance), .018f)
            }
            val reach = with(screen.density) { 48.dp.roundToPx() }
            check(folded + reach, 1f)
            check(folded + reach / 2, .90f)
            check(folded, .65f)
            check(folded / 2, .24f)
            check(4, .05f)

            // Another window can change the finish while this dock stays at the same coordinates.
            fun switchFinish(glass: Boolean): Float {
                screen.runOnIdle { styles.update { it.copy(blueGlassHeader = glass) } }
                screen.mainClock.advanceTimeBy(450)
                assertEquals(dock, panel.fetchSemanticsNode().boundsInRoot)
                return transmission(cool.height - folded, panel.captureToImage().toPixelMap())
            }
            assertEquals("Solid panel", 0f, switchFinish(false), .01f)
            assertEquals("Restored glass", grid * .65f, switchFinish(true), .02f)
        } finally {
            screen.runOnIdle { styles.update { original } }
        }
    }

    private fun handoff(
        name: String, draft: String, middle: Boolean, navigation: Int = 60, immediate: Boolean = false,
        reverse: Boolean = false,
    ) {
        val app = isolatedApp()
        val messages = buildList {
            repeat(12) { n ->
                val user = Message(role = Role.User, text = "Question " + n)
                add(user)
                add(Message(role = Role.Assistant, text = "Answer " + n + "\nAn extra line.", replyTo = user.id))
            }
        }
        val chat = Conversation(title = "Handoff", messages = messages)
        val store = ThreadChatStore(AppRestoreStore.current(app).threads(app.filesDir))
        assertTrue(store.write(HistoryChanges().full(SavedWorkspace(history = listOf(chat),
            drafts = mapOf(chat.id to Draft(text = draft))))))
        val vm = attach(app, null, ResponsesTransport { error("Unexpected model request") })
        screen.runOnIdle { vm.openConversation(chat.id) }
        val field = screen.onNode(hasSetTextAction() and hasTestTag("chat-draft-editor"))
        field.performClick()
        val height = 995 + navigation
        screen.runOnUiThread { ViewCompat.dispatchApplyWindowInsets(content, insets(height, navigation)) }
        if (draft.isNotEmpty()) field.performTextInputSelection(TextRange(6, 10))
        if (middle) {
            // Relinquish automatic following with an actual user scroll before positioning the probe.
            tag("message-timeline").performTouchInput {
                swipe(androidx.compose.ui.geometry.Offset(centerX, height * .28f),
                    androidx.compose.ui.geometry.Offset(centerX, height * .54f), 410)
            }.performScrollToIndex(10)
        }
        val row = "message-turn-" + messages[if (middle) 11 else messages.lastIndex].id
        val shell = "composer-capsule"
        val before = top(row)
        val bar = top(shell)
        val frames = mutableListOf<Triple<Int, Int, Int>>()
        fun sample(inset: Int) {
            screen.mainClock.advanceTimeByFrame()
            screen.waitForIdle()
            frames.add(Triple(inset, top(row) - before, top(shell) - bar))
        }
        screen.mainClock.autoAdvance = false
        try {
            tag("chat-sticker-button").performClick()
            if (immediate) {
                screen.runOnUiThread { ViewCompat.dispatchApplyWindowInsets(content, insets(0, navigation)) }
            } else {
                repeat(3) { sample(height) }
                fun start(from: Int, to: Int) = screen.runOnUiThread {
                    val animation = WindowInsetsAnimation(ime, null, 240)
                    content.dispatchWindowInsetsAnimationPrepare(animation)
                    ViewCompat.dispatchApplyWindowInsets(content, insets(to, navigation))
                    content.dispatchWindowInsetsAnimationStart(animation, WindowInsetsAnimation.Bounds(
                        android.graphics.Insets.of(0, 0, 0, minOf(from, to)),
                        android.graphics.Insets.of(0, 0, 0, maxOf(from, to))))
                    animation
                }
                fun progress(animation: WindowInsetsAnimation, inset: Int) {
                    screen.runOnUiThread {
                        content.dispatchWindowInsetsAnimationProgress(
                            requireNotNull(insets(inset, navigation).toWindowInsets()), listOf(animation))
                    }
                    sample(inset)
                }
                val closing = start(height, 0)
                if (reverse) {
                    for (i in 0..8) progress(closing, height * (16 - i) / 16)
                    tag("sticker-panel").assertIsDisplayed()
                    tag("chat-sticker-button").assertIsEnabled().performClick()
                    // Android may still dispatch the old easing curve before reversing direction.
                    for (i in 9..10) progress(closing, height * (16 - i) / 16)
                    val at = height * 6 / 16
                    screen.runOnUiThread {
                        ViewCompat.dispatchApplyWindowInsets(content, insets(at, navigation))
                        content.dispatchWindowInsetsAnimationEnd(closing)
                    }
                    val opening = start(at, height)
                    for (i in 0..10) progress(opening, at + (height - at) * i / 10)
                    screen.runOnUiThread { content.dispatchWindowInsetsAnimationEnd(opening) }
                } else {
                    for (i in 0..15) progress(closing, height * (15 - i) / 15)
                    screen.runOnUiThread { content.dispatchWindowInsetsAnimationEnd(closing) }
                }
            }
            if (reverse) repeat(16) { sample(height) } else repeat(8) { sample(0) }
        } finally {
            screen.mainClock.autoAdvance = true
        }
        if (reverse) {
            tag("sticker-panel").assertDoesNotExist()
            field.assertIsFocused()
        } else tag("sticker-panel").assertIsDisplayed()
        assertEquals(draft, vm.state.value.draft.text)
        if (draft.isNotEmpty()) assertEquals(TextRange(6, 10), field.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
        System.getenv("HYDRION_STICKER_QA")?.let { path ->
            File(path, "ime-" + name + ".csv").writeText("imePx,rowDeltaPx,composerDeltaPx\n" +
                frames.joinToString("\n") { (h, r, c) -> "$h,$r,$c" })
        }
        assertTrue("IME, message and composer deltas: $frames",
            frames.all { (_, rowDelta, shellDelta) -> rowDelta in -1..1 && shellDelta in -1..1 })
    }
}
