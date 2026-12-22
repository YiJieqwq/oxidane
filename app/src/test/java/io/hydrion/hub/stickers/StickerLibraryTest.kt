package io.hydrion.hub.stickers

import android.graphics.Bitmap
import android.os.Looper
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import io.hydrion.hub.MainActivity
import io.hydrion.hub.ui.TouchRecorder
import io.hydrion.hub.R
import io.hydrion.hub.timeline.digest
import io.hydrion.hub.ui.stickers.StickerDock
import io.hydrion.hub.ui.stickers.StickerPanel
import io.hydrion.hub.ui.stickers.StickerPreviewWindow
import io.hydrion.hub.ui.stickers.StickerTab
import io.hydrion.hub.ui.stickers.StickerViewModel
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt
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
@Config(sdk = [35], qualifiers = "en-rUS-w320dp-h568dp-night-xhdpi")
class StickerLibraryTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val owner = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }
    private val dock = StickerDock()
    private val haptics = TouchRecorder()
    private val tick = HapticFeedbackType.SegmentTick
    private val edits = mutableListOf<String>()
    private val chat get() = ChatStickerStore(ui.activity)

    @After fun close() = ui.runOnUiThread { owner.viewModelStore.clear() }

    private fun tag(id: String) = ui.onNodeWithTag(id, useUnmergedTree = true)
    private fun tap(id: String) = tag(id).assertIsDisplayed().performTouchInput { click() }
    private fun waitFor(id: String, present: Boolean = true) {
        ui.waitUntil(10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            ui.onAllNodesWithTag(id, true).fetchSemanticsNodes().isNotEmpty() == present
        }
    }

    private fun assertLibraryIntact(vm: StickerViewModel, items: List<Sticker>) {
        val store = StickerStore(ui.activity)
        assertEquals(items.map { it.key }.toSet(), vm.saved.keys)
        items.forEach { assertEquals(it, store.find(it.key)) }
    }

    private fun install(count: Int = 4, local: Boolean = false): List<Sticker> {
        val store = StickerStore(ui.activity)
        return List(count) { i ->
            val image = Bitmap.createBitmap(18, 18, Bitmap.Config.ARGB_8888)
            image.eraseColor(android.graphics.Color.rgb(22 + i, 52, 86))
            val data = ByteArrayOutputStream().also { image.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
            image.recycle()
            val item = if (local) store.importImage(data) else {
                val source = Sticker(digest(data), "pack-${i / 2}", "Shared title", i % 2 + 1,
                    "", StickerFormat.Png, 18, 18, data.size)
                store.install(source, data, null)
            }
            check(requireNotNull(store.original(item).parentFile).setLastModified(1_701_000_000_000L - i * 1000L))
            item
        }
    }

    private fun open(): StickerViewModel {
        val vm = ui.runOnIdle {
            ViewModelProvider(owner, ViewModelProvider.AndroidViewModelFactory(ui.activity.application))[StickerViewModel::class.java]
        }
        ui.waitUntil(10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            !vm.loadingLibrary
        }
        ui.runOnIdle {
            dock.open(0.dp)
            dock.tab = StickerTab.Stickers
            ui.activity.setContent {
                CompositionLocalProvider(LocalViewModelStoreOwner provides owner, LocalHapticFeedback provides haptics) {
                    StickerPreviewWindow {
                        StickerPanel(dock, null, Modifier.fillMaxWidth().height(330.dp),
                            edit = { edits.add(it) }, thread = "A",
                            insertSticker = { fail("Staging must not insert a sticker") }, isCurrent = { true })
                    }
                }
            }
        }
        waitFor(if (vm.saved.isEmpty()) "sticker-pack-0" else "sticker-saved-0")
        return vm
    }

    @Test fun emptyLibraryOpensAtTheLeadingImageEntry() {
        open()
        tag("sticker-pack-0").assertIsSelected()
            .assert(hasAnyDescendant(hasContentDescription(ui.activity.getString(R.string.sticker_local))))
        ui.onNodeWithText(ui.activity.getString(R.string.sticker_add)).assertIsDisplayed()
        ui.onNodeWithText(ui.activity.getString(R.string.sticker_import)).assertIsDisplayed()
    }

    @Test fun importedPacksOpenOnContentAndCanReturnFromTheEmptyImageEntry() {
        val items = install()
        val vm = open()
        tag("sticker-pack-3").assertIsSelected()
        tap("sticker-pack-0").assertIsSelected()
        ui.onNodeWithText(ui.activity.getString(R.string.sticker_add)).assertIsDisplayed()
        tap("sticker-pack-3").assertIsSelected()
        tap("sticker-saved-0")
        waitFor("queued-sticker-saved-0")
        assertEquals(items.first().key, chat.list("A").single().key)
        assertLibraryIntact(vm, items)
    }

    @Test fun populatedImageEntryKeepsBothAddActionsAndDoesNotBuryFavorites() {
        val items = install(12, local = true)
        StickerNotes(ui.activity).toggleFavorite(items.last().key)
        val vm = open()
        tag("sticker-pack-1").assertIsSelected()
        tap("sticker-pack-0").assertIsSelected()
        ui.onNodeWithContentDescription(ui.activity.getString(R.string.sticker_manage))
            .performTouchInput { click() }
        ui.onNodeWithText(ui.activity.getString(R.string.sticker_add)).assertIsDisplayed()
        ui.onNodeWithText(ui.activity.getString(R.string.sticker_import)).assertIsDisplayed().performClick()
        tag("sticker-link").assertIsDisplayed()
        tag("sticker-fetch").assertIsNotEnabled()
        assertNull(vm.pack)
        assertLibraryIntact(vm, items)
    }

    @Test fun localOnlyLibraryOpensOnRecentAndHidesTelegramImport() {
        val items = install(12, local = true)
        ui.activity.getSharedPreferences("sticker-keyboard", 0).edit()
            .putString("origin", "").putString("stickers", items.first().key).apply()
        open()
        tag("sticker-pack-2").assertIsSelected()
        tap("sticker-pack-0").assertIsSelected()
        ui.onNodeWithContentDescription(ui.activity.getString(R.string.sticker_manage))
            .performTouchInput { click() }
        ui.onNodeWithText(ui.activity.getString(R.string.sticker_add)).assertIsDisplayed()
        ui.onNodeWithText(ui.activity.getString(R.string.sticker_import)).assertDoesNotExist()
        ui.onNodeWithText(ui.activity.getString(R.string.sticker_zip)).assertIsDisplayed()
    }

    private fun recentShelf(columns: Int) {
        val items = install(12)
        val history = listOf("missing-key", items[1].key) + items.map { it.key }
        val prefs = ui.activity.getSharedPreferences("sticker-keyboard", 0)
        prefs.edit().putString("stickers", history.joinToString(" ")).apply()
        StickerNotes(ui.activity).toggleFavorite(items.first().key)
        val vm = open()
        val images = tag("sticker-pack-0").assertIsDisplayed().assertIsNotSelected()
            .assert(hasAnyDescendant(hasContentDescription(ui.activity.getString(R.string.sticker_local))))
        val star = tag("sticker-pack-1")
        val clock = tag("sticker-pack-2")
        assertTrue(images.fetchSemanticsNode().boundsInRoot.center.x < star.fetchSemanticsNode().boundsInRoot.center.x)
        star.assertIsSelected().assert(hasAnyDescendant(hasContentDescription(ui.activity.getString(R.string.sticker_library_favorites))))
        clock.assertIsNotSelected().assert(hasAnyDescendant(hasContentDescription(ui.activity.getString(R.string.sticker_recent))))
        tag("sticker-library-favorites").assertDoesNotExist()
        tag("sticker-add").assertDoesNotExist()
        tag("sticker-import").assertDoesNotExist()
        tag("sticker-saved-0").assertIsDisplayed()
        tag("sticker-saved-2-0").assertIsDisplayed()
        val grid = tag("sticker-grid")
        grid.performScrollToIndex(2)
        clock.assertIsSelected()
        val origin = tag("sticker-saved-0").fetchSemanticsNode().boundsInRoot
        for (i in 1 until columns) {
            val cell = tag("sticker-saved-$i").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertEquals(origin.top, cell.top, 1f)
            assertTrue(cell.left > origin.left)
        }
        tag("sticker-saved-$columns").assertDoesNotExist()
        // One 82dp recent row and the next pack's heading, without a phantom second row.
        val next = tag("sticker-saved-3-0").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertEquals(109f * ui.density.density, next.top - origin.top, 2f)
        assertEquals(history, vm.recentStickers)
        assertEquals(history.joinToString(" "), prefs.getString("stickers", null))
        tap("sticker-saved-0")
        waitFor("queued-sticker-saved-0")
        assertEquals(items[1].key, chat.list("A").single().key)
        tap("sticker-pack-3").assertIsSelected()
        tag("queued-sticker-saved-1").assertIsDisplayed()
        star.performClick().assertIsSelected()
        tag("sticker-saved-0").assertIsDisplayed()
        ui.runOnIdle { vm.toggleFavorite(items.first().key) }
        ui.waitUntil(10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            vm.favorites.isEmpty()
        }
        clock.assertIsSelected()
        tag("sticker-saved-0").assertIsDisplayed()
        assertEquals(items[1].key, chat.list("A").single().key)
        assertTrue(edits.isEmpty())
    }

    @Test fun recentUsesOnlyOneLiveRowAndSkipsMissingAndFavoriteStickers() = recentShelf(4)

    @Test @Config(qualifiers = "zh-rCN-w400dp-h869dp-night-xxhdpi")
    fun recentGrowsToFiveColumnsWithoutChangingTheHistory() = recentShelf(5)

    @Test fun longPackStripShowsANeighborAndTheLastTapOwnsTheGrid() {
        val items = install(44)
        open()
        val strip = tag("sticker-pack-strip")
        val width = strip.fetchSemanticsNode().boundsInRoot.width
        val slot = tag("sticker-pack-3").fetchSemanticsNode().boundsInRoot.width
        val last = (width / slot).roundToInt() - 1
        tap("sticker-pack-$last").assertIsSelected()
        val neighbor = tag("sticker-pack-${last + 1}").assertIsDisplayed()
        assertEquals(slot, neighbor.fetchSemanticsNode().boundsInRoot.width, 1f)
        strip.performScrollToIndex(23)
        tap("sticker-pack-23").assertIsSelected()
        tag("sticker-pack-24").assertIsDisplayed()
        // Change direction in the middle of a short animated jump.
        ui.mainClock.autoAdvance = false
        try {
            tag("sticker-pack-21").performClick()
            ui.mainClock.advanceTimeBy(48)
            tag("sticker-pack-22").performClick()
        } finally {
            ui.mainClock.autoAdvance = true
        }
        tag("sticker-pack-22").assertIsSelected()
        tap("sticker-saved-0")
        waitFor("queued-sticker-saved-0")
        assertEquals(items[(22 - 3) * 2].key, chat.list("A").single().key)
        tag("sticker-tab-Stickers").assertIsSelected()
        assertTrue(edits.isEmpty())
    }

    @Test fun multiSelectAndTapFeedbackKeepTheSamePackCenters() {
        val items = install()
        StickerNotes(ui.activity).toggleFavorite(items.first().key)
        open()
        fun centers() = (0..2).map {
            tag("sticker-pack-$it").assertIsDisplayed().fetchSemanticsNode().boundsInRoot.center
        }
        fun assertFullLabel(text: String) {
            val label = ui.onNodeWithText(text, useUnmergedTree = true)
            val layout = mutableListOf<TextLayoutResult>()
            label.assertIsDisplayed().performSemanticsAction(SemanticsActions.GetTextLayoutResult) { read ->
                assertTrue(read(layout))
            }
            assertFalse(text, layout.single().isLineEllipsized(0))
        }
        val origin = centers()
        assertFullLabel("Multi-select")
        tap("sticker-library-multi")
        assertFullLabel("Hold and drag")
        assertEquals(origin, centers())
        tap("sticker-saved-0").assertIsOn()
        assertFullLabel("Stage")
        assertEquals(origin, centers())
        tap("sticker-batch-cancel")
        fun toggleAndCheck(message: Int, staged: Boolean) {
            tap("sticker-saved-0")
            waitFor("sticker-library-feedback")
            tag("sticker-library-feedback").assertIsDisplayed()
            assertFullLabel(ui.activity.getString(message))
            tag("sticker-library-multi").assertDoesNotExist()
            assertEquals(origin, centers())
            assertEquals(staged, chat.list("A").isNotEmpty())
            ui.mainClock.advanceTimeBy(2_000)
            tag("sticker-library-feedback").assertDoesNotExist()
            tag("sticker-library-multi").assertIsDisplayed()
            assertEquals(origin, centers())
        }
        toggleAndCheck(R.string.sticker_staged_feedback, true)
        tap("sticker-library-multi")
        tap("sticker-saved-0").assertIsOn()
        assertFullLabel("Unstage")
        assertEquals(origin, centers())
        tap("sticker-batch-cancel")
        toggleAndCheck(R.string.sticker_unstaged_feedback, false)
        assertTrue(edits.isEmpty())
    }

    @Test fun crossPackBatchTakesItsActionFromTheFirstPickAndDeduplicatesFavorites() {
        val items = install()
        StickerNotes(ui.activity).toggleFavorite(items[0].key)
        chat.add("A", items[1])
        val vm = open()
        tag("sticker-pack-1").assertIsSelected()
        tap("sticker-pack-3").assertIsSelected()
        haptics.expect(tick)
        waitFor("queued-sticker-saved-1")
        tap("sticker-library-multi")
        tag("sticker-batch-apply").assertIsNotEnabled()
        tap("sticker-saved-1").assertIsOn()
        tag("sticker-batch-apply").assertIsEnabled()
            .assert(hasAnyDescendant(hasText(ui.activity.getString(R.string.sticker_unqueue))))
        tap("sticker-saved-0").assertIsNotEnabled().assertIsOff()
        haptics.expect(tick)
        tap("sticker-saved-1").assertIsOff()
        tag("sticker-batch-apply").assertIsNotEnabled()
        tag("sticker-saved-0").assertIsEnabled()
        haptics.expect(tick)
        tap("sticker-saved-0").assertIsSelected()
        tag("sticker-batch-apply")
            .assert(hasAnyDescendant(hasText(ui.activity.getString(R.string.sticker_library_batch_add))))
        tap("sticker-saved-1").assertIsNotEnabled().assertIsOff()
        haptics.expect(tick)
        tap("sticker-pack-1").assertIsSelected()
        tag("sticker-saved-0").assertIsSelected()
        haptics.expect(tick)
        tap("sticker-saved-0").assertIsNotSelected()
        tag("sticker-batch-apply").assertIsNotEnabled()
        haptics.expect(tick)
        tap("sticker-saved-0").assertIsSelected()
        haptics.expect(tick)
        tap("sticker-pack-3").assertIsSelected()
        tag("sticker-pack-1").assertIsDisplayed().assertIsNotSelected()
        tag("sticker-saved-0").assertIsSelected()
        tag("sticker-pack-strip").performScrollToIndex(4)
        tag("sticker-pack-4").performClick().assertIsSelected()
        haptics.expect(listOf(tick, tick))
        tap("sticker-saved-0").assertIsSelected()
        haptics.expect(tick)
        assertEquals(listOf(items[1].key), chat.list("A").map { it.key })
        tap("sticker-batch-apply")
        waitFor("sticker-candidate-2")
        tag("sticker-tab-Chat").assertDoesNotExist()
        assertEquals(StickerTab.Chat, dock.tab)
        haptics.expect(HapticFeedbackType.Confirm)
        tag("sticker-selection-count").assertTextEquals("2/3")
        tag("sticker-candidate-0").assertIsOff()
        tag("sticker-candidate-1").assertIsOn().assert(hasAnyDescendant(hasText("1")))
        tag("sticker-candidate-2").assertIsOn().assert(hasAnyDescendant(hasText("2")))
        tag("sticker-preview-atlas").assertIsEnabled()
        tag("sticker-atlas").assertDoesNotExist()
        val staged = chat.list("A")
        assertEquals(listOf(items[1].key, items[0].key, items[2].key), staged.map { it.key })
        assertTrue(staged.all { it.sheet == null })
        assertTrue(chat.list("B").isEmpty())
        assertNull(vm.notice)
        tag("sticker-chat-hint").assertTextEquals(
            ui.activity.resources.getQuantityString(R.plurals.sticker_library_batch_added, 2, 2))
        assertTrue(edits.isEmpty())
    }

    @Test fun draggingFromAStagedCellSkipsOtherCellsAndOnlyUnstagesAfterApply() {
        val items = install(6)
        val staged = listOf(items[0], items[2], items[4])
        chat.addAll("A", staged)
        chat.addAll("B", staged)
        val vm = open()
        waitFor("queued-sticker-saved-0")
        tap("sticker-library-multi")
        val grid = tag("sticker-grid")
        val start = "sticker-saved-0"
        val gap = "sticker-saved-1"
        val next = "sticker-saved-4-0"
        val end = "sticker-saved-4-1"
        fun centerOf(id: String) = tag(id).fetchSemanticsNode().boundsInRoot.center -
            grid.fetchSemanticsNode().boundsInRoot.topLeft
        fun moveOver(id: String) {
            val point = centerOf(id)
            grid.performTouchInput { moveTo(point) }
            ui.mainClock.advanceTimeBy(32)
            ui.waitForIdle()
            // Observe the lazy cell after its parent has published the new range.
            ui.mainClock.advanceTimeByFrame()
        }
        val first = centerOf(start)
        ui.mainClock.autoAdvance = false
        try {
            grid.performTouchInput { down(first) }
            ui.mainClock.advanceTimeBy(620)
            tag("sticker-peek").assertDoesNotExist()
            tag(start).assertIsOn()
            // A single move passes another state, a pack header and a second staged sticker.
            moveOver(end)
            tag(gap).assertIsOff().assertIsNotEnabled()
            tag(next).assertIsOn()
            tag(end).assertIsOff().assertIsNotEnabled()
            moveOver(gap)
            tag(start).assertIsOn()
            tag(next).assertIsOff()
            moveOver(next)
            grid.performTouchInput { up() }
        } finally {
            ui.mainClock.autoAdvance = true
        }
        tag(start).assertIsOn()
        tag(next).assertIsOn()
        assertEquals(staged.map { it.key }, chat.list("A").map { it.key })
        tap("sticker-batch-apply")
        waitFor("sticker-batch-apply", present = false)
        tag("sticker-tab-Stickers").assertIsSelected()
        assertEquals(items[4].key, chat.list("A").single().key)
        assertEquals(staged.map { it.key }, chat.list("B").map { it.key })
        assertLibraryIntact(vm, items)
        assertTrue(edits.isEmpty())
    }

    @Test fun removingFromAnAllStagedLibraryConfirmsTheAffectedPageAndKeepsOtherMembers() {
        val items = install()
        chat.addAll("A", items)
        val pair = chat.list("A").take(2)
        val bytes = StickerStore(ui.activity).original(items.first()).readBytes()
        val page = chat.append("A", pair, LocalAtlas(bytes, atlasLabels(pair, items.associateBy { it.key })))
        chat.setEnabled("A", page, true)
        val vm = open()
        waitFor("queued-sticker-saved-0")
        tap("sticker-library-multi")
        tap("sticker-saved-0").assertIsOn()
        tap("sticker-saved-4-1").assertIsOn()
        val prompt = ui.activity.resources.getQuantityString(R.plurals.sticker_unstage_sheets, 2, 2, 1)
        fun confirmWith(label: Int) {
            tap("sticker-batch-apply")
            ui.onNodeWithText(prompt).assertIsDisplayed()
            ui.onNode(hasText(ui.activity.getString(label)) and hasAnyAncestor(isDialog())).performClick()
        }
        confirmWith(R.string.sticker_cancel)
        assertEquals(items.take(2).map { it.key }, chat.listEnabled("A").map { it.key })
        assertArrayEquals(bytes, chat.page("A", page).artwork)
        tag("sticker-saved-0").assertIsOn()
        tag("sticker-saved-4-1").assertIsOn()
        confirmWith(R.string.sticker_unqueue)
        waitFor("sticker-batch-apply", present = false)
        val left = chat.list("A")
        assertEquals(listOf(items[1].key, items[2].key), left.map { it.key })
        assertTrue(left.all { it.sheet == null && !it.enabled })
        assertTrue(chat.listEnabled("A").isEmpty())
        assertLibraryIntact(vm, items)
        assertTrue(edits.isEmpty())
    }

    @Test fun concurrentStageOnlyAutoSelectsTheStickersInsertedByThisWindow() {
        val items = install()
        open()
        tap("sticker-library-multi")
        tap("sticker-saved-0").assertIsOn()
        tap("sticker-saved-1").assertIsOn()
        // A second window has already staged the first sticker.
        chat.add("A", items.first())
        tap("sticker-batch-apply")
        waitFor("sticker-candidate-1")
        tag("sticker-selection-count").assertTextEquals("1/2")
        haptics.expect(listOf(tick, tick, HapticFeedbackType.Confirm))
        tag("sticker-candidate-0").assertIsOff()
        tag("sticker-candidate-1").assertIsOn()
        assertEquals(items.take(2).map { it.key }, chat.list("A").map { it.key })
        assertTrue(chat.list("A").none { it.enabled })
    }

    @Test fun concurrentStageWithoutNewItemsDoesNotConfirm() {
        val item = install().first()
        open()
        tap("sticker-library-multi")
        tap("sticker-saved-0").assertIsOn()
        haptics.expect(tick)
        chat.add("A", item)
        tap("sticker-batch-apply")
        waitFor("sticker-candidate-0")
        tag("sticker-tab-Chat").assertIsSelected()
        tag("sticker-chat-total").assertTextEquals("1")
        tag("sticker-selection-count").assertDoesNotExist()
        tag("sticker-candidate-0").assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.ToggleableState))
        assertEquals(item.key, chat.list("A").single().key)
        haptics.expect()
    }

    @Test fun savedStickerOnlyTicksAfterConfirmedRemoval() {
        val item = install().first()
        chat.add("A", item)
        val cells = chat.list("A")
        val bytes = StickerStore(ui.activity).original(item).readBytes()
        val page = chat.append("A", cells, LocalAtlas(bytes, atlasLabels(cells, mapOf(item.key to item))))
        open()
        waitFor("queued-sticker-saved-0")
        val prompt = ui.activity.getString(R.string.sticker_unstage_sheet)
        fun askToRemove() {
            tap("sticker-saved-0")
            ui.waitUntil(10_000) {
                shadowOf(Looper.getMainLooper()).idle()
                ui.onAllNodesWithText(prompt).fetchSemanticsNodes().isNotEmpty()
            }
            ui.onNodeWithText(prompt).assertIsDisplayed()
            haptics.expect()
        }
        askToRemove()
        ui.onNodeWithText(ui.activity.getString(R.string.sticker_cancel)).performClick()
        ui.onNodeWithText(prompt).assertDoesNotExist()
        assertEquals(page, chat.list("A").single().sheet)
        haptics.expect()
        askToRemove()
        ui.onNodeWithText(ui.activity.getString(R.string.sticker_unqueue)).performClick()
        waitFor("queued-sticker-saved-0", present = false)
        assertTrue(chat.list("A").isEmpty())
        haptics.expect(HapticFeedbackType.ToggleOff)
    }

    @Test fun openSingleRemovalDialogCannotRemoveAReenabledPage() {
        val item = install().first()
        val peer = chat
        peer.add("A", item)
        val cells = peer.list("A")
        val bytes = StickerStore(ui.activity).original(item).readBytes()
        val page = peer.append("A", cells, LocalAtlas(bytes, atlasLabels(cells, mapOf(item.key to item))))
        assertTrue(peer.setEnabled("A", page, true))
        val vm = open()
        waitFor("queued-sticker-saved-0")
        tap("sticker-saved-0")
        val prompt = ui.activity.getString(R.string.sticker_unstage_sheet)
        ui.waitUntil(10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            ui.onAllNodesWithText(prompt).fetchSemanticsNodes().isNotEmpty()
        }
        assertTrue(peer.setEnabled("A", page, false))
        assertTrue(peer.setEnabled("A", page, true))
        val revision = vm.shelfRevision
        ui.onNodeWithText(ui.activity.getString(R.string.sticker_unqueue)).performClick()
        ui.waitUntil(10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            vm.shelfRevision > revision
        }
        assertEquals(page, chat.listEnabled("A").single().sheet)
        assertArrayEquals(bytes, chat.page("A", page).artwork)
        tag("queued-sticker-saved-0").assertIsDisplayed()
        haptics.expect()
    }

    @Test fun newBatchesLockPagingAndKeepManualSelectionOrderAcrossPacksPastOnePage() {
        val items = install(28)
        chat.addAll("A", items.drop(4))
        open()
        tag("sticker-tab-Chat").performClick()
        waitFor("sticker-candidate-0")
        tag("sticker-chat-total").assertTextEquals("24")
        val grid = tag("sticker-chat-grid")
        fun chooseInOrder(indices: List<Int>) {
            tap("sticker-chat-multi")
            val current = chat.list("A")
            for (i in indices) {
                if (i > 0 && i % 2 == 0) grid.performScrollToKey(current[i].id)
                tag("sticker-candidate-$i").performClick().assertIsSelected()
            }
        }
        fun leaveSelection() {
            tag("sticker-tab-Chat").assertDoesNotExist()
            tap("sticker-chat-cancel")
            tag("sticker-tab-Chat").assertIsDisplayed().assertIsSelected()
            grid.performScrollToIndex(0)
        }
        val manual = listOf(1, 0) + (2..23)
        chooseInOrder(manual)
        tag("sticker-selection-count").assertTextEquals("24/24")
        leaveSelection()
        tag("sticker-tab-Stickers").performClick()
        tap("sticker-library-multi")
        tap("sticker-saved-1")
        tap("sticker-saved-0")
        tap("sticker-batch-apply")
        waitFor("sticker-candidate-0")
        tag("sticker-tab-Chat").assertDoesNotExist()
        assertEquals(StickerTab.Chat, dock.tab)
        tag("sticker-candidate-1").assertIsOff()
        tag("sticker-candidate-0").assertIsOff()
        tag("sticker-chat-hint").assertIsDisplayed().assertTextEquals(
            ui.activity.resources.getQuantityString(R.plurals.sticker_library_batch_added, 2, 2))
        val staged = chat.list("A")
        grid.performScrollToKey(staged[24].id)
        waitFor("sticker-candidate-25")
        tag("sticker-selection-count").assertTextEquals("2/26")
        tag("sticker-candidate-24").assertIsOn().assert(hasAnyDescendant(hasText("1")))
        tag("sticker-candidate-25").assertIsOn().assert(hasAnyDescendant(hasText("2")))
        leaveSelection()
        chooseInOrder(manual + listOf(24, 25))
        tag("sticker-selection-count").assertTextEquals("26/26")
        tag("sticker-candidate-24").assertIsOn().assert(hasAnyDescendant(hasText("25")))
        tag("sticker-candidate-25").assertIsOn().assert(hasAnyDescendant(hasText("26")))
        assertEquals((items.drop(4) + listOf(items[1], items[0])).map { it.key }, staged.map { it.key })
        assertTrue(staged.all { it.sheet == null && !it.enabled })

        // Unchecking an earlier entry compacts the numbering without losing the next pair.
        grid.performScrollToKey(staged[23].id)
        tag("sticker-candidate-23").performClick().assertIsOff()
        tag("sticker-selection-count").assertTextEquals("25/26")
        tag("sticker-candidate-24").assertIsOn().assert(hasAnyDescendant(hasText("24")))
        tag("sticker-candidate-25").assertIsOn().assert(hasAnyDescendant(hasText("25")))
        leaveSelection()
        tag("sticker-tab-Stickers").performClick()
        tag("sticker-pack-strip").performScrollToIndex(4)
        tag("sticker-pack-4").performClick().assertIsSelected()
        tap("sticker-library-multi")
        tag("sticker-batch-apply").assertIsNotEnabled()
        tap("sticker-saved-1").assertIsOn()
        tap("sticker-saved-0").assertIsOn()
        tap("sticker-batch-apply")
        waitFor("sticker-candidate-0")
        tag("sticker-selection-count").assertTextEquals("2/28")
        leaveSelection()
        chooseInOrder(manual.dropLast(1) + (24..27))
        grid.performScrollToKey(staged[24].id)
        tag("sticker-selection-count").assertTextEquals("27/28")
        tag("sticker-candidate-24").assertIsOn().assert(hasAnyDescendant(hasText("24")))
        tag("sticker-candidate-25").assertIsOn().assert(hasAnyDescendant(hasText("25")))
        grid.performScrollToKey(chat.list("A")[26].id)
        waitFor("sticker-candidate-27")
        tag("sticker-candidate-26").assertIsOn().assert(hasAnyDescendant(hasText("26")))
        tag("sticker-candidate-27").assertIsOn().assert(hasAnyDescendant(hasText("27")))
        grid.performScrollToIndex(0)
        tag("sticker-candidate-1").assertIsOn().assert(hasAnyDescendant(hasText("1")))
        tag("sticker-candidate-0").assertIsOn().assert(hasAnyDescendant(hasText("2")))
        assertEquals(listOf(items[3].key, items[2].key), chat.list("A").drop(26).map { it.key })
        assertTrue(chat.list("A").all { it.sheet == null && !it.enabled })
        tag("sticker-atlas").assertDoesNotExist()
        assertTrue(edits.isEmpty())
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h568dp-night-xhdpi")
    fun cancelDoesNotStageAndRecentAndFavoritesShareSingleTapState() {
        val item = install().first()
        val vm = open()
        tap("sticker-pack-1")
        ui.onNodeWithText(ui.activity.getString(R.string.sticker_library_empty_favorites), useUnmergedTree = true)
            .assertIsDisplayed()
        tap("sticker-pack-3").assertIsSelected()
        haptics.expect(listOf(tick, tick))
        tap("sticker-library-multi")
        tap("sticker-saved-0").assertIsSelected()
        haptics.expect(tick)
        tap("sticker-batch-cancel")
        tag("sticker-batch-apply").assertDoesNotExist()
        assertTrue(chat.list("A").isEmpty())
        haptics.expect()
        tap("sticker-saved-0")
        waitFor("queued-sticker-saved-0")
        assertEquals(item.key, chat.list("A").single().key)
        haptics.expect(HapticFeedbackType.ToggleOn)
        tag("sticker-pack-2").performClick().assertIsSelected()
        tag("queued-sticker-saved-0").assertIsDisplayed()
        haptics.expect(tick)
        ui.runOnIdle { vm.toggleFavorite(item.key) }
        ui.waitUntil(10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            item.key in vm.favorites
        }
        // The last recent moved to Favorites, which now occupies the first row.
        tag("sticker-pack-1").assertIsSelected()
        tap("sticker-pack-1")
        tag("queued-sticker-saved-0").assertIsDisplayed()
        haptics.expect()
        tap("sticker-saved-0")
        waitFor("queued-sticker-saved-0", present = false)
        haptics.expect(HapticFeedbackType.ToggleOff)
        assertTrue(chat.list("A").isEmpty())
        assertEquals(setOf(item.key), vm.favorites)
        assertTrue(edits.isEmpty())
    }
}
