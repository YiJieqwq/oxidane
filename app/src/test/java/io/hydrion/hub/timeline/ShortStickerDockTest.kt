package io.hydrion.hub.timeline

import android.graphics.Bitmap
import android.os.Looper
import android.view.View
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import io.hydrion.hub.R
import io.hydrion.hub.model.Attachment
import io.hydrion.hub.model.ResponsesTransport
import io.hydrion.hub.stickers.Sticker
import io.hydrion.hub.stickers.StickerFormat
import io.hydrion.hub.stickers.StickerStore
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream

@Config(sdk = [35], qualifiers = "zh-rCN-w568dp-h320dp-land-night-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ShortStickerDockTest : PlainChatFixture() {
    private lateinit var host: View

    @Composable override fun AppContent() {
        host = LocalView.current
        super.AppContent()
    }

    @After fun close() = screen.runOnUiThread { owner.viewModelStore.clear() }

    private fun tag(id: String) = screen.onNodeWithTag(id, true)
    private fun bounds(id: String) = tag(id).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
    private fun tap(id: String) = tag(id).performTouchInput { click() }

    private fun checkDock(withBars: Boolean = false) {
        val header = bounds("floating-header")
        val draft = bounds("composer-capsule")
        val panel = bounds("sticker-panel")
        val text = bounds("composer-editable-text")
        val actions = bounds("composer-action-row")
        val dp = screen.density.density
        println("Short dock px: header=$header draft=$draft text=$text actions=$actions panel=$panel")
        if (withBars) {
            val tabs = bounds("sticker-tab-Stickers")
            println("System bars px: top=${header.top} bottom=${panel.bottom - tabs.bottom} tabs=$tabs")
            assertEquals("Header clears the injected status bar", 24 * dp, header.top, 1f)
            assertEquals("Panel reaches the bottom edge", 320 * dp, panel.bottom, 1f)
            assertEquals("Tabs clear the injected gesture area", 16 * dp, panel.bottom - tabs.bottom, 1f)
        }
        assertTrue("Header $header vs. draft $draft", header.bottom <= draft.top)
        assertTrue("Editor $text vs. controls $actions", text.height >= 16 * dp && text.bottom <= actions.top)
        assertTrue("Actions $actions vs. panel $panel", actions.height >= 40 * dp && draft.bottom < panel.top)
        assertTrue("Keep the sticker grid usable: $panel", panel.height >= 120 * dp)
    }

    @Test fun shortWindowClearsTheTitleWhenEnteringAndLeavingMultiSelect() {
        val image = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        image.eraseColor(android.graphics.Color.CYAN)
        val bytes = ByteArrayOutputStream().also { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            .toByteArray()
        image.recycle()
        StickerStore(screen.activity).install(Sticker(digest(bytes), "pack", "Test pack", 1, "😊",
            StickerFormat.Png, 64, 64, bytes.size), bytes, null)
        val vm = attach(isolatedApp(), null, ResponsesTransport { error("Unexpected model request") })
        val original = screen.runOnIdle {
            vm.setDraft("周末一起去野餐吧！")
            vm.state.value.draft
        }
        tap("chat-sticker-button")
        tap("sticker-tab-Stickers")
        screen.waitUntil(15_000) {
            shadowOf(Looper.getMainLooper()).idle()
            screen.onAllNodesWithTag("sticker-saved-0", true).fetchSemanticsNodes().isNotEmpty() &&
                screen.onAllNodes(hasTestTag("sticker-library-multi") and isEnabled(), true).fetchSemanticsNodes().isNotEmpty()
        }
        checkDock()
        val top = bounds("composer-capsule").top
        tap("sticker-library-multi")
        checkDock()
        tap("sticker-saved-0")
        tag("sticker-batch-apply").assertIsEnabled()
        tap("sticker-batch-cancel")
        checkDock()
        assertEquals(top, bounds("composer-capsule").top, 1f)
        assertEquals(original, vm.state.value.draft)
    }

    @Test fun statusAndGestureInsetsLeaveRoomForLongDraftAndAttachment() {
        val vm = attach(isolatedApp(), null, ResponsesTransport { error("Unexpected model request") })
        val file = Attachment("notes", "Notes.txt", mimeType = "text/plain")
        val text = "Line\n".repeat(6) + "End"
        screen.runOnIdle { vm.setDraft(text); vm.addAttachment(file) }
        // attach() replaces the activity content. Wait for the new Compose host's
        // insets listener before dispatching directly to that view.
        val bars = with(screen.density) {
            val status = WindowInsetsCompat.Type.statusBars()
            val navigation = WindowInsetsCompat.Type.navigationBars()
            WindowInsetsCompat.Builder()
                .setInsets(status, Insets.of(0, 24.dp.roundToPx(), 0, 0)).setVisible(status, true)
                .setInsets(navigation, Insets.of(0, 0, 0, 16.dp.roundToPx())).setVisible(navigation, true)
                .build()
        }
        screen.runOnIdle { ViewCompat.dispatchApplyWindowInsets(host, bars) }
        tap("chat-sticker-button")
        checkDock(withBars = true)
        val tray = bounds("draft-attachments")
        val editor = bounds("composer-editable-text")
        assertTrue("Attachment $tray vs. editor $editor", !tray.overlaps(editor))
        assertTrue(tray.height >= screen.density.density * 32)
        tap("sticker-tab-Stickers")
        tag("sticker-tab-Stickers").assertIsSelected()
        assertEquals(listOf(file), vm.state.value.draft.attachments)
        screen.onNodeWithContentDescription(screen.activity.getString(R.string.chat_remove_draft_attachment, file.name))
            .performTouchInput { click() }
        tag("draft-attachments").assertDoesNotExist()
        checkDock(withBars = true)
        tap("chat-sticker-button")
        tag("sticker-panel").assertDoesNotExist()
        assertEquals(text, vm.state.value.draft.text)
    }
}
