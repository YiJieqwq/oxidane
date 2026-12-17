package io.hydrion.hub.timeline

sealed interface TurnWindow {
    data class Before(val cursor: Long) : TurnWindow
    data class After(val cursor: Long) : TurnWindow
    data class Around(val turnId: String) : TurnWindow
}

/** One thread at one fixed watermark. All reads return up to the requested number of turns in chronological order. */
interface TurnPageReader<T> {
    /** The paging key for this ordering: event sequence for recorded turns, local ordinal for fork copies. */
    fun cursorOf(turn: T): Long

    /** Both directions exclude the cursor. */
    suspend fun older(beforeCursor: Long, limit: Int): List<T>
    suspend fun newer(afterCursor: Long, limit: Int): List<T>

    /** The last row is the requested stable ID. Return an empty list if it is absent from this snapshot. */
    suspend fun windowAt(turnId: String, limit: Int): List<T>
}

/** Place a visible anchor first when enough successors exist; fill the remaining space with earlier turns. */
suspend fun <T> TurnPageReader<T>.turnPage(window: TurnWindow, limit: Int): List<T> {
    require(limit in 1..128)
    return when (window) {
        is TurnWindow.Before -> older(window.cursor, limit)
        is TurnWindow.After -> newer(window.cursor, limit)
        is TurnWindow.Around -> {
            val preceding = windowAt(window.turnId, limit)
            if (preceding.isEmpty()) return older(Long.MAX_VALUE, limit)
            if (limit == 1) return preceding
            val successors = newer(cursorOf(preceding.last()), limit - 1)
            preceding.takeLast(limit - successors.size) + successors
        }
    }
}
