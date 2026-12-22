package io.hydrion.hub.stickers

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Looper
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import io.hydrion.hub.MainActivity
import io.hydrion.hub.model.Mode
import io.hydrion.hub.ui.stickers.*
import java.io.ByteArrayOutputStream
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Only real touch actions create selections. No direct pager changes or injected saved values. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h869dp-night-xxhdpi")
class StickerPageLockTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val owner = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }
    private val thread = "synthetic-lock-ownership"
    private lateinit var original: List<Sticker>
    private lateinit var vm: StickerViewModel
    private lateinit var dock: StickerDock
    private var mounted by mutableStateOf(true)
    private val book get() = ChatStickerStore(ui.activity)

    @After fun finish() {
        ui.mainClock.autoAdvance = true
        ui.runOnUiThread { owner.viewModelStore.clear() }
    }

    private fun tag(id: String) = ui.onNodeWithTag(id, true)
    private fun present(id: String) = ui.onAllNodesWithTag(id, true).fetchSemanticsNodes().isNotEmpty()
    private fun visible(id: String) = present(id) && tag(id).isDisplayed()
    private fun tap(id: String) = tag(id).assertIsDisplayed().performTouchInput { click() }
    private fun await(condition: () -> Boolean) = ui.waitUntil(15_000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }

    private fun prepare() {
        val store = StickerStore(ui.activity)
        original = List(6) { i ->
            val art = Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888)
            art.eraseColor(Color.rgb(30 * i, 164, 230))
            val bytes = ByteArrayOutputStream().apply { check(art.compress(Bitmap.CompressFormat.PNG, 100, this)) }
            art.recycle()
            store.importImage(bytes.toByteArray()).also {
                check(requireNotNull(store.original(it).parentFile).setLastModified(1_700_000_000_000L - 1000L * i))
            }
        }
        vm = ui.runOnIdle {
            ViewModelProvider(owner, ViewModelProvider.AndroidViewModelFactory(ui.activity.application))[StickerViewModel::class.java]
        }
        await { !vm.loadingLibrary }
        ui.runOnIdle {
            ui.activity.setContent {
                CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
                    // Save exactly what production registers, including the dock, pager and both
                    // selection owners. Detaching these together cancels in-flight scrolling.
                    val state = rememberSaveableStateHolder()
                    if (mounted) state.SaveableStateProvider(thread) {
                        val current = rememberStickerDock(thread, Mode.Chat)
                        SideEffect { dock = current }
                        if (current.visible) StickerPreviewWindow {
                            StickerPanel(current, null, Modifier.fillMaxWidth().height(344.dp),
                                edit = { fail("Unexpected input") }, thread = thread,
                                insertSticker = { fail("Unexpected insert") }, isCurrent = { true })
                        }
                    }
                }
            }
        }
        ui.runOnIdle { dock.open(0.dp) }
        tap("sticker-tab-Stickers")
        await { visible("sticker-library-multi") }
        tap("sticker-library-multi")
        tap("sticker-saved-0").assertIsOn()
        tap("sticker-saved-1").assertIsOn()
        tag("sticker-batch-apply").assertIsEnabled()
        assertTrue(book.list(thread).isEmpty())
    }

    private fun restoreContent() {
        val before = dock
        ui.runOnIdle { mounted = false }
        ui.mainClock.advanceTimeByFrame()
        tag("sticker-panel").assertDoesNotExist()
        ui.runOnIdle { mounted = true }
        ui.mainClock.advanceTimeByFrame()
        ui.mainClock.autoAdvance = true
        await { visible("sticker-panel") }
        assertNotSame(before, dock)
        await { visible("sticker-saved-0") || visible("sticker-candidate-0") }
        ui.mainClock.advanceTimeBy(900)
        ui.waitForIdle()
    }

    private fun checkCommitted() {
        assertEquals(original.take(2).map { it.key }, book.list(thread).map { it.key })
        assertTrue(book.listEnabled(thread).isEmpty())
    }

    private fun checkExit(label: String) {
        ui.mainClock.advanceTimeBy(900)
        ui.waitForIdle()
        val page = dock.tab
        val cancel = when (page) {
            StickerTab.Chat -> "sticker-chat-cancel"
            StickerTab.Stickers -> "sticker-batch-cancel"
            else -> error("Unexpected tab $page")
        }
        val hadCancel = visible(cancel)
        if (hadCancel) tap(cancel)
        ui.mainClock.advanceTimeBy(600)
        ui.waitForIdle()
        val tabs = visible("sticker-tab-$page")
        val stuck = !tabs && !visible(cancel)
        val idle = "page=$page cancelBefore=$hadCancel footerAfter=$tabs cancelAfter=${visible(cancel)}"
        tag("sticker-pages").performTouchInput {
            if (page == StickerTab.Chat) swipeRight(durationMillis = 160)
            else swipeLeft(durationMillis = 160)
        }
        ui.waitForIdle()
        val destination = if (page == StickerTab.Chat) StickerTab.Stickers else StickerTab.Chat
        val evidence = "$label $idle afterSwipe=${dock.tab}"
        assertFalse("No accessible exit, hidden footer and disabled swipe: $evidence", stuck && dock.tab == page)
        assertTrue("Missing footer: $evidence", tabs)
        assertEquals(evidence, destination, dock.tab)
    }

    @Test fun restoreStableLibraryControl() {
        prepare()
        restoreContent()
        assertEquals(StickerTab.Stickers, dock.tab)
        tag("sticker-saved-0").assertIsOn()
        tag("sticker-saved-1").assertIsOn()
        checkExit("library control")
        assertTrue(book.list(thread).isEmpty())
    }

    @Test fun restoreStableStagingControl() {
        prepare()
        tap("sticker-batch-apply")
        await { visible("sticker-selection-count") }
        tag("sticker-selection-count").assertTextEquals("2/2")
        restoreContent()
        assertEquals(StickerTab.Chat, dock.tab)
        tag("sticker-selection-count").assertTextEquals("2/2")
        checkExit("staging control")
        checkCommitted()
    }

    @Test fun stagingConflictKeepsOnlyTheUnchangedPickUntilTheReplacementIsSelectedAgain() {
        prepare()
        tap("sticker-batch-apply")
        await { dock.tab == StickerTab.Chat && visible("sticker-selection-count") }
        tag("sticker-selection-count").assertTextEquals("2/2")
        val peer = book
        assertTrue(peer.toggle(thread, original[1]).removed)
        assertTrue(peer.toggle(thread, original[1]).added)
        val revision = vm.shelfRevision
        tap("sticker-unqueue")
        await { vm.shelfRevision > revision }
        checkCommitted()
        await { ui.onAllNodes(hasTestTag("sticker-selection-count") and hasText("1/2"), true)
            .fetchSemanticsNodes().isNotEmpty() }
        tag("sticker-candidate-0").assertIsOn()
        tag("sticker-candidate-1").assertIsOff()
        // The conflict notice temporarily covers the top-row controls.
        ui.mainClock.advanceTimeBy(4100)
        tap("sticker-candidate-1").assertIsOn()
        tag("sticker-selection-count").assertTextEquals("2/2")
        tap("sticker-unqueue")
        await { visible("sticker-chat-browse") }
        assertTrue(book.list(thread).isEmpty())
    }

    @Test fun restoredLibraryRemovalDoesNotSelectReaddedStickers() {
        prepare()
        tap("sticker-batch-apply")
        await { dock.tab == StickerTab.Chat && visible("sticker-chat-cancel") }
        tap("sticker-chat-cancel")
        tap("sticker-tab-Stickers")
        await { dock.tab == StickerTab.Stickers && visible("sticker-library-multi") }
        tap("sticker-library-multi")
        tap("sticker-saved-0").assertIsOn()
        tap("sticker-saved-1").assertIsOn()
        tag("sticker-batch-apply").assertIsEnabled()
        val peer = book
        assertTrue(peer.removeSelection(thread, peer.list(thread)))
        assertEquals(2, peer.addAll(thread, original.take(2)))
        restoreContent()
        await { visible("queued-sticker-saved-0") && visible("queued-sticker-saved-1") }
        tag("sticker-saved-0").assertIsOff()
        tag("sticker-saved-1").assertIsOff()
        tag("sticker-batch-apply").assertIsNotEnabled()
        checkCommitted()
        tap("sticker-saved-0").assertIsOn()
        tag("sticker-batch-apply").assertIsEnabled()
    }

    private fun duringAutomaticChange(reenter: Boolean) {
        prepare()
        val revision = vm.shelfRevision
        var trace = ""
        ui.mainClock.autoAdvance = false
        try {
            tap("sticker-batch-apply")
            // Keep the virtual clock paused during the physical SQLite write. Then step
            // through the real pager until the source moves AND the committed row is visible.
            await {
                if (vm.shelfRevision == revision) ui.mainClock.advanceTimeByFrame()
                vm.shelfRevision > revision
            }
            val start = ui.mainClock.currentTime
            val panel = tag("sticker-panel").fetchSemanticsNode().boundsInRoot
            var visibleWidth = 1f
            await {
                ui.mainClock.advanceTimeByFrame()
                ui.waitForIdle()
                visibleWidth = if (present("sticker-grid")) {
                    val grid = tag("sticker-grid").fetchSemanticsNode().boundsInRoot
                    (grid.right - panel.left) / panel.width
                } else 0f
                (visibleWidth < .995f && present("queued-sticker-saved-0")) ||
                    visibleWidth <= .5f || ui.mainClock.currentTime - start >= 480
            }
            trace = "reenter=$reenter t=${ui.mainClock.currentTime - start}ms sourceWidth=$visibleWidth" +
                " queued=${present("queued-sticker-saved-0")} sourceButton=${visible("sticker-library-multi")}"
            checkCommitted()
            if (visibleWidth > .5f && visibleWidth < .995f && present("queued-sticker-saved-0")) {
                if (reenter) {
                    if (visible("sticker-library-multi")) {
                        // Hold the same physical point across a frame; do not invoke semantics on
                        // a moving, disabled or offscreen target. An ignored tap is a valid outcome.
                        val target = tag("sticker-library-multi").fetchSemanticsNode().boundsInRoot.center - panel.topLeft
                        tag("sticker-panel").performTouchInput { down(target) }
                        ui.mainClock.advanceTimeByFrame()
                        tag("sticker-panel").performTouchInput { up() }
                        ui.mainClock.advanceTimeByFrame()
                        trace += " secondTapAt=$target reentered=${present("sticker-batch-cancel")}"
                    }
                } else restoreContent()
            } else {
                // An atomic jump has no source-page tap window. Do not fabricate one.
                assertTrue("No observed movement: $trace", visibleWidth <= .5f)
                trace += " noEarlyWindow"
                if (!reenter) restoreContent()
            }
        } finally {
            ui.mainClock.autoAdvance = true
        }
        await { visible("sticker-chat-cancel") && dock.tab == StickerTab.Chat }
        tag("sticker-selection-count").assertTextEquals("2/2")
        checkExit(trace)
        checkCommitted()
    }

    @Test fun touchLibraryMultiAgainWhileAutomaticStagingIsMoving() = duringAutomaticChange(true)
    @Test fun restoreDuringAutomaticStagingWithCommittedRows() = duringAutomaticChange(false)
}
