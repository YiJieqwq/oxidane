package io.hydrion.hub.model

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TimelineEditTest {
    private val original = Message(id = "a", role = Role.Assistant, text = "A👩‍🚀e\u0301B")
    private val call = ReplyToolCall("review", ToolCallState.Completed, arguments = "{}", result = "fixture",
        slot = 0, delivery = ToolResultDelivery.Acknowledged)
    private fun target(m: Message) = TimelineTarget("chat", "instance", m, null)

    @Test fun textOffsetsCannotBreakGraphemesOrChangeSurroundingText() {
        val item = target(original)
        assertEquals("A一e\u0301B", item.preview(1, 6, "一"))
        for (offset in listOf(2, 3, 4, 5, 7)) assertNull(item.preview(0, offset, "bad"))
        for ((start, end) in listOf(-1 to 2, 0 to 0, 4 to 2, 0 to 10)) assertNull(item.preview(start, end, "bad"))
        assertNull(item.preview(0, 1, "  "))
        assertNull(item.preview(0, 1, "A"))
    }

    @Test fun toolsRemainPairedAndUnconfirmedResultsStayOutOfTheEditor() {
        val paired = original.copy(toolCalls = listOf(call), replySteps = listOf(ReplyStep.Tool(0)))
        assertEquals("Summary", target(paired).preview(0, paired.text.length, "Summary"))
        assertNull(target(paired).preview(0, 1, "bad"))
        val invalid = listOf(call.copy(slot = null), call.copy(slot = -1), call.copy(result = null),
            call.copy(arguments = null), call.copy(delivery = null), call.copy(delivery = ToolResultDelivery.Unconfirmed)) +
            ToolCallState.entries.filter { it != ToolCallState.Completed }.map { call.copy(state = it) }
        for (bad in invalid) assertFalse(paired.copy(toolCalls = listOf(bad)).canEditTimeline())
        assertFalse(paired.copy(toolCalls = listOf(call, call)).canEditTimeline())
        assertFalse(paired.copy(toolCalls = emptyList()).canEditTimeline())
    }

    @Test fun wrongInstanceActiveThreadAndChangedVersionsRejectStaleProposals() {
        val chat = Conversation(id = "chat", messages = listOf(original))
        val draft = target(original)
        assertTrue(draft.matches(chat, "instance"))
        assertFalse(draft.matches(chat, "replacement"))
        assertFalse(draft.matches(chat.copy(id = "other"), "instance"))
        assertFalse(draft.matches(chat.copy(archived = true), "instance"))
        assertFalse(draft.matches(chat.copy(mode = Mode.Image), "instance"))
        assertFalse(draft.matches(chat.copy(messages = listOf(original, Message(role = Role.Assistant,
            status = Generation.Generating))), "instance"))
        val next = chat.appendEdit(original, "Other", 42)
        assertFalse(draft.matches(next, "instance"))
        assertFalse(draft.matches(next.withVersion(original.id, 0), "instance"))
        assertFalse(draft.matches(chat.copy(messages = listOf(original, original)), "instance"))
    }

    @Test fun noUserInputUnfinishedResultOrNonTextMessageCanBeRevisedHere() {
        val protected = listOf(original.copy(role = Role.User), original.copy(text = ""), original.copy(error = "x"),
            original.copy(imageKeys = listOf("synthetic")), original.copy(tool = "other")) +
            Generation.entries.filter { it != Generation.Completed }.map { original.copy(status = it) }
        for (message in protected) assertFalse(message.canEditTimeline())
    }
}
