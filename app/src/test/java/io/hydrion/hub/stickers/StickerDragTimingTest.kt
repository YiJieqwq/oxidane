package io.hydrion.hub.stickers

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import io.hydrion.hub.MainActivity
import io.hydrion.hub.ui.TouchRecorder
import io.hydrion.hub.ui.stickers.StickerDrag
import io.hydrion.hub.ui.stickers.StickerPreviewWindow
import io.hydrion.hub.ui.stickers.dragStickerSelection
import io.hydrion.hub.ui.stickers.rememberStickerDrag
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "en-rUS-w320dp-h568dp-night-xhdpi")
class StickerDragTimingTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val feedback = TouchRecorder()
    private val taps = mutableListOf<Int>()
    private val commits = mutableListOf<List<String>>()
    private lateinit var drag: StickerDrag
    private lateinit var grid: LazyGridState
    private val surface get() = ui.onNodeWithTag("grid", true)

    // Isolate the same two recognizers used in both grids. A locked pager
    // cannot help the range detector cancel a pending checkbox click.
    private fun open(staged: Set<String> = emptySet()) {
        val keys = List(40) { it.toString() }
        ui.runOnIdle {
            ui.activity.setContent {
                CompositionLocalProvider(LocalHapticFeedback provides feedback) {
                    StickerPreviewWindow {
                        drag = rememberStickerDrag("test")
                        grid = rememberLazyGridState()
                        LazyVerticalGrid(GridCells.Fixed(4), state = grid,
                            modifier = Modifier.fillMaxWidth().height(256.dp).testTag("grid")
                                .dragStickerSelection(drag, grid, keys, selection = { emptyList() },
                                    current = { true }, commit = { commits.add(it) }, stagedKeys = staged)) {
                            items(keys.size) { i ->
                                Spacer(Modifier.height(80.dp).testTag("cell-$i")
                                    .toggleable(false) { taps.add(i) })
                            }
                        }
                    }
                }
            }
        }
        surface.assertIsDisplayed()
    }

    private fun point(i: Int) = ui.onNodeWithTag("cell-$i", true).fetchSemanticsNode().boundsInRoot.center -
        surface.fetchSemanticsNode().boundsInRoot.topLeft

    private fun timedGesture(block: () -> Unit) {
        ui.mainClock.autoAdvance = false
        try {
            block()
        } finally {
            ui.mainClock.autoAdvance = true
        }
        ui.waitForIdle()
        assertNull(drag.preview)
        assertFalse(drag.held)
    }

    @Test fun shortHoldStartsRangeBeforeTheSystemLongPressAndCommitsOnlyOnRelease() {
        open(staged = setOf("1"))
        val first = point(0)
        val jitter = first + Offset(2 * ui.density.density, 0f)
        val last = point(3)
        timedGesture {
            surface.performTouchInput { down(first) }
            ui.mainClock.advanceTimeBy(160)
            assertNull(drag.preview)
            surface.performTouchInput { moveTo(jitter) }
            ui.mainClock.advanceTimeBy(96)
            assertEquals(listOf("0"), drag.preview)
            feedback.expect(HapticFeedbackType.LongPress)
            surface.performTouchInput { moveTo(last) }
            assertEquals(listOf("0", "2", "3"), drag.preview)
            assertTrue(commits.isEmpty())
            surface.performTouchInput { up() }
        }
        assertEquals(listOf(listOf("0", "2", "3")), commits)
        assertTrue(taps.isEmpty())
    }

    @Test fun horizontalTravelInsideOneCellCancelsEvenAfterReturningAndWaiting() {
        open()
        val first = point(0)
        val drift = first + Offset(18 * ui.density.density, 0f)
        timedGesture {
            surface.performTouchInput { down(first) }
            ui.mainClock.advanceTimeBy(64)
            surface.performTouchInput { moveTo(drift); moveTo(first) }
            ui.mainClock.advanceTimeBy(640)
            assertNull(drag.preview)
            surface.performTouchInput { up() }
        }
        feedback.expect()
        assertTrue(taps.isEmpty() && commits.isEmpty())
        surface.performTouchInput { click(first) }
        assertEquals(listOf(0), taps)
    }

    @Test fun earlyVerticalSwipeStillScrollsInsteadOfPickingCells() {
        open()
        val start = point(8)
        val end = point(0)
        surface.performTouchInput { swipe(start, end, 120) }
        ui.waitForIdle()
        assertTrue(grid.firstVisibleItemIndex > 0)
        feedback.expect()
        assertTrue(taps.isEmpty() && commits.isEmpty())
    }

    @Test fun secondTouchBeforeRecognitionAndCancelAfterRecognitionAreSilentOnRelease() {
        open()
        val first = point(0)
        val other = point(2)
        timedGesture {
            surface.performTouchInput { down(0, first) }
            ui.mainClock.advanceTimeBy(112)
            surface.performTouchInput { down(1, other); up(1) }
            ui.mainClock.advanceTimeBy(320)
            surface.performTouchInput { up(0) }
        }
        feedback.expect()
        timedGesture {
            surface.performTouchInput { down(first) }
            ui.mainClock.advanceTimeBy(256)
            assertEquals(listOf("0"), drag.preview)
            surface.performTouchInput { cancel() }
        }
        feedback.expect(HapticFeedbackType.LongPress)
        assertTrue(taps.isEmpty() && commits.isEmpty())
    }
}
