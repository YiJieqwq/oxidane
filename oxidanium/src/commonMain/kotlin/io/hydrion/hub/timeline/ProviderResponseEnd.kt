package io.hydrion.hub.timeline

/** Only an explicit Responses terminal frame can establish one of these results.
 * Format 1 stores it as a provider ENTITY_END on the local request. Its incomplete
 * outcome is distinct from a client/recovery interruption on the generation. */
enum class ProviderResult(val format1Outcome: Outcome) {
    COMPLETED(Outcome.COMPLETED), FAILED(Outcome.FAILED), INCOMPLETE(Outcome.INTERRUPTED)
}

data class ProviderResponseEnd(val result: ProviderResult, val reason: String? = null) {
    init {
        require(reason == null || (result == ProviderResult.INCOMPLETE && reason in reasons))
    }

    companion object {
        // Never persist free-form provider text or credentials as an event subject.
        private val reasons = setOf("max_output_tokens", "content_filter", "max_messages", "steered", "reasoning_deadline_exceeded")

        fun fromFrame(type: String, declared: String?, reason: String?): ProviderResponseEnd? {
            if (declared != null && type != "response.$declared") return null
            return when (type) {
                "response.completed" -> ProviderResponseEnd(ProviderResult.COMPLETED)
                "response.failed" -> ProviderResponseEnd(ProviderResult.FAILED)
                "response.incomplete" -> ProviderResponseEnd(ProviderResult.INCOMPLETE, reason?.takeIf { it in reasons })
                else -> null
            }
        }

        /** Call only after matching the parent to an actual REQUEST in this turn. */
        fun recorded(end: EventHead): ProviderResponseEnd {
            require(end.kind == FactKind.ENTITY_END && end.origin == Origin.PROVIDER)
            val result = requireNotNull(ProviderResult.entries.find { it.format1Outcome.name == end.outcome })
            return ProviderResponseEnd(result, end.subject)
        }
    }
}
