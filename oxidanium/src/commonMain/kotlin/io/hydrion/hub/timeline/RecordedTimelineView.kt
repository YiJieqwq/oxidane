package io.hydrion.hub.timeline

import io.hydrion.hub.model.Message

interface RecordedTimelineSource {
    suspend fun openCardView(thread: String, at: Long? = null): RecordedTimelineView?
}

/** One thread instance, event watermark and reply selection. Bodies are resolved at read time. */
interface RecordedTimelineView {
    val threadId: String
    val watermark: Long
    suspend fun cards(window: TurnWindow, limit: Int): TimelineCardWindow
    suspend fun landmarks(numbers: List<Long>): List<RailLandmark>
}

const val MAX_RAIL_MARKERS = 256

data class RailPoint(val number: Long, val id: String, val time: Long?)
data class RailLandmark(val point: RailPoint, val complete: Boolean)
data class TimelineCardWindow(val cards: List<TimelineCardFacts>, val first: String?, val last: String?, val range: LongRange?,
    val totalTurns: Int? = null)
data class InputReference(val event: String, val deleted: Boolean)
data class DisplayGeneration(val candidates: List<String>, val id: String?, val terminal: EventHead?)

data class TimelineCardFacts(
    val display: DisplayGeneration,
    val recorded: RecordedChatTurn, val events: List<EventHead>, val deleted: Set<String>,
    val bodies: Map<String, Message>, val copies: List<Message>, val writes: RequestWriteSnapshot,
    val references: Map<String, List<InputReference>>,
)
