package io.hydrion.hub.timeline

/** Format 1 uses event IDs for input boundaries and local entity identities. */
enum class FactKind {
    TURN, GENERATION, ATTEMPT, REQUEST, INPUT, ASSET, REQUEST_CONTEXT, DISPATCH, RESPONSE,
    ITEM_BEGIN, ITEM_END, TOOL_PROPOSED, TOOL_EXECUTION, TOOL_OUTPUT, TOOL_RESULT, TOOL_DELIVERY,
    ENTITY_END, GENERATION_SELECTED, SETTINGS_CHANGED, VERSION_DELETED, STEER_ACCEPTED, STEER_APPLIED, OPAQUE, COMPACTION_PRODUCED, COMPACTION_APPLIED, CURSOR_MOVED,
    TOOL_RESULTS_WRITTEN, REQUEST_WRITTEN, REQUEST_ENQUEUED,
}

enum class Origin { CLIENT, PROVIDER, RECOVERY }
enum class Outcome { COMPLETED, CANCELLED, INTERRUPTED, FAILED }

data class EventHead(
    val seq: Long, val id: String, val kind: FactKind, val turn: String, val generation: String?,
    val parent: String?, val number: Long?, val observedAtMs: Long, val origin: Origin,
    val clockRun: String?, val elapsedMs: Long?, val subject: String?, val outcome: String?, val endedAtMs: Long?,
    /** Local RESPONSE binding that first supplied this fact. Unknown for legacy and inferred events. */
    val firstObservedResponse: String? = null,
)
