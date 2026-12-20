package io.hydrion.hub.stickers

import androidx.activity.compose.setContent
import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import io.hydrion.hub.MainActivity
import io.hydrion.hub.ui.stickers.PanelCategories
import io.hydrion.hub.ui.stickers.rememberStickerShelfNavigator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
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
class StickerShelfNavigationTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private fun checkWidths(direction: LayoutDirection) {
        var actions by mutableIntStateOf(74)
        var selected by mutableIntStateOf(2)
        ui.runOnIdle {
            ui.activity.setContent {
                CompositionLocalProvider(LocalLayoutDirection provides direction) {
                    PanelCategories(18, selected, "pack", select = { selected = it },
                        actions = { Spacer(Modifier.width(actions.dp)) }, keepNeighbor = true) { _, _ ->
                        Spacer(Modifier.size(27.dp))
                    }
                }
            }
        }
        fun tab(index: Int) = ui.onNodeWithTag("pack-$index", true)
        fun bounds(index: Int) = tab(index).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val original = (0..2).map(::bounds)
        // Feedback, Cancel + Apply, an extra digit, back to the default label.
        for (width in listOf(132, 172, 192, 74)) {
            ui.runOnIdle { actions = width }
            assertEquals(original, (0..2).map(::bounds))
            tab(2).assertIsSelected()
        }
        tab(5).performTouchInput { click() }.assertIsSelected()
        ui.runOnIdle { actions = 192 }
        assertEquals(original[2].width, bounds(5).width, 1f)
        tab(5).assertIsSelected()
    }

    @Test fun actionWidthOnlyChangesHowManyWholeTabsFit() = checkWidths(LayoutDirection.Ltr)

    @Test @Config(qualifiers = "en-rUS-w320dp-h568dp-night-420dpi")
    fun reverseStripAlsoKeepsItsPitchAtFractionalDensity() = checkWidths(LayoutDirection.Rtl)

    // Full-width hint, a short shelf, an empty group, a partial row, then a long shelf.
    private val sizes = listOf(6, 0, 8, 4, 72, 1)
    private val starts = sizes.runningFold(1) { i, size -> i + if (size == 0) 0 else 1 + size }
    private lateinit var grid: LazyGridState
    private lateinit var scope: CoroutineScope
    private lateinit var navigate: suspend (Int) -> Unit

    // Five visible slots. At the end of the strip, choosing 20 from 22 starts
    // both an upward grid jump and a one-slot reveal towards the start.
    private fun openEndOfStrip(): MutableList<Int> {
        val taps = mutableListOf<Int>()
        var chosen by mutableIntStateOf(22)
        val headings = List(23) { 3 * it }
        ui.runOnIdle {
            ui.activity.setContent {
                Column {
                    PanelCategories(25, chosen, "pack", select = { taps.add(it); chosen = it },
                        actions = { Spacer(Modifier.width(121.dp)) }, keepNeighbor = true) { _, _ ->
                        Spacer(Modifier.size(27.dp))
                    }
                    grid = rememberLazyGridState(initialFirstVisibleItemIndex = 60)
                    val go = rememberStickerShelfNavigator(grid, headings, 4)
                    LaunchedEffect(chosen) { go(chosen - 2) }
                    LazyVerticalGrid(GridCells.Fixed(4), state = grid, modifier = Modifier.height(294.dp),
                        contentPadding = PaddingValues(bottom = 185.dp)) {
                        repeat(22) {
                            item(span = { GridItemSpan(maxLineSpan) }) { Spacer(Modifier.height(27.dp)) }
                            items(2) { Spacer(Modifier.height(82.dp)) }
                        }
                    }
                }
            }
        }
        ui.onNodeWithTag("pack-22").assertIsSelected()
        return taps
    }

    private fun redirect(delay: Long, crossed: Boolean) {
        val taps = openEndOfStrip()
        val next = ui.onNodeWithTag("pack-21")
        val origin = next.fetchSemanticsNode().boundsInRoot
        ui.mainClock.autoAdvance = false
        try {
            ui.onNodeWithTag("pack-20").performTouchInput { click() }
            ui.mainClock.advanceTimeBy(delay)
            val moved = next.fetchSemanticsNode().boundsInRoot.left - origin.left
            assertTrue("The strip should still be moving, delta $moved", moved > 0 && moved < origin.width)
            ui.runOnIdle {
                assertTrue(if (crossed) grid.firstVisibleItemIndex < 57 else grid.firstVisibleItemIndex > 57)
            }
            next.performTouchInput { click() }
        } finally {
            ui.mainClock.autoAdvance = true
        }
        next.assertIsSelected()
        assertEquals(listOf(20, 21), taps)
        ui.runOnIdle {
            assertEquals(57, grid.firstVisibleItemIndex)
            assertEquals(0, grid.firstVisibleItemScrollOffset)
        }
    }

    @Test fun secondTapCanShortenTheCurrentJump() = redirect(48, crossed = false)
    @Test fun secondTapCanReverseTheCurrentJump() = redirect(144, crossed = true)

    @Test fun pressingDuringRevealPausesThenDraggingTakesOverWithoutClicking() {
        val taps = openEndOfStrip()
        val strip = ui.onNodeWithTag("pack-strip", true)
        val next = ui.onNodeWithTag("pack-21")
        ui.mainClock.autoAdvance = false
        try {
            ui.onNodeWithTag("pack-20").performTouchInput { click() }
            ui.mainClock.advanceTimeBy(64)
            strip.performTouchInput { down(Offset(width * .2f, centerY)) }
            ui.mainClock.advanceTimeBy(32)
            val held = next.fetchSemanticsNode().boundsInRoot
            ui.mainClock.advanceTimeBy(224)
            assertEquals(held, next.fetchSemanticsNode().boundsInRoot)
            strip.performTouchInput {
                moveTo(Offset(width * .5f, centerY))
                moveTo(Offset(width * .95f, centerY))
                advanceEventTime(200)
                up()
            }
        } finally {
            ui.mainClock.autoAdvance = true
        }
        ui.onNodeWithTag("pack-18").assertIsDisplayed()
        assertEquals(listOf(20), taps)
    }

    private fun openGrid(row: Int = 82, heading: Int = 27) {
        ui.runOnIdle {
            ui.activity.setContent {
                scope = rememberCoroutineScope()
                grid = rememberLazyGridState(initialFirstVisibleItemIndex = starts[3])
                navigate = rememberStickerShelfNavigator(grid, starts, 4, row.dp)
                LazyVerticalGrid(GridCells.Fixed(4), state = grid, modifier = Modifier.height(236.dp),
                    contentPadding = PaddingValues(bottom = (236 - row - heading).dp)) {
                    item(span = { GridItemSpan(maxLineSpan) }) { Spacer(Modifier.height(41.dp)) }
                    for (size in sizes) if (size > 0) {
                        item(span = { GridItemSpan(maxLineSpan) }) { Spacer(Modifier.height(heading.dp)) }
                        items(size) { Spacer(Modifier.height(row.dp)) }
                    }
                }
            }
        }
        ui.waitForIdle()
        assertAt(3)
    }

    private fun jump(shelf: Int) = ui.runOnIdle { scope.launch { navigate(shelf) } }

    private fun assertAt(shelf: Int) = ui.runOnIdle {
        assertEquals(starts[shelf], grid.firstVisibleItemIndex)
        assertEquals(0, grid.firstVisibleItemScrollOffset)
    }

    @Test fun movingUpAcrossMixedRowsDoesNotStopOrReverseHalfway() {
        openGrid()
        // Exact y positions of the first three nonempty headings and their rows.
        val tops = mapOf(1 to 0, 2 to 27, 6 to 109, 8 to 191, 9 to 218, 13 to 300, 17 to 382)
        val density = ui.density.density
        ui.mainClock.autoAdvance = false
        try {
            jump(0)
            val positions = List(22) {
                ui.mainClock.advanceTimeByFrame()
                ui.runOnIdle {
                    tops.getValue(grid.firstVisibleItemIndex) * density + grid.firstVisibleItemScrollOffset
                }
            }
            assertTrue(positions.toString(), positions.zipWithNext().all { (a,b) -> b <= a })
            val middle = positions.filter { it in (38 * density)..(344 * density) }
            assertTrue(positions.toString(), middle.size >= 4 && middle.distinct().size == middle.size)
            assertAt(0)
        } finally {
            ui.mainClock.autoAdvance = true
        }
    }

    @Test fun measuredTitlesAndAPrefixStillAlignAndAnEmptyPackDoesNotJump() {
        openGrid(row = 88, heading = 42)
        jump(1)
        assertAt(3)
        for (index in listOf(0, 2, 5, 4, 0)) {
            jump(index)
            assertAt(index)
        }
    }

    @Test fun touchCanInterruptWithoutSnappingBack() {
        openGrid()
        ui.mainClock.autoAdvance = false
        try {
            val request = jump(0)
            ui.mainClock.advanceTimeBy(80)
            ui.runOnIdle { scope.launch { grid.scroll(MutatePriority.UserInput) { scrollBy(23f) } } }
            ui.mainClock.advanceTimeByFrame()
            val stopped = ui.runOnIdle { grid.firstVisibleItemIndex to grid.firstVisibleItemScrollOffset }
            ui.mainClock.advanceTimeBy(480)
            assertTrue(request.isCancelled)
            assertNotEquals(starts[0] to 0, stopped)
            ui.runOnIdle { assertEquals(stopped, grid.firstVisibleItemIndex to grid.firstVisibleItemScrollOffset) }
        } finally {
            ui.mainClock.autoAdvance = true
        }
    }
}
