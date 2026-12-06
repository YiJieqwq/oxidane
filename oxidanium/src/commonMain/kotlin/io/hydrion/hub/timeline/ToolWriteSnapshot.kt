package io.hydrion.hub.timeline

import io.hydrion.hub.model.ToolResultDelivery

/** Local tool-result writes visible in one thread's turn at a fixed event sequence. */
class ToolWriteSnapshot private constructor(
    private val slotsByGeneration: Map<String, Set<Int>>,
    private val endedGenerations: Set<String>,
) {
    fun wasWritten(generation: String, slot: Int, savedDelivery: ToolResultDelivery?): Boolean {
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
        ): ToolWriteSnapshot {
            val written = mutableMapOf<String, MutableSet<Int>>()
            val ended = mutableSetOf<String>()
            for (event in events) {
                val head = headOf(event)
                if (head.seq > watermark) continue
                when (head.kind) {
                    FactKind.TOOL_RESULTS_WRITTEN -> {
                        val generation = head.generation ?: continue
                        written.getOrPut(generation) { mutableSetOf() }.addAll(readSlots(event))
                    }
                    FactKind.ENTITY_END -> head.parent?.let(ended::add)
                    else -> Unit
                }
            }
            return ToolWriteSnapshot(written, ended)
        }
    }
}
