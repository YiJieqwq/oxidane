package io.hydrion.hub.ui.messages

import io.hydrion.hub.model.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatVisibleRowsTest {
    @Test fun visibleRetryMatchesTheConversationAcrossContextBoundaries() {
        val rows = listOf(
            Message("orphan", Role.Assistant, replyTo = "missing"),
            Message("q1", Role.User),
            Message("a1", Role.Assistant, replyTo = "q1"),
            Message("q2", Role.User),
            Message("late", Role.Assistant, replyTo = "q1"),
            Message("continued", Role.Assistant, replyTo = "q1", continuesAssistant = true),
            Message("missing", Role.Assistant, replyTo = "q3"),
        )
        for (anchor in rows.map { it.id } + listOf(null, "absent")) {
            val chat = Conversation(messages = rows, contextStart = anchor)
            rows.forEachIndexed { index, msg ->
                val expected = chat.canRetryChatMessage(msg)
                assertEquals(expected, chat.canRetryVisibleMessage(msg, index))
                assertEquals(expected, chat.canRetryVisibleMessage(msg, -1))
                assertEquals(expected, chat.canRetryVisibleMessage(msg, index + 1))
            }
        }
    }

    @Test fun promptAndAdjacentReplyOnlyReadTheirOwnPair() {
        val prompt = Message("q", Role.User)
        val reply = Message("a", Role.Assistant, replyTo = prompt.id)
        val rows = object : AbstractList<Message>() {
            override val size = 10_000
            override fun get(index: Int) = when (index) {
                size - 2 -> prompt
                size - 1 -> reply
                else -> error("Unrelated row read at $index")
            }
        }
        val chat = Conversation(messages = rows)
        assertTrue(chat.canRetryVisibleMessage(prompt, rows.size - 2))
        assertTrue(chat.canRetryVisibleMessage(reply, rows.size - 1))
    }
}
