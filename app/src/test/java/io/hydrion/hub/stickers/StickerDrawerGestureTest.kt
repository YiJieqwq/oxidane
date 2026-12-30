package io.hydrion.hub.stickers

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Looper
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import io.hydrion.hub.model.*
import io.hydrion.hub.timeline.PlainChatFixture
import io.hydrion.hub.ui.stickers.StickerTab
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream

@Config(sdk = [35], qualifiers = "en-rUS-w407dp-h904dp-night-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StickerDrawerGestureTest : PlainChatFixture() {
    @After fun close() = screen.runOnUiThread { owner.viewModelStore.clear() }
    private fun tag(id: String) = screen.onNodeWithTag(id, true)
    private fun click(id: String) = tag(id).assertIsDisplayed().performTouchInput { click() }
    private fun bounds(id: String) = tag(id).fetchSemanticsNode().boundsInRoot
    private fun await(id: String) = screen.waitUntil(15_000) {
        shadowOf(Looper.getMainLooper()).idle()
        screen.onAllNodesWithTag(id, true).fetchSemanticsNodes().isNotEmpty() && tag(id).isDisplayed()
    }

    private fun open(tab: StickerTab) {
        val app = isolatedApp()
        val chat = Conversation(title = "Gesture", messages = listOf(Message(role = Role.User, text = "Offline")))
        val history = ThreadChatStore(AppRestoreStore.current(app).threads(app.filesDir))
        check(history.write(HistoryChanges().full(SavedWorkspace(history = listOf(chat),
            drafts = mapOf(chat.id to Draft(text = "Draft"))))))
        val vm = attach(app, null, ResponsesTransport { error("Unexpected model request") })
        screen.runOnIdle { vm.openConversation(chat.id) }
        screen.onNode(hasSetTextAction() and hasTestTag("chat-draft-editor")).performClick()
        val store = StickerStore(screen.activity)
        val items = List(33) { index ->
            val image = Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888)
            image.eraseColor(Color.rgb(index * 7, 100, 200))
            val bytes = ByteArrayOutputStream().apply { check(image.compress(Bitmap.CompressFormat.PNG, 100, this)) }
            image.recycle()
            store.importImage(bytes.toByteArray())
        }
        check(vm.chatStickers.addAll(chat.id, items) == items.size)
        click("chat-sticker-button")
        await("sticker-tab-Chat")
        click("sticker-tab-$tab")
        await(if (tab == StickerTab.Chat) "sticker-candidate-0" else "sticker-saved-0")
    }

    // Replay the 375 ms device stroke at 3x density. Only a full chat host includes
    // the outer drawer that can take a drag from the disabled sticker pager.
    private val from = Offset(190f, 2188f)
    private val to = Offset(1008f, 2188f)

    @Test fun stagingKeepsAllChecksAndReleasesPagingWhenCancelled() {
        open(StickerTab.Chat)
        click("sticker-chat-multi")
        click("sticker-chat-all")
        val count = tag("sticker-selection-count").assertTextEquals("33/33")
        val grid = bounds("sticker-chat-grid")
        assertTrue(from in grid && to in grid)
        screen.onRoot().performTouchInput { swipe(from, to, 375) }
        tag("drawer-sheet").assertIsNotDisplayed()
        count.assertIsDisplayed().assertTextEquals("33/33")
        tag("sticker-candidate-0").assertIsOn()
        tag("sticker-tab-Chat").assertDoesNotExist()

        click("sticker-chat-cancel")
        tag("sticker-tab-Chat").assertIsSelected()
        screen.onRoot().performTouchInput { swipe(from, to, 375) }
        tag("sticker-tab-Stickers").assertIsSelected()
        tag("drawer-sheet").assertIsNotDisplayed()
    }

    @Test fun libraryDoesNotExposeTheDrawerEvenDuringTheStroke() {
        open(StickerTab.Stickers)
        click("sticker-library-multi")
        click("sticker-saved-0")
        val first = tag("sticker-saved-0").assertIsOn()
        val root = screen.onRoot()
        root.performTouchInput {
            down(from)
            for (i in 1..9) moveTo(from + (to - from) * (i / 15f), 25L)
        }
        try {
            tag("drawer-sheet").assertIsNotDisplayed()
        } finally {
            root.performTouchInput { cancel() }
        }
        repeat(2) { root.performTouchInput { swipe(from, to, 375) } }
        tag("drawer-sheet").assertIsNotDisplayed()
        first.assertIsDisplayed().assertIsOn()
        root.performTouchInput { swipe(to, from, 375) }
        first.assertIsDisplayed().assertIsOn()
        click("sticker-batch-cancel")
        root.performTouchInput { swipe(to, from, 375) }
        tag("sticker-tab-Chat").assertIsSelected()
    }

    @Test fun lockStartsBeforeFirstSelectionAndDoesNotDisableTheChatDrawerOnExit() {
        open(StickerTab.Chat)
        click("sticker-chat-multi")
        screen.onRoot().performTouchInput { swipe(from, to, 375) }
        tag("drawer-sheet").assertIsNotDisplayed()
        tag("sticker-selection-count").assertIsDisplayed().assertTextEquals("0/33")
        click("sticker-chat-cancel")
        screen.onRoot().performTouchInput { swipe(Offset(190f, 800f), Offset(1008f, 800f), 375) }
        tag("drawer-settings").assertIsDisplayed()
    }

    @Test fun verticalScrollAndHeldRangeSelectionStillReachTheGrid() {
        open(StickerTab.Chat)
        click("sticker-chat-multi")
        val count = tag("sticker-selection-count").assertTextEquals("0/33")
        val grid = tag("sticker-chat-grid")
        grid.performTouchInput { swipeUp(durationMillis = 175) }
        tag("sticker-candidate-0").assertIsNotDisplayed()
        grid.performScrollToIndex(0)
        count.assertTextEquals("0/33")
        val start = bounds("sticker-candidate-0").center
        val end = bounds("sticker-candidate-2").center
        screen.mainClock.autoAdvance = false
        try {
            screen.onRoot().performTouchInput { down(start) }
            screen.mainClock.advanceTimeBy(260)
            screen.onRoot().performTouchInput { moveTo(end); up() }
        } finally {
            screen.mainClock.autoAdvance = true
        }
        count.assertTextEquals("3/33")
        tag("drawer-sheet").assertIsNotDisplayed()
    }
}
