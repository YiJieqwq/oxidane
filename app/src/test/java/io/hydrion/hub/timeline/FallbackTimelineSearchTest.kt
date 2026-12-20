package io.hydrion.hub.timeline

import android.view.ViewGroup
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.text.input.TextFieldValue
import io.hydrion.hub.MainActivity
import io.hydrion.hub.model.AskUserInbox
import io.hydrion.hub.model.Attachment
import io.hydrion.hub.model.Conversation
import io.hydrion.hub.model.Generation
import io.hydrion.hub.model.Message
import io.hydrion.hub.model.ReplyStep
import io.hydrion.hub.model.ReplyToolCall
import io.hydrion.hub.model.Role
import io.hydrion.hub.model.ToolCallState
import io.hydrion.hub.timeline.query.QueryProblem
import io.hydrion.hub.ui.LocalThreadPageSearch
import io.hydrion.hub.ui.ThreadPageSearch
import io.hydrion.hub.ui.chrome.ConversationTimeline
import io.hydrion.hub.ui.theme.HydrionTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w320dp-h640dp-night-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FallbackTimelineSearchTest {
    @get:Rule val screen = createAndroidComposeRule<MainActivity>()
    private val search = ThreadPageSearch()

    private fun show(chat: Conversation) {
        val inbox = AskUserInbox({ chat.id }) { false }
        screen.runOnIdle { screen.activity.findViewById<ViewGroup>(android.R.id.content).removeAllViews() }
        screen.setContent {
            HydrionTheme {
                CompositionLocalProvider(LocalThreadPageSearch provides search) {
                    ConversationTimeline(chat, null, inbox)
                }
            }
        }
    }

    private fun expect(input: String, vararg targets: String) {
        search.edit(TextFieldValue(input))
        assertNull(input, search.problem)
        assertEquals(input, targets.toList(), search.matches.map { it.id })
    }

    @Test fun onlyTurnsHaveOrdinalsAndAssistantContinuationsKeepTheSameTurn() {
        val chat = Conversation(messages = listOf(
            Message("u", Role.User, "Probe", createdAt = 10),
            Message("a", Role.Assistant, "Probe response", createdAt = 20),
            Message("b", Role.Assistant, "Followup", status = Generation.Stopped, createdAt = 30),
            Message("v", Role.User, "Second", createdAt = 40),
        ))
        show(chat)
        screen.runOnIdle {
            assertEquals(2, search.totalTurns)
            assertEquals(chat.id, search.scopeThread)
            assertEquals(listOf("u:heading", "a:body:0", "b:body:0", "v:heading"), search.items.map { it.id })
            assertTrue(search.items.all { it.record == null })
            expect("probe", "u:heading", "a:body:0")
            expect("keyword:probe sort:time-desc", "a:body:0", "u:heading")
            expect("probe sort:time-asc", "u:heading", "a:body:0")
            expect("1")
            expect("keyword:2")
            expect("keyword:2 OR from:assistant", "a:body:0", "b:body:0")
            expect("is:turn id:2", "v:heading")
            expect("is:turn OR from:user", "u:heading", "v:heading")
            expect("thread:${chat.id} is:item from:user type:text turn:1", "u:heading")
            expect("turn:1 from:assistant type:text", "a:body:0", "b:body:0")
            expect("is:item state:stopped", "b:body:0")
            expect("is:item id:1")
            expect("is:event OR is:generation OR is:attempt")
            expect("is:turn sort:time-desc", "v:heading", "u:heading")
            search.edit(TextFieldValue("thread:00000000-0000-0000-0000-000000000000 is:turn"))
            assertEquals(QueryProblem.SCOPE, search.problem)
            assertTrue(search.matches.isEmpty())
        }
    }

    @Test fun outputExitTargetsTheVisibleCallWithoutIndexingHiddenDataOrDuplicatingMatches() {
        val calls = listOf(
            ReplyToolCall("shell", ToolCallState.Completed, bodyOffset = 6, slot = 7,
                arguments = """{"command":"echo marker","extra":"SecretArg"}""",
                result = """{"exit_code":-7,"stdout":"SecretResult","code":429}"""),
            ReplyToolCall("read_file", ToolCallState.Failed, bodyOffset = 6, slot = 8,
                result = """{"exitCode":8}"""),
            ReplyToolCall("shell", ToolCallState.Incomplete, bodyOffset = 6, slot = 9),
        )
        val reply = Message("a", Role.Assistant, "BeforeAfter", prompt = "SecretPrompt", thought = "SecretThought",
            toolCalls = calls, replySteps = listOf(ReplyStep.Thought(0, 0, 0, 13),
                ReplyStep.Tool(7), ReplyStep.Tool(8), ReplyStep.Tool(9)))
        show(Conversation(messages = listOf(Message("u", Role.User, "HTTP 429 exit 8"), reply)))
        screen.runOnIdle {
            assertEquals(listOf("u:heading", "a:thought:0", "a:body:0", "a:tool:7", "a:tool:8", "a:tool:9", "a:body:6"),
                search.items.map { it.id })
            expect("shell", "a:tool:7", "a:tool:9")
            expect("marker", "a:tool:7")
            expect("Secret")
            expect("is:item Secret")
            expect("from:assistant type:reasoning", "a:thought:0")
            expect("is:item type:text from:assistant", "a:body:0", "a:body:6")
            expect("type:fc OR type:fco", "a:tool:7", "a:tool:8", "a:tool:9")
            expect("from:tool", "a:tool:7", "a:tool:8")
            expect("type:fc exit:-7")
            expect("code:429 OR exit:8")
            expect("from:tool type:fco exit:-7 state:completed", "a:tool:7")
        }
        screen.onNodeWithTag("page-match:a:tool:7", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test fun unorderedLegacyRepliesDoNotInventPromptsOutputsOrExitCodes() {
        val legacy = Message("old", Role.Assistant, "Legacy", tool = "local", thought = "Private",
            toolCalls = listOf(ReplyToolCall("shell", ToolCallState.Completed, result = """{"exitCode":"9"}""")))
        val image = Message("image", Role.User, attachments = listOf(Attachment("a", "Cover"), Attachment("b", "Private")))
        show(Conversation(messages = listOf(legacy, image)))
        screen.runOnIdle {
            expect("is:turn", "old:heading", "image:heading")
            expect("from:user turn:1")
            expect("from:user type:input Cover", "image:heading")
            expect("Private")
            expect("is:item Private")
            expect("turn:1 from:assistant type:text", "old:body:0")
            expect("type:fc", "old:local", "old:tool:-1")
            expect("from:tool", "old:tool:-1")
            expect("exit:9")
        }
    }
}
