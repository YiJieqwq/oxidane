package io.hydrion.hub.timeline

import android.graphics.Color
import android.graphics.drawable.RippleDrawable
import androidx.activity.compose.setContent
import androidx.compose.runtime.*
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.roundToIntRect
import androidx.core.view.allViews
import androidx.core.view.drawToBitmap
import io.hydrion.hub.R
import io.hydrion.hub.model.AskUserInbox
import io.hydrion.hub.model.Conversation
import io.hydrion.hub.model.Message
import io.hydrion.hub.model.Role as Author
import io.hydrion.hub.timeline.preview.CardLine
import io.hydrion.hub.timeline.preview.RecordedTurnRow
import io.hydrion.hub.timeline.preview.StoredTurnCard
import io.hydrion.hub.timeline.preview.TurnLabels
import io.hydrion.hub.ui.chrome.ConversationTimeline
import io.hydrion.hub.ui.theme.HydrionTheme
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h869dp-night-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TimelineCardPressTest : PlainChatFixture() {
    private fun verifyHeader() {
        val collapsed = hasStateDescription(screen.activity.getString(R.string.turn_collapsed))
        val expanded = hasStateDescription(screen.activity.getString(R.string.turn_expanded))
        val header = screen.onNode(collapsed or expanded, useUnmergedTree = true).assertHasClickAction()
        header.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
        fun press(cancelled: Boolean): Pair<Int, Int> {
            val box = header.fetchSemanticsNode().boundsInWindow.roundToIntRect()
            fun pixels() = screen.runOnIdle {
                val bitmap = screen.activity.window.decorView.drawToBitmap()
                try {
                    IntArray(box.width * box.height).also {
                        bitmap.getPixels(it, 0, box.width, box.left, box.top, box.width, box.height)
                    }
                } finally { bitmap.recycle() }
            }
            val rest = pixels()
            header.performTouchInput { down(center) }
            screen.mainClock.advanceTimeBy(240)
            val held = pixels()
            // A software capture can omit the native ripple even when its drawable is pressed.
            val ripple = screen.runOnIdle {
                screen.activity.window.decorView.allViews.any {
                    val drawable = it.background as? RippleDrawable
                    drawable != null && android.R.attr.state_pressed in drawable.state
                }
            }
            header.performTouchInput { if (cancelled) cancel() else up() }
            assertFalse("Turn header started a press ripple", ripple)
            assertArrayEquals("Holding changed the turn header", rest, held)
            // In this dark mdpi fixture the 20dp disc sits 14dp from the trailing edge.
            // Sample the fill and the brightest ink, independent of the arrow's rotation.
            val cx = box.width - 14 - 10
            val fill = rest[22 * box.width + cx - 7]
            val ink = (15..29).flatMap { y -> (cx - 6..cx + 6).map { x -> rest[y * box.width + x] } }
                .maxBy { Color.green(it) }
            assertTrue("Chevron must be visible", Color.green(ink) > Color.green(fill) + 40)
            return fill to ink
        }
        header.assert(collapsed)
        val (fill, arrow) = press(cancelled = false)
        header.assert(expanded)
        val (expandedFill, expandedArrow) = press(cancelled = true)
        assertEquals("Expanding recolored the disc", fill, expandedFill)
        // Rotation can change the peak antialiased pixel by one level at mdpi.
        for (shift in listOf(16, 8, 0)) {
            val before = (arrow shr shift) and 255
            val after = (expandedArrow shr shift) and 255
            assertTrue("Arrow channel changed from $before to $after", kotlin.math.abs(before - after) <= 1)
        }
        header.assert(expanded)
        press(cancelled = false)
        header.assert(collapsed)
    }

    @Test fun recordedHeaderStaysClearAndVersionButtonsRemainIndependent() {
        val turn = EventHead(10, "turn", FactKind.TURN, "turn", null, null, 10, 0, Origin.CLIENT,
            null, null, null, null, null)
        val card = StoredTurnCard(turn, TurnLabels("Question", "15:24", listOf(CardLine("step", null, "Reply"))),
            null, null, Outcome.COMPLETED, Origin.CLIENT, listOf("a", "b"), "b")
        screen.runOnIdle {
            screen.activity.setContent {
                var expanded by remember { mutableStateOf(false) }
                var version by remember { mutableStateOf("b") }
                HydrionTheme {
                    RecordedTurnRow(card, expanded, version, first = true, last = true,
                        onSelect = { version = card.generations[it] }) { expanded = !expanded }
                }
            }
        }
        verifyHeader()
        screen.onNodeWithContentDescription(screen.activity.getString(R.string.turn_previous)).performTouchInput { click() }
        screen.onNodeWithText("1/2", useUnmergedTree = true).assertIsDisplayed()
        screen.onNodeWithTag("preview-toggle:turn").assert(hasStateDescription(screen.activity.getString(R.string.turn_collapsed)))
    }

    @Test fun fallbackHeaderAlsoStaysClearWhenPressed() {
        val chat = Conversation(messages = listOf(Message("u", Author.User, "Question"),
            Message("a", Author.Assistant, "Answer", replyTo = "u")))
        val inbox = AskUserInbox({ chat.id }) { false }
        screen.runOnIdle {
            screen.activity.setContent { HydrionTheme { ConversationTimeline(chat, null, inbox) } }
        }
        verifyHeader()
    }
}
