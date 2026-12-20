package io.hydrion.hub.timeline.preview

import android.content.res.Resources
import io.hydrion.hub.R
import io.hydrion.hub.timeline.*
import io.hydrion.hub.ui.TurnTimeFormatter

internal enum class PhaseInk { CONNECTION, REASONING, TOOL, TEXT, OTHER }
internal data class RailBand(val ink: PhaseInk?, val from: Double, val to: Double)
internal data class RecordedCall(val state: String, val displayJson: String?, val delivered: Boolean, val output: List<OutputChunk> = emptyList(),
    val partial: Boolean = false, val pending: Boolean = false, val queuedSlot: Int? = null)
internal data class StepMeasure(val elapsed: Long, val from: Double?, val to: Double?) {
    companion object {
        fun observed(elapsed: Long?, total: Long?, start: Long = 0): StepMeasure? {
            if (elapsed == null || elapsed < 0) return null
            if (total == null || total <= 0 || start !in 0..total || elapsed > total - start)
                return StepMeasure(elapsed, null, null)
            return StepMeasure(elapsed, start.toDouble() / total, (start + elapsed).toDouble() / total)
        }
    }
}

internal data class CardLine(
    val id: String, val generation: String?, val label: String, val body: String = "",
    val stepInk: PhaseInk? = null, val phase: RecordedPhase? = null,
    val inputAlsoUsedBy: Set<String> = emptySet(), val outcome: Outcome? = null, val terminalOrigin: Origin? = null, val call: RecordedCall? = null,
    val summary: String? = null, val measure: StepMeasure? = null, val requestResult: String? = null,
    val searchBody: String = if (stepInk != null) body else "",
    val observedAtMs: Long? = null,
) {
    fun visibleIn(version: String?) = generation == null || generation == version || version in inputAlsoUsedBy
}
internal data class TurnLabels(
    val heading: String, val stamp: String, val lines: List<CardLine>,
)
internal data class VersionTiming(
    val start: RailTime?, val end: RailTime?, val outcome: Outcome?, val origin: Origin?,
)
internal data class StoredTurnCard(
    val turn: EventHead, val labels: TurnLabels, val start: RailTime?, val end: RailTime?,
    val outcome: Outcome?, val terminalOrigin: Origin?, val generations: List<String>, val recordedGeneration: String?,
    val headingTimeMs: Long? = turn.searchTime,
    val versionTimings: Map<String, VersionTiming> = emptyMap(),
) {
    private val phases = labels.lines.mapNotNull { it.phase }
    private val inks = labels.lines.associate { it.id to it.stepInk }
    val timing = turnRail(start, end, phases, 1.0)
    val railBands = when (timing) {
        is TurnRail.Measured -> timing.spans.map { RailBand(inks[it.event], it.topPx, it.bottomPx) }
        TurnRail.Unavailable.OVERLAP -> if (phases.any { inks[it.event] == PhaseInk.CONNECTION })
            connectionOverlapBands(start, end, phases, inks) else emptyList()
        else -> emptyList()
    }
    // Attempts annotate transport. The summary counts the same content and tool steps as search.
    private val stepCount = labels.lines.count { it.stepInk != null && it.stepInk != PhaseInk.CONNECTION }

    fun title(resources: Resources) = resources.getString(R.string.timeline_preview_turn_number, turn.number)

    // Only the card preview follows a browsed generation. Keep the full, recorded
    // projection for searching other versions and for returning to chat.
    fun previewVersion(id: String?): StoredTurnCard {
        val timing = versionTimings[id] ?: return this
        return copy(labels = labels.copy(lines = labels.lines.filter { it.visibleIn(id) }),
            start = timing.start, end = timing.end, outcome = timing.outcome, terminalOrigin = timing.origin)
    }

    fun generationForMatch(event: String, current: String?): String? {
        if (event in generations) return event
        val line = labels.lines.firstOrNull { it.id == event } ?: return current
        return if (line.visibleIn(current)) current else line.generation
    }

    fun metrics(resources: Resources) = resources.turnMetrics(recordedMillis(start, end), stepCount, outcome)
}

// Split this bounded fixture at observed endpoints once per card. Parallel connections share one
// band. Where different kinds overlap, neither owns the interval exclusively.
private fun connectionOverlapBands(start: RailTime?, end: RailTime?, phases: List<RecordedPhase>,
    inks: Map<String, PhaseInk?>): List<RailBand> {
    val intervals = phases.mapNotNull { phase ->
        val measured = turnRail(start, end, listOf(phase), 1.0) as? TurnRail.Measured ?: return emptyList()
        measured.spans.singleOrNull { it.event == phase.event }
    }
    val edges = sortedSetOf(0.0, 1.0)
    intervals.forEach {
        edges.add(it.topPx)
        edges.add(it.bottomPx)
    }
    return edges.zipWithNext { from, to ->
        val kinds = intervals.filter { it.topPx <= from && it.bottomPx >= to }.map { inks[it.event] }.distinct()
        RailBand(kinds.singleOrNull(), from, to)
    }
}

internal fun Resources.connectionLabel(number: Long): String =
    getString(if (number == 1L) R.string.timeline_preview_attempt else R.string.timeline_preview_reconnect, number)

internal fun Resources.turnMetrics(millis: Long?, stepCount: Int, outcome: Outcome?): String {
    val elapsed = millis?.let { elapsedTime(it) } ?: "—"
    val steps = if (stepCount > 0 || outcome == Outcome.COMPLETED)
        getQuantityString(R.plurals.timeline_preview_steps, stepCount, stepCount)
    else getString(R.string.timeline_preview_steps_unknown)
    return getString(R.string.timeline_preview_metrics, elapsed, steps)
}

internal fun recordedMillis(start: RailTime?, end: RailTime?): Long? {
    if (start == null || end == null || start.clockRun != end.clockRun ||
        start.elapsedMs < 0 || end.elapsedMs < start.elapsedMs) return null
    return end.elapsedMs - start.elapsedMs
}

internal fun Resources.elapsedTime(millis: Long): String {
    require(millis >= 0)
    val hundredths = millis / 10 + if (millis % 10 >= 5) 1 else 0
    val seconds = getString(R.string.timeline_preview_elapsed_seconds, hundredths / 100 % 60, hundredths % 100)
    val minutes = hundredths / 6_000
    return when {
        minutes >= 60 -> getString(R.string.timeline_preview_elapsed_hours, minutes / 60, minutes % 60, seconds)
        minutes > 0 -> getString(R.string.timeline_preview_elapsed_minutes, minutes, seconds)
        else -> seconds
    }
}
internal fun EventHead.startStamp(timestamps: TurnTimeFormatter) = startStamp(observedAtMs, origin, timestamps)

internal fun startStamp(observedAtMs: Long, origin: Origin, timestamps: TurnTimeFormatter): String =
    if (origin == Origin.RECOVERY || observedAtMs < 0) "—" else timestamps.format(observedAtMs)
