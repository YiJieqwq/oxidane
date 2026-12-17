package io.hydrion.hub.model

import io.hydrion.hub.timeline.Outcome

/** Names are also used in saved message revisions and chat archives. */
enum class Generation { Sending, Generating, Completed, Stopped, Error }

val Generation.isActive: Boolean
    get() = this == Generation.Sending || this == Generation.Generating

/** Chat projection and locally observed Timeline outcome of a single reply update. */
enum class ReplyUpdate(val status: Generation, val outcome: Outcome? = null) {
    Sending(Generation.Sending),
    Streaming(Generation.Generating),
    Completed(Generation.Completed, Outcome.COMPLETED),
    Stopped(Generation.Stopped, Outcome.CANCELLED),
    Failed(Generation.Error, Outcome.FAILED),
    TransportInterrupted(Generation.Error, Outcome.INTERRUPTED),
    ProcessInterrupted(Generation.Stopped, Outcome.INTERRUPTED),
    OwnerInterrupted(Generation.Stopped, Outcome.INTERRUPTED);

    /** The first terminal update wins. A queued snapshot can still carry content after streaming starts. */
    fun after(current: Generation): ReplyUpdate? = when {
        !current.isActive -> null
        current == Generation.Generating && this == Sending -> Streaming
        else -> this
    }

    companion object {
        fun reported(status: Generation): ReplyUpdate = when (status) {
            Generation.Sending -> Sending
            Generation.Generating -> Streaming
            Generation.Completed -> Completed
            Generation.Stopped -> Stopped
            Generation.Error -> Failed
        }
    }
}

data class RecordedRequest(val process: String?, val delivery: String?)

/** Caller supplies requests for this exact, published revision only when it has no recorded end. */
fun Generation.recoverOrphan(currentProcess: String, requests: Sequence<RecordedRequest>): ReplyUpdate? {
    if (!isActive && this != Generation.Stopped) return null
    var sawPreviousProcess = false
    for ((owner, delivery) in requests) {
        if (owner.isNullOrEmpty()) continue
        if (delivery != "local" && delivery != "written" && delivery != "unconfirmed") continue
        if (owner == currentProcess) return null
        sawPreviousProcess = true
    }
    return if (sawPreviousProcess) ReplyUpdate.ProcessInterrupted else null
}
