package io.hydrion.hub.timeline

import android.os.Looper
import android.view.ViewGroup
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.input.TextFieldValue
import io.hydrion.hub.MainActivity
import io.hydrion.hub.model.*
import io.hydrion.hub.timeline.preview.ChatTimelinePage
import io.hydrion.hub.timeline.preview.page
import io.hydrion.hub.timeline.preview.timelineInputLabel
import io.hydrion.hub.ui.LocalThreadPageSearch
import io.hydrion.hub.ui.ThreadPageSearch
import io.hydrion.hub.ui.chrome.ConversationTimeline
import io.hydrion.hub.ui.theme.HydrionTheme
import java.time.ZoneOffset
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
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
@Config(sdk = [35], qualifiers = "en-rUS-w393dp-h915dp-night-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class StickerTimelineTest {
    @get:Rule val screen = createAndroidComposeRule<MainActivity>()
    @get:Rule val files = TemporaryFolder()
    private val webp = "UklGRjQAAABXRUJQVlA4ICgAAACQAQCdASoCAAIAAgA0JZgCdLoAA5gA/u8VB9qYJIzC390X2oq3YAAA"
    private val moon = MessageSticker(newId(), newId(), "02-017", "🌙", webp)
    private val plain = MessageSticker(newId(), newId(), "01-007", "", webp)
    private val prompt = Message(role = Role.User, stickers = listOf(moon, plain, moon.copy(id = newId())))
    private val label = "🌙 02-017 · 01-007 · 🌙 02-017"
    private val reply = prompt.pendingReply({ 42 }) { null }.copy(status = Generation.Completed, text = "Ready")
    private val chat = Conversation(messages = listOf(prompt, reply))

    @Test fun ordinaryTimelineFollowsTheVisibleVersionAndKeepsTextAndAttachmentPrecedence() {
        val pictures = listOf(Attachment("a", "First"), Attachment("b", "Second"))
        assertEquals("First", prompt.copy(attachments = pictures).timelineInputLabel())
        assertEquals("Input", prompt.copy(text = "Input", attachments = pictures).timelineInputLabel())
        val current = mutableStateOf(chat.appendEdit(prompt, "Reworded", 60))
        val inbox = AskUserInbox({ chat.id }) { false }
        val search = ThreadPageSearch(TextFieldValue("01-007"))
        screen.runOnIdle { screen.activity.findViewById<ViewGroup>(android.R.id.content).removeAllViews() }
        screen.setContent { HydrionTheme { CompositionLocalProvider(LocalThreadPageSearch provides search) {
            ConversationTimeline(current.value, null, inbox)
        } } }
        screen.onNodeWithText("Reworded", useUnmergedTree = true).assertIsDisplayed()
        screen.runOnIdle {
            assertTrue(search.matches.isEmpty())
            current.value = current.value.withVersion(prompt.id, 0)
        }
        screen.onNodeWithText(label, useUnmergedTree = true).assertIsDisplayed()
        screen.runOnIdle { assertEquals(prompt.id + ":heading", search.matches.single().id) }
    }

    @Test fun recordedVersionIsSearchableAfterReopenAndLocalForkKeepsTheOriginalCodes() {
        val store = ThreadChatStore(files.newFolder())
        val edited = chat.appendEdit(prompt, "Reworded", 60)
        val revised = edited.messages.first()
        val retry = reply.copy(sourceId = newId(), promptSourceId = revised.sourceId, prompt = revised.text)
        val selected = edited.appendVersion(reply, retry)
        val fork = chat.copyThrough(1, "Branch", 70, keepVersions = false)
        store.stageFork(fork)
        assertTrue(store.write(HistoryChanges().full(SavedWorkspace(history = listOf(selected, fork)))))
        val cold = ThreadChatStore(store.root)
        val resources = screen.activity.resources
        runBlocking {
            for ((input, output) in listOf(prompt to reply, revised to retry)) {
                val dispatch = ChatDispatch(store, chat.id, output) { true }
                dispatch.inputs = listOf(input)
                dispatch.beforeWrite(local = true)
                dispatch.finish(Outcome.COMPLETED)
            }
            val card = cold.page(chat.id, null, Long.MAX_VALUE, resources, ZoneOffset.UTC).cards.single()
            assertEquals("Reworded", card.labels.heading)
            val original = card.labels.lines.single { it.id == "source:" + prompt.sourceId }
            assertEquals(label, original.body)
            assertEquals(label, original.summary)
            assertEquals(label, cold.page(fork.id, null, Long.MAX_VALUE, resources, ZoneOffset.UTC).cards.single().labels.heading)
        }
        val search = ThreadPageSearch(TextFieldValue("02-017"))
        screen.runOnIdle { screen.activity.findViewById<ViewGroup>(android.R.id.content).removeAllViews() }
        screen.setContent { HydrionTheme { CompositionLocalProvider(LocalThreadPageSearch provides search) {
            ChatTimelinePage(cold, chat.id, cold.revision)
        } } }
        screen.waitUntil(15_000) {
            shadowOf(Looper.getMainLooper()).idle()
            search.current?.id == "source:" + prompt.sourceId
        }
        screen.onNodeWithText(label, useUnmergedTree = true).assertIsDisplayed()
        screen.runOnIdle {
            assertEquals(prompt.chatTurnId(), search.current?.turn)
            assertTrue(search.items.none { it.text.contains(webp) || it.text.contains(moon.stickerId) })
        }
    }
}
