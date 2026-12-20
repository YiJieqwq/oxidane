package io.hydrion.hub.ui.messages

import android.view.ViewGroup
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontFamily
import io.hydrion.hub.MainActivity
import io.hydrion.hub.model.*
import io.hydrion.hub.ui.theme.HydrionTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w393dp-h915dp-night-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AssistantStickersTest {
    @get:Rule val screen = createAndroidComposeRule<MainActivity>()
    private val item = MessageSticker("12345678-0000-4000-8000-000000000001", "12345678-0000-4000-8000-000000000002",
        "01-001", "🌙", "UklGRjQAAABXRUJQVlA4ICgAAACQAQCdASoCAAIAAgA0JZgCdLoAA5gA/u8VB9qYJIzC390X2oq3YAAA")
    private val tag = "message-sticker-01-001"
    private val marker = "[sticker:01-001]"

    private fun layout(text: String): TextLayoutResult {
        val results = mutableListOf<TextLayoutResult>()
        screen.onNodeWithText(text, useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(results)) }
        return results.single().also { assertEquals(text, it.layoutInput.text.text) }
    }

    @Test fun textSharePreservesStickerOnlyUsersAndDoesNotExposePrivateDataOrRepeatAssistantMarkers() {
        val prompt = Message(role = Role.User, text = "", stickers = listOf(item))
        val answer = Message(role = Role.Assistant, text = "OK $marker", stickers = listOf(item))
        assertEquals(marker, prompt.stickerInputText())
        assertEquals("You\n$marker\n\nAI\nOK $marker", shareableText(listOf(prompt, answer), "You", "AI"))
        val mixed = prompt.copy(text = "Hello")
        assertEquals("You\nHello\n$marker", shareableText(listOf(mixed), "You", "AI"))
        assertNull(shareableText(listOf(prompt.copy(text = "中".repeat(24_000))), "You", "AI"))
    }

    @Test fun replyKeepsOriginalStepOffsetsAndSelectableTextAndOnlyBindsMappedProse() {
        val first = "Left **$marker** `$marker` [sticker:99-999]"
        val last = "> Right $marker\r\n\r\n~~~txt\r\n$marker\r\n~~~"
        val msg = Message(role = Role.Assistant, text = first + last, stickers = listOf(item),
            toolCalls = listOf(ReplyToolCall("sample_tool", ToolCallState.Completed, first.length, slot = 1)),
            replySteps = listOf(ReplyStep.Tool(1, 200)))
        val reply = mutableStateOf(msg)
        screen.runOnIdle { screen.activity.findViewById<ViewGroup>(android.R.id.content).removeAllViews() }
        screen.setContent { HydrionTheme { Column { ReplyTimeline(reply.value, "Left") } } }
        val left = "Left $marker $marker [sticker:99-999]"
        val source = layout(left).layoutInput
        assertEquals(listOf(left.indexOf(marker)), source.placeholders.map { it.start })
        assertTrue(source.text.spanStyles.any { it.item.fontFamily == FontFamily.Monospace && it.start == left.lastIndexOf(marker) })
        assertEquals(1, layout("Right $marker").placeholderRects.size)
        assertTrue(layout(marker).placeholderRects.isEmpty())
        screen.onAllNodesWithTag(tag, useUnmergedTree = true).assertCountEquals(2)
        screen.onNodeWithTag("message-tool-chain", useUnmergedTree = true).assertExists()
        assertEquals(first + last, reply.value.text)
        screen.runOnIdle { reply.value = msg.copy(stickers = emptyList()) }
        screen.onAllNodesWithTag(tag, useUnmergedTree = true).assertCountEquals(0)
        assertTrue(layout(left).placeholderRects.isEmpty())
        val conflict = item.copy(id = "12345678-0000-4000-8000-000000000003", stickerId = "12345678-0000-4000-8000-000000000004")
        screen.runOnIdle { reply.value = msg.copy(stickers = listOf(item, conflict)) }
        assertTrue(layout(left).placeholderRects.isEmpty())
    }

    @Test fun listHeadingInlineFormulaAndTableKeepIndependentOffsets() {
        val source = "# Header $marker\r\n-  First $marker\r\n- Second $marker\r\n\r\n" +
            "Text \\(x\\) $marker\r\n\r\n| One | Two |\r\n| --- | --- |\r\n| \\(y\\) | Cell $marker |"
        val fragments = requireNotNull(richMessagePlan(listOf(ReplyBlock.Body(source)))).bodies.getValue(0)
        val runs = AssistantStickers.bind(source, listOf(item))
        screen.runOnIdle { screen.activity.findViewById<ViewGroup>(android.R.id.content).removeAllViews() }
        screen.setContent { HydrionTheme { MarkdownBody(source, "", Modifier, chat = true, fragments = fragments, stickers = runs) } }
        for (prefix in listOf("Header", "First", "Second", "Text \\(x\\)", "Cell")) {
            assertEquals(listOf(prefix.length + 1), layout("$prefix $marker").layoutInput.placeholders.map { it.start })
        }
        screen.onAllNodesWithTag(tag, useUnmergedTree = true).assertCountEquals(5)
    }

    @Test fun repeatedCodeUsesOneSnapshotAndOneBudgetAcrossTheEntireReply() {
        val section = "[sticker:99-999]" + marker.repeat(24)
        val body = "$section\n\nAfter $marker $marker"
        val msg = Message(role = Role.Assistant, text = body, stickers = listOf(item))
        screen.runOnIdle { screen.activity.findViewById<ViewGroup>(android.R.id.content).removeAllViews() }
        screen.setContent { HydrionTheme { Column { ReplyTimeline(msg, "") } } }
        assertEquals(24, layout(section).placeholderRects.size)
        assertEquals(listOf(6), layout("After $marker $marker").layoutInput.placeholders.map { it.start })
    }

    @Test fun streamedSuffixAndCodeClosureKeepTheFirstStickerAndFinalText() {
        val reply = mutableStateOf(Message(role = Role.Assistant, text = marker, status = Generation.Generating, stickers = listOf(item)))
        screen.runOnIdle { screen.activity.findViewById<ViewGroup>(android.R.id.content).removeAllViews() }
        screen.setContent { HydrionTheme { Column { ReplyTimeline(reply.value, "") } } }
        assertEquals(1, layout(marker).placeholderRects.size)
        for (suffix in listOf(" and", " and more", " and more `$marker`")) {
            screen.runOnIdle { reply.value = reply.value.copy(text = marker + suffix) }
            assertEquals(1, layout(marker + suffix.replace("`", "")).placeholderRects.size)
        }
        val final = "$marker and more $marker"
        screen.runOnIdle { reply.value = Message(role = Role.Assistant, text = final, stickers = listOf(item)) }
        assertEquals(2, layout(final).placeholderRects.size)
    }
}
