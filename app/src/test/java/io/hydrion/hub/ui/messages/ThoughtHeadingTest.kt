package io.hydrion.hub.ui.messages

import android.os.Looper
import android.view.ViewGroup
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.roundToIntRect
import io.hydrion.hub.MainActivity
import io.hydrion.hub.ui.theme.HydrionTheme
import java.time.Duration
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w393dp-h851dp-night-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ThoughtHeadingTest {
    @get:Rule val screen = createAndroidComposeRule<MainActivity>()
    private val summary = mutableStateOf("Inspect the north bed")
    private val running = mutableStateOf(false)
    private val prefix = "Deep thinking"

    @After fun restoreClock() { screen.mainClock.autoAdvance = true }

    private fun show(motion: Boolean) {
        // MainActivity is in the release manifest. Give its content slot to the rule's test recomposer.
        screen.runOnIdle { screen.activity.findViewById<ViewGroup>(android.R.id.content).removeAllViews() }
        screen.setContent {
            HydrionTheme {
                Column(Modifier.fillMaxSize().testTag("heading-fixture").background(Color.Black)
                    .padding(horizontal = 24.dp, vertical = 72.dp)) {
                    ThoughtHeading(prefix, summary.value, "bed", running.value, motion, Color.White,
                        Modifier.fillMaxWidth().testTag("heading"))
                    val phase = if (running.value) "live" else "complete"
                    ThoughtElapsedText("2.0s", running.value, motion, Color.White, Modifier.testTag("fixture-time-$phase"))
                }
            }
        }
        screen.onNodeWithText(prefix, useUnmergedTree = true).assertIsDisplayed()
        screen.mainClock.autoAdvance = false
    }

    private fun textBounds(text: String) =
        screen.onNodeWithText(text, useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode()
            .boundsInWindow.roundToIntRect()

    private fun update(block: () -> Unit) {
        // Publish the input before advancing the paused frame clock, as a stream collector would.
        screen.runOnIdle {
            Snapshot.withMutableSnapshot { block() }
            Snapshot.sendApplyNotifications()
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun pixels(box: IntRect): IntArray {
        screen.waitForIdle()
        // Native view traversal uses Android's clock, independently of the paused Compose animation clock.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(32))
        val fixture = screen.onNodeWithTag("heading-fixture", useUnmergedTree = true)
        val origin = fixture.fetchSemanticsNode().boundsInWindow.roundToIntRect().topLeft
        val image = fixture.captureToImage().asAndroidBitmap()
        return try {
            IntArray(box.width * box.height).also {
                image.getPixels(it, 0, box.width, box.left - origin.x, box.top - origin.y, box.width, box.height)
                assertTrue("A glyph and its background must both be painted in $box", it.any { pixel -> pixel != it[0] })
            }
        } finally {
            image.recycle()
        }
    }

    @Test fun summaryRollsWhileThePrefixStaysOnItsOriginalPixels() {
        show(motion = true)
        val label = textBounds(prefix)
        val row = screen.onNodeWithTag("heading", useUnmergedTree = true).fetchSemanticsNode().boundsInWindow.roundToIntRect()
        val ending = IntRect(label.right, row.top, row.right, row.bottom)
        val before = pixels(ending)
        val fixed = pixels(label)
        update { summary.value = "Measure the west bed" }
        screen.mainClock.advanceTimeBy(128)
        val changing = pixels(ending)
        assertFalse("The previous summary has begun to move", before.contentEquals(changing))
        assertArrayEquals("Changing the suffix leaves the prefix in place", fixed, pixels(label))
        screen.mainClock.advanceTimeBy(480)
        assertFalse("The intermediate frame differs from the final summary", changing.contentEquals(pixels(ending)))
        assertEquals(label, textBounds(prefix))
        assertArrayEquals(fixed, pixels(label))
    }

    @Test fun reducedMotionReplacesTheSummaryInOneFrameAndHoldsTheRunningGlyphMaskStill() {
        running.value = true
        show(motion = false)
        update { summary.value = "Measure the west bed" }
        screen.mainClock.advanceTimeByFrame()
        val label = textBounds(summary.value)
        val timer = textBounds("2.0s")
        val fixedTitle = pixels(label)
        val fixedTime = pixels(timer)
        screen.mainClock.advanceTimeBy(672)
        assertArrayEquals(fixedTitle, pixels(label))
        assertArrayEquals(fixedTime, pixels(timer))
        screen.onNodeWithTag("step-running-title", useUnmergedTree = true).assertDoesNotExist()
        screen.onNodeWithTag("step-running-duration", useUnmergedTree = true).assertDoesNotExist()
        update { running.value = false }
        screen.mainClock.advanceTimeByFrame()
        screen.onNodeWithTag("fixture-time-complete", useUnmergedTree = true).assertIsDisplayed()
        assertFalse("Finishing removes the static live title mask", fixedTitle.contentEquals(pixels(label)))
        assertFalse("Finishing removes the static live time mask", fixedTime.contentEquals(pixels(timer)))
    }
}
