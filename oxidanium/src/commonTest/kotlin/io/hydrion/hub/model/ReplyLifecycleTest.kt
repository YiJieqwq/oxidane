package io.hydrion.hub.model

import io.hydrion.hub.timeline.Outcome
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ReplyLifecycleTest {
    @Test fun reportedStatusesKeepTheirChatAndTimelineMeanings() {
        val reports = mapOf(
            Generation.Sending to ReplyUpdate.Sending,
            Generation.Generating to ReplyUpdate.Streaming,
            Generation.Completed to ReplyUpdate.Completed,
            Generation.Stopped to ReplyUpdate.Stopped,
            Generation.Error to ReplyUpdate.Failed,
        )
        assertEquals(reports.keys, Generation.entries.toSet())
        assertEquals(setOf(Generation.Sending, Generation.Generating), Generation.entries.filter { it.isActive }.toSet())
        for ((status, update) in reports) {
            assertEquals(update, ReplyUpdate.reported(status))
            assertEquals(status, update.status)
        }
        assertNull(ReplyUpdate.Sending.outcome)
        assertNull(ReplyUpdate.Streaming.outcome)
        assertEquals(Outcome.COMPLETED, ReplyUpdate.Completed.outcome)
        assertEquals(Outcome.CANCELLED, ReplyUpdate.Stopped.outcome)
        assertEquals(Outcome.FAILED, ReplyUpdate.Failed.outcome)
        assertEquals(Generation.Error, ReplyUpdate.TransportInterrupted.status)
        assertEquals(Generation.Stopped, ReplyUpdate.ProcessInterrupted.status)
        assertEquals(Outcome.INTERRUPTED, ReplyUpdate.TransportInterrupted.outcome)
        assertEquals(Outcome.INTERRUPTED, ReplyUpdate.ProcessInterrupted.outcome)
    }

    @Test fun lateReportsCannotRewindStreamingOrReplaceATerminalReply() {
        for (update in ReplyUpdate.entries) {
            assertEquals(update, update.after(Generation.Sending))
            val afterStreaming = if (update == ReplyUpdate.Sending) ReplyUpdate.Streaming else update
            assertEquals(afterStreaming, update.after(Generation.Generating))
            for (closed in listOf(Generation.Completed, Generation.Stopped, Generation.Error)) {
                assertNull(update.after(closed), "$update after $closed")
            }
        }
    }

    @Test fun previousProcessRequestsCanRecoverActiveOrStoppedReplies() {
        for (delivery in listOf("local", "written", "unconfirmed")) {
            val previous = RecordedRequest("previous", delivery)
            for (state in listOf(Generation.Sending, Generation.Generating, Generation.Stopped)) {
                assertEquals(ReplyUpdate.ProcessInterrupted, state.recoverOrphan("current", sequenceOf(previous)))
            }
            for (closed in listOf(Generation.Completed, Generation.Error)) {
                assertNull(closed.recoverOrphan("current", sequenceOf(previous)))
            }
        }
    }

    @Test fun currentProcessEvidenceVetoesRecoveryInEitherOrder() {
        val previous = RecordedRequest("previous", "written")
        for (delivery in listOf("local", "written", "unconfirmed")) {
            val current = RecordedRequest("current", delivery)
            for (rows in listOf(listOf(previous, current), listOf(current, previous))) {
                assertNull(Generation.Generating.recoverOrphan("current", rows.asSequence()))
            }
        }
    }

    @Test fun missingOrUnrecognizedEvidenceIsIgnored() {
        val state = Generation.Generating
        val unknown = listOf(RecordedRequest(null, "written"), RecordedRequest("", "local"),
            RecordedRequest("previous", null), RecordedRequest("previous", "unknown"), RecordedRequest("current", "unknown"))
        assertNull(state.recoverOrphan("current", emptySequence()))
        assertNull(state.recoverOrphan("current", unknown.asSequence()))
        assertNull(state.recoverOrphan("current", sequenceOf(RecordedRequest("current", "written"))))
        val previous = RecordedRequest("previous", "unconfirmed")
        for (rows in listOf(unknown + previous, listOf(previous) + unknown)) {
            assertEquals(ReplyUpdate.ProcessInterrupted, state.recoverOrphan("current", rows.asSequence()))
        }
    }
}
