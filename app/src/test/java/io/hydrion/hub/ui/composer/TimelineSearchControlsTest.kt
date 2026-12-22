package io.hydrion.hub.ui.composer

import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inspector.WindowInspector
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.roundToIntRect
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.drawToBitmap
import io.hydrion.hub.MainActivity
import io.hydrion.hub.R
import io.hydrion.hub.ui.PageSearchItem
import io.hydrion.hub.ui.ThreadPageSearch
import io.hydrion.hub.ui.TimelineTheme
import io.hydrion.hub.ui.conversationColors
import io.hydrion.hub.ui.messages.LocalMessageStyle
import io.hydrion.hub.ui.messages.MessageStyle
import io.hydrion.hub.ui.messages.MessageTone
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h869dp-night-xhdpi")
@OptIn(ExperimentalTestApi::class)
class TimelineSearchControlsTest {
    private var durationScale = 1f
    @get:Rule val ui = createAndroidComposeRule<MainActivity>(effectContext = object : MotionDurationScale {
        override val scaleFactor get() = durationScale
    })
    private val search = ThreadPageSearch()
    private val active = mutableStateOf(true)
    private fun tag(id: String) = ui.onNodeWithTag(id, true)
    private val editor get() = tag("page-search-editor")
    private val filter get() = tag("timeline-filter")
    private val menu get() = tag("timeline-suggestions")

    private fun mount(tone: MessageTone = MessageTone.Dark) {
        val colors = conversationColors(tone)
        ui.runOnIdle {
            search.publish(0, listOf(PageSearchItem("1", "oak tree"), PageSearchItem("2", "old oak")))
            ui.activity.setContent {
                CompositionLocalProvider(LocalMessageStyle provides MessageStyle(tone = tone)) {
                    TimelineTheme(colors) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Box(Modifier.fillMaxWidth().background(colors.surfaceContainerHigh)) {
                                TimelineSearchField(search, R.string.timeline_search_hint, 2,
                                    opened = if (search.focused) 1f else 0f, active = active.value, transferFocus = false)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun keyboard(height: Int) {
        ui.runOnUiThread {
            val view = ui.activity.findViewById<View>(android.R.id.content)
            val ime = WindowInsetsCompat.Type.ime()
            val original = ViewCompat.getRootWindowInsets(view) ?: WindowInsetsCompat.CONSUMED
            ViewCompat.dispatchApplyWindowInsets(view, WindowInsetsCompat.Builder(original)
                .setInsets(ime, Insets.of(0, 0, 0, height)).setVisible(ime, height > 0).build())
        }
        ui.waitForIdle()
    }

    @Test fun onlyTheEditorStartsInputAndTheMagnifierNeverNavigates() {
        mount()
        val icon = tag("page-search-icon")
        icon.assertHasNoClickAction()
        assertFalse(SemanticsProperties.ContentDescription in icon.fetchSemanticsNode().config)
        icon.performTouchInput { click() }
        editor.assertIsNotFocused()
        editor.performTouchInput { click() }
        keyboard(460)
        editor.assertIsFocused().performTextReplacement("oak")
        tag("page-search-count").assertTextEquals("1/2")
        ui.onNodeWithContentDescription(ui.activity.getString(R.string.page_search_next)).performClick()
        tag("page-search-count").assertTextEquals("2/2")
        keyboard(0)
        editor.assertIsNotFocused()
        val before = ui.runOnIdle { search.input to search.visit }
        icon.performTouchInput { click() }
        editor.assertIsNotFocused()
        assertEquals(before, ui.runOnIdle { search.input to search.visit })
        tag("page-search-count").assertTextEquals("2/2")
        ui.onNodeWithContentDescription(ui.activity.getString(R.string.page_search_previous)).performClick()
        tag("page-search-count").assertTextEquals("1/2")
    }

    // Non-focusable Android windows can receive OUTSIDE before the host receives
    // DOWN for the same touch. Deliver it explicitly to the real popup window.
    private fun outside() = ui.runOnUiThread {
        val popup = WindowInspector.getGlobalWindowViews().last()
        assertNotSame(ui.activity.window.decorView, popup)
        val flags = (popup.layoutParams as WindowManager.LayoutParams).flags
        assertTrue(flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE != 0)
        val now = SystemClock.uptimeMillis()
        val event = MotionEvent.obtain(now, now, MotionEvent.ACTION_OUTSIDE, 0f, 0f, 0)
        try { assertTrue(popup.dispatchTouchEvent(event)) } finally { event.recycle() }
    }

    @Test fun outsideBeforeAnchorDownAndLateUpStillCloseJustOnce() = checkOutsideFirst()

    @Test fun outsideBeforeAnchorDownWithAnimationsDisabled() {
        durationScale = 0f
        checkOutsideFirst()
    }

    private fun checkOutsideFirst() {
        mount()
        editor.performTouchInput { click() }
        keyboard(460)
        editor.performTextReplacement("oak")
        val before = ui.runOnIdle { search.input }
        filter.performTouchInput { click() }
        menu.assertIsDisplayed()
        ui.mainClock.autoAdvance = false
        try {
            outside()
            ui.mainClock.advanceTimeByFrame()
            filter.performTouchInput { down(center) }
            ui.mainClock.advanceTimeBy(360)
            menu.assertDoesNotExist()
            filter.performTouchInput {
                advanceEventTime(360)
                up()
            }
        } finally { ui.mainClock.autoAdvance = true }
        menu.assertDoesNotExist()
        editor.assertIsFocused()
        assertEquals(before, ui.runOnIdle { search.input })
        filter.performTouchInput { click() }
        menu.assertIsDisplayed()
        outside()
        menu.assertDoesNotExist()
        editor.assertIsFocused()
    }

    @Test fun filterTogglesManualAndAutomaticSuggestionsWithoutLosingTheEditor() {
        mount()
        editor.performTouchInput { click() }
        keyboard(460)
        filter.performTouchInput { click() }
        tag("timeline-complete:is:").assertIsDisplayed()
        filter.performTouchInput { click() }
        menu.assertDoesNotExist()
        editor.assertIsFocused().performTextReplacement("from:as")
        tag("timeline-complete:from:assistant").assertIsDisplayed()
        filter.performTouchInput { click() }
        menu.assertDoesNotExist()
        editor.assertIsFocused().assertTextContains("from:as")
        filter.performClick()
        menu.assertIsDisplayed()
        ui.runOnUiThread { ui.activity.onBackPressedDispatcher.onBackPressed() }
        menu.assertDoesNotExist()
        editor.assertIsFocused().assertTextContains("from:as")
    }

    @Test fun darkSearchAndFilterAreWhiteWithACircularSelection() = checkControls(MessageTone.Dark)
    @Test fun lightSearchAndFilterUseSurfaceInkWithACircularSelection() = checkControls(MessageTone.Light)

    @Test fun darkResultControlsKeepTheirInkDuringSwipes() = checkResultControls(MessageTone.Dark)
    @Test fun lightResultControlsKeepTheirInkDuringSwipes() = checkResultControls(MessageTone.Light)

    private fun checkResultControls(tone: MessageTone) {
        mount(tone)
        val palette = conversationColors(tone)
        val ink = (if (tone == MessageTone.Dark) Color.White else palette.onSurface).toArgb()
        fun action(id: Int) = ui.onNodeWithContentDescription(ui.activity.getString(id))
        val next = action(R.string.page_search_next)
        val previous = action(R.string.page_search_previous)
        val clear = action(R.string.page_search_clear)
        editor.performClick().performTextReplacement("oak")
        for (atRest in listOf(true, false, true)) {
            ui.runOnIdle { active.value = atRest }
            val boxes = listOf(filter, previous, next, clear).map {
                if (atRest) it.assertIsEnabled() else it.assertIsNotEnabled()
                it.assertIsDisplayed().fetchSemanticsNode().boundsInWindow.roundToIntRect()
            }
            val frame = ui.runOnIdle { ui.activity.window.decorView.drawToBitmap() }
            try {
                for (box in boxes) {
                    val strokes = (box.top until box.bottom).sumOf { y ->
                        (box.left until box.right).count { x -> frame.getPixel(x, y) == ink }
                    }
                    assertTrue("Active=$atRest, expected control ink at $box, found $strokes", strokes >= 12)
                }
                val r = with(ui.density) { 13.dp.roundToPx() }
                for (box in boxes.slice(1..2)) {
                    val (x, y) = box.center
                    val face = frame.getPixel(x + r, y)
                    assertNotEquals(palette.surfaceContainerHigh.toArgb(), face)
                    assertEquals(face, frame.getPixel(x, y + r))
                    for (dx in listOf(-r, r)) for (dy in listOf(-r, r)) {
                        assertEquals(palette.surfaceContainerHigh.toArgb(), frame.getPixel(x + dx, y + dy))
                    }
                }
            } finally { frame.recycle() }
            if (!atRest) {
                next.performTouchInput { click() }
                clear.performTouchInput { click() }
                tag("page-search-count").assertTextEquals("1/2")
            }
        }
        next.performTouchInput { click() }
        tag("page-search-count").assertTextEquals("2/2")
        previous.performTouchInput { click() }
        tag("page-search-count").assertTextEquals("1/2")
        editor.performTextReplacement("missing")
        next.assertIsNotEnabled()
        previous.assertIsNotEnabled()
        clear.assertIsEnabled().performClick()
        next.assertDoesNotExist()
        clear.assertDoesNotExist()
    }

    @Test fun anOverlongQueryDisablesFiltersButCanStillBeCleared() {
        mount()
        editor.performClick().performTextReplacement("x".repeat(2048))
        filter.assertIsEnabled()
        editor.performTextReplacement("x".repeat(2049))
        filter.assertIsNotEnabled().performTouchInput { click() }
        menu.assertDoesNotExist()
        ui.onNodeWithContentDescription(ui.activity.getString(R.string.page_search_clear))
            .assertIsEnabled().performClick()
        filter.assertIsEnabled().performClick()
        menu.assertIsDisplayed()
    }

    @Test fun anInvalidQueryKeepsItsFeedbackRowInTheSwipePreview() {
        mount()
        editor.performClick().performTextReplacement("id:bad")
        val feedback = tag("timeline-query-problem")
        fun row() = feedback.assertIsDisplayed().fetchSemanticsNode().boundsInWindow
        val original = row()
        ui.runOnIdle { active.value = false }
        editor.assertDoesNotExist()
        assertEquals(original, row())
        ui.runOnIdle { active.value = true }
        editor.assertTextContains("id:bad")
        assertEquals(original, row())
    }

    private fun checkControls(tone: MessageTone) {
        mount(tone)
        editor.performTouchInput { click() }
        val palette = conversationColors(tone)
        val ink = if (tone == MessageTone.Dark) Color.White else palette.onSurface
        val surface = palette.surfaceContainerHigh.toArgb()
        val reach = with(ui.density) { 15.dp.roundToPx() }
        for (open in listOf(false, true)) {
            if (open) {
                filter.performClick()
                menu.assertIsDisplayed()
            }
            val boxes = listOf(tag("page-search-icon"), filter).map {
                it.assertIsDisplayed().fetchSemanticsNode().boundsInWindow.roundToIntRect()
            }
            val frame = ui.runOnIdle { ui.activity.window.decorView.drawToBitmap() }
            try {
                boxes.forEach { box ->
                    val count = (box.top until box.bottom).sumOf { y ->
                        (box.left until box.right).count { x -> frame.getPixel(x, y) == ink.toArgb() }
                    }
                    assertTrue("Expected solid $ink strokes at $box, found $count", count >= 16)
                }
                val (x, y) = boxes.last().center
                val face = frame.getPixel(x + reach, y)
                if (open) assertNotEquals(surface, face) else assertEquals(surface, face)
                assertEquals(face, frame.getPixel(x, y - reach))
                for (dx in listOf(-reach, reach)) for (dy in listOf(-reach, reach)) {
                    assertEquals(surface, frame.getPixel(x + dx, y + dy))
                }
            } finally { frame.recycle() }
        }
    }
}
