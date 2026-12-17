package io.hydrion.hub.model

import kotlin.test.*

class ChatToolLifecycleTest {
    @Test fun repeatedCallIsClaimedOnceAndABadBatchDoesNotClaimItsNewCalls() {
        val calls = GenerationToolCalls<Int>()
        assertTrue(calls.claim(listOf("first")))
        assertFalse(calls.claim(listOf("new", "first")))
        assertFalse(calls.claim(listOf("new", "new")))
        assertTrue(calls.claim(listOf("new")))
        assertTrue(GenerationToolCalls<Int>().claim(listOf("first")))
    }

    @Test fun receiptsRequireExactIdAndContentAndAmbiguityIsOrderIndependent() {
        val calls = GenerationToolCalls<Int>()
        assertTrue(calls.claim(listOf("first", "second")))
        calls.confirm("first", 0, "same-digest")
        calls.confirm("second", 1, "same-digest")
        val first = "first" to "same-digest"
        val second = "second" to "same-digest"
        val wrong = "first" to "wrong-digest"
        assertEquals(setOf(0), calls.matchingResults(sequenceOf(first, first, "other" to first.second)))
        assertEquals(setOf(1), calls.matchingResults(sequenceOf(first, second, wrong)))
        assertEquals(setOf(1), calls.matchingResults(sequenceOf(wrong, first, second)))
        assertTrue(calls.matchingResults(sequenceOf(first, "first" to null)).isEmpty())
        assertEquals(setOf(0, 1), calls.matchingResults(sequenceOf(first, second)))
        assertFailsWith<IllegalStateException> { calls.confirm("first", 0, "replacement") }
        assertFailsWith<IllegalArgumentException> { calls.confirm("never-claimed", 0, "same-digest") }
        assertTrue(GenerationToolCalls<Int>().matchingResults(sequenceOf(first)).isEmpty())
    }

    @Test fun interruptionOnlyChangesUnfinishedCallsAndWrittenDoesNotMeanAcknowledged() {
        assertEquals(ToolCallState.Incomplete, ToolCallState.Running.afterInterruption())
        assertEquals(ToolCallState.Incomplete, ToolCallState.Requested.afterInterruption())
        for (confirmed in listOf(ToolCallState.Failed, ToolCallState.Completed)) {
            assertEquals(confirmed, confirmed.afterInterruption())
            assertTrue(confirmed.hasConfirmedResult)
        }
        val saved = ToolResultDelivery.Unconfirmed
        assertEquals(saved, saved.afterFollowup(true, false))
        assertEquals(saved, saved.afterFollowup(false, true))
        val acknowledged = saved.afterFollowup(true, true)
        assertEquals(ToolResultDelivery.Acknowledged, acknowledged)
        assertEquals(acknowledged, acknowledged.afterFollowup(false, false))
    }
}
