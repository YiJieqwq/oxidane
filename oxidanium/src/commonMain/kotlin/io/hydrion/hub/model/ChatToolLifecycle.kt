package io.hydrion.hub.model

/** Stable names are also used in saved chat revisions and archives. */
enum class ToolCallState {
    Requested, Running, Completed, Failed, Incomplete;

    val hasConfirmedResult: Boolean get() = this == Completed || this == Failed

    fun afterInterruption(): ToolCallState = when (this) {
        Requested, Running -> Incomplete
        else -> this
    }
}

/** Provider response evidence is separate from a locally observed request body write. */
enum class ToolResultDelivery {
    Unconfirmed, Acknowledged;

    fun afterFollowup(included: Boolean, responseObserved: Boolean): ToolResultDelivery =
        if (included && responseObserved) Acknowledged else this
}

/** One instance belongs to one live reply version. References may be chat slots or Timeline result IDs. */
class GenerationToolCalls<R : Any> {
    private val claimed = mutableSetOf<String>()
    private data class Answer<R>(val result: R, val digest: String)
    private val confirmed = mutableMapOf<String, Answer<R>>()

    fun wasClaimed(callId: String): Boolean = callId in claimed

    /** Validate the whole batch before allowing the first local execution to start. */
    fun claim(callIds: List<String>): Boolean {
        if (callIds.any { it in claimed } || callIds.toSet().size != callIds.size) return false
        claimed.addAll(callIds)
        return true
    }

    fun confirm(callId: String, result: R, digest: String) {
        require(callId in claimed)
        val answer = Answer(result, digest)
        val previous = confirmed[callId]
        check(previous == null || previous == answer)
        confirmed[callId] = answer
    }

    val hasAnswers: Boolean get() = confirmed.isNotEmpty()

    /** Only an exact result from this generation can be credited to a dispatch.
     * An ambiguous pair with the same call ID is never evidence, in either order. */
    fun matchingResults(outputs: Sequence<Pair<String, String?>>): Set<R> {
        val matches = mutableSetOf<R>()
        val conflicts = mutableSetOf<R>()
        for ((callId, digest) in outputs) {
            val answer = confirmed[callId] ?: continue
            if (answer.digest == digest) matches.add(answer.result) else conflicts.add(answer.result)
        }
        return matches - conflicts
    }
}
