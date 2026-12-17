package io.hydrion.hub.ui

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.staticCompositionLocalOf

internal data class ChatReadingAnchor(val message: String, val offset: Int, val turn: String, val following: Boolean)

/** Lives with a single thread pager. Both surfaces report keys from measured lazy items. */
internal class ConversationReadingPosition(val timelineAtRest: () -> Boolean) {
    var captureChat: () -> ChatReadingAnchor? = { null }
    var restoreChat: (ChatReadingAnchor) -> Unit = {}
    private var original: ChatReadingAnchor? = null
    var locateChat: suspend (String) -> Unit = {}
    var timelineTurn: String? = null

    fun enterTimeline(): String? {
        timelineTurn = null
        original = captureChat()
        return original?.turn
    }

    suspend fun returnToChat() {
        val target = timelineTurn
        val entry = original
        if (target != null && target != entry?.turn) locateChat(target)
        else entry?.let(restoreChat)
        timelineTurn = null
        original = null
    }
}

internal val LocalConversationReading = staticCompositionLocalOf<ConversationReadingPosition?> { null }

internal fun LazyListState.readingKey(preferWhole: Boolean = false): String? {
    val layout = layoutInfo
    val top = layout.viewportStartOffset + layout.beforeContentPadding
    val bottom = layout.viewportEndOffset - layout.afterContentPadding
    if (preferWhole) layout.visibleItemsInfo.firstOrNull {
        it.offset >= top && it.offset + it.size <= bottom && it.key is String
    }?.let { return it.key as String }
    return layout.visibleItemsInfo.firstOrNull { it.offset + it.size > top && it.offset < bottom }?.key as? String
}
