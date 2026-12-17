package io.hydrion.hub.timeline

import io.hydrion.hub.model.ToolResultDelivery
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RequestWriteSnapshotTest {
    private val first = EventHead(
        seq = 10, id = "write-a", kind = FactKind.TOOL_RESULTS_WRITTEN, turn = "turn", generation = "reply",
        parent = "request-a", number = null, observedAtMs = 100, origin = Origin.CLIENT,
        clockRun = null, elapsedMs = null, subject = null, outcome = null, endedAtMs = null,
    )
    private val acknowledged = ToolResultDelivery.Acknowledged

    @Test fun onlyReceiptsAlreadyVisibleForThisGenerationContributeSlots() {
        val next = first.copy(seq = 20, id = "write-ab", parent = "request-ab")
        val other = first.copy(seq = 8, id = "other-write", generation = "other", parent = "other-request")
        val events = mutableListOf(other, first)
        fun snapshot(at: Long) = RequestWriteSnapshot.at(at, events, { it }) { event ->
            check(event.seq <= at)
            when (event.id) {
                "write-a" -> setOf(0)
                "write-ab" -> setOf(0, 1)
                "other-write" -> setOf(1)
                else -> error("Unexpected receipt")
            }
        }
        val old = snapshot(10)
        events.add(next)
        events.add(next)
        val latest = snapshot(20)
        assertTrue(latest.wasToolResultWritten("reply", 0, null))
        assertTrue(latest.wasToolResultWritten("reply", 1, ToolResultDelivery.Unconfirmed))
        assertFalse(snapshot(9).wasToolResultWritten("reply", 0, acknowledged))
        for (view in listOf(old, snapshot(10), snapshot(19))) {
            assertTrue(view.wasToolResultWritten("reply", 0, null))
            assertFalse(view.wasToolResultWritten("reply", 1, acknowledged))
            assertTrue(view.wasToolResultWritten("other", 1, null))
        }
    }

    @Test fun aPlainWriteHasItsOwnRequestBoundaryAndConfirmsNoToolSlots() {
        val plain = first.copy(kind = FactKind.REQUEST_WRITTEN, id = "plain-write", parent = "plain")
        val tool = first.copy(seq = 20, kind = FactKind.REQUEST_WRITTEN, parent = "follow-up")
        val end = first.copy(seq = 25, kind = FactKind.ENTITY_END, id = "end", parent = "reply")
        fun at(seq: Long) = RequestWriteSnapshot.at(seq, listOf(plain, tool, end), { it }) {
            if (it == plain) emptySet() else setOf(0)
        }
        assertFalse(at(9).wasRequestWritten("plain"))
        assertTrue(at(10).wasRequestWritten("plain"))
        assertFalse(at(19).wasRequestWritten("follow-up"))
        assertFalse(at(19).wasToolResultWritten("reply", 0, acknowledged))
        assertTrue(at(20).wasRequestWritten("follow-up"))
        assertTrue(at(20).wasToolResultWritten("reply", 0, null))
        assertFalse(at(25).wasToolResultWritten("reply", 1, acknowledged))
    }

    @Test fun queuedResultsBelongToTheirExactRequestsWithoutBecomingWrites() {
        val queued = first.copy(kind = FactKind.REQUEST_ENQUEUED)
        val later = queued.copy(seq = 20, parent = "request-b")
        val end = first.copy(seq = 30, kind = FactKind.ENTITY_END, parent = "reply")
        fun at(seq: Long) = RequestWriteSnapshot.at(seq, listOf(queued, later, end), { it }) {
            if (it == queued) emptySet() else setOf(0)
        }
        assertNull(at(9).enqueuedSlots("request-a"))
        assertEquals(emptySet(), at(10).enqueuedSlots("request-a"))
        assertNull(at(19).enqueuedSlots("request-b"))
        assertEquals(setOf(0), at(20).enqueuedSlots("request-b"))
        assertEquals(emptySet(), at(30).enqueuedSlots("request-a"))
        assertTrue(at(30).wasToolResultEnqueued("reply", 0))
        assertFalse(at(19).wasToolResultEnqueued("reply", 0))
        assertFalse(at(30).wasToolResultEnqueued("other", 0))
        assertFalse(at(30).wasRequestWritten("request-b"))
        assertFalse(at(30).wasToolResultWritten("reply", 0, acknowledged))
    }

    @Test fun aTerminalRequiresAnExplicitFrameAndOnlyPersistsRecognisedReasons() {
        assertNull(ProviderResponseEnd.fromFrame("error", "failed", "max_output_tokens"))
        val statuses = listOf("completed", "failed", "incomplete")
        for (type in statuses) for (declared in statuses) if (type != declared) {
            assertNull(ProviderResponseEnd.fromFrame("response.$type", declared, "content_filter"))
        }
        assertEquals(ProviderResponseEnd(ProviderResult.FAILED),
            ProviderResponseEnd.fromFrame("response.failed", null, "max_output_tokens"))
        val incomplete = ProviderResponseEnd(ProviderResult.INCOMPLETE)
        assertEquals(incomplete, ProviderResponseEnd.fromFrame("response.incomplete", null, null))
        assertEquals(incomplete, ProviderResponseEnd.fromFrame("response.incomplete", null, "private provider text"))
        assertEquals(incomplete.copy(reason = "content_filter"),
            ProviderResponseEnd.fromFrame("response.incomplete", "incomplete", "content_filter"))
    }

    @Test fun legacyAcknowledgementRequiresAVisibleEndForItsGenerationAndNoMeasuredReceipt() {
        val attemptEnd = first.copy(seq = 15, kind = FactKind.ENTITY_END, id = "end-attempt", parent = "attempt-a")
        val replyEnd = attemptEnd.copy(seq = 16, id = "end-reply", parent = "reply")
        val ends = listOf(attemptEnd, replyEnd)
        fun snapshot(at: Long, events: List<EventHead>) = RequestWriteSnapshot.at(at, events, { it }) { event ->
            check(event == first && event.seq <= at)
            setOf(0)
        }
        assertFalse(snapshot(15, ends).wasToolResultWritten("reply", 1, acknowledged))
        val legacy = snapshot(16, ends)
        assertTrue(legacy.wasToolResultWritten("reply", 1, acknowledged))
        assertFalse(legacy.wasToolResultWritten("reply", 1, ToolResultDelivery.Unconfirmed))
        assertFalse(legacy.wasToolResultWritten("reply", 1, null))
        assertFalse(snapshot(16, listOf(first) + ends).wasToolResultWritten("reply", 1, acknowledged))
    }
}
