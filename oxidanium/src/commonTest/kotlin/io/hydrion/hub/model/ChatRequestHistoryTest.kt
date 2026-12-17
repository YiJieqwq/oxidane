package io.hydrion.hub.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ChatRequestHistoryTest {
    @Test fun distinguishesFailedPairsFromFailedContinuations() {
        val first = Message(role = Role.User, text = "Question")
        val answer = Message(role = Role.Assistant, text = "Answer", replyTo = first.id)
        val failed = answer.copy(id = "continued", status = Generation.Error, continuesAssistant = true)
        val omitted = first.copy(id = "unanswered")
        val empty = answer.copy(id = "empty", text = "", replyTo = null)
        val next = first.copy(id = "followup")
        assertEquals(listOf(first, answer, next),
            listOf(first, answer, failed, omitted, empty, next).chatRequestHistory())
    }

    @Test fun assistantTailRequiresExplicitContinuationAndUsableText() {
        val stopped = Message(role = Role.Assistant, text = "Partial answer", status = Generation.Stopped)
        assertEquals(listOf(stopped), listOf(stopped).chatRequestHistory(allowAssistantTail = true))
        assertFailsWith<IllegalArgumentException> { listOf(stopped).chatRequestHistory() }
        assertFailsWith<IllegalArgumentException> { listOf(stopped.copy(text = "")).chatRequestHistory(true) }
        assertFailsWith<IllegalArgumentException> { listOf(stopped.copy(status = Generation.Error)).chatRequestHistory(true) }
    }
}
