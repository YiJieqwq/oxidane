package io.oxidane.reader

import io.hydrion.hub.timeline.TurnWindow
import io.hydrion.hub.timeline.turnPage
import java.io.File

data class SelectedReply(val source: String, val version: Int, val text: String)
data class ReplyTurn(val id: String, val cursor: Long, val replies: List<SelectedReply>)
data class ReplyPage(val turns: List<ReplyTurn>, val hasPrevious: Boolean, val hasNext: Boolean)

/** A validated, in-memory snapshot of one export. Only selected Assistant text leaves the adapter. */
class ReplyBook private constructor(private val timeline: PackageTimeline) {
    val thread get() = timeline.thread

    companion object {
        fun open(file: File) = ReplyBook(readPackage(file, includeReplyText = true))
    }

    suspend fun page(boundary: Long = 0, backwards: Boolean = false, size: Int = 16): ReplyPage {
        val window = if (backwards) TurnWindow.Before(boundary) else TurnWindow.After(boundary)
        val rows = timeline.turnPage(window, size)
        val first = rows.firstOrNull()?.cursor
        val last = rows.lastOrNull()?.cursor
        return ReplyPage(rows.map { turn ->
            ReplyTurn(turn.id, turn.cursor, turn.selected.mapNotNull { revision ->
                revision.replyText?.let { SelectedReply(revision.selection.sourceId, revision.selection.version, it) }
            })
        }, first != null && timeline.older(first, 1).isNotEmpty(), last != null && timeline.newer(last, 1).isNotEmpty())
    }
}
