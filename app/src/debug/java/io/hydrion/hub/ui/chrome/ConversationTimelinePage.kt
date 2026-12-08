package io.hydrion.hub.ui.chrome

import androidx.compose.runtime.Composable
import io.hydrion.hub.model.Conversation
import io.hydrion.hub.timeline.preview.ChatTimelinePage
import io.hydrion.hub.model.HubViewModel
import io.hydrion.hub.model.LocalAssistant
import io.hydrion.hub.timeline.preview.RecordedConversationPage

@Composable
internal fun ConversationTimelinePage(chat: Conversation, assistant: LocalAssistant?, vm: HubViewModel) {
    val source = vm.timeline
    if (source == null) requireNotNull(vm.threadStore).let { store ->
        ChatTimelinePage(store, chat.id, store.revision)
    }
    else RecordedConversationPage(source, chat.id)
}
