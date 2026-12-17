package io.hydrion.hub.timeline

/** Geometry is relative to one card. Only comparable, recorded monotonic endpoints may be scaled. */
internal data class RailTime(val clockRun: String, val elapsedMs: Long)
internal data class RecordedPhase(val event: String, val start: RailTime?, val end: RailTime?)
internal data class RailSpan(val event: String?, val topPx: Double, val bottomPx: Double)
internal sealed interface TurnRail {
    data class Measured(val spans: List<RailSpan>) : TurnRail
    enum class Unavailable : TurnRail { MISSING_TIME, INCOMPARABLE_CLOCK, INVALID_INTERVAL, OVERLAP }
}

internal fun turnRail(
    start: RailTime?, end: RailTime?, phases: List<RecordedPhase>, heightPx: Double,
): TurnRail {
    require(heightPx.isFinite() && heightPx >= 0)
    if (start == null || end == null) return TurnRail.Unavailable.MISSING_TIME
    if (start.clockRun != end.clockRun) return TurnRail.Unavailable.INCOMPARABLE_CLOCK
    if (start.elapsedMs < 0 || end.elapsedMs <= start.elapsedMs) return TurnRail.Unavailable.INVALID_INTERVAL
    if (phases.any { it.start == null || it.end == null }) return TurnRail.Unavailable.MISSING_TIME
    val duration = end.elapsedMs - start.elapsedMs
    fun position(time: Long) = (time - start.elapsedMs).toDouble() / duration * heightPx
    val result = mutableListOf<RailSpan>()
    var cursor = start.elapsedMs
    for (phase in phases.sortedBy { it.start!!.elapsedMs }) {
        val from = phase.start!!
        val to = phase.end!!
        if (from.clockRun != start.clockRun || to.clockRun != start.clockRun) return TurnRail.Unavailable.INCOMPARABLE_CLOCK
        if (from.elapsedMs < start.elapsedMs || to.elapsedMs > end.elapsedMs || to.elapsedMs < from.elapsedMs)
            return TurnRail.Unavailable.INVALID_INTERVAL
        if (from.elapsedMs == to.elapsedMs) continue
        if (from.elapsedMs < cursor) return TurnRail.Unavailable.OVERLAP
        if (cursor < from.elapsedMs) result += RailSpan(null, position(cursor), position(from.elapsedMs))
        result += RailSpan(phase.event, position(from.elapsedMs), position(to.elapsedMs))
        cursor = to.elapsedMs
    }
    if (cursor < end.elapsedMs) result += RailSpan(null, position(cursor), heightPx)
    return TurnRail.Measured(result)
}

internal enum class DividerStroke { SOLID, DASHED }

/** The first card also owns the opening marker. Every card owns its closing marker, including the last. */
internal data class TurnDividers(val opening: DividerStroke?, val closing: DividerStroke)

internal fun turnDividers(firstTurn: Boolean, outcome: Outcome?) = TurnDividers(
    opening = DividerStroke.SOLID.takeIf { firstTurn },
    closing = if (outcome == Outcome.COMPLETED) DividerStroke.SOLID else DividerStroke.DASHED,
)
