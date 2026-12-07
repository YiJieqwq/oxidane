package io.hydrion.hub.model

import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlin.test.*

class ToolReplyRoundsTest {
    private val name = "fixture-tool"
    private val empty = Message(id = "reply", role = Role.Assistant, status = Generation.Generating)
    private fun invalid(reason: ToolRoundFailure): Nothing = error(reason.name)

    @Test fun successiveRequestsKeepDisplaySlotsOffsetsAndOnlyAcknowledgeIncludedAnswers() = runBlocking {
        val rounds = mutableListOf<Int>()
        val saved = mutableListOf<Message>()
        val messages = toolReplyRounds(1, name, 3, ::invalid) { number, calls ->
            rounds += number
            val slot = if (number == 1) 2 else 0
            val id = "call-$number"
            val inputs = when (number) {
                2 -> listOf("call-1" to "digest-1")
                3 -> listOf("call-2" to "different")
                else -> emptyList()
            }
            val slots = calls.matchingResults(inputs.asSequence())
            val complete = if (number < 3) {
                assertTrue(calls.claim(listOf(id)))
                empty.copy(status = Generation.Completed, text = if (number == 1) "A😀" else "B",
                    thought = "t", toolCalls = listOf(ReplyToolCall(name, ToolCallState.Requested, 1, slot = slot)),
                    replySteps = listOf(ReplyStep.Thought(0, 0, 0, 1, 10), ReplyStep.Tool(slot, 5)))
            } else empty.copy(status = Generation.Completed, text = "C")
            ToolExchange(flowOf(empty, complete), slots, hasCalls = { number < 3 }) { answers ->
                val absolute = answers.start(slot)
                saved += answers.submitted(absolute, "display-$number")
                answers.confirm(id, absolute, "digest-$number")
                number + 1
            }
        }.toList()
        assertEquals(listOf(1, 2, 3), rounds)
        assertEquals(listOf(2, 3), saved.map { it.toolCalls.last().slot })
        // The first follow-up starts by yielding a local, empty Generating row.
        val firstReceipt = messages.indexOfFirst { it.toolCalls.singleOrNull()?.result == "display-1" }
        assertTrue(firstReceipt >= 0)
        assertEquals(ToolResultDelivery.Unconfirmed, messages[firstReceipt + 1].toolCalls.single().delivery)
        assertEquals(ToolResultDelivery.Acknowledged, saved[1].toolCalls.first().delivery)
        val final = messages.last()
        assertEquals(listOf(Generation.Completed), messages.map { it.status }.filterNot { it.isActive })
        assertEquals("A😀BC", final.text)
        assertEquals("tt", final.thought)
        assertEquals(listOf(1, 4), final.toolCalls.map { it.bodyOffset })
        assertEquals(listOf(ToolResultDelivery.Acknowledged, ToolResultDelivery.Unconfirmed), final.toolCalls.map { it.delivery })
        assertEquals(listOf(ReplyStep.Thought(0, 0, 0, 1, 10), ReplyStep.Tool(2, 5),
            ReplyStep.Thought(1, 3, 1, 2, 10), ReplyStep.Tool(3, 5)), final.replySteps)
    }

    @Test fun cancellingThePendingCallAndExhaustingTheBudgetDoNotDispatchAgain() = runBlocking {
        val proposed = empty.copy(status = Generation.Completed, toolCalls = listOf(
            ReplyToolCall(name, ToolCallState.Requested, slot = 0)))
        var sends = 0
        var prompts = 0
        fun run(limit: Int) = toolReplyRounds(1, name, limit, ::invalid) { _, calls ->
            sends++
            assertTrue(calls.claim(listOf("proposal")))
            ToolExchange(flowOf(proposed), emptySet(), hasCalls = { true }) { answers ->
                answers.start(0)
                prompts++
                null
            }
        }
        val cancelled = run(2).toList()
        assertEquals(listOf(ToolCallState.Requested, ToolCallState.Running, ToolCallState.Incomplete),
            cancelled.map { it.toolCalls.single().state })
        assertEquals(Generation.Stopped, cancelled.last().status)
        assertNull(cancelled.last().toolCalls.single().delivery)
        assertEquals(1, sends)
        assertEquals("RequestLimit", assertFailsWith<IllegalStateException> { run(1).toList() }.message)
        assertEquals(2, sends)
        assertEquals(1, prompts)
    }
}
