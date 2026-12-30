package io.hydrion.hub.ui.messages

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import io.hydrion.hub.MainActivity
import io.hydrion.hub.model.*
import io.hydrion.hub.ui.ConversationReadingPosition
import io.hydrion.hub.ui.LocalConversationReading
import io.hydrion.hub.ui.theme.HydrionTheme
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ChatListViewportTest {
    @get:Rule val screen = createAndroidComposeRule<MainActivity>()
    private val reading = ConversationReadingPosition { true }
    private val rows = List(40) { i ->
        if (i % 2 == 0) Message("m$i", Role.User, "Question $i")
        else Message("m$i", Role.Assistant, "Answer $i", replyTo = "m${i-1}")
    }
    private val chat = mutableStateOf(Conversation(messages = rows))
    private val find = mutableStateOf(false)

    @Before fun openList() {
        screen.activityRule.scenario.onActivity { activity ->
            val vm = ViewModelProvider(activity)[HubViewModel::class.java]
            activity.setContent {
                HydrionTheme {
                    CompositionLocalProvider(LocalConversationReading provides reading) {
                        ProvideMessageStyle {
                            MessageList(vm, HubState(current = chat.value), if (find.value) "absent" else "", null, 0L,
                                floatingBars = if (find.value) PaddingValues(top = 64.dp, bottom = 200.dp) else PaddingValues(0.dp))
                        }
                    }
                }
            }
        }
        screen.waitForIdle()
    }

    private fun anchor() = screen.runOnIdle { checkNotNull(reading.captureChat()) }
    private fun findAndAppend() {
        screen.runOnIdle { find.value = true }
        screen.runOnIdle { find.value = false }
        screen.runOnIdle { chat.value = chat.value.copy(messages = rows + Message("extra", Role.User, "New")) }
    }

    @Test fun instantReturnFromAnOlderRowFollowsBothAppends() = returnToEnd(oldRow = true)

    @Test fun instantReturnWithinTheSameRowFollowsBothAppends() = returnToEnd(oldRow = false)

    @Test fun touchReturnAfterAnInstantJumpStillFollowsBothAppends() = returnToEnd(oldRow = false, touch = true)

    @Test fun jumpWhileFindHidesTheEndKeepsTheEarlierAnchor() {
        screen.runOnIdle { find.value = true }
        screen.onNodeWithTag("message-timeline").performScrollToIndex(10)
        val earlier = anchor()
        assertEquals("m10", earlier.message)
        assertFalse(earlier.following)
        screen.runOnIdle { find.value = false }
        assertEquals(earlier, anchor())
        screen.runOnIdle { chat.value = chat.value.copy(messages = rows + Message("extra", Role.User, "New")) }
        assertEquals(earlier, anchor())
    }

    @Test fun revealingTheEndByClosingFindDoesNotResumeFollowing() {
        screen.runOnIdle { find.value = true }
        screen.onNodeWithTag("message-timeline").performScrollToIndex(34)
        assertFalse(anchor().following)
        screen.runOnIdle { find.value = false }
        screen.onNodeWithTag("turn-time-m39", true).assertIsDisplayed()
        val resized = anchor()
        assertFalse(resized.following)
        screen.runOnIdle { chat.value = chat.value.copy(messages = rows + Message("extra", Role.User, "New")) }
        assertEquals(resized, anchor())
    }

    private fun returnToEnd(oldRow: Boolean, touch: Boolean = false) {
        val list = screen.onNodeWithTag("message-timeline")
        val start = anchor()
        assertTrue(start.following && start.offset > 0)
        val key = if (oldRow) "m10" else start.message
        list.performScrollToKey(key)
        val away = anchor()
        assertEquals(key, away.message)
        assertEquals(0, away.offset)
        assertFalse(away.following)
        if (touch) list.performTouchInput { swipeUp() } else list.performScrollToIndex(rows.lastIndex)
        assertEquals(start, anchor())
        for (message in listOf(Message("m40", Role.User, "Next"),
            Message("m41", Role.Assistant, "Reply", replyTo = "m40"))) {
            screen.runOnIdle { chat.value = chat.value.copy(messages = chat.value.messages + message) }
            assertTrue(anchor().following)
            screen.onNodeWithTag("turn-time-${message.id}", true).assertIsDisplayed()
        }
    }

    @Test fun findAfterInstantJumpKeepsTheReaderAwayFromNewMessages() {
        screen.onNodeWithTag("message-timeline").performScrollToIndex(10)
        val before = anchor()
        assertEquals("m10", before.message)
        findAndAppend()
        assertEquals(before, anchor())
    }

    @Test fun jumpWithinTheTopRowIsNotLostWhenTheLastMessageChanges() {
        val initial = anchor()
        assertTrue(initial.following && initial.offset > 0)
        screen.onNodeWithTag("message-timeline").performScrollToKey(initial.message)
        val before = anchor()
        assertEquals(initial.message, before.message)
        assertEquals(0, before.offset)
        assertFalse(before.following)
        screen.runOnIdle { chat.value = chat.value.copy(messages = rows.dropLast(1) + rows.last().copy(text = "Updated")) }
        assertEquals(before, anchor())
    }

    @Test fun findFromTheEndStillFollowsNewMessages() {
        assertTrue(anchor().following)
        findAndAppend()
        assertTrue(anchor().following)
        screen.onNodeWithTag("turn-time-extra", true).assertIsDisplayed()
    }

    @Test fun actionsFollowAnOffscreenStatusChangeEvenWithTheSameRowCount() {
        screen.onNodeWithTag("message-timeline").performScrollToIndex(10)
        val controls = listOf("10" to "Edit message", "10" to "Resend message", "11" to "Regenerate reply")
        for (status in listOf(Generation.Completed, Generation.Sending, Generation.Generating, Generation.Stopped)) {
            screen.runOnIdle {
                chat.value = chat.value.copy(messages = rows.dropLast(1) + rows.last().copy(status = status))
            }
            controls.forEach { (index, label) ->
                val button = screen.onNode(hasAnyAncestor(hasTestTag("turn-actions-m$index")) and hasContentDescription(label))
                if (status.isActive) button.assertIsNotEnabled() else button.assertIsEnabled()
            }
        }
    }
}
