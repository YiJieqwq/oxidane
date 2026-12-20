package io.hydrion.hub.stickers

import android.graphics.Bitmap
import android.os.Looper
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import io.hydrion.hub.MainActivity
import io.hydrion.hub.R
import io.hydrion.hub.timeline.digest
import io.hydrion.hub.ui.stickers.AtlasPreview
import io.hydrion.hub.ui.stickers.StickerViewModel
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "zh-rCN-w393dp-h851dp-night-xxhdpi")
class AtlasPreviewStabilityTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val owner = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }
    private val thread = "sheet-preview"
    private val book by lazy { ChatStickerStore(ui.activity) }
    private var completed = 0
    private val started = CountDownLatch(1)
    private val resume = CountDownLatch(1)
    @Volatile private var delayRead = false
    @Volatile private var failRead = false

    @After fun close() {
        resume.countDown()
        ui.runOnUiThread { owner.viewModelStore.clear() }
    }

    private fun tag(name: String) = ui.onNodeWithTag(name, useUnmergedTree = true)
    private fun picture() = ui.onNodeWithContentDescription(
        ui.activity.getString(R.string.sticker_atlas_title), useUnmergedTree = true)
    private fun await(condition: () -> Boolean) = ui.waitUntil(10_000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }
    private fun awaitImage() = await { ui.onAllNodesWithTag("sticker-atlas", true).fetchSemanticsNodes().isNotEmpty() }

    private fun open(count: Int): List<ChatSticker> {
        val store = StickerStore(ui.activity)
        val items = List(count) { i ->
            val image = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
            image.eraseColor(android.graphics.Color.rgb(26 + 6 * i, 105, 174))
            val data = ByteArrayOutputStream().apply { check(image.compress(Bitmap.CompressFormat.PNG, 100, this)) }.toByteArray()
            image.recycle()
            store.install(Sticker(digest(data), "pack", "Sample", i + 1, "", StickerFormat.Png, 32, 32, data.size),
                data, null)
        }
        book.addAll(thread, items)
        val rows = book.list(thread)
        // Hold an actual render between planning and reading its artwork, without
        // sleeping on the UI thread or altering the production rendering path.
        val selection = object : AbstractList<ChatSticker>() {
            override val size get() = rows.size
            override fun get(index: Int): ChatSticker {
                if (Thread.currentThread() !== Looper.getMainLooper().thread) {
                    if (delayRead) {
                        started.countDown()
                        check(resume.await(20, TimeUnit.SECONDS))
                    }
                    check(!failRead)
                }
                return rows[index]
            }
        }
        val vm = ui.runOnIdle {
            val factory = ViewModelProvider.AndroidViewModelFactory(ui.activity.application)
            ViewModelProvider(owner, factory)[StickerViewModel::class.java]
        }
        await { !vm.loadingLibrary && vm.saved.size == count }
        val visible = mutableStateOf(true)
        ui.runOnIdle {
            ui.activity.setContent {
                if (visible.value) AtlasPreview(vm, thread, selection, null, isCurrent = { true }, export = { error("Unexpected export") },
                    done = { completed++ }, close = { visible.value = false })
            }
        }
        awaitImage()
        return rows
    }

    @Test fun changingGridRetainsArtworkAndTableUntilTheirReplacementIsReady() {
        val rows = open(4)
        val original = picture().captureToImage().asAndroidBitmap()
        delayRead = true
        tag("atlas-grid-3").performClick().assertIsSelected()
        await { started.count == 0L }
        assertTrue(original.sameAs(picture().captureToImage().asAndroidBitmap()))
        rows.forEach { ui.onNodeWithText(it.code, useUnmergedTree = true).assertExists() }
        tag("sticker-export-atlas").assertIsEnabled()
        tag("sticker-enable").assertIsEnabled()
        resume.countDown()
        awaitImage()
        assertFalse(original.sameAs(picture().captureToImage().asAndroidBitmap()))
        assertEquals(rows, book.list(thread))
    }

    @Test fun rapidChangesAndImmediateConfirmationCommitOnlyTheLastGrid() {
        val rows = open(32)
        tag("atlas-page").assertTextEquals("1 / 2")
        delayRead = true
        tag("atlas-grid-1").performClick()
        await { started.count == 0L }
        tag("atlas-grid-5").performClick().assertIsSelected()
        tag("sticker-enable").assertIsEnabled().performClick()
        tag("sticker-enable").assertIsNotEnabled()
        tag("sticker-export-atlas").assertIsNotEnabled()
        assertEquals(rows, book.list(thread))
        resume.countDown()
        await { completed == 1 }
        val enabled = book.listEnabled(thread)
        val ids = enabled.map { requireNotNull(it.sheet) }.distinct()
        val sheets = ids.map { book.page(thread, it) }
        assertEquals(listOf(25, 7), sheets.map { it.labels.size })
        assertEquals(rows.map { it.code }, sheets.flatMap { it.labels }.map { it.code })
        val first = stickerBitmap(sheets.first().artwork, MAX_ATLAS_SIDE)
        assertEquals(1280, first.width)
        first.recycle()
    }

    @Test fun failedReplacementCannotPublishThePreviousBitmap() {
        val rows = open(4)
        delayRead = true
        failRead = true
        tag("atlas-grid-5").performClick()
        await { started.count == 0L }
        tag("sticker-enable").performClick()
        resume.countDown()
        await { ui.onAllNodesWithText(ui.activity.getString(R.string.sticker_failed)).fetchSemanticsNodes().isNotEmpty() }
        tag("sticker-enable").assertIsNotEnabled()
        tag("sticker-export-atlas").assertIsNotEnabled()
        picture().assertDoesNotExist()
        assertEquals(0, completed)
        assertEquals(rows, book.list(thread))
        failRead = false
        tag("atlas-grid-3").performClick()
        awaitImage()
        tag("sticker-export-atlas").assertIsEnabled()
    }

    @Test @Config(qualifiers = "en-rUS-w320dp-h568dp-night-xhdpi")
    fun controlsAndPictureStayInPlaceAcrossWrappingHintsAndPageMerges() {
        open(17)
        val ids = listOf("atlas-grid-4", "sticker-atlas", "sticker-preview-status", "sticker-enable", "sticker-export-atlas")
        fun bounds() = ids.map { tag(it).fetchSemanticsNode().boundsInRoot }
        val original = bounds()
        for (id in listOf("atlas-next", "atlas-grid-2", "atlas-prev", "atlas-grid-5", "atlas-grid-3", "atlas-next")) {
            tag(id).performClick()
            awaitImage()
            assertEquals(id, original, bounds())
        }
    }
}
