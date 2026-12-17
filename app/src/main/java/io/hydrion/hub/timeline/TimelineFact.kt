package io.hydrion.hub.timeline

internal enum class ItemType { TEXT, REASONING, FUNCTION, OTHER }

internal data class Observation(
    val id: String,
    val fact: TimelineFact,
    val observedAtMs: Long,
    val origin: Origin = Origin.CLIENT,
    val sourceEventId: String? = null,
    val clockRun: String? = null,
    val elapsedMs: Long? = null,
)

/** A text slice is the exact representation used on this dispatch (e.g. truncated tool output).
 * A null slice refers to an app-owned asset or a compatibility-checked opaque artifact. */
internal data class InputSlice(val event: String, val text: String?)
internal data class AppAsset(val hash: String, val size: Long)
internal enum class ContextPart { SYSTEM, TOOL_DEFINITION }
internal data class TimelineSettings(val assistant: String, val provider: String?, val model: String?)

internal sealed interface TimelineFact {
    data object Turn : TimelineFact
    data class Generation(val turn: String) : TimelineFact
    data class EntityEnd(val entity: String, val outcome: Outcome, val endedAtMs: Long? = null) : TimelineFact
    data class GenerationSelected(val generation: String) : TimelineFact
    data class SettingsChanged(val turn: String, val revision: String) : TimelineFact
    data class Attempt(val generation: String) : TimelineFact
    data class Request(val generation: String) : TimelineFact
    data class Input(val generation: String, val text: String, val steer: Boolean = false) : TimelineFact
    data class Asset(val input: String, val content: AppAsset) : TimelineFact
    data class RequestContext(val request: String, val type: ContextPart, val text: String) : TimelineFact
    data class Dispatch(
        val request: String, val attempt: String, val settings: String, val inputs: List<InputSlice>,
        val compatibilityContext: String? = null,
        // Receipt-only observation: these results were written in the body. No replay/body snapshot.
        val observedResults: List<String> = emptyList(),
    ) : TimelineFact
    data class Response(val dispatch: String, val providerResponseId: String) : TimelineFact
    sealed interface ResponseContent : TimelineFact {
        val response: String
    }
    data class ItemBegin(
        override val response: String, val itemId: String, val boundary: String, val type: ItemType,
    ) : ResponseContent
    data class ItemEnd(
        override val response: String, val itemId: String, val outcome: Outcome,
        val endedAtMs: Long? = null, val visibleText: String? = null,
    ) : ResponseContent
    data class ToolProposed(override val response: String, val callId: String, val name: String) : ResponseContent
    data class ToolExecution(val proposal: String) : TimelineFact
    /** One decoded batch from an execution; both channels share the recorder's chunk numbering. */
    data class ToolOutput(val execution: String, val chunkNumber: Long, val channel: OutputChannel, val text: String,
        val display: OutputDisplay? = null) : TimelineFact
    data class ToolResult(val execution: String, val outcome: ToolOutcome, val fullOutput: String? = null, val displayJson: String? = null) : TimelineFact
    data class ToolDelivery(val result: String, val dispatch: String) : TimelineFact
    data class SteerAppliedToResponse(val input: String, val response: String) : TimelineFact
    data class SteerAccepted(val input: String) : TimelineFact
    data class SteerApplied(val input: String, val dispatch: String) : TimelineFact
    /** Opaque compatibility is opt-in, exact and local to the thread. Never exposed by view queries. */
    data class Opaque(
        val response: String, val type: String, val bytes: ByteArray, val compatibilityContext: String?,
    ) : TimelineFact
    data class CompactionProduced(
        val generation: String, val first: String, val last: String, val artifact: String,
    ) : TimelineFact
    data class CompactionApplied(val product: String) : TimelineFact
    data class CursorMoved(val generation: String, val boundary: String) : TimelineFact
}

internal data class ChatPart(
    val seq: Long, val boundary: String, val input: Boolean, val type: ItemType, val text: String?,
    val outcome: Outcome?, val endedAtMs: Long?, val terminalOrigin: Origin?,
)
internal data class SteerState(val submitted: Boolean, val accepted: Boolean, val appliedDispatch: String?, val appliedResponse: String?)
internal data class ToolState(
    val proposal: String, val name: String, val execution: String?, val outcome: ToolOutcome?,
    val fullOutput: String?, val deliveries: List<String>,
)
internal data class ContextSelection(val cursor: String?, val appliedProduct: String?)
internal data class FrozenInput(val position: Int, val event: String, val text: String?, val opaqueDigest: String?, val assetDigest: String?)
internal data class FrozenDispatch(
    val request: String, val attempt: String, val settingsRevision: String, val inputCount: Int?, val observedResults: List<String> = emptyList(),
)


internal data class CommittedOutput(val seq: Long, val chunk: OutputChunk)
