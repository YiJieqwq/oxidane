package io.hydrion.hub.ui.composer

import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.core.view.drawToBitmap
import io.hydrion.hub.MainActivity
import io.hydrion.hub.R
import io.hydrion.hub.ui.ThreadPageSearch
import io.hydrion.hub.ui.assertChatTextStyle
import io.hydrion.hub.ui.theme.HydrionTheme
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h869dp-night-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TimelineSearchPromptTest {
    @get:Rule val screen = createAndroidComposeRule<MainActivity>()

    @Test fun promptGoesFromCenterToStartWithAnUnfilledSearchIcon() = checkPrompt(LayoutDirection.Ltr)
    @Test fun promptFollowsTheEditorInRtl() = checkPrompt(LayoutDirection.Rtl)

    private fun checkPrompt(direction: LayoutDirection) {
        val search = ThreadPageSearch()
        val background = Color(0xFF263342)
        screen.activityRule.scenario.onActivity { activity ->
            activity.setContent {
                HydrionTheme {
                    CompositionLocalProvider(LocalLayoutDirection provides direction) {
                        Box(Modifier.fillMaxWidth().padding(top = 80.dp).background(background).testTag("test-bar")) {
                            TimelineSearchField(search, R.string.timeline_search_hint, 241,
                                opened = if (search.focused) 1f else 0f, active = true, transferFocus = false)
                        }
                    }
                }
            }
        }
        val editor = screen.onNodeWithTag("page-search-editor", true)
        val hint = screen.onNodeWithText(screen.activity.getString(R.string.timeline_search_hint), useUnmergedTree = true)
        fun bounds(id: String) = screen.onNodeWithTag(id, true).fetchSemanticsNode().boundsInWindow
        fun checkFrame(): androidx.compose.ui.geometry.Rect {
            val layout = mutableListOf<TextLayoutResult>()
            hint.assertIsDisplayed().performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layout) }
            assertChatTextStyle(layout.single().layoutInput.style, weight = 400)
            // Just outside the 21dp glyph, still inside the old 32dp button fill.
            val center = bounds("page-search-icon").center
            screen.runOnIdle {
                val pixels = screen.activity.window.decorView.drawToBitmap()
                try {
                    assertEquals(background.toArgb(), pixels.getPixel(center.x.roundToInt(), center.y.roundToInt() - 13))
                } finally { pixels.recycle() }
            }
            return hint.fetchSemanticsNode().boundsInWindow
        }
        val folded = checkFrame()
        assertEquals(bounds("test-bar").center.x, folded.center.x, 1f)
        editor.performClick().assertIsFocused()
        val opened = checkFrame()
        val field = bounds("page-search-editor")
        if (direction == LayoutDirection.Ltr) assertEquals(field.left, opened.left, 1f)
        else assertEquals(field.right, opened.right, 1f)
    }
}
