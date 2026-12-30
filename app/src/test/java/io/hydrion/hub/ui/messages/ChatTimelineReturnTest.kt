package io.hydrion.hub.ui.messages

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import io.hydrion.hub.MainActivity
import io.hydrion.hub.model.*
import io.hydrion.hub.timeline.TurnWindow
import io.hydrion.hub.timeline.preview.RecordedPage
import io.hydrion.hub.timeline.preview.TurnPageList
import io.hydrion.hub.ui.ConversationPages
import io.hydrion.hub.ui.ConversationReadingPosition
import io.hydrion.hub.ui.LocalConversationReading
import io.hydrion.hub.ui.theme.HydrionTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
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
class ChatTimelineReturnTest {
    @get:Rule val screen = createAndroidComposeRule<MainActivity>()
    private lateinit var scope: CoroutineScope
    private lateinit var pager: PagerState
    private lateinit var reading: ConversationReadingPosition
    private var requestedTurn: String? = null
    private val page = RecordedPage(1L, null, null, emptyList())
    private val rows = List(40) { i ->
        if (i % 2 == 0) Message("m$i", Role.User, "Question $i")
        else Message("m$i", Role.Assistant, "Answer $i", replyTo = "m${i - 1}")
    }
    private val chat = mutableStateOf(Conversation(id = "return-fixture", messages = rows))

    @Before fun open() {
        screen.activityRule.scenario.onActivity { activity ->
            val vm = ViewModelProvider(activity)[HubViewModel::class.java]
            activity.setContent {
                HydrionTheme {
                    scope = rememberCoroutineScope()
                    pager = rememberPagerState { 2 }
                    ProvideMessageStyle {
                        ConversationPages(pager, true, PaddingValues(0.dp), timeline = {
                            TurnPageList("return-fixture",
                                read = { _, _, _, _ -> page },
                                navigate = { _, move, _, _ ->
                                    if (move is TurnWindow.Around) requestedTurn = move.turnId
                                    page
                                })
                        }, chat = {
                            reading = checkNotNull(LocalConversationReading.current)
                            MessageList(vm, HubState(current = chat.value), "", null, 0L)
                        })
                    }
                }
            }
        }
        screen.waitForIdle()
    }

    private fun show(n: Int) {
        screen.runOnIdle { scope.launch { pager.animateScrollToPage(n) } }
        screen.waitForIdle()
        screen.runOnIdle {
            assertEquals(n, pager.settledPage)
            assertFalse(pager.isScrollInProgress)
            assertEquals(n == 1, reading.timelineAtRest())
        }
        screen.onNodeWithTag(if (n == 1) "thread-timeline" else "message-timeline", true).assertIsDisplayed()
    }

    private fun anchor() = screen.runOnIdle { checkNotNull(reading.captureChat()) }

    @Test fun returnToLiveEndBeforeAnyFurtherUpdate() = checkReturn(true)

    @Test fun keepAnOlderReadingPositionWhenReplyGrowsOffScreen() = checkReturn(false)

    private fun checkReturn(following: Boolean) {
        if (!following) screen.onNodeWithTag("message-timeline").performScrollToIndex(10)
        val entry = anchor()
        assertEquals(following, entry.following)
        if (!following) assertEquals("m10", entry.message)
        show(1)
        screen.runOnIdle {
            assertEquals(entry.turn, requestedTurn)
            val reply = rows.last().copy(text = (1..24).joinToString("\n") { "Answer $it" })
            chat.value = chat.value.copy(messages = rows.dropLast(1) + reply)
        }
        val away = anchor()
        if (following) {
            assertTrue(away.following)
            assertNotEquals(entry, away)
        } else assertEquals(entry, away)
        show(0)
        fun checkTail(key: String) {
            val tail = screen.onNodeWithTag("turn-time-$key", true)
            if (following) {
                assertTrue(anchor().following)
                tail.assertIsDisplayed()
            } else {
                assertEquals(entry, anchor())
                tail.assertIsNotDisplayed()
            }
        }
        checkTail("m39")
        screen.mainClock.advanceTimeBy(2048)
        checkTail("m39")
        screen.runOnIdle {
            val grown = chat.value.messages
            chat.value = chat.value.copy(messages = grown.dropLast(1) + grown.last().copy(text = grown.last().text + "\nLine 25"))
        }
        checkTail("m39")
        screen.runOnIdle { chat.value = chat.value.copy(messages = chat.value.messages + Message("m40", Role.User, "Next")) }
        checkTail("m40")
    }
}
