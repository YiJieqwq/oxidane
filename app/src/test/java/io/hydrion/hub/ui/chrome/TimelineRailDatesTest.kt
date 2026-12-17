package io.hydrion.hub.ui.chrome

import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Test

class TimelineRailDatesTest {
    private val zone = ZoneId.of("UTC")

    private fun marks(vararg times: String?) = railDateMarks(times.size,
        { i -> times[i]?.let { Instant.parse(it).toEpochMilli() } }, 3, zone, Locale.US)

    @Test fun usesRecordedDatesAtAnAppropriatePrecisionAndSkipsMissingTurns() {
        assertEquals(emptyList<RailDateMark>(), marks(null, null))
        assertEquals(listOf(RailDateMark(1, "00:00:00.047"), RailDateMark(3, "00:00:00.210")),
            marks(null, "2025-01-01T00:00:00.047Z", null, "2025-01-01T00:00:00.210Z"))
        assertEquals(listOf(RailDateMark(0, "2023"), RailDateMark(2, "2025"), RailDateMark(4, "2029")),
            marks("2023-02-01T00:00:00Z", null, "2025-06-01T00:00:00Z", null, "2029-01-31T00:00:00Z"))
        assertEquals(listOf(RailDateMark(0, "08:15:30.100")),
            marks("2026-12-02T08:15:30.100Z", "2026-12-02T08:15:30.100Z"))
    }
}
