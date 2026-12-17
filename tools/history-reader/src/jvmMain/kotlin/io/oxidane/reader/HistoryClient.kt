package io.oxidane.reader

import io.hydrion.hub.timeline.ChatHistoryReader
import io.hydrion.hub.timeline.RecordedThreadReader
import io.hydrion.hub.timeline.RecordedTurnPage
import io.hydrion.hub.timeline.TurnWindow

/** A headless consumer of the public artifact. The host supplies its read-only storage adapter. */
class HistoryClient(private val history: ChatHistoryReader) {
    suspend fun threads(): List<String> = history.threadIds()

    suspend fun chat(threadId: String) = history.readChat(threadId)

    suspend fun selectedMessages(threadId: String): List<Pair<String, String>>? =
        chat(threadId)?.messages?.map { it.sourceId to it.text }

    suspend fun open(threadId: String): Timeline? = history.openRecordedThread(threadId)?.let(::Timeline)

    class Timeline internal constructor(private val reader: RecordedThreadReader) : AutoCloseable {
        val threadOrder get() = reader.threadOrder
        val watermark get() = reader.watermark
        private var after = 0L

        suspend fun next(limit: Int): RecordedTurnPage {
            val page = reader.page(TurnWindow.After(after), limit)
            page.nextAfter?.let { after = it }
            return page
        }

        fun rewind() { after = 0L }
        override fun close() = reader.close()
    }
}
