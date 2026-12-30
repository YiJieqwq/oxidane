package io.hydrion.hub.model

import android.icu.text.BreakIterator
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** A proposal has no persistence or dispatch capability. Hold a specific visible revision,
 * never a row number or a reference to whatever thread happens to be open on confirmation. */
internal class TimelineTarget(
    val thread: String,
    val instance: String,
    val reply: Message,
    val versions: MessageVersions?,
) {
    private val invalidated = MutableStateFlow(false)
    val selectionChanged = invalidated.asStateFlow()

    fun invalidateSelection() {
        invalidated.value = true
    }

    fun matches(chat: Conversation, currentInstance: String?): Boolean =
        !invalidated.value && currentInstance == instance && chat.id == thread &&
            chat.mode == Mode.Chat && !chat.archived &&
            chat.versions[reply.id] == versions && chat.messages.singleOrNull { it.id == reply.id } == reply &&
            chat.messages.none { it.status.isActive }

    fun preview(start: Int, end: Int, summary: String): String? {
        if (invalidated.value) return null
        val body = reply.text
        if (!reply.canEditTimeline() || summary.isBlank() || start < 0 || end <= start || end > body.length) return null
        if (reply.toolCalls.isNotEmpty() && (start != 0 || end != body.length)) return null
        if (body.substring(start, end).isBlank()) return null
        // Compose offsets are UTF-16. A selection must not tear apart a displayed character.
        if (start != 0 || end != body.length) {
            val boundaries = BreakIterator.getCharacterInstance(Locale.ROOT).apply { setText(body) }
            if (!boundaries.isBoundary(start) || !boundaries.isBoundary(end)) return null
        }
        return body.replaceRange(start, end, summary).takeIf { it != body }
    }
}

internal fun Message.canEditTimeline(): Boolean {
    if (role != Role.Assistant || status != Generation.Completed || error != null || tool != null ||
        imageInvocation != null || imageKeys.isNotEmpty() || attachments.isNotEmpty() || stickers.isNotEmpty() ||
        text.isBlank()) return false
    // A tool-bearing reply is indivisible. Its calls and real receipts stay together on the
    // original version. Never move a pending result or create a synthetic tool receipt.
    val slots = mutableSetOf<Int>()
    for (call in toolCalls) {
        val slot = call.slot ?: return false
        if (slot < 0 || !slots.add(slot) || call.name.isBlank() || call.arguments == null ||
            call.result == null || call.state != ToolCallState.Completed ||
            call.delivery != ToolResultDelivery.Acknowledged) return false
    }
    return replySteps.none { it is ReplyStep.Tool && it.slot !in slots }
}

internal fun HubViewModel.timelineTarget(message: Message): TimelineTarget? {
    val chat = state.value.current
    if (workspaceLoad.value != WorkspaceLoad.Ready || !message.canEditTimeline()) return null
    val instance = threadStore?.editorInstance(chat.id) ?: return null
    return TimelineTarget(chat.id, instance, message, chat.versions[message.id])
        .takeIf { it.matches(chat, instance) }
        ?.also { watchTimelineEdit(it) }
}

internal class TimelineUndo(
    private val after: TimelineTarget,
    private val before: TimelineTarget,
) {
    fun restore(vm: HubViewModel): Boolean {
        if (vm.workspaceLoad.value != WorkspaceLoad.Ready ||
            !after.matches(vm.state.value.current, vm.threadStore?.editorInstance(after.thread))) return false
        val index = before.versions?.selected ?: 0
        if (after.versions?.others?.getOrNull(index) != before.reply) return false
        vm.chooseMessageVersion(before.reply.id, index)
        return vm.state.value.current.messages.singleOrNull { it.id == before.reply.id } == before.reply
    }
}

/** Recheck the preview against the live editor on the UI thread. This uses the regular
 * local version journal. The earlier version remains available from the chat version menu. */
internal fun HubViewModel.applyTimelineEdit(
    target: TimelineTarget, start: Int, end: Int, summary: String,
): TimelineUndo? {
    val body = target.preview(start, end, summary) ?: return null
    if (workspaceLoad.value != WorkspaceLoad.Ready ||
        !target.matches(state.value.current, threadStore?.editorInstance(target.thread))) return null
    if (!editMessage(target.reply.id, body)) return null
    val next = state.value.current.messages.single { it.id == target.reply.id }
    val after = TimelineTarget(target.thread, target.instance, next, state.value.current.versions[next.id])
    return TimelineUndo(after, target)
}
