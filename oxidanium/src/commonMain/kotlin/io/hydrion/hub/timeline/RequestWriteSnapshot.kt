package io.hydrion.hub.timeline

import io.hydrion.hub.model.ToolResultDelivery

/** Local request and tool-result writes visible in one thread's turn at a fixed event sequence. */
class RequestWriteSnapshot private constructor(
    private val requests: Set<String>,
    private val slotsByGeneration: Map<String, Set<Int>>,
    private val endedGenerations: Set<String>,
) {
    fun wasRequestWritten(request: String): Boolean = request in requests

    fun wasToolResultWritten(generation: String, slot: Int, savedDelivery: ToolResultDelivery?): Boolean {
        val measured = slotsByGeneration[generation]
        if (measured != null) return slot in measured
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
            val written = mutableMapOf<String, MutableSet<Int>>()
            val ended = mutableSetOf<String>()
            for (event in events) {
                val head = headOf(event)
                if (head.seq > watermark) continue
                when (head.kind) {
                    FactKind.REQUEST_WRITTEN, FactKind.TOOL_RESULTS_WRITTEN -> {
                        val generation = head.generation ?: continue
                        val request = head.parent ?: continue
                        requests.add(request)
                        written.getOrPut(generation) { mutableSetOf() }.addAll(readSlots(event))
                    }
                    FactKind.ENTITY_END -> head.parent?.let(ended::add)
                    else -> Unit
                }
            }
            return RequestWriteSnapshot(requests, written, ended)
        }
    }
}
