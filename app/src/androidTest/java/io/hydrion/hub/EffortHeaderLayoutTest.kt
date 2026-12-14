package io.hydrion.hub

import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.hydrion.hub.provider.Capability
import io.hydrion.hub.provider.ChatModelControls
import io.hydrion.hub.provider.ChatSpeedControls
import io.hydrion.hub.provider.ProviderModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class EffortHeaderLayoutTest {
    @get:Rule val screen = createAndroidComposeRule<MainActivity>()

    @Test fun detailsStayOnTheLeadingSideWithIndependentActionsAndVerticalRail() {
        val width = mutableStateOf(288.dp)
        val direction = mutableStateOf(LayoutDirection.Ltr)
        val scale = mutableStateOf(1f)
        val model = ProviderModel("test", "DeepSeek V4.1 Flash", listOf(
            Capability("effort", "Effort", listOf("Low", "Max")),
            Capability("speed", "Speed", listOf("Standard", "Fast"))))
        val values = mutableStateOf(mapOf("effort" to "Low"))
        val changes = mutableListOf<String>()
        screen.activityRule.scenario.onActivity { activity ->
            activity.setContent {
                val density = Density(LocalDensity.current.density, scale.value)
                CompositionLocalProvider(LocalLayoutDirection provides direction.value, LocalDensity provides density) {
                    MaterialTheme(colorScheme = darkColorScheme()) {
                        Box(Modifier.width(width.value).background(Color.Black).testTag("test-header")) {
                            ChatModelControls(model, values.value, ChatSpeedControls("Fast", "Standard"), null, {},
                                onChoose = { cap, value ->
                                    values.value = values.value + (cap.key to value)
                                    changes += value
                                }, onReset = { changes += "Reset" })
                        }
                    }
                }
            }
        }
        fun node(tag: String) = screen.onNodeWithTag(tag, useUnmergedTree = true)
        fun bounds(tag: String) = node(tag).fetchSemanticsNode().boundsInRoot
        val minimum = 48f * screen.activity.resources.displayMetrics.density - 1f
        for (layout in LayoutDirection.entries) {
            for ((widthDp, fontScale) in listOf(288 to 1f, 216 to 1f, 128 to 1f, 88 to 1f, 288 to 1.55f)) {
                screen.runOnIdle {
                    width.value = widthDp.dp
                    direction.value = layout
                    scale.value = fontScale
                    changes.clear()
                }
                val details = bounds("chat-effort-details")
                val rail = bounds("chat-model-effort")
                val available = bounds("test-header")
                assertTrue(rail.width >= minimum && rail.height > rail.width * 3f)
                assertTrue(!details.overlaps(rail))
                if (widthDp >= 128) {
                    if (layout == LayoutDirection.Ltr) {
                        assertTrue(details.right <= rail.left)
                        assertEquals(available.right, rail.right, 1f)
                    } else {
                        assertTrue(details.left >= rail.right)
                        assertEquals(available.left, rail.left, 1f)
                    }
                } else assertTrue(details.bottom <= rail.top)
                if (fontScale == 1f) {
                    val fast = bounds("chat-model-fast")
                    val reset = bounds("chat-model-reset")
                    assertTrue(bounds("chat-model-effort-title").bottom <= fast.top)
                    assertTrue(fast.bottom <= reset.top)
                    for (box in listOf(fast, reset)) assertTrue(box.width >= minimum && box.height >= minimum)
                    val pixels = node("test-header").captureToImage().asAndroidBitmap()
                    val margin = if (layout == LayoutDirection.Ltr) 9 else pixels.width - 10
                    for (box in listOf(bounds("chat-effort-readout"), fast, reset)) {
                        assertTrue("Each label has its own backing",
                            pixels.getPixel(margin, (box.center.y - available.top).toInt()) != android.graphics.Color.BLACK)
                    }
                    assertEquals("Keep the gap transparent", android.graphics.Color.BLACK,
                        pixels.getPixel(margin, ((fast.bottom + reset.top) / 2 - available.top).toInt()))
                }
                val slider = node("chat-model-effort")
                slider.performTouchInput { swipeUp() }
                screen.runOnIdle { assertEquals(listOf("Max"), changes) }
                slider.performTouchInput { swipeDown() }
                for (tag in listOf("chat-model-fast", "chat-model-reset")) {
                    val button = node(tag)
                    if (SemanticsActions.ScrollBy in node("chat-effort-details").fetchSemanticsNode().config) {
                        button.performScrollTo()
                    }
                    button.assertIsDisplayed().performTouchInput { click(center) }
                }
                screen.runOnIdle { assertEquals(listOf("Max", "Low", "Fast", "Reset"), changes) }
            }
        }
    }
}
