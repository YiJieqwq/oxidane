package io.hydrion.hub.model

import io.hydrion.hub.timeline.Outcome
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame

class ReplyGenerationTest {
    private val initial = Message(id = "reply", sourceId = "version-1", role = Role.Assistant,
        status = Generation.Sending, createdAt = 1, replyTo = "question")

    @Test fun oneTransportWriteStreamsReasoningAndTextUntilTheFirstTerminal() = runBlocking {
        val generation = ReplyGeneration("thread", initial)
        val reasoning = initial.copy(status = Generation.Generating, thought = "Checking the sample")
        val body = reasoning.copy(text = "First")
        val complete = body.copy(status = Generation.Completed, text = "First and second")
        val seen = mutableListOf<Message>()
        var writes = 0
        generation.collect(open = {
            flow {
                writes++
                emit(reasoning)
                emit(body)
                emit(complete)
                emit(body.copy(text = "Late partial"))
            }
        }, publish = seen::add)
        assertEquals(1, writes)
        assertEquals(listOf(reasoning, body, complete), seen)
        assertEquals(complete, generation.reply)
        assertEquals(Outcome.COMPLETED, generation.outcome)
        assertNull(generation.stop())
        assertNull(generation.interrupt("Late disconnect"))
    }

    @Test fun stoppingBeforeOpeningSkipsTransportAndMidstreamStopKeepsTheLatestSnapshot() = runBlocking {
        val before = ReplyGeneration("thread", initial)
        assertEquals(Generation.Stopped, before.stop()?.status)
        before.collect(open = { error("A stopped reply opened transport") }, publish = { error("Unexpected reply") })

        val running = ReplyToolCall("Synthetic", ToolCallState.Running, slot = 0)
        val confirmed = ReplyToolCall("Synthetic", ToolCallState.Completed, slot = 1,
            result = "Saved receipt", delivery = ToolResultDelivery.Unconfirmed)
        val partial = initial.copy(status = Generation.Generating, thought = "Observed reasoning", text = "Partial",
            toolCalls = listOf(running, confirmed))
        val active = ReplyGeneration("thread", initial)
        val seen = mutableListOf<Message>()
        val timed = partial.copy(timing = ReplyTiming(null, 20, 50))
        active.collect(open = { flowOf(partial, partial.copy(text = "Late", status = Generation.Completed)) }) {
            seen += it
            active.stop(timed)
        }
        assertEquals(listOf(partial), seen)
        assertEquals(timed.copy(status = Generation.Stopped,
            toolCalls = listOf(running.copy(state = ToolCallState.Incomplete), confirmed)), active.reply)
        assertEquals(Outcome.CANCELLED, active.outcome)
    }

    @Test fun neitherEndOfStreamNorCoroutineCancellationFabricatesAProviderTerminal() = runBlocking {
        val partial = initial.copy(text = "Visible", status = Generation.Generating)
        val eof = ReplyGeneration("thread", initial)
        eof.collect({ flowOf(partial) }) { }
        assertEquals(partial, eof.reply)
        assertNull(eof.outcome)
        eof.collect({ error("Reopening this stream would dispatch twice") }) { }

        val deleted = ReplyGeneration("thread", initial)
        deleted.discard()
        deleted.collect({ error("A discarded revision opened transport") }) { }
        assertNull(deleted.receive(partial))
        assertNull(deleted.interrupt("Late callback"))
        assertNull(deleted.outcome)

        val cancelled = ReplyGeneration("thread", initial)
        val cause = CancellationException("Fixture cancelled")
        val thrown = assertFailsWith<CancellationException> {
            cancelled.collect({ flow { emit(partial); throw cause } }) { }
        }
        assertSame(cause, thrown)
        assertEquals(partial, cancelled.reply)
        assertNull(cancelled.outcome)
    }

    @Test fun stoppingWhileTransportIsBeingPreparedSkipsTheColdRequest() = runBlocking {
        val run = ReplyGeneration("thread", initial)
        val preparing = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        var writes = 0
        val job = launch {
            run.collect(open = {
                preparing.complete(Unit)
                resume.await()
                flow<Message> { writes++ }
            }) { error("Unexpected reply") }
        }
        preparing.await()
        run.stop()
        resume.complete(Unit)
        job.join()
        assertEquals(0, writes)
        assertEquals(Outcome.CANCELLED, run.outcome)
    }

    @Test fun reportedFailureAndTransportInterruptionRetainDifferentOutcomes() = runBlocking {
        val reported = ReplyGeneration("thread", initial)
        val failed = initial.copy(status = Generation.Error, error = "Model reported failure")
        reported.collect({ flowOf(failed) }) { }
        assertEquals(failed, reported.reply)
        assertEquals(Outcome.FAILED, reported.outcome)

        val interrupted = ReplyGeneration("thread", initial)
        val pending = ReplyToolCall("Synthetic", ToolCallState.Requested, slot = 0)
        val partial = initial.copy(status = Generation.Generating, thought = "Reasoning", text = "Visible prefix",
            toolCalls = listOf(pending))
        val cause = IOException("Fixture disconnect")
        val thrown = assertFailsWith<IOException> {
            interrupted.collect({ flow { emit(partial); throw cause } }) { }
        }
        assertSame(cause, thrown)
        assertNull(interrupted.outcome)
        val stopped = partial.copy(status = Generation.Error, error = "Connection interrupted",
            toolCalls = listOf(pending.copy(state = ToolCallState.Incomplete)))
        assertEquals(stopped, interrupted.interrupt("Connection interrupted"))
        assertEquals(Outcome.INTERRUPTED, interrupted.outcome)
        assertNull(interrupted.receive(partial.copy(status = Generation.Completed)))
        assertNull(interrupted.stop())
        assertEquals(stopped, interrupted.reply)
    }

    @Test fun aRetryRejectsTheOldSourceAndOtherSlotsWhileAnotherThreadKeepsItsOwnAttempt() {
        val original = ReplyGeneration("thread-A", initial)
        val sibling = ReplyGeneration("thread-B", initial)
        val retry = ReplyGeneration(original.threadId, initial.copy(sourceId = "version-2"))
        original.stop()
        val stale = initial.copy(status = Generation.Completed, text = "Old result")
        assertNull(original.receive(stale))
        assertNull(retry.receive(stale))
        val wrongSlot = retry.reply.copy(id = "another-reply", status = Generation.Completed)
        assertNull(retry.receive(wrongSlot))
        assertNull(retry.stop(stale))
        assertNull(retry.interrupt("Wrong slot", wrongSlot))
        assertEquals(Generation.Sending, retry.reply.status)
        assertNull(retry.outcome)
        val fresh = retry.reply.copy(status = Generation.Completed, text = "New result")
        assertEquals(fresh, retry.receive(fresh))
        assertEquals(Generation.Sending, sibling.reply.status)
        assertNull(sibling.outcome)
        val other = initial.copy(status = Generation.Completed, text = "Other thread")
        assertEquals(other, sibling.receive(other))
        assertEquals(fresh, retry.reply)
        assertEquals(Outcome.CANCELLED, original.outcome)
    }

    @Test fun retryHistoryEndsAtItsQuestionAndContinuationIncludesTheEditedAnswer() {
        val first = Message(id = "first-question", role = Role.User, text = "First question", createdAt = 1)
        val firstReply = initial.copy(id = "first-answer", replyTo = first.id, status = Generation.Completed)
        val question = first.copy(id = "question", text = "Next question")
        val answer = initial.copy(text = "Edited answer", status = Generation.Completed, replyTo = question.id)
        val continuation = initial.copy(id = "continued-answer", replyTo = question.id, continuesAssistant = true)
        val newer = first.copy(id = "later-question", text = "A later question")
        val rows = listOf(first, firstReply, question, answer, continuation, newer)
        assertEquals(listOf(first, firstReply, question), replyHistory(rows, answer, null, null))
        assertEquals(listOf(firstReply, question), replyHistory(rows, answer, firstReply.id, 2))
        assertEquals(listOf(question, answer), replyHistory(rows, continuation, question.id, null))
        assertEquals(listOf(answer), replyHistory(rows, continuation, firstReply.id, 1))
        assertEquals(emptyList(), replyHistory(rows, answer, newer.id, null))
    }
}
