package io.hydrion.hub.timeline

private const val CONFIRMED_RESULT = "confirmed"

enum class ToolOutcome {
    SUCCEEDED, FAILED, UNKNOWN;

    val confirmed: Boolean get() = this != UNKNOWN

    /** An uncertain observation may be followed by a separately recorded confirmation. */
    fun resultSubject(hasFinalContent: Boolean): String {
        require(confirmed || !hasFinalContent) { "An unknown result cannot supply final content" }
        return if (confirmed) CONFIRMED_RESULT else "unknown"
    }
}

val EventHead.isConfirmedToolResult: Boolean
    get() = kind == FactKind.TOOL_RESULT && subject == CONFIRMED_RESULT &&
        (outcome == ToolOutcome.SUCCEEDED.name || outcome == ToolOutcome.FAILED.name)

fun EventHead.isConfirmedToolResultFor(generationId: String?): Boolean =
    isConfirmedToolResult && generationId != null && generation == generationId

/** The caller resolves both canonical events and their input membership in the same thread. */
data class ToolDeliveryKey(val resultId: String, val dispatchId: String)

fun toolDeliveryKey(
    result: EventHead,
    dispatch: EventHead,
    includesResult: (ToolDeliveryKey) -> Boolean,
): ToolDeliveryKey {
    require(dispatch.kind == FactKind.DISPATCH && result.isConfirmedToolResultFor(dispatch.generation))
    val key = ToolDeliveryKey(result.id, dispatch.id)
    require(includesResult(key)) { "The written dispatch does not include this result" }
    return key
}

enum class OutputDisplay { TEXT, REDACTED, TRUNCATED }
enum class OutputChannel { STDOUT, STDERR }

data class OutputChunk(val number: Long, val channel: OutputChannel, val text: String, val display: OutputDisplay? = null)

data class RecordedToolOutput(val chunks: List<OutputChunk>, val outcome: ToolOutcome, val hasFinalOutput: Boolean)

/** A page of committed chunks is independent of any final result observed at the same watermark. */
fun recordedToolOutput(chunks: List<OutputChunk>, result: ToolOutcome?, hasResultText: Boolean): RecordedToolOutput {
    val outcome = result ?: ToolOutcome.UNKNOWN
    return RecordedToolOutput(chunks, outcome, outcome.confirmed && hasResultText)
}
