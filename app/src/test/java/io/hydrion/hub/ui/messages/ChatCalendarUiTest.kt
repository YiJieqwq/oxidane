package io.hydrion.hub.ui.messages

import android.content.Intent
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import io.hydrion.hub.MainActivity
import io.hydrion.hub.model.*
import io.hydrion.hub.ui.ConversationReadingPosition
import io.hydrion.hub.ui.LocalConversationReading
import io.hydrion.hub.ui.theme.HydrionTheme
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w320dp-h900dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ChatCalendarUiTest {
    @get:Rule val screen = createAndroidComposeRule<MainActivity>()
    @get:Rule val files = TemporaryFolder()
    private val chat = mutableStateOf(Conversation())
    private val match = mutableStateOf<String?>(null)
    private val eve = LocalDateTime.of(2026, 12, 24, 10, 30).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

    private fun show(vararg rows: Message, scale: Float = 1f) {
        chat.value = Conversation(messages = rows.toList())
        screen.activityRule.scenario.onActivity { activity ->
            val vm = ViewModelProvider(activity)[HubViewModel::class.java]
            activity.setContent {
                HydrionTheme {
                    CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, scale)) {
                        ProvideMessageStyle {
                            MessageList(vm, HubState(current = chat.value), if (match.value == null) "" else "hit",
                                match.value, searchJump = 0L)
                        }
                    }
                }
            }
        }
    }

    private fun checkLabel(id: String, text: String) {
        val clock = screen.onNodeWithTag("turn-time-$id", true).assertIsDisplayed()
        val label = screen.onNodeWithTag("turn-occasion-$id", true)
            .assertIsDisplayed().assertTextEquals(text).assertHasNoClickAction()
        val bounds = label.fetchSemanticsNode().boundsInWindow
        val list = screen.onNodeWithTag("message-timeline").fetchSemanticsNode().boundsInWindow
        assertTrue(bounds.top >= clock.fetchSemanticsNode().boundsInWindow.bottom)
        assertTrue(bounds.left >= list.left && bounds.right <= list.right)
        assertCalendarTextFits(clock)
        assertCalendarTextFits(label)
    }

    @Test fun englishNarrowScreenKeepsOneLabelBelowTheTimestamp() {
        assertEquals(320, screen.activity.resources.configuration.screenWidthDp)
        val first = Message(id = "one", role = Role.User, text = "First", createdAt = eve)
        val next = first.copy(id = "two", text = "Next", createdAt = eve + 1)
        show(first, next, scale = 2f)
        checkLabel(first.id, "Christmas Eve")
        screen.onNodeWithTag("turn-time-one", true).assertTextEquals("Dec 24, 2026, 10:30:00")
        screen.onNodeWithTag("turn-time-two", true).assertIsDisplayed()
        screen.onAllNodesWithText("Christmas Eve", useUnmergedTree = true).assertCountEquals(1)
        screen.runOnIdle { chat.value = chat.value.copy(messages = listOf(next)) }
        checkLabel(next.id, "Christmas Eve")
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h900dp-night-mdpi")
    fun chineseReplyAcrossMidnightRetainsItsLabelWhenStreamingFinishes() {
        val midnight = LocalDateTime.of(2026, 12, 24, 0, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val question = Message(id = "q", role = Role.User, text = "昨天", createdAt = midnight - 1)
        val reply = Message(id = "a", role = Role.Assistant, replyTo = question.id,
            text = "今天", createdAt = midnight, status = Generation.Generating)
        show(question, reply, scale = 2f)
        screen.onNodeWithTag("turn-occasion-q", true).assertDoesNotExist()
        checkLabel(reply.id, "平安夜")
        screen.runOnIdle {
            chat.value = chat.value.copy(messages = listOf(question, reply.copy(status = Generation.Completed)))
        }
        checkLabel(reply.id, "平安夜")
        screen.onNodeWithTag("turn-time-a", true).assertTextEquals("2026年12月24日 00:00:00")
        screen.onAllNodesWithText("平安夜", useUnmergedTree = true).assertCountEquals(1)
    }

    @Test fun searchJumpDoesNotPromoteTheFirstVisibleResultOrCreateSearchHits() {
        val rows = List(40) { Message(id = "m$it", role = Role.User, text = if (it % 20 == 0) "hit" else "other",
            createdAt = eve + it) }
        show(*rows.toTypedArray())
        val original = chat.value
        val state = HubState(current = original)
        val hits = matchingMessages(state, "hit")
        assertEquals(listOf("m0", "m20"), hits)
        assertTrue(matchingMessages(state, "Christmas Eve").isEmpty())
        screen.runOnIdle { match.value = hits.last() }
        screen.onNodeWithTag("turn-time-m20", true).assertIsDisplayed()
        screen.onNodeWithTag("turn-occasion-m20", true).assertDoesNotExist()
        screen.runOnIdle { match.value = hits.first() }
        checkLabel("m0", "Christmas Eve")
        screen.runOnIdle { assertEquals(original, chat.value) }
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h900dp-mdpi")
    @SQLiteMode(SQLiteMode.Mode.NATIVE)
    fun storedHistoryOwnsTheDayEvenWhenTheSearchWindowStartsAtC() {
        val saved = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"))
            val rows = listOf("2026-12-23T15:59:59Z", "2026-12-23T16:00:00Z",
                "2026-12-23T16:01:00Z", "2026-12-24T08:00:00Z").mapIndexed { index, utc ->
                Message(id = "ABCD"[index].toString(), role = Role.User,
                    text = listOf("昨天", "零点", "hit", "下午\n阅读\n记录")[index],
                    createdAt = Instant.parse(utc).toEpochMilli())
            }
            val first = Conversation(messages = rows)
            val second = Conversation(messages = listOf(Message(id = "E", role = Role.User,
                text = "hit", createdAt = rows[2].createdAt)))
            val store = ThreadChatStore(files.newFolder())
            assertTrue(store.write(HistoryChanges().full(SavedWorkspace(history = listOf(first, second)))))
            val history = store.load().history.associateBy { it.id }
            val active = mutableStateOf(history.getValue(first.id))
            val height = mutableStateOf(225.dp)
            val reading = ConversationReadingPosition { false }
            fun hit() = matchingMessages(HubState(current = active.value), "hit").single()
            screen.activityRule.scenario.onActivity { host ->
                val vm = ViewModelProvider(host)[HubViewModel::class.java]
                host.setContent {
                    HydrionTheme {
                        CompositionLocalProvider(LocalConversationReading provides reading) {
                            ProvideMessageStyle {
                                MessageList(vm, HubState(current = active.value), "hit", hit(), 1L,
                                    modifier = Modifier.height(height.value))
                            }
                        }
                    }
                }
            }
            screen.onNodeWithTag("turn-time-C", true).assertIsDisplayed()
            screen.onNodeWithTag("message-turn-B", true).assertIsNotDisplayed()
            screen.onNodeWithTag("turn-occasion-C", true).assertDoesNotExist()
            screen.runOnIdle {
                assertEquals("C", reading.captureChat()?.message)
                height.value = 880.dp // Bring earlier lazy rows back without changing the search or requesting a jump.
            }
            fun only(id: String) {
                checkLabel(id, "平安夜")
                screen.onAllNodesWithText("平安夜", useUnmergedTree = true).assertCountEquals(1)
            }
            only("B")
            screen.onNodeWithTag("turn-time-C", true).assertIsDisplayed()
            screen.runOnIdle {
                assertEquals("C", hit())
                active.value = history.getValue(second.id)
            }
            only("E")
            screen.runOnIdle { active.value = history.getValue(first.id) }
            only("B")
            screen.runOnIdle {
                TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"))
                screen.activity.sendBroadcast(Intent(Intent.ACTION_TIMEZONE_CHANGED))
            }
            only("D")
            screen.onNodeWithTag("turn-time-D", true).assertTextEquals("2026年12月24日 00:00:00")
            screen.runOnIdle { assertEquals("C", hit()) }
            val reloaded = store.load().history.single { it.id == first.id }
            assertEquals(rows.map { it.id to it.createdAt }, reloaded.messages.map { it.id to it.createdAt })
        } finally {
            TimeZone.setDefault(saved)
        }
    }

    @Test fun timeAndLabelMoveTogetherOnZoneChangeAndReturnFromBackground() {
        val saved = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            show(Message(id = "zone", role = Role.User, text = "Time",
                createdAt = Instant.parse("2026-12-24T18:00:00Z").toEpochMilli()))
            checkLabel("zone", "Christmas Eve")
            screen.runOnIdle {
                TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"))
                screen.activity.sendBroadcast(Intent(Intent.ACTION_TIMEZONE_CHANGED))
            }
            checkLabel("zone", "Christmas Day")
            screen.onNodeWithTag("turn-time-zone", true).assertTextEquals("Dec 25, 2026, 02:00:00")
            screen.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            screen.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            checkLabel("zone", "Christmas Eve")
            screen.onNodeWithTag("turn-time-zone", true).assertTextEquals("Dec 24, 2026, 18:00:00")
        } finally {
            TimeZone.setDefault(saved)
        }
    }
}

// The semantics paragraph can be wider than the glyphs. Check the visible end and the
// position of every line against both the allocated text box and the actual viewport.
internal fun assertCalendarTextFits(node: SemanticsNodeInteraction) {
    val layouts = mutableListOf<TextLayoutResult>()
    node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
    val layout = layouts.single()
    val visible = node.fetchSemanticsNode().boundsInWindow
    val last = layout.lineCount - 1
    val info = "${layout.layoutInput.text} in ${layout.size}, visible=$visible, paragraph=${layout.multiParagraph.width}"
    assertEquals(info, layout.layoutInput.text.length, layout.getLineEnd(last, visibleEnd = true))
    assertFalse(info, layout.didOverflowHeight)
    assertTrue(info, layout.getLineBottom(last) <= minOf(layout.size.height.toFloat(), visible.height))
    for (line in 0..last) {
        assertFalse(info, layout.isLineEllipsized(line))
        assertTrue(info, layout.getLineLeft(line) >= 0f)
        assertTrue(info, layout.getLineRight(line) <= minOf(layout.size.width.toFloat(), visible.width))
    }
}
