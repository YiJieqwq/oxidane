package io.hydrion.hub.ui.messages

import io.hydrion.hub.model.*
import org.junit.Assert.*
import org.junit.Test

class ReplyUsageReadingTest {
    private val reply = Message(role = Role.Assistant, text = "Hello")

    @Test fun contextBarScalesTheLastReceiptsCachedUncachedAndOutputAgainstItsOwnWindow() {
        val last = TokenUsage(inputTokens = 8580, outputTokens = 69, cachedInputTokens = 3712)
        val rounds = listOf(RequestTimeline(1, 100, toolMs = listOf(200), endedMs = 300),
            RequestTimeline(2, 500, firstBodyMs = 600, endedMs = 1250))
        fun read(window: Int?) = requireNotNull(replyUsageReading(reply.copy(usage = last,
            parameters = window?.let { mapOf("context_window_tokens" to it.toString()) }.orEmpty(),
            requestTimeline = rounds)))
        val large = read(1_000_000)
        assertEquals(8649L, large.contextTotal)
        assertEquals(.008649, large.contextFraction!!, 1e-9)
        assertEquals(.00858, large.windowUsed!!, 1e-9)
        assertEquals(4868L, large.input.remainder)
        assertEquals(ContextTokenShares(.003712, .004868, .000069, .991351), large.contextShares)
        assertEquals(750L, large.durationMs)
        assertEquals(2, large.recordedSteps)
        assertEquals(92.0, large.tokensPerSecond!!, 0.0)
        assertNull(large.ttftMs)

        val unbounded = read(null)
        assertNull(unbounded.contextFraction)
        val occupied = ContextTokenShares(3712.0 / 8649, 4868.0 / 8649, 69.0 / 8649, 0.0)
        assertEquals(occupied, unbounded.contextShares)
        val full = read(2000)
        assertEquals(8649.0 / 2000, full.contextFraction!!, 1e-9)
        assertEquals(occupied, full.contextShares)
    }

    @Test fun partialReceiptsAndInconsistentSplitsDoNotInventSegments() {
        fun read(usage: TokenUsage, window: Int? = 100) = requireNotNull(replyUsageReading(reply.copy(usage = usage,
            parameters = window?.let { mapOf("context_window_tokens" to it.toString()) }.orEmpty())))
        val totalOnly = read(TokenUsage(totalTokens = 30))
        assertEquals(30L, totalOnly.total)
        assertNull(totalOnly.contextTotal)
        assertNull(totalOnly.contextFraction)
        assertNull(totalOnly.contextShares)
        val noCache = read(TokenUsage(inputTokens = 24, outputTokens = 6))
        assertEquals(30L, noCache.contextTotal)
        assertNull(noCache.input.subset)
        assertNull(noCache.contextShares)
        assertNull(read(TokenUsage(inputTokens = 15)).contextTotal)
        assertNull(read(TokenUsage(24, 6, cachedInputTokens = 25)).contextShares)
        val inconsistent = read(TokenUsage(24, 6, totalTokens = 70, cachedInputTokens = 5))
        assertEquals(70L, inconsistent.total)
        assertNull(inconsistent.contextTotal)
        assertNull(inconsistent.contextFraction)
        assertNull(inconsistent.contextShares)
        assertNull(read(TokenUsage(Long.MAX_VALUE, 1, cachedInputTokens = 4)).contextShares)
        assertEquals(ContextTokenShares(.0, .24, .06, .7), read(TokenUsage(24, 6, cachedInputTokens = 0)).contextShares)
        val zero = TokenUsage(0, 0, cachedInputTokens = 0)
        assertEquals(ContextTokenShares(.0, .0, .0, 1.0), read(zero).contextShares)
        assertNull(read(zero, null).contextShares)
    }

    @Test fun partitionsNeverDoubleCountAndUnknownIsDifferentFromZero() {
        val reading = requireNotNull(replyUsageReading(reply.copy(
            parameters = mapOf("context_window_tokens" to "200"),
            usage = TokenUsage(inputTokens = 80, outputTokens = 20, cachedInputTokens = 20, reasoningTokens = 4))))
        assertEquals(100L, reading.total)
        assertEquals(.4, reading.windowUsed!!, 1e-9)
        assertEquals(60L, reading.input.remainder)
        assertEquals(16L, reading.output.remainder)
        assertEquals(.25, reading.input.fraction!!, 1e-9)
        assertEquals(.2, reading.output.fraction!!, 1e-9)
        assertEquals(0L, UsagePartition(10, 10).remainder)
        assertNull(UsagePartition(0, 0).fraction)
        assertNull(UsagePartition(10, null).remainder)
        assertNull(UsagePartition(2, 3).remainder)
        val mismatch = requireNotNull(replyUsageReading(reply.copy(usage = TokenUsage(8, 9, totalTokens = 100))))
        assertEquals(100L, mismatch.total)
        assertNull(mismatch.windowUsed)
        val unknownLimit = requireNotNull(replyUsageReading(reply.copy(
            parameters = mapOf("context_window_tokens" to "128000"), usage = TokenUsage(inputTokens = 2))))
        assertNull(unknownLimit.window)
    }

    @Test fun firstSubstantiveEventStartsAtDispatchAndAnUnrecordedThoughtIsNeverSubstituted() {
        var now = 0L
        val generation = ReplyObservation { now }
        val meter = RequestInputMeter(reply) { now }
        meter.begin("fixture")
        val wire = requireNotNull(meter.wire)
        now = 400
        wire.start()
        now = 650
        val empty = reply.copy(text = "", status = Generation.Generating)
        wire.observe(empty)
        generation.record(empty, true)
        now = 1000
        val thought = empty.copy(thought = "Considering the question")
        wire.observe(thought)
        generation.record(thought, true)
        now = 1600
        val body = thought.copy(text = "Hello")
        wire.observe(body)
        generation.record(body, true)
        now = 2000
        val complete = body.copy(status = Generation.Completed)
        wire.observe(complete)
        val saved = generation.record(complete, true).copy(requestTimeline = meter.finishTimeline())
        assertEquals(1000L, saved.timing!!.firstTokenMs)
        assertEquals(1600L, saved.requestTimeline.single().firstBodyMs)
        // The wire stores neither an instant for the first reasoning delta nor a first model token.
        assertNull(requireNotNull(replyUsageReading(saved)).ttftMs)
        assertEquals(1600L, requireNotNull(replyUsageReading(saved)).durationMs)
    }

    @Test fun wireAndGenerationSnapshotTimesAreNeverReportedAsFirstModelToken() {
        var now = 400L
        val meter = RequestInputMeter(reply) { now }
        meter.begin("fixture")
        val wire = requireNotNull(meter.wire)
        wire.start()
        now = 600
        val empty = reply.copy(text = "", status = Generation.Generating)
        wire.observe(empty)
        now = 1000
        val tool = ReplyToolCall("lookup", ToolCallState.Requested, slot = 0)
        wire.observe(empty.copy(toolCalls = listOf(tool)))
        now = 1600
        val complete = reply.copy(toolCalls = listOf(tool), usage = TokenUsage(outputTokens = 12))
        wire.observe(complete)
        val row = complete.copy(requestTimeline = meter.finishTimeline())
        val reading = requireNotNull(replyUsageReading(row))
        assertNull(reading.ttftMs)
        assertEquals(10.0, reading.tokensPerSecond!!, 1e-9)
        assertNull(reading.recordedSteps)
        val first = row.requestTimeline.single()
        val textOnly = reply.copy(requestTimeline = listOf(first.copy(toolMs = emptyList())))
        assertEquals(1600L, first.firstBodyMs)
        assertNull(requireNotNull(replyUsageReading(textOnly)).ttftMs)
        assertNull(requireNotNull(replyUsageReading(textOnly.copy(timing = ReplyTiming(1200, 1200, 1200)))).ttftMs)
        assertNull(requireNotNull(replyUsageReading(textOnly.copy(requestTimeline =
            listOf(first.copy(firstBodyMs = first.startedMs, toolMs = emptyList()))))).ttftMs)
        assertNull(requireNotNull(replyUsageReading(textOnly.copy(timing = ReplyTiming(50, 650, 1000)))).ttftMs)
        assertNull(requireNotNull(replyUsageReading(textOnly.copy(text = "   Hello"))).ttftMs)
        assertNull(requireNotNull(replyUsageReading(row.copy(status = Generation.Stopped))).ttftMs)
        assertNull(requireNotNull(replyUsageReading(row.copy(requestTimeline = listOf(first, first.copy(number = 2))))).ttftMs)
    }
    @Test fun aLegacyToolOrInterruptedContinuationCannotBorrowThePreviousRequestsRate() {
        val receipt = TokenUsage(100, 20, 120)
        val tool = ReplyToolCall("search", ToolCallState.Completed, slot = 0)
        val legacy = reply.copy(usage = receipt, toolCalls = listOf(tool), timing = ReplyTiming(100, 500, 2000))
        val reading = requireNotNull(replyUsageReading(legacy))
        assertEquals(2000L, reading.durationMs)
        assertEquals(20L, reading.output.total)
        assertNull(reading.tokensPerSecond)
        val rounds = listOf(RequestTimeline(1, 100, toolMs = listOf(200), endedMs = 300),
            RequestTimeline(2, 1000, endedMs = 1400))
        for (status in listOf(Generation.Error, Generation.Stopped)) {
            val stopped = requireNotNull(replyUsageReading(legacy.copy(status = status, requestTimeline = rounds)))
            assertNull(stopped.total)
            assertNull(stopped.output.total)
            assertNull(stopped.contextTotal)
            assertNull(stopped.contextShares)
            assertNull(stopped.tokensPerSecond)
            assertEquals(400L, stopped.durationMs)
        }
        val complete = requireNotNull(replyUsageReading(legacy.copy(requestTimeline = rounds)))
        assertEquals(50.0, complete.tokensPerSecond!!, 1e-9)
        val openLast = requireNotNull(replyUsageReading(legacy.copy(requestTimeline =
            listOf(rounds.first(), rounds.last().copy(endedMs = null)))))
        assertNull(openLast.durationMs)
        assertNull(openLast.recordedSteps)
        assertNull(openLast.tokensPerSecond)
    }

}
