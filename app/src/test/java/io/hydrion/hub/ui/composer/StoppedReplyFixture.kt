package io.hydrion.hub.ui.composer

import android.os.Looper
import androidx.compose.ui.test.junit4.ComposeTestRule
import io.hydrion.hub.model.HubViewModel
import io.hydrion.hub.model.Role
import org.robolectric.Shadows.shadowOf

/** Seed an existing turn for controls that operate on a real reply after Send. */
internal fun ComposeTestRule.seedStoppedReply(
    vm: HubViewModel, prompt: String, model: String = "Hydrion",
    search: String? = null, imageTool: String? = null
): String {
    val (threadId, previousReplyId) = runOnIdle {
        val chat = vm.state.value.current
        vm.setDraft(prompt)
        vm.send(model, search = search, imageTool = imageTool, remoteModel = null)
        chat.id to chat.messages.lastOrNull()?.id
    }
    waitUntil(10_000) {
        shadowOf(Looper.getMainLooper()).idle()
        val chat = vm.state.value.current
        val reply = chat.messages.lastOrNull()
        chat.id == threadId && reply != null && reply.id != previousReplyId &&
            reply.role == Role.Assistant && reply.prompt == prompt.trim()
    }
    return runOnIdle {
        val replyId = vm.state.value.current.messages.last().id
        vm.stop()
        replyId
    }
}
