package io.hydrion.hub.timeline

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ToolResultTest {
    private val confirmation = EventHead(
        seq = 50, id = "result-a", kind = FactKind.TOOL_RESULT, turn = "turn", generation = "generation",
        parent = "execution-a", number = null, observedAtMs = 100, origin = Origin.CLIENT,
        clockRun = null, elapsedMs = null, subject = "confirmed", outcome = "SUCCEEDED", endedAtMs = null,
    )
    private val dispatch = confirmation.copy(
        seq = 51, id = "written-a", kind = FactKind.DISPATCH, parent = "request", subject = null, outcome = null,
    )

    @Test fun aReplayHasOneIdentityForEachWrittenDispatchAndEachConfirmedResult() {
        val retry = dispatch.copy(seq = 52, id = "written-b")
        val failure = confirmation.copy(id = "result-b", parent = "execution-b", outcome = "FAILED")
        val sent = setOf(
            ToolDeliveryKey("result-a", "written-a"), ToolDeliveryKey("result-a", "written-b"),
            ToolDeliveryKey("result-b", "written-b"),
        )
        val first = toolDeliveryKey(confirmation, dispatch, sent::contains)
        val second = toolDeliveryKey(confirmation, retry, sent::contains)
        val other = toolDeliveryKey(failure, retry, sent::contains)
        assertEquals(sent, setOf(first, second, other))
        assertEquals(second, toolDeliveryKey(confirmation, retry, sent::contains))
        assertFailsWith<IllegalArgumentException> { toolDeliveryKey(failure, dispatch, sent::contains) }
    }

    @Test fun deliveryRequiresAMatchingGenerationConfirmedOutcomeAndActualDispatch() {
        val invalid = listOf(
            confirmation.copy(outcome = "UNKNOWN", subject = "unknown") to dispatch,
            confirmation.copy(subject = "confirmed", outcome = "UNKNOWN") to dispatch,
            confirmation.copy(kind = FactKind.TOOL_OUTPUT) to dispatch,
            confirmation to dispatch.copy(kind = FactKind.REQUEST),
            confirmation to dispatch.copy(generation = "another-version"),
            confirmation.copy(generation = null) to dispatch.copy(generation = null),
        )
        for ((result, send) in invalid) {
            assertFailsWith<IllegalArgumentException> {
                toolDeliveryKey(result, send) { error("Invalid facts must not reach the input lookup") }
            }
        }
    }

    @Test fun committedChunksAreReadableBeforeAnExecutionResultIsKnown() {
        val chunks = listOf(OutputChunk(1, OutputChannel.STDOUT, "first"), OutputChunk(2, OutputChannel.STDERR, "second"))
        for (observation in listOf(null, ToolOutcome.UNKNOWN)) {
            val output = recordedToolOutput(chunks, observation, hasResultText = false)
            assertEquals(chunks, output.chunks)
            assertEquals(ToolOutcome.UNKNOWN, output.outcome)
            assertFalse(output.hasFinalOutput)
        }
        assertFalse(recordedToolOutput(chunks, ToolOutcome.UNKNOWN, hasResultText = true).hasFinalOutput)
        assertFalse(recordedToolOutput(chunks, ToolOutcome.SUCCEEDED, hasResultText = false).hasFinalOutput)
        assertTrue(recordedToolOutput(chunks, ToolOutcome.FAILED, hasResultText = true).hasFinalOutput)
    }

    @Test fun provisionalAndConfirmedResultsHaveSeparateSlotsUnderTheExecution() {
        assertEquals("unknown", ToolOutcome.UNKNOWN.resultSubject(hasFinalContent = false))
        assertFailsWith<IllegalArgumentException> { ToolOutcome.UNKNOWN.resultSubject(hasFinalContent = true) }
        assertEquals("confirmed", ToolOutcome.SUCCEEDED.resultSubject(hasFinalContent = true))
        assertEquals("confirmed", ToolOutcome.FAILED.resultSubject(hasFinalContent = false))
    }
}
