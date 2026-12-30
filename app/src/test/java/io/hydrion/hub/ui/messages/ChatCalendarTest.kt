package io.hydrion.hub.ui.messages

import io.hydrion.hub.R
import io.hydrion.hub.model.Message
import io.hydrion.hub.model.Role
import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Test

class ChatCalendarTest {
    private val shanghai = ZoneId.of("Asia/Shanghai")
    private fun labels(vararg instants: String, zone: ZoneId = shanghai): List<Int?> {
        val rows = instants.map { Message(role = Role.User, createdAt = Instant.parse(it).toEpochMilli()) }
        return rows.indices.map { chatDateAt(rows, it, zone).occasion }
    }

    @Test fun localMidnightAndTheFollowingDayHaveIndependentOwners() {
        assertEquals(listOf(null, R.string.turn_christmas_eve, null, R.string.turn_christmas_day, null),
            labels("2026-12-23T15:59:59.999Z", "2026-12-23T16:00:00Z", "2026-12-24T15:59:59.999Z",
                "2026-12-24T16:00:00Z", "2026-12-25T16:00:00Z"))
    }

    @Test fun oneInstantCanFallOnDifferentLocalDates() {
        val time = "2026-12-24T12:30:00Z"
        assertEquals(listOf(R.string.turn_christmas_eve), labels(time))
        assertEquals(listOf(R.string.turn_christmas_day), labels(time, zone = ZoneId.of("Pacific/Kiritimati")))
        assertEquals(listOf(null), labels("2026-12-24T00:01:00Z", zone = ZoneId.of("America/Los_Angeles")))
    }

    @Test fun tiesAndNonContiguousDatesUseTranscriptOrderIncludingTheYear() {
        assertEquals(listOf(R.string.turn_christmas_eve, null, R.string.turn_new_year, null, R.string.turn_christmas_eve),
            labels("2026-12-24T07:00:00Z", "2026-12-24T07:00:00Z", "2026-12-31T16:00:00Z",
                "2026-12-24T01:00:00Z", "2027-12-24T07:00:00Z"))
    }

    @Test fun missingTimestampDoesNotTakeTheFirstNewYearLabel() {
        assertEquals(listOf(null, R.string.turn_new_year, null),
            labels("1970-01-01T00:00:00Z", "1970-01-01T00:00:00.001Z", "1970-01-01T00:00:00.002Z"))
    }
}
