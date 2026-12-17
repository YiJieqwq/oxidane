package io.hydrion.hub.ui.messages

import io.hydrion.hub.model.Generation
import io.hydrion.hub.model.Message
import io.hydrion.hub.model.RequestTimeline
import io.hydrion.hub.ui.chrome.recordedWindow

internal data class UsagePartition(val total: Long?, val subset: Long?) {
    val remainder: Long? get() = if (total != null && subset != null && subset <= total) total - subset else null
    val fraction: Double? get() = if (remainder != null && total != null && total > 0) subset!!.toDouble() / total else null
}

/** Fractions of the displayed capacity. Cached tokens are already included in input. */
internal data class ContextTokenShares(val cached: Double, val uncached: Double, val output: Double, val remaining: Double)

internal data class ReplyUsageReading(
    val total: Long?, val input: UsagePartition, val output: UsagePartition,
    val window: Int?, val durationMs: Long?, val tokensPerSecond: Double?, val recordedSteps: Int?,
) {
    // The compact line continues to show the input-only occupancy.
    val windowUsed: Double? get() = window?.let { input.total?.toDouble()?.div(it) }

    // The saved receipt is for the last request; earlier tool rounds only persist their times.
    val contextTotal: Long? get() {
        val prompt = input.total ?: return null
        val generated = output.total ?: return null
        if (generated > Long.MAX_VALUE - prompt) return null
        return (prompt + generated).takeIf { total == null || total == it }
    }
    val contextFraction: Double? get() = window?.let { contextTotal?.toDouble()?.div(it) }
    val contextShares: ContextTokenShares? get() {
        val used = contextTotal ?: return null
        val cached = input.subset ?: return null
        val uncached = input.remainder ?: return null
        val generated = output.total ?: return null
        if (used == 0L && window == null) return null
        val capacity = maxOf(window?.toLong() ?: 0L, used, 1L)
        return ContextTokenShares(cached.toDouble() / capacity, uncached.toDouble() / capacity,
            generated.toDouble() / capacity, (capacity - used).toDouble() / capacity)
    }

    // The wire timestamps visible snapshots and tool proposals. None of the saved transports
    // records a first model-token instant paired with the dispatch, even for plain text replies.
    val ttftMs: Long? get() = null
}

internal fun replyUsageReading(msg: Message): ReplyUsageReading? {
    // On interruption a continuation's last snapshot may still hold its predecessor's receipt.
    val interrupted = msg.status == Generation.Stopped || msg.status == Generation.Error
    val ambiguousReceipt = interrupted && (msg.toolCalls.isNotEmpty() || msg.requestTimeline.size > 1)
    val usage = msg.reportedUsage.takeUnless { ambiguousReceipt }
    val input = UsagePartition(usage?.inputTokens.validCount(), usage?.cachedInputTokens.validCount())
    val output = UsagePartition(usage?.outputTokens.validCount(), usage?.reasoningTokens.validCount())
    val total = usage?.contextTokens ?: msg.totalTokens.takeUnless { ambiguousReceipt }.validCount()
    val latest = msg.requestTimeline.lastOrNull()
    val wireDuration = latest?.intervalTo(latest.endedMs)
    val duration = if (latest == null) msg.timing?.elapsedMs.validCount() else wireDuration
    val hasTiming = duration != null || msg.timing?.firstTokenMs != null || msg.timing?.firstBodyMs != null
    if (total == null && input.total == null && input.subset == null && output.total == null &&
        output.subset == null && !hasTiming) return null
    // Legacy whole-generation elapsed can include a user's wait and multiple requests.
    val speedDuration = wireDuration ?: duration.takeIf { latest == null && msg.toolCalls.isEmpty() }
    val speed = if (speedDuration != null && speedDuration > 0 && output.total != null)
        output.total * 1000.0 / speedDuration else null
    // Multiple content parts or tools can come from one dispatch. Count only a complete
    // sequence of observed request rounds, without assigning their last receipt to the others.
    val rounds = msg.requestTimeline
    val recordedSteps = rounds.size.takeIf { it > 1 && msg.status == Generation.Completed &&
        rounds.withIndex().all { (index, round) -> round.number == index + 1 && round.intervalTo(round.endedMs) != null } }
    return ReplyUsageReading(total, input, output, msg.recordedWindow(), duration, speed, recordedSteps)
}

private fun Long?.validCount() = this?.takeIf { it >= 0 }
private fun RequestTimeline.intervalTo(end: Long?): Long? =
    end?.takeIf { startedMs >= 0 && it >= startedMs }?.minus(startedMs)
