package io.hydrion.hub.timeline

import android.os.Looper
import android.view.ViewGroup
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import io.hydrion.hub.MainActivity
import io.hydrion.hub.model.*
import io.hydrion.hub.timeline.preview.ChatTimelinePage
import io.hydrion.hub.timeline.preview.page
import io.hydrion.hub.ui.LocalThreadPageSearch
import io.hydrion.hub.ui.ThreadPageSearch
import io.hydrion.hub.ui.chrome.ConversationTimeline
import io.hydrion.hub.ui.chrome.RailHints
import io.hydrion.hub.ui.messages.TurnTimestamp
import io.hydrion.hub.ui.theme.HydrionTheme
import java.time.LocalDateTime
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w320dp-h640dp-night-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class TurnTimeFormatterTest {
    @get:Rule val screen = createAndroidComposeRule<MainActivity>()
    @get:Rule val files = TemporaryFolder()

    @Test fun englishUsesTheChatClockToSeconds() = compare("Nov 7, 2026, 15:09:03")

    @Test @Config(qualifiers = "zh-rCN-w320dp-h640dp-mdpi")
    fun chineseUsesTheChatClockToSeconds() = compare("2026年11月7日 15:09:03")

    private fun compare(expected: String) {
        val zone = ZoneId.systemDefault()
        val millis = LocalDateTime.of(2026, 11, 7, 15, 9, 3, 654_000_000).atZone(zone).toInstant().toEpochMilli()
        val user = Message(role = Role.User, text = "Anchor", createdAt = millis)
        val answer = Message(role = Role.Assistant, replyTo = user.id, text = "Reply", createdAt = millis + 1000)
        val chat = Conversation(messages = listOf(user, answer))
        val store = ThreadChatStore(files.newFolder())
        assertTrue(store.write(HistoryChanges().full(SavedWorkspace(history = listOf(chat)))))
        runBlocking {
            val dispatch = ChatDispatch(store, chat.id, answer) { true }
            dispatch.inputs = listOf(user)
            dispatch.beforeWrite(local = true)
            dispatch.finish(Outcome.COMPLETED)
            val page = store.page(chat.id, null, Long.MAX_VALUE, screen.activity.resources, zone)
            assertEquals(1, page.totalTurns)
            assertEquals(user.chatTurnId(), page.cards.single().turn.id)
            assertEquals(expected, page.cards.single().labels.stamp)
        }
        val showRecorded = mutableStateOf(false)
        val inbox = AskUserInbox({ chat.id }) { false }
        val search = ThreadPageSearch(TextFieldValue(expected))
        screen.runOnIdle { screen.activity.findViewById<ViewGroup>(android.R.id.content).removeAllViews() }
        screen.setContent {
            HydrionTheme {
                Column(Modifier.fillMaxSize()) {
                    TurnTimestamp(user)
                    RailHints(.5f, millis, emptyList(), zone, Modifier.fillMaxWidth().height(52.dp))
                    CompositionLocalProvider(LocalThreadPageSearch provides search) {
                        if (showRecorded.value) ChatTimelinePage(store, chat.id, store.revision)
                        else ConversationTimeline(chat, null, inbox)
                    }
                }
            }
        }
        screen.onNodeWithTag("turn-time-${user.id}", true).assertIsDisplayed().assertTextEquals(expected)
        screen.onNodeWithTag("timeline-rail-time", true).assertIsDisplayed().assertTextEquals(expected)
        screen.onNodeWithText("#1, $expected", useUnmergedTree = true).assertIsDisplayed()
        screen.runOnIdle {
            assertEquals("${user.id}:heading", search.matches.single().id)
            showRecorded.value = true
        }
        screen.waitUntil(15_000) {
            shadowOf(Looper.getMainLooper()).idle()
            screen.onAllNodesWithTag("preview-card:" + user.chatTurnId(), true).fetchSemanticsNodes().isNotEmpty() &&
                search.current?.id == user.chatTurnId()
        }
        val card = hasAnyAncestor(hasTestTag("preview-card:${user.chatTurnId()}"))
        screen.onNode(card and hasText(expected), useUnmergedTree = true).assertIsDisplayed()
        screen.runOnIdle { assertEquals(user.chatTurnId(), search.matches.single().id) }
    }
}
