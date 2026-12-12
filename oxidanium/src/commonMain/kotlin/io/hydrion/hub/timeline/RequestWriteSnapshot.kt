package io.hydrion.hub.timeline

import io.hydrion.hub.model.ToolResultDelivery

/** Local request and tool-result transport receipts visible in one thread's turn at a fixed event sequence. */
class RequestWriteSnapshot private constructor(
    private val requests: Set<String>,
    private val slotsByGeneration: Map<String, ResultSlots>,
    private val enqueuedByRequest: Map<String, Set<Int>>,
    private val endedGenerations: Set<String>,
) {
    private class ResultSlots {
        val written = mutableSetOf<Int>()
        val queued = mutableSetOf<Int>()
    }

    fun wasRequestWritten(request: String): Boolean = request in requests

    /** Null until the local WebSocket queue accepted this request. Slots belong to its exact generation. */
    fun enqueuedSlots(request: String): Set<Int>? = enqueuedByRequest[request]

    fun wasToolResultEnqueued(generation: String, slot: Int): Boolean =
        slotsByGeneration[generation]?.queued?.contains(slot) == true

    fun wasToolResultWritten(generation: String, slot: Int, savedDelivery: ToolResultDelivery?): Boolean {
        val measured = slotsByGeneration[generation]
        if (measured != null) return slot in measured.written
        // Older revisions can record an acknowledgement without identifying its request.
        return generation in endedGenerations && savedDelivery == ToolResultDelivery.Acknowledged
    }

    companion object {
        /** The reader scopes events to one turn. Decode slots only for a visible receipt. */
        fun <E> at(
            watermark: Long,
            events: Iterable<E>,
            headOf: (E) -> EventHead,
            readSlots: (E) -> Set<Int>,
        ): RequestWriteSnapshot {
            val requests = mutableSetOf<String>()
            val slots = mutableMapOf<String, ResultSlots>()
            val queued = mutableMapOf<String, Set<Int>>()
            val ended = mutableSetOf<String>()
            for (event in events) {
                val head = headOf(event)
                if (head.seq > watermark) continue
                when (head.kind) {
                    FactKind.REQUEST_WRITTEN, FactKind.TOOL_RESULTS_WRITTEN, FactKind.REQUEST_ENQUEUED -> {
                        val generation = head.generation ?: continue
                        val request = head.parent ?: continue
                        val included = readSlots(event)
                        val measured = slots.getOrPut(generation) { ResultSlots() }
                        if (head.kind == FactKind.REQUEST_ENQUEUED) {
                            queued[request] = included
                            measured.queued.addAll(included)
                        } else {
                            requests.add(request)
                            measured.written.addAll(included)
                        }
                    }
                    FactKind.ENTITY_END -> if (head.parent == head.generation) head.parent?.let(ended::add)
                    else -> Unit
                }
            }
            return RequestWriteSnapshot(requests, slots, queued, ended)
        }
    }
}
