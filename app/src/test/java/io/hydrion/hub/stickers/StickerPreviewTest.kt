package io.hydrion.hub.stickers

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.os.Looper
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import io.hydrion.hub.MainActivity
import io.hydrion.hub.ui.TouchRecorder
import io.hydrion.hub.ui.chrome.ChatHeaderLayout
import io.hydrion.hub.R
import io.hydrion.hub.timeline.digest
import io.hydrion.hub.ui.stickers.*
import java.io.ByteArrayOutputStream
import java.io.File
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
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h869dp-night-xxhdpi")
class StickerPreviewTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val owner = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }
    private val thread = mutableStateOf("A")
    private var leaks = 0
    private val haptics = TouchRecorder()
    private val pulses get() = haptics.pulses
    private lateinit var vm: StickerViewModel
    private lateinit var items: List<Sticker>
    private val chat get() = ChatStickerStore(ui.activity)
    private fun tag(id: String) = ui.onNodeWithTag(id, true)
    private val root get() = tag("peek-window")
    private fun area(id: String) = tag(id).fetchSemanticsNode().boundsInRoot
    private fun point(id: String) = area(id).center - area("peek-window").topLeft
    private fun waitFor(id: String) = ui.waitUntil(10_000) {
        shadowOf(Looper.getMainLooper()).idle()
        ui.onAllNodesWithTag(id, true).fetchSemanticsNodes().isNotEmpty()
    }

    @After fun close() {
        ui.mainClock.autoAdvance = true
        ui.runOnUiThread { owner.viewModelStore.clear() }
        assertEquals("Gesture escaped to the conversation", 0, leaks)
    }

    private fun open(inChat: Boolean = false, total: Int = 3, wide: Boolean = false, background: Modifier = Modifier) {
        val store = StickerStore(ui.activity)
        val width = if (wide) 144 else 72
        items = List(total) { i ->
            val bitmap = Bitmap.createBitmap(width, 72, Bitmap.Config.ARGB_8888)
            val canvas = android.graphics.Canvas(bitmap)
            if (wide) canvas.drawColor(android.graphics.Color.rgb(32, 68, 104))
            val paint = android.graphics.Paint().apply {
                textSize = 56f
                textAlign = android.graphics.Paint.Align.CENTER
            }
            val emoji = if (i % 2 == 0) "🦊" else "🐱"
            canvas.drawText(emoji, width / 2f, 56f, paint)
            bitmap.setPixel(0, 0, android.graphics.Color.rgb(8 + i, 22, 46))
            val data = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
            bitmap.recycle()
            val sticker = Sticker(digest(data), "synthetic", "Animals", i + 1, emoji, StickerFormat.Png, width, 72, data.size)
            store.install(sticker, data, null).also {
                check(requireNotNull(store.original(it).parentFile).setLastModified(1_701_000_000_000L - i * 1000L))
            }
        }
        if (inChat) chat.add("A", items.first())
        vm = ui.runOnIdle {
            ViewModelProvider(owner, ViewModelProvider.AndroidViewModelFactory(ui.activity.application))[StickerViewModel::class.java]
        }
        ui.waitUntil(10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            !vm.loadingLibrary && vm.saved.size >= total
        }
        ui.runOnIdle {
            val dock = StickerDock().apply {
                tab = if (inChat) StickerTab.Chat else StickerTab.Stickers
                open(0.dp)
            }
            ui.activity.setContent {
                CompositionLocalProvider(LocalViewModelStoreOwner provides owner, LocalHapticFeedback provides haptics) {
                    Box(Modifier.fillMaxSize().testTag("peek-window")) {
                        StickerPreviewWindow {
                            Spacer(Modifier.fillMaxSize().then(background).clickable { leaks++ })
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                                StickerPanel(dock, null, Modifier.fillMaxWidth().height(300.dp),
                                    edit = { leaks++ }, thread = thread.value,
                                    insertSticker = { leaks++ }, isCurrent = { true })
                            }
                        }
                    }
                }
            }
        }
        waitFor(if (inChat) "sticker-candidate-0" else "sticker-saved-0")
        ui.waitForIdle()
    }

    private fun capture(name: String) {
        val folder = System.getenv("HYDRION_PANEL_PREVIEW_DIR") ?: return
        val bitmap = root.captureToImage().asAndroidBitmap()
        File(folder, "peek-$name.png").apply { parentFile?.mkdirs() }.outputStream().use {
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
    }

    private fun waitForGridImages() = ui.waitUntil(10_000) {
        shadowOf(Looper.getMainLooper()).idle()
        items.take(2).all { vm.cachedLocalPreview(it) != null }
    }

    private fun assertPreviewImage(item: Sticker) {
        val artwork = hasTestTag("sticker-image") and hasAnyAncestor(hasTestTag("sticker-peek-image"))
        ui.onNode(artwork, true).assertIsDisplayed().assertContentDescriptionEquals(
            ui.activity.getString(R.string.sticker_preview, item.number, item.emoji))
    }

    private fun begin(id: String = "sticker-saved-0") {
        val position = point(id)
        ui.mainClock.autoAdvance = false
        root.performTouchInput { down(0, position) }
        ui.mainClock.advanceTimeBy(420)
        tag("sticker-peek").assertExists()
    }

    private fun menu(id: String = "sticker-saved-0") {
        begin(id)
        ui.mainClock.advanceTimeBy(1350)
        root.performTouchInput { up(0) }
        ui.mainClock.autoAdvance = true
        tag("sticker-peek-menu").assertIsDisplayed()
    }

    @Test fun onlyTheMenuBlursTheBackgroundWhileHoldingAndSlidingJustDimsIt() {
        open(background = Modifier.drawBehind {
            drawRect(Color.Black)
            for (y in 0 until 300 step 4) {
                drawRect(Color.White, Offset(0f, y.dp.toPx()), Size(size.width, 2.dp.toPx()))
            }
        })
        waitForGridImages()
        val next = point("sticker-saved-1")
        fun levels(): IntRange {
            // Sample the stripes to the left of the foreground artwork and menu.
            val image = root.captureToImage().asAndroidBitmap()
            val density = ui.density.density
            val red = (110..170).map { y ->
                android.graphics.Color.red(image.getPixel((24 * density).toInt(), (y * density).toInt()))
            }
            return red.min()..red.max()
        }
        val original = levels()
        assertEquals(0..255, original)
        begin()
        val held = levels()
        assertTrue("Expected lightly dimmed stripes, got $held", held.first < 5 && held.last in 194..232)
        root.performTouchInput { moveTo(next) }
        ui.mainClock.advanceTimeBy(32)
        ui.waitForIdle()
        ui.mainClock.advanceTimeBy(300)
        assertPreviewImage(items[1])
        tag("sticker-peek-menu").assertDoesNotExist()
        assertEquals(held, levels())
        ui.mainClock.advanceTimeBy(1350)
        tag("sticker-peek-menu").assertIsDisplayed()
        val blurred = levels()
        assertTrue("Expected blurred stripes, got $blurred", blurred.first in 40..75 && blurred.last - blurred.first < 8)
        root.performTouchInput { up() }
        ui.mainClock.autoAdvance = true
        ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }
        tag("sticker-peek").assertDoesNotExist()
        assertEquals(original, levels())
    }

    @Test fun holdSlidesAcrossStickersAndTheLastOneOwnsTheMenuTimer() {
        open()
        waitForGridImages()
        assertNull(vm.cachedLocalPreview(items.first().copy(emoji = items[1].emoji)))
        val next = point("sticker-saved-1")
        val top = area("sticker-panel").top
        begin()
        tag("sticker-peek-emoji").assertTextEquals(items.first().emoji)
        assertPreviewImage(items.first())
        val image = area("sticker-peek-image")
        val symbol = area("sticker-peek-emoji")
        // The centered emoji can tuck into the transparent margin above the fox.
        assertTrue(symbol.bottom > image.top)
        assertTrue(symbol.bottom <= image.top + image.height / 8f + 1f)
        assertTrue(image.bottom < top)
        capture("hold")
        ui.mainClock.advanceTimeBy(850)
        root.performTouchInput { moveTo(next) }
        ui.mainClock.advanceTimeBy(440)
        tag("sticker-peek-emoji").assertTextEquals(items[1].emoji)
        assertPreviewImage(items[1])
        capture("slide")
        tag("sticker-peek-menu").assertDoesNotExist()
        root.performTouchInput { up() }
        ui.mainClock.autoAdvance = true
        tag("sticker-peek").assertDoesNotExist()
        assertTrue(chat.list("A").isEmpty())
        tag("sticker-saved-1").performTouchInput { click() }
        waitFor("queued-sticker-saved-1")
        assertEquals(items[1].key, chat.list("A").single().key)
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h568dp-night-xhdpi")
    fun compactPortraitClearsTheSharpHeaderAndKeepsTheArtworkStillWhenTheMenuAppears() {
        open()
        waitForGridImages()
        val buttonBottom = area("peek-window").top + with(ui.density) {
            (ChatHeaderLayout.TopPadding + ChatHeaderLayout.ActionSize).toPx()
        }
        val dockTop = area("sticker-panel").top
        val cellWidth = area("sticker-saved-0").width
        begin()
        val image = area("sticker-peek-image")
        assertTrue(area("sticker-peek-emoji").top >= buttonBottom)
        assertTrue(image.width > cellWidth)
        assertTrue(area("sticker-peek-details").bottom < dockTop)
        ui.mainClock.advanceTimeBy(1500)
        tag("sticker-peek-menu").assertIsDisplayed()
        assertEquals(image, area("sticker-peek-image"))
        root.performTouchInput { up() }
        ui.mainClock.autoAdvance = true
        tag("sticker-peek-remove").performScrollTo().assertIsDisplayed()
        ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }
        tag("sticker-peek").assertDoesNotExist()
        assertTrue(chat.list("A").isEmpty())
        assertEquals(0, leaks)
    }

    @Test fun wideStickerKeepsTheSymbolAndInformationNextToTheImage() {
        open(wide = true)
        waitForGridImages()
        begin()
        val image = area("sticker-peek-image")
        val symbol = area("sticker-peek-emoji")
        assertEquals(image.width / 2f, image.height, 1f)
        assertTrue(image.width <= area("peek-window").width * .56f)
        assertEquals(image.center.x, symbol.center.x, 1f)
        assertEquals(image.top, symbol.bottom, 1f)
        assertEquals(6f * ui.density.density, area("sticker-peek-details").top - image.bottom, 1f)
        capture("wide")
        root.performTouchInput { up() }
        ui.mainClock.autoAdvance = true
        tag("sticker-peek").assertDoesNotExist()
    }

    @Test fun slidingThenHoldingSavesTheVisibleOriginalWithoutOpeningDetails() {
        open()
        waitForGridImages()
        val next = point("sticker-saved-1")
        begin()
        root.performTouchInput { moveTo(next) }
        // Let the queued MotionEvent traverse the view before advancing the menu timer.
        ui.mainClock.advanceTimeBy(32)
        ui.waitForIdle()
        ui.mainClock.advanceTimeBy(388)
        tag("sticker-peek-emoji").assertTextEquals(items[1].emoji)
        tag("sticker-peek-menu").assertDoesNotExist()
        ui.mainClock.advanceTimeBy(1350)
        tag("sticker-peek-menu").assertIsDisplayed()
        root.performTouchInput { up() }
        ui.mainClock.autoAdvance = true
        assertPreviewImage(items[1])
        assertEquals(listOf(HapticFeedbackType.LongPress, HapticFeedbackType.SegmentFrequentTick,
            HapticFeedbackType.ContextClick), pulses)
        tag("sticker-peek-export").performScrollTo().performTouchInput { click() }
        tag("sticker-detail").assertDoesNotExist()
        assertEquals(listOf(items[1]), vm.pendingExport?.items)
        val intent = requireNotNull(shadowOf(ui.activity).nextStartedActivityForResult).intent
        assertEquals("sticker-002.png", intent.getStringExtra(Intent.EXTRA_TITLE))
        ui.runOnIdle { shadowOf(ui.activity).receiveResult(intent, Activity.RESULT_CANCELED, null) }
        assertNull(vm.pendingExport)
        assertTrue(chat.list("A").isEmpty())
    }

    @Test fun fastCrossingsLimitTicksWithoutSlowingPreviewChanges() {
        open()
        waitForGridImages()
        val first = point("sticker-saved-0")
        val next = point("sticker-saved-1")
        val tick = HapticFeedbackType.SegmentFrequentTick
        begin()
        assertEquals(listOf(HapticFeedbackType.LongPress), pulses)
        root.performTouchInput {
            moveTo(first + Offset(2f, 0f), delayMillis = 120)
            moveTo(next, delayMillis = 120)
            moveTo(first, delayMillis = 10)
            moveTo(next, delayMillis = 10)
        }
        ui.mainClock.advanceTimeBy(32)
        ui.waitForIdle()
        ui.mainClock.advanceTimeBy(96)
        assertPreviewImage(items[1])
        assertEquals(listOf(HapticFeedbackType.LongPress, tick), pulses)
        root.performTouchInput {
            moveTo(next + Offset(2f, 0f), delayMillis = 120)
            moveTo(first, delayMillis = 120)
        }
        ui.mainClock.advanceTimeBy(32)
        ui.waitForIdle()
        ui.mainClock.advanceTimeBy(96)
        assertPreviewImage(items[0])
        root.performTouchInput { up() }
        ui.mainClock.autoAdvance = true
        tag("sticker-peek").assertDoesNotExist()
        assertEquals(listOf(HapticFeedbackType.LongPress, tick, tick), pulses)
    }

    @Test fun openingActionsWithoutTouchOrLeavingTheGridDoesNotBuzz() {
        open()
        tag("sticker-saved-0").performSemanticsAction(SemanticsActions.OnLongClick)
        tag("sticker-peek-menu").assertIsDisplayed()
        assertTrue(pulses.isEmpty())
        ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }
        begin()
        root.performTouchInput { moveTo(Offset(20f, 60f)) }
        ui.mainClock.advanceTimeBy(32)
        ui.waitForIdle()
        ui.mainClock.advanceTimeBy(1500)
        tag("sticker-peek-menu").assertDoesNotExist()
        root.performTouchInput { up() }
        ui.mainClock.autoAdvance = true
        tag("sticker-peek").assertDoesNotExist()
        assertEquals(listOf(HapticFeedbackType.LongPress), pulses)
    }

    @Test fun overlappingMenuTapsDoNotStartBothEditingAndExport() {
        open()
        menu()
        val edit = point("sticker-peek-edit")
        val save = point("sticker-peek-export")
        for (firstUp in listOf(0, 1)) {
            root.performTouchInput { down(0, edit); down(1, save); up(firstUp); up(1 - firstUp) }
            assertNull(vm.pendingExport)
            tag("sticker-peek-input").assertDoesNotExist()
            tag("sticker-peek-menu").assertIsDisplayed()
        }
        tag("sticker-peek-edit").performTouchInput { click() }
        tag("sticker-peek-input").assertIsDisplayed()
        tag("sticker-peek-cancel").performClick()
        assertTrue(chat.list("A").isEmpty())
    }

    @Test fun crossAreaSecondFingerAndCancelNeverCommitOrOpenTheMenu() {
        open()
        val first = point("sticker-saved-0")
        val next = point("sticker-saved-1")
        ui.mainClock.autoAdvance = false
        root.performTouchInput { down(0, first); down(1, next); up(1) }
        ui.mainClock.advanceTimeBy(2000)
        root.performTouchInput { up(0) }
        tag("sticker-peek").assertDoesNotExist()
        assertTrue(pulses.isEmpty())
        begin()
        root.performTouchInput { down(1, Offset(30f, 80f)); up(0); up(1) }
        ui.mainClock.advanceTimeBy(2000)
        tag("sticker-peek").assertDoesNotExist()
        begin()
        root.performTouchInput { cancel() }
        ui.mainClock.autoAdvance = true
        tag("sticker-peek").assertDoesNotExist()
        assertEquals(listOf(HapticFeedbackType.LongPress, HapticFeedbackType.LongPress), pulses)
        assertTrue(chat.list("A").isEmpty())
    }

    private fun assertReadOnlyPreview() {
        tag("sticker-peek-caption").assertDoesNotExist()
        tag("sticker-peek-input").assertDoesNotExist()
        tag("sticker-peek-details").assertIsDisplayed().assertHasNoClickAction()
        ui.onNodeWithText(ui.activity.getString(R.string.sticker_peek_optional), useUnmergedTree = true)
            .assertDoesNotExist()
    }

    @Test fun secondFingerOnFileInfoCannotTriggerAnActionInEitherReleaseOrder() {
        open()
        for (firstUp in listOf(1, 0)) {
            begin()
            assertReadOnlyPreview()
            tag("sticker-peek-export").assertDoesNotExist()
            val info = point("sticker-peek-details")
            root.performTouchInput { down(1, info); up(firstUp); up(1 - firstUp) }
            ui.mainClock.advanceTimeBy(1800)
            ui.mainClock.autoAdvance = true
            tag("sticker-peek").assertDoesNotExist()
            tag("sticker-peek-input").assertDoesNotExist()
            assertNull(vm.pendingExport)
            assertTrue(chat.list("A").isEmpty())
        }
    }

    @Test fun captionsAreVisibleOnlyInTheEditorAndCanBeClearedFromTheMenu() {
        open()
        val text = "  Chat 🦊\ncaption  "
        val key = items.first().key
        menu()
        assertReadOnlyPreview()
        tag("sticker-peek-edit").assert(hasAnyDescendant(hasText("Add a caption")))
            .performTouchInput { click() }
        tag("sticker-peek-input").performTextInput(text)
        tag("sticker-peek-save").performClick()
        ui.waitUntil(10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            vm.caption(key) == text
        }
        assertEquals("", vm.caption(items[1].key))
        assertTrue(chat.list("A").isEmpty())
        begin()
        assertReadOnlyPreview()
        ui.onNodeWithText("Chat 🦊", substring = true, useUnmergedTree = true).assertDoesNotExist()
        ui.mainClock.advanceTimeBy(1350)
        root.performTouchInput { up(0) }
        ui.mainClock.autoAdvance = true
        assertReadOnlyPreview()
        ui.onNodeWithText("Chat 🦊", substring = true, useUnmergedTree = true).assertDoesNotExist()
        tag("sticker-peek-edit").assert(hasAnyDescendant(hasText("Edit caption")))
            .performTouchInput { click() }
        tag("sticker-peek-input").assertTextContains(text)
        tag("sticker-peek-clear").performClick()
        tag("sticker-peek-cancel").performClick()
        assertEquals(text, vm.caption(key))
        menu()
        tag("sticker-peek-edit").performTouchInput { click() }
        tag("sticker-peek-clear").performClick()
        tag("sticker-peek-save").performClick()
        ui.waitUntil(10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            vm.caption(key).isEmpty()
        }
        assertTrue(chat.list("A").isEmpty())
    }

    @Test @Config(qualifiers = "zh-rCN-w400dp-h869dp-night-xxhdpi")
    fun captionLimitCountsCodePointsAndKeepsOverlongInputEditable() {
        open()
        menu()
        tag("sticker-peek-edit").performClick()
        ui.onNodeWithText("所有启用了这张贴纸的会话，都会在下次发送消息时把注释发给模型。").assertIsDisplayed()
        val exact = "字".repeat(319) + "🦊"
        val overflow = exact + "🐱"
        tag("sticker-peek-input").performTextReplacement(overflow)
        tag("sticker-peek-count").assertTextEquals("321 / 320")
        tag("sticker-peek-save").assertIsNotEnabled().performTouchInput { click() }
        tag("sticker-peek-input").assertTextContains(overflow)
        val key = items.first().key
        assertEquals("", vm.caption(key))
        tag("sticker-peek-input").performTextReplacement(exact)
        tag("sticker-peek-count").assertTextEquals("320 / 320")
        tag("sticker-peek-save").assertIsEnabled().performClick()
        ui.waitUntil(10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            vm.caption(key) == exact
        }
        assertEquals(exact, StickerNotes(ui.activity).caption(key))
        assertTrue(chat.list("A").isEmpty())
    }

    @Test fun releaseAfterMenuDoesNotSelectUnderTheOriginalFinger() {
        open()
        waitForGridImages()
        menu()
        assertPreviewImage(items.first())
        capture("menu")
        tag("sticker-peek-modify").assertIsNotEnabled()
        tag("sticker-peek-stage").performTouchInput { click() }
        waitFor("queued-sticker-saved-0")
        haptics.expect(listOf(HapticFeedbackType.LongPress, HapticFeedbackType.ContextClick, HapticFeedbackType.ToggleOn))
        menu()
        tag("sticker-peek-stage").assertDoesNotExist()
        assertReadOnlyPreview()
        tag("sticker-peek-export").performTouchInput { click() }
        tag("sticker-detail").assertDoesNotExist()
        tag("sticker-peek-menu").assertDoesNotExist()
        val intent = requireNotNull(shadowOf(ui.activity).nextStartedActivityForResult).intent
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, intent.action)
        assertEquals("image/png", intent.type)
        assertEquals("sticker-001.png", intent.getStringExtra(Intent.EXTRA_TITLE))
        ui.runOnIdle { shadowOf(ui.activity).receiveResult(intent, Activity.RESULT_CANCELED, null) }
        assertNull(vm.pendingExport)
        haptics.expect(listOf(HapticFeedbackType.LongPress, HapticFeedbackType.ContextClick))
        assertEquals(items.first().key, chat.list("A").single().key)
    }

    @Test fun accessibilityOpensActionsAndFavoritesCanBeToggled() {
        open()
        val key = items.first().key
        for (selected in listOf(true, false)) {
            tag("sticker-saved-0").performSemanticsAction(SemanticsActions.OnLongClick)
            tag("sticker-peek-favorite").assertIsDisplayed().performTouchInput { click() }
            ui.waitUntil(10_000) {
                shadowOf(Looper.getMainLooper()).idle()
                (key in vm.favorites) == selected
            }
            haptics.expect(if (selected) HapticFeedbackType.ToggleOn else HapticFeedbackType.ToggleOff)
        }
        tag("sticker-saved-0").performSemanticsAction(SemanticsActions.OnLongClick)
        tag("sticker-peek-remove").performClick()
        ui.onNodeWithText(ui.activity.getString(R.string.sticker_remove_hint)).assertIsDisplayed()
        ui.onNodeWithText(ui.activity.getString(R.string.sticker_cancel)).performClick()
        ui.onNodeWithText(ui.activity.getString(R.string.sticker_remove_hint)).assertDoesNotExist()
        haptics.expect()
        assertEquals(items.first(), vm.saved[key])
        assertTrue(chat.list("A").isEmpty())
    }

    @Test fun openStagingMenuDoesNotTargetAReplacementAfterRefreshingTheSameShelf() {
        open(inChat = true)
        menu("sticker-candidate-0")
        val peer = chat
        val item = items.first()
        assertTrue(peer.toggle("A", item).removed)
        assertTrue(peer.toggle("A", item).added)
        // A local operation refreshes the underlying grid while this menu is still open.
        ui.runOnIdle { vm.addCandidate("A", items[1]) }
        waitFor("sticker-candidate-1")
        val revision = vm.shelfRevision
        tag("sticker-peek-remove").performScrollTo().performClick()
        ui.waitUntil(10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            vm.shelfRevision > revision
        }
        assertEquals(items.take(2).map { it.key }, peer.list("A").map { it.key })
        haptics.expect(listOf(HapticFeedbackType.LongPress, HapticFeedbackType.ContextClick))
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h568dp-night-xhdpi")
    fun stagingDetailsCanRemoveOnlyTheCandidateNotItsLibraryOriginal() {
        open(inChat = true)
        menu("sticker-candidate-0")
        tag("sticker-peek-stage").assertDoesNotExist()
        tag("sticker-peek-remove").performScrollTo().assertIsDisplayed()
        tag("sticker-peek-export").performScrollTo().assertIsDisplayed()
        ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }
        val details = tag("sticker-candidate-0").fetchSemanticsNode().config[SemanticsActions.CustomActions]
            .single { it.label == ui.activity.getString(R.string.sticker_peek_details) }
        ui.runOnIdle { assertTrue(details.action()) }
        tag("sticker-detail-remove").performScrollTo().performClick()
        ui.waitUntil(10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            chat.list("A").isEmpty()
        }
        assertEquals(items.first(), vm.saved[items.first().key])
        assertTrue(vm.store.original(items.first()).isFile)
    }

    @Test @Config(qualifiers = "zh-rCN-w568dp-h320dp-land-night-xhdpi")
    fun shortLandscapeCanSaveFromStagingWithOneFinger() {
        open(inChat = true)
        menu("sticker-candidate-0")
        assertReadOnlyPreview()
        assertTrue(area("sticker-peek-image").right < area("sticker-peek-menu").left)
        tag("sticker-peek-export").performScrollTo().assertIsDisplayed().performTouchInput { click() }
        val intent = requireNotNull(shadowOf(ui.activity).nextStartedActivityForResult).intent
        assertEquals(items.first().filename, intent.getStringExtra(Intent.EXTRA_TITLE))
        assertEquals(listOf(items.first()), vm.pendingExport?.items)
        ui.runOnIdle { shadowOf(ui.activity).receiveResult(intent, Activity.RESULT_CANCELED, null) }
        assertEquals(items.first().key, chat.list("A").single().key)
        assertNull(vm.pendingExport)
    }

    @Test fun outsideTapAndBackDismissWithoutSendingAndPackActionReturnsToTheLibrary() {
        open(inChat = true)
        val id = "sticker-candidate-0"
        menu(id)
        val top = point("sticker-peek-image").y
        root.performTouchInput { click(Offset(width * .07f, top)) }
        tag("sticker-peek").assertDoesNotExist()
        menu(id)
        ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }
        tag("sticker-peek").assertDoesNotExist()
        menu(id)
        tag("sticker-peek-set").performTouchInput { click() }
        tag("sticker-tab-Stickers").assertIsSelected()
        assertEquals(items.first().key, chat.list("A").single().key)
    }

    @Test fun changingThreadsInvalidatesBothThePreviewAndItsHeldKey() {
        open()
        begin()
        ui.runOnUiThread { thread.value = "B" }
        ui.mainClock.advanceTimeBy(1800)
        root.performTouchInput { up() }
        ui.mainClock.autoAdvance = true
        tag("sticker-peek").assertDoesNotExist()
        assertEquals(listOf(HapticFeedbackType.LongPress), pulses)
        assertTrue(chat.list("A").isEmpty())
        assertTrue(chat.list("B").isEmpty())
    }

    @Test fun scrollingBeforeTheHoldDoesNotQueueOrInspectAnItem() {
        open(total = 32)
        val point = point("sticker-saved-6")
        root.performTouchInput { swipe(point, point - Offset(0f, ui.density.density * 170f), 340) }
        tag("sticker-peek").assertDoesNotExist()
        tag("sticker-detail").assertDoesNotExist()
        tag("sticker-saved-0").assertIsNotDisplayed()
        assertTrue(chat.list("A").isEmpty())
    }
}
