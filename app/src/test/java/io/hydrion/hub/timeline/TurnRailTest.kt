package io.hydrion.hub.timeline

import org.junit.Assert.*
import org.junit.Test

class TurnRailTest {
    private fun t(ms: Long) = RailTime("recording", ms)
    private val phases = listOf(RecordedPhase("connect", t(100), t(3_100)),
        RecordedPhase("reason", t(3_100), t(15_100)), RecordedPhase("context", t(15_100), t(20_100)))

    @Test fun oneTurnUsesItsOwnHeightOnEveryAnimationFrame() {
        for (height in listOf(20.0, 87.0, 200.0, 20.0)) {
            val spans = (turnRail(t(100), t(20_100), phases, height) as TurnRail.Measured).spans
            assertEquals(0.0, spans.first().topPx, 0.0)
            assertEquals(height, spans.last().bottomPx, 0.0)
            assertEquals(listOf("connect", "reason", "context"), spans.map { it.event })
            listOf(0.15, 0.60, 0.25).forEachIndexed { i, share ->
                assertEquals(share * height, spans[i].bottomPx - spans[i].topPx, 1e-9)
            }
        }
    }

    @Test fun keepsGapsUnassignedAndFlagsMissingOverlappingOrCrossClockDurations() {
        assertEquals(TurnRail.Unavailable.MISSING_TIME, turnRail(t(100), null, phases, 20.0))
        assertEquals(TurnRail.Unavailable.MISSING_TIME, turnRail(t(100), t(20_100),
            listOf(RecordedPhase("missing", t(100), null)), 20.0))
        assertEquals(TurnRail.Unavailable.OVERLAP, turnRail(t(100), t(20_100),
            phases + RecordedPhase("parallel", t(200), t(300)), 20.0))
        assertEquals(TurnRail.Unavailable.INCOMPARABLE_CLOCK, turnRail(t(100), RailTime("restart", 20_100), phases, 20.0))
        val gap = (turnRail(t(100), t(20_100), phases.drop(1), 20.0) as TurnRail.Measured).spans.first()
        assertEquals(RailSpan(null, 0.0, 3.0), gap)
    }

    @Test fun openingAndEveryClosingHorizontalDividerHaveIndependentStatus() {
        val one = turnDividers(true, null)
        assertEquals(TurnDividers(DividerStroke.SOLID, DividerStroke.DASHED), one)
        assertEquals(TurnDividers(DividerStroke.SOLID, DividerStroke.SOLID), turnDividers(true, Outcome.COMPLETED))
        for (incomplete in listOf(null, Outcome.INTERRUPTED, Outcome.CANCELLED, Outcome.FAILED)) {
            assertEquals(TurnDividers(null, DividerStroke.DASHED), turnDividers(false, incomplete))
        }
        assertEquals(TurnDividers(null, DividerStroke.SOLID), turnDividers(false, Outcome.COMPLETED))
    }
}
