package io.hydrion.hub.ui.chrome

import io.hydrion.hub.model.*
import io.hydrion.hub.provider.*
import org.junit.Assert.*
import org.junit.Test

class ContextUsageTest {
    private val flash = deepSeekProvider.models.single { it.id == "deepseek-flash" }
    private val pro = deepSeekProvider.models.single { it.id == "deepseek-v4-pro" }
    private val selected = flash to deepSeekProvider
    private val route = RemoteModel(deepSeekProvider.id, flash.id)
    private fun reply(input: Long?, at: Long = 1) = Message(role = Role.Assistant, model = flash.name,
        parameters = flash.requestParameters(emptyMap()), remoteModel = route, createdAt = at, usage = TokenUsage(inputTokens = input))

    @Test fun profileOnlySplitsVerifiedCacheSubsetsAndNeverAddsAnEstimateToAReceipt() {
        for (cache in listOf(null, -1L, 0L, 90L, 200L, 201L, Long.MAX_VALUE)) {
            val usage = ContextUsage(TokenUsage(200, 40, 240, cache), 1000, RequestInputEstimate(51, 8, 10))
            assertFalse(usage.usesEstimate)
            assertEquals(1000L, usage.profileParts.sumOf { usage.count(it) ?: 0L })
            assertNull(usage.count(ContextPart.Messages))
            if (cache != null && cache in 0L..200L) {
                assertEquals(cache, usage.count(ContextPart.Cached))
                assertEquals(200 - cache, usage.count(ContextPart.Uncached))
                assertFalse(ContextPart.Unattributed in usage.profileParts)
            } else {
                assertNull(usage.count(ContextPart.Cached))
                assertNull(usage.count(ContextPart.Uncached))
                assertTrue(ContextPart.Unattributed in usage.profileParts)
            }
        }
        val noInput = ContextUsage(TokenUsage(cachedInputTokens = 4), 1000)
        assertTrue(noInput.profileParts.all { noInput.count(it) == null })
    }

    @Test fun compactCountsZeroThresholdAndOverageKeepTheirMeaning() {
        fun reported(input: Long, limit: Int?) = ContextUsage(TokenUsage(inputTokens = input), limit)
        assertEquals("0", reported(0, 1000).label)
        assertEquals("999", reported(999, null).label)
        assertEquals("1.0k", reported(1000, 8000).label)
        assertEquals("≈3", ContextUsage(null, 1000, RequestInputEstimate(1, 2, 0)).label)
        assertNull(ContextUsage(null, 150000).label)
        assertFalse(reported(799_999, 1_000_000).high)
        assertTrue(reported(800_000, 1_000_000).high)
        assertFalse(reported(4, 6).high)
        assertTrue(reported(5, 6).high)
        val over = reported(1250, 1000)
        assertEquals(1.25, over.share(over.tokens)!!, 0.0)
        assertEquals(1f, over.fraction, 0f)
        assertEquals(0L, over.count(ContextPart.Free))
        assertNull(reported(27, null).count(ContextPart.Free))
    }

    @Test fun onlyInputIsReportedAndNeitherOutputNorSubtotalsEnterTheWindow() {
        for ((usage, expected) in listOf(
            TokenUsage(700, 100, 800, 90, 10) to 700L, TokenUsage(inputTokens = 28) to 28L,
            TokenUsage(totalTokens = 0) to null, TokenUsage(outputTokens = 3) to null,
            TokenUsage(cachedInputTokens = 12) to null, TokenUsage(inputTokens = 0) to 0L,
            TokenUsage(inputTokens = -1) to null
        )) {
            val reading = contextUsage(Conversation(messages = listOf(reply(null).copy(usage = usage))), selected)
            assertEquals(expected, reading.tokens)
            assertEquals(expected, reading.count(ContextPart.Unattributed))
            assertNull(reading.estimate)
            assertNull(reading.count(ContextPart.Messages))
        }
        val legacy = reply(null).copy(usage = null, totalTokens = 450)
        assertNull(contextUsage(Conversation(messages = listOf(legacy)), selected).tokens)
        assertEquals(450L, legacy.reportedUsage?.contextTokens) // Reply brief still owns this total.
    }

    @Test fun chooseTheTurnBeforeCheckingStatusProviderOrModel() {
        val a = reply(550)
        for (status in Generation.entries) {
            val newer = reply(null, 2).copy(status = status)
            assertNull(contextUsage(Conversation(messages = listOf(a, newer)), selected).tokens)
        }
        val different = reply(77, 2).copy(remoteModel = RemoteModel(route.providerId, pro.id), parameters = pro.requestParameters(emptyMap()))
        val history = Conversation(messages = listOf(a, different))
        assertNull(contextUsage(history, selected).tokens)
        assertEquals(77L, contextUsage(history, pro to deepSeekProvider).tokens)
        assertNull(contextUsage(history, pro to deepSeekProvider.copy(id = "another")).tokens)
        assertNull(contextUsage(Conversation(messages = listOf(a, reply(10, 3).copy(role = Role.User))), selected).tokens)
        val retry = reply(130, 3)
        assertEquals(130L, contextUsage(Conversation(messages = listOf(retry, different)), selected).tokens)
        val modelEdited = flash.copy(profile = flash.profile.copy(externalId = "other"))
        assertNull(contextUsage(Conversation(messages = listOf(a)), modelEdited to deepSeekProvider).tokens)
        assertNull(contextUsage(Conversation(messages = listOf(a.copy(model = "", parameters = emptyMap()))), selected).tokens)
    }

    @Test fun replyTotalsRetainTheirExistingHandlingOfPartialCountsAndOverflow() {
        for ((usage, expected) in listOf(
            TokenUsage(60, 11, 73) to 73L, TokenUsage(60, 11) to 71L,
            TokenUsage(0, 0) to 0L, TokenUsage(inputTokens = 60) to null,
            TokenUsage(outputTokens = 11) to null, TokenUsage(Long.MAX_VALUE, 1) to null,
            TokenUsage(10, -1) to null
        )) assertEquals(expected, usage.contextTokens)
    }

    @Test fun newWireRoundReplacesOldUsageAndOnlyDisjointInputBucketsAreDrawn() {
        val message = reply(550)
        val chat = Conversation(messages = listOf(message))
        val estimate = RequestInputEstimate(27, 13, 2)
        val reading = contextUsage(chat, selected, message, RequestInput(flash.externalModelId, estimate))
        assertEquals(42L, reading.tokens)
        assertEquals(27L, reading.count(ContextPart.Messages))
        assertEquals(13L, reading.count(ContextPart.System))
        assertEquals(2L, reading.count(ContextPart.Tools))
        assertNull(reading.count(ContextPart.Unattributed))
        assertNull(reading.count(ContextPart.Skills))
        val times = listOf(RequestTimeline(1, 10, endedMs = 20), RequestTimeline(2, 40))
        val observed = RequestInput(flash.externalModelId, estimate, TokenUsage(inputTokens = 0), number = 2, timeline = times)
        val actual = contextUsage(chat, selected, message, observed)
        assertEquals(0L, actual.tokens)
        assertFalse(actual.usesEstimate)
        assertEquals(estimate, actual.estimate)
        assertEquals(2, actual.requestNumber)
        assertEquals(times, actual.timeline)
        assertNull(actual.count(ContextPart.Tools))
        val switched = contextUsage(chat, pro to deepSeekProvider, message, observed)
        assertNull(switched.estimate)
        assertNull(switched.reported)
        assertNull(switched.requestNumber)
        assertTrue(switched.timeline.isEmpty())
        val partial = contextUsage(chat, selected, message, observed.copy(reported = TokenUsage(totalTokens = 127)))
        assertEquals(42L, partial.tokens)
        assertTrue(partial.usesEstimate)
        assertNull(partial.reportedInput)
        assertNull(contextUsage(chat, selected, message, RequestInput(flash.externalModelId)).tokens)
        val interrupted = message.copy(status = Generation.Error, toolCalls = listOf(ReplyToolCall(ASK_USER, ToolCallState.Completed)))
        assertNull(contextUsage(chat.copy(messages = listOf(interrupted)), selected).tokens)
        val recorded = message.copy(requestTimeline = listOf(times.first(), times.last().copy(endedMs = 55)))
        assertEquals(2, contextUsage(chat, selected, recorded).requestNumber)
        assertNull(contextUsage(chat, selected, recorded.copy(status = Generation.Stopped)).requestNumber)
        assertNull(contextUsage(chat, selected, recorded.copy(requestTimeline = times)).requestNumber)
    }

    @Test fun limitComesFromSelectedOrRecordedModelAndNeverTheGenericSuggestion() {
        val opaque = flash.copy(id = "opaque", profile = flash.profile.copy(externalId = "opaque"))
        val parameters = mapOf("model" to "opaque", CONTEXT_WINDOW_PARAMETER to "128000")
        val msg = reply(27).copy(remoteModel = route.copy(modelId = opaque.id), parameters = parameters)
        val chat = Conversation(messages = listOf(msg))
        for (entry in listOf(opaque to deepSeekProvider, null)) {
            val usage = contextUsage(chat, entry)
            assertEquals(27L, usage.tokens)
            assertNull(usage.window)
            assertNull(usage.share(usage.tokens))
        }
        fun restored(params: Map<String, String>) = contextUsage(chat.copy(messages = listOf(msg.copy(parameters = params))), null)
        assertEquals(64000, restored(parameters + (CONTEXT_WINDOW_PARAMETER to "64000")).window)
        assertEquals(128000, restored(parameters + (CONFIGURED_WINDOW_PARAMETER to "true")).window)
        assertEquals(1_000_000, contextUsage(Conversation(messages = listOf(reply(5))), null).window)
        assertEquals(900, contextUsage(chat, flash.copy(profile = flash.profile.copy(contextWindowTokens = 900)) to deepSeekProvider).window)
        assertNull(contextUsage(Conversation(), null).tokens)
        assertNull(contextUsage(Conversation(), null).window)
    }
}
