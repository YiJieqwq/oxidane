package io.hydrion.hub.project

import io.hydrion.hub.model.Attachment
import io.hydrion.hub.model.Conversation
import io.hydrion.hub.model.Message
import io.hydrion.hub.model.Role

/** Identifies one observed binding, never authority on its own. Instance IDs are host issued. */
data class ProjectBinding(
    val threadId: String,
    val instance: String,
    val environmentId: String,
    val generation: Long,
    val enabled: Boolean = true,
) {
    fun permits(thread: Conversation, live: ProjectBinding?): Boolean =
        enabled && this == live && thread.id == threadId && thread.environmentId == null &&
            !thread.panelActionsDenied && !thread.archived
}

/** The slot and selected revision remain distinct when a user edits a turn. */
data class ProjectAttachment(val slot: String, val revision: String, val ordinal: Int, val attachment: Attachment) {
    fun matches(message: Message): Boolean =
        message.role == Role.User && message.id == slot && message.sourceId == revision &&
            message.attachments.getOrNull(ordinal) == attachment
}

data class ProjectCopy(
    val binding: ProjectBinding,
    val operationId: String,
    val source: ProjectAttachment,
    val bytes: Long,
    val digest: String,
)

data class ProjectReceipt(
    val operationId: String,
    val environmentId: String,
    val generation: Long,
    val sourceRef: String,
    val name: String,
    val bytes: Long,
    val digest: String,
    val savedAt: Long,
) {
    val destination: String get() = "/oxidane/environments/$environmentId/workspace/$name"
}

sealed interface CopyResult {
    data class Saved(val receipt: ProjectReceipt) : CopyResult
    data object NameTaken : CopyResult
    data object Uncertain : CopyResult
}

/** Only explicit keep-both requests may advance past the first candidate. */
fun projectFileName(original: String, number: Int = 1): String {
    require(number > 0 && original.isNotBlank() && original != "." && original != "..")
    require(original.none { it == '/' || it == '\\' || it.isISOControl() || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069' })
    val size = original.encodeToByteArray(throwOnInvalidSequence = true).size
    require(size <= 255)
    if (number == 1) return original

    val dot = original.lastIndexOf('.').takeIf { it > 0 } ?: original.length
    val stem = original.substring(0, dot)
    val suffix = " ($number)"
    val ending = suffix + original.substring(dot)
    if (size + suffix.length <= 255) return stem + ending

    // Keep extended grapheme clusters intact, including combining marks and emoji joined by ZWJ.
    var budget = 255 - ending.encodeToByteArray().size
    var end = 0
    for (cluster in Regex("""\X""").findAll(stem)) {
        budget -= cluster.value.encodeToByteArray().size
        if (budget < 0) break
        end = cluster.range.last + 1
    }
    require(end > 0)
    return stem.substring(0, end) + ending
}

/** Recovery needs proof that this specific operation published the file, even for identical bytes. */
enum class ProjectOutcome { Pending, Saved, Cancelled, Unknown }

fun recoverProjectCopy(targetAbsent: Boolean, publicationProved: Boolean): ProjectOutcome = when {
    targetAbsent && !publicationProved -> ProjectOutcome.Cancelled
    !targetAbsent && publicationProved -> ProjectOutcome.Saved
    else -> ProjectOutcome.Unknown
}
