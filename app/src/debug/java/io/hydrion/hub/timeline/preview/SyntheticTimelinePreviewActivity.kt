package io.hydrion.hub.timeline.preview

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import io.hydrion.hub.R
import io.hydrion.hub.timeline.*
import io.hydrion.hub.timeline.TimelineFact as Fact
import io.hydrion.hub.ui.theme.HydrionTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files
import java.time.Instant

/** Private debug entry. It accepts no path or thread identifier from the caller. */
class SyntheticTimelinePreviewActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            HydrionTheme {
                Surface(color = MaterialTheme.colorScheme.background) {
                    var session by remember { mutableStateOf<Pair<StoredTurnPreview, List<Observation>>?>(null) }
                    var failed by remember { mutableStateOf(false) }
                    LaunchedEffect(Unit) {
                        var scratch: File? = null
                        var opened: StoredTurnPreview? = null
                        try {
                            session = withContext(Dispatchers.IO) {
                                val parent = Files.createTempDirectory(cacheDir.toPath(), "timeline-preview-").toFile()
                                scratch = parent
                                val fixture = seedPreviewTimeline(parent)
                                val reader = StoredTurnPreview.open(fixture.directory, fixture.connections)
                                opened = reader
                                reader to fixture.events
                            }
                            awaitCancellation()
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (error: Exception) {
                            failed = true
                        } finally {
                            withContext(NonCancellable + Dispatchers.IO) {
                                opened?.close()
                                scratch?.deleteRecursively()
                            }
                        }
                    }
                    val current = session
                    if (current != null) RecordedTimelineScreen(current.first, current.second)
                    else Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        if (failed) Text(stringResource(R.string.timeline_preview_failed)) else CircularProgressIndicator()
                    }
                }
            }
        }
    }
}

internal const val FieldNotesThread = "tidal-notes"

/** Only writes to a fresh caller-owned fixture directory. No providers, tools or network clients are created. */
private data class SeededTimeline(val directory: File, val events: List<Observation>, val connections: List<RecordedPhase>)

private suspend fun seedPreviewTimeline(parent: File): SeededTimeline {
    val settings = TimelineSettings("Field assistant", "fixture", "field-notes")
    return ThreadTimeline.create(parent, FieldNotesThread, settings).use { store ->
        val events = fieldNotesObservations(store.initialSettings)
        store.append(events)
        SeededTimeline(File(parent, FieldNotesThread), events, fieldNotesConnectionTrace())
    }
}

private const val fixtureClock = "fixture-clock"

/** Explicit dial-start and transport-ready observations from the synthetic transport, keyed by attempt.
 * Format 1 has no connection-ready fact. Dispatch, response and first item times are independent. */
internal fun fieldNotesConnectionTrace(): List<RecordedPhase> {
    fun dial(attempt: String, started: Long, ready: Long?) =
        RecordedPhase(attempt, RailTime(fixtureClock, started), ready?.let { RailTime(fixtureClock, it) })
    return listOf(
        dial("atlas-attempt", 0, null),
        dial("field-attempt1", 60_000, 61_000),
        dial("field-attempt2", 74_000, 76_000),
        dial("field-v2-attempt", 77_000, 77_000),
    )
}

/** The same authored sample can be read directly in memory, without creating a database. */
internal fun fieldNotesObservations(revision: String): List<Observation> {
    val base = Instant.parse("2025-11-29T19:23:47Z").toEpochMilli()
    fun event(id: String, ms: Long, fact: Fact, origin: Origin = Origin.CLIENT) =
        Observation(id, fact, base + ms, origin, clockRun = fixtureClock, elapsedMs = ms)
    val firstInput = "Choose a site for the survey"
    val fieldInput = "Survey the tidal pools"
    val units = "Use metric units."
    val secondInput = "Compare the two sites in one sentence."
    return listOf(
        event("atlas", 0, Fact.Turn),
        event("atlas-v1", 0, Fact.Generation("atlas")),
        event("atlas-input", 0, Fact.Input("atlas-v1", firstInput)),
        event("atlas-request", 0, Fact.Request("atlas-v1")),
        event("atlas-attempt", 0, Fact.Attempt("atlas-v1")),
        event("atlas-send", 0, Fact.Dispatch("atlas-request", "atlas-attempt", revision, listOf(InputSlice("atlas-input", firstInput)))),
        event("atlas-response", 0, Fact.Response("atlas-send", "site-response"), Origin.PROVIDER),
        event("atlas-text", 0, Fact.ItemBegin("atlas-response", "reply", "atlas-input", ItemType.TEXT), Origin.PROVIDER),
        event("atlas-text-end", 4_000, Fact.ItemEnd("atlas-response", "reply", Outcome.COMPLETED,
            base + 4_000, "Start with the shallow pools at survey marker 250."), Origin.PROVIDER),
        event("atlas-ended", 4_000, Fact.EntityEnd("atlas", Outcome.CANCELLED, base + 4_000)),
        event("field", 60_000, Fact.Turn),
        event("field-v1", 60_000, Fact.Generation("field")),
        event("field-input", 60_000, Fact.Input("field-v1", fieldInput)),
        event("field-request", 60_000, Fact.Request("field-v1")),
        event("field-attempt1", 60_000, Fact.Attempt("field-v1")),
        event("field-send", 60_000, Fact.Dispatch("field-request", "field-attempt1", revision, listOf(InputSlice("field-input", fieldInput)))),
        event("field-response", 61_300, Fact.Response("field-send", "survey-response"), Origin.PROVIDER),
        event("field-opaque", 61_300, Fact.Opaque("field-response", "fixture-data",
            "fixture-only provider bytes".toByteArray(), null), Origin.PROVIDER),
        event("field-thought", 61_500, Fact.ItemBegin("field-response", "thought", "field-input", ItemType.REASONING), Origin.PROVIDER),
        event("field-thought-end", 63_000, Fact.ItemEnd("field-response", "thought", Outcome.COMPLETED,
            base + 63_000, "Compare the water depth at the two sites."), Origin.PROVIDER),
        event("field-function", 62_900, Fact.ItemBegin("field-response", "function-item", "field-input", ItemType.FUNCTION), Origin.PROVIDER),
        event("field-function-end", 63_000, Fact.ItemEnd("field-response", "function-item", Outcome.COMPLETED,
            base + 63_000), Origin.PROVIDER),
        event("field-call", 63_000, Fact.ToolProposed("field-response", "sample", "read_sample_depths"), Origin.PROVIDER),
        event("field-execution", 63_000, Fact.ToolExecution("field-call")),
        event("field-units", 64_000, Fact.Input("field-v1", units, steer = true)),
        event("field-units-applied", 64_000, Fact.SteerAppliedToResponse("field-units", "field-response"), Origin.PROVIDER),
        event("field-attempt2", 74_000, Fact.Attempt("field-v1")),
        event("field-resend", 74_000, Fact.Dispatch("field-request", "field-attempt2", revision, listOf(InputSlice("field-input", fieldInput)))),
        event("field-resumed", 76_000, Fact.Response("field-resend", "survey-response"), Origin.PROVIDER),
        // Written after the reconnect, but observed earlier within the same turn.
        event("field-steer", 67_000, Fact.Input("field-v1", "Include the north inlet.", steer = true)),
        event("field-accepted", 67_000, Fact.SteerAccepted("field-steer")),
        event("field-applied", 67_000, Fact.SteerAppliedToResponse("field-steer", "field-response"), Origin.PROVIDER),
        event("field-result", 75_000, Fact.ToolResult("field-execution", ToolOutcome.SUCCEEDED, "fixture-only raw depth result")),
        event("field-reply", 76_000, Fact.ItemBegin("field-resumed", "reply", "field-steer", ItemType.TEXT), Origin.PROVIDER),
        event("field-reply-end", 77_000, Fact.ItemEnd("field-resumed", "reply", Outcome.COMPLETED,
            base + 77_000, "Both pools are shallow. The eastern pool holds water longer."), Origin.PROVIDER),
        event("field-v2", 77_000, Fact.Generation("field")),
        event("field-v2-input", 77_000, Fact.Input("field-v2", secondInput)),
        event("field-v2-request", 77_000, Fact.Request("field-v2")),
        event("field-v2-attempt", 77_000, Fact.Attempt("field-v2")),
        event("field-v2-send", 77_000, Fact.Dispatch("field-v2-request", "field-v2-attempt",
            revision, listOf(InputSlice("field-input", fieldInput), InputSlice("field-units", units),
                InputSlice("field-v2-input", secondInput)))),
        event("field-v2-response", 77_000, Fact.Response("field-v2-send", "alternate-response"), Origin.PROVIDER),
        event("field-v2-reply", 77_000, Fact.ItemBegin("field-v2-response", "reply", "field-v2-input", ItemType.TEXT), Origin.PROVIDER),
        event("field-v2-end", 80_000, Fact.ItemEnd("field-v2-response", "reply", Outcome.COMPLETED,
            base + 80_000, "The western pool drains first."), Origin.PROVIDER),
        event("field-selected", 80_000, Fact.GenerationSelected("field-v1")),
        event("field-done", 80_000, Fact.EntityEnd("field", Outcome.COMPLETED, base + 80_000)),
        event("sketch", 120_000, Fact.Turn),
        event("sketch-v1", 120_000, Fact.Generation("sketch")),
        event("sketch-input", 120_000, Fact.Input("sketch-v1", "Sketch the shoreline")),
        // Recovery knows this turn was interrupted, without an observed end instant.
        Observation("sketch-interrupted", Fact.EntityEnd("sketch", Outcome.INTERRUPTED), base + 180_000, Origin.RECOVERY),
    )
}
