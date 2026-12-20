package io.hydrion.hub.timeline.preview

import android.content.res.Resources
import io.hydrion.hub.R
import io.hydrion.hub.timeline.Observation
import io.hydrion.hub.timeline.Origin
import io.hydrion.hub.timeline.RailTime
import io.hydrion.hub.timeline.TimelineFact as Fact
import io.hydrion.hub.timeline.search.SearchRecord
import io.hydrion.hub.timeline.search.TimelineSearchSource
import io.hydrion.hub.ui.TurnTimeFormatter
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import java.util.UUID

internal val fieldNotesThread: UUID = UUID.fromString("8ed0a705-45da-4328-9193-aeca14366355")

/** Public search fixtures only. The reader has no database, path or transport handle. */
internal class FieldNotesSearchSource(events: List<Observation>, resources: Resources, zone: ZoneId) : TimelineSearchSource {
    private val rows by lazy { FieldNotesProjection(events, resources, zone).build() }
    override fun read(thread: UUID): List<SearchRecord> = if (thread == fieldNotesThread) rows else emptyList()
}

private class FieldNotesProjection(events: List<Observation>, private val res: Resources, zone: ZoneId) {
    private val timestamps = TurnTimeFormatter.from(res, zone)
    private val observations = events.associateBy { it.id }
    private val ends = events.filter { it.fact is Fact.EntityEnd }.associateBy { (it.fact as Fact.EntityEnd).entity }
    private val selectedVersions = buildMap {
        for (event in events) when (val fact = event.fact) {
            is Fact.Generation -> put(fact.turn, event.id)
            is Fact.GenerationSelected -> put((observations.getValue(fact.generation).fact as Fact.Generation).turn, fact.generation)
            else -> Unit
        }
    }
    private val rows = mutableListOf<SearchRecord>()
    private fun observation(id: String) = observations.getValue(id)
    private fun time(id: String) = observation(id).takeIf { it.origin != Origin.RECOVERY && it.observedAtMs >= 0 }
        ?.let { Instant.ofEpochMilli(it.observedAtMs) }
    private fun input(id: String) = (observation(id).fact as Fact.Input).text
    private fun Observation.clock() = clockRun?.let { run -> elapsedMs?.let { RailTime(run, it) } }

    // Stable public ordinals are part of this authored sample. No SQLite key, list index
    // or match position is a public ID. Multiple facts may navigate to one display row.
    fun build(): List<SearchRecord> {
        val atlas = turn("atlas", 1, "atlas-input", 103)
        val atlasV1 = generation(atlas, "atlas-v1", 1)
        val atlasAttempt = attempt(atlasV1, "atlas-attempt", 1)
        stream(atlasAttempt, "atlas-text", "atlas-text-end", 1, 110, 111, "text")

        val field = turn("field", 2, "field-input", 203)
        val fieldV1 = generation(field, "field-v1", 1)
        val first = attempt(fieldV1, "field-attempt1", 1)
        stream(first, "field-thought", "field-thought-end", 1, 240, 241, "reasoning")
        val call = observation("field-call").fact as Fact.ToolProposed
        rows += SearchRecord(fieldNotesThread, field.turnKey, "field-call", "event", 250, field.turn, 1, 1,
            time("field-call"), res.getString(R.string.timeline_preview_tool), call.name,
            type = "function_call", from = "assistant", phase = "begin", toolName = call.name)
        val result = observation("field-result").fact as Fact.ToolResult
        rows += SearchRecord(fieldNotesThread, field.turnKey, "field-call", "event", 270, field.turn, 1, 1,
            time("field-result"), type = "function_call_output", from = "tool", phase = "end",
            state = result.outcome.name.lowercase(Locale.ROOT), sourceId = "field-result")
        userInput(fieldV1, "field-units", 255, R.string.timeline_preview_shared_input)
        steerTransition(fieldV1, "field-units-applied", 256)
        userInput(fieldV1, "field-steer", 260, R.string.timeline_preview_steer)
        steerTransition(fieldV1, "field-accepted", 261)
        steerTransition(fieldV1, "field-applied", 262)
        val second = attempt(fieldV1, "field-attempt2", 2)
        stream(second, "field-reply", "field-reply-end", 3, 280, 281, "text")
        val fieldV2 = generation(field, "field-v2", 2)
        userInput(fieldV2, "field-v2-input", 290, R.string.timeline_preview_input)
        val alternate = attempt(fieldV2, "field-v2-attempt", 1)
        stream(alternate, "field-v2-reply", "field-v2-end", 1, 295, 296, "text")

        val sketch = turn("sketch", 3, "sketch-input", 303)
        generation(sketch, "sketch-v1", 1)
        val steps = rows.filter { it.layer == "item" || (it.type == "function_call" && it.phase == "begin") }
            .groupingBy { it.turnKey }.eachCount()
        return rows.map { row ->
            if (row.layer != "turn") row else {
                val end = ends[row.turnKey]
                val elapsed = recordedMillis(observation(row.turnKey).clock(), end?.clock())
                val metrics = res.turnMetrics(elapsed, steps.getOrDefault(row.turnKey, 0), (end?.fact as? Fact.EntityEnd)?.outcome)
                row.copy(label = row.label + " " + metrics)
            }
        }
    }

    private fun turn(id: String, number: Long, inputId: String, inputNumber: Long): SearchRecord {
        val start = observation(id)
        val outcome = (ends[id]?.fact as? Fact.EntityEnd)?.outcome
        val label = listOf(res.getString(R.string.timeline_preview_turn_number, number), "#$number",
            startStamp(start.observedAtMs, start.origin, timestamps))
            .joinToString(" ")
        val body = input(inputId)
        val row = SearchRecord(fieldNotesThread, id, id, "turn", number, number,
            time = time(id), label = label, content = body, state = outcome?.name?.lowercase(Locale.ROOT), visibleText = body)
        rows += row
        rows += SearchRecord(fieldNotesThread, id, id, "event", inputNumber, number, 1,
            time = time(inputId), content = body, type = "input", from = "user", sourceId = inputId, visibleText = body)
        return row
    }

    private fun generation(turn: SearchRecord, id: String, number: Long): SearchRecord {
        val label = if (selectedVersions[turn.turnKey] == id) R.string.timeline_preview_selected else R.string.timeline_preview_generation
        return SearchRecord(fieldNotesThread, turn.turnKey, id, "generation", number, turn.turn, number,
            time = time(id), label = res.getString(label, number)).also(rows::add)
    }

    private fun attempt(generation: SearchRecord, id: String, number: Long): SearchRecord =
        SearchRecord(fieldNotesThread, generation.turnKey, id, "attempt", number, generation.turn, generation.number,
            number, time(id), res.connectionLabel(number)).also(rows::add)

    private fun userInput(generation: SearchRecord, id: String, number: Long, label: Int) {
        val fact = observation(id).fact as Fact.Input
        rows += SearchRecord(fieldNotesThread, generation.turnKey, id, "event", number, generation.turn, generation.number,
            time = time(id), label = res.getString(label), content = fact.text,
            type = if (fact.steer) "steer" else "input", from = "user", state = if (fact.steer) "submitted" else null,
            visibleText = fact.text)
    }

    private fun steerTransition(generation: SearchRecord, id: String, number: Long) {
        val (target, state) = when (val fact = observation(id).fact) {
            is Fact.SteerAccepted -> fact.input to "accepted"
            is Fact.SteerAppliedToResponse -> fact.input to "applied"
            else -> error("Expected an observed steer transition")
        }
        rows += SearchRecord(fieldNotesThread, generation.turnKey, target, "event", number, generation.turn,
            generation.number, time = time(id), type = "steer", state = state, sourceId = id)
    }

    private fun stream(parent: SearchRecord, beginId: String, endId: String, itemNumber: Long,
        beginNumber: Long, endNumber: Long, type: String) {
        val end = observation(endId).fact as Fact.ItemEnd
        val label = res.getString(if (type == "reasoning") R.string.turn_thinking else R.string.timeline_reply)
        val item = SearchRecord(fieldNotesThread, parent.turnKey, beginId, "item", itemNumber, parent.turn,
            parent.generation, parent.attempt, time(beginId), label, end.visibleText.orEmpty(), type, "assistant",
            end.outcome.name.lowercase(Locale.ROOT), visibleText = end.visibleText)
        rows += item
        rows += item.copy(layer = "event", number = beginNumber, phase = "begin", content = "", visibleText = null, state = null)
        rows += item.copy(layer = "event", number = endNumber, phase = "end", time = time(endId), sourceId = endId)
    }
}
