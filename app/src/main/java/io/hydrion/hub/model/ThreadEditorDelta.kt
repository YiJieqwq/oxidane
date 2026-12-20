package io.hydrion.hub.model

import android.database.sqlite.SQLiteDatabase
import io.hydrion.hub.timeline.query
import org.json.JSONArray
import org.json.JSONObject

internal data class RevisionSlot(val message: Message, val position: Int, val version: Int, val selected: Boolean, val turn: String)

internal fun Conversation.slots(): Map<String, RevisionSlot> = buildMap {
    var turn = ""
    messages.forEachIndexed { position, row ->
        if (position == 0 || row.role == Role.User) turn = row.chatTurnId()
        val revisions = versions[row.id]
        (revisions?.ordered(row) ?: listOf(row)).forEachIndexed { n, revision ->
            check(put(revision.sourceId, RevisionSlot(revision, position, n, (revisions?.selected ?: 0) == n, turn)) == null)
        }
    }
}

internal enum class DraftField { Entry, Text, Attachments, Search, ImageTool, Stickers }

/** Apply only this editor's changes inside the caller's scoped transaction. A conflicting layout
 * aborts the transaction. Only an independent draft may be skipped, returning its unresolved fields. */
internal fun SQLiteDatabase.applyEditorDelta(delta: JSONObject, before: Conversation, after: Conversation,
    beforeDraft: Draft?, afterDraft: Draft?, allowDraftConflict: Boolean, previousConflicts: Set<DraftField>,
    preparedDraft: Draft? = null, promptChanged: () -> Unit, peerIsGenerating: (String) -> Boolean): Set<DraftField> {
    val changes = delta.getJSONArray("changes")
    val removed = delta.getJSONArray("removed")
    var layoutChanged = removed.length() != 0
    var appendsUserInput = false
    if (changes.length() != 0 || removed.length() != 0) {
        val previous = before.slots()
        val next = after.slots()
        val placements = JSONArray()
        for (i in 0 until changes.length()) {
            val row = changes.getJSONObject(i)
            val source = row.getString("source")
            val old = previous[source]
            if (old == null) {
                if (row.getInt("position") >= before.messages.size && next.getValue(source).message.role == Role.User)
                    appendsUserInput = true
                placements.put(row)
            } else {
                check(old.message.id == row.getString("slot"))
                if (old.position != row.getInt("position") || old.version != row.getInt("version") ||
                    old.selected != (row.getInt("selected") == 1) || old.turn != row.getString("turn"))
                    placements.put(JSONObject(row, arrayOf("source", "slot", "position", "version", "selected", "turn")))
            }
        }
        layoutChanged = layoutChanged || placements.length() != 0
        if (layoutChanged) {
            checkRevisionLayout(previous)
            val activeAnchor = readConversation(readJson("thread")).contextStart
            check(activeAnchor == null || activeAnchor == before.contextStart || after.messages.any { it.id == activeAnchor }) {
                "Another editor moved the context start to a removed message"
            }
            for (i in 0 until removed.length()) {
                val old = previous.getValue(removed.getString(i)).message
                check(old.role != Role.Assistant || old.status.isActive || !hasOpenRequest(old.sourceId)) {
                    "Cannot retire another editor's active request"
                }
            }
            applyRevisionChanges(delta, placements)
        }
        for (i in 0 until changes.length()) {
            val row = changes.getJSONObject(i)
            val source = row.getString("source")
            val old = previous[source]?.message ?: continue
            if (row.has("body")) updateEditorBody(old, next.getValue(source).message, peerIsGenerating)
        }
    }

    val oldMeta = before.copy(messages = emptyList(), versions = emptyMap(), recoveredInterruptedSources = emptySet())
    val nextMeta = after.copy(messages = emptyList(), versions = emptyMap(), recoveredInterruptedSources = emptySet())
    if (oldMeta != nextMeta || removed.length() != 0) {
        val current = readConversation(readJson("thread"))
        check(current.id == before.id && before.id == after.id)
        val titleRemoved = current.titleSourceId != null && (0 until removed.length()).any { removed.getString(it) == current.titleSourceId }
        val title = when {
            !titleRemoved -> editValue(oldMeta.title to oldMeta.titleSourceId, nextMeta.title to nextMeta.titleSourceId,
                current.title to current.titleSourceId)
            current.titleSourceId == before.titleSourceId && after.titleSourceId == null -> after.title to null
            else -> Conversation(id = current.id).title to null
        }
        val contextStart = editValue(before.contextStart, after.contextStart, current.contextStart)
        if (contextStart != null && contextStart != current.contextStart)
            check(query("SELECT 1 FROM chat_revision WHERE slot=? AND selected=1 LIMIT 1", contextStart).use { it.moveToFirst() }) {
                "Context start no longer exists"
            }
        val merged = current.copy(title = title.first, titleSourceId = title.second,
            mode = editValue(before.mode, after.mode, current.mode),
            pinned = editValue(before.pinned, after.pinned, current.pinned),
            updatedAt = if (before.updatedAt == after.updatedAt) current.updatedAt else maxOf(after.updatedAt, current.updatedAt),
            environmentId = editValue(before.environmentId, after.environmentId, current.environmentId),
            assistantId = editValue(before.assistantId, after.assistantId, current.assistantId),
            modelRoutes = editValue(before.modelRoutes, after.modelRoutes, current.modelRoutes),
            contextStart = contextStart,
            archived = editValue(before.archived, after.archived, current.archived),
            panelActionsDenied = editValue(before.panelActionsDenied, after.panelActionsDenied, current.panelActionsDenied))
        if (merged != current) replaceRecord("thread", writeConversation(merged))
    }
    val consumesDraft = preparedDraft != null || (allowDraftConflict && appendsUserInput)
    if (!consumesDraft && beforeDraft == afterDraft && previousConflicts.isEmpty()) return emptySet()
    val current = readOptionalJson("draft")?.let { decodeWorkspace(JSONObject().put("drafts", it)).drafts.getValue(after.id) }
    // Text, attachments and stickers are consumed as one prompt. Never clear only part of a peer's input.
    if (preparedDraft != null) {
        val accepted = acceptedSendDraft(beforeDraft, preparedDraft, afterDraft, current, previousConflicts)
        if (!samePrompt(current, accepted)) promptChanged()
        if (current != accepted) replaceDraft(after.id, accepted)
        return emptySet()
    }
    if (consumesDraft) {
        check(samePrompt(current, beforeDraft) || samePrompt(current, afterDraft)) { "The draft to send changed in another editor" }
        if (beforeDraft == afterDraft && previousConflicts.isEmpty()) return emptySet()
    }
    val conflicts = mutableSetOf<DraftField>()
    fun <T> mergeField(field: DraftField, base: T, desired: T, stored: T): T {
        // Reverting a known conflicting field to the original local value does not resolve
        // it while the peer's value still differs. Unrelated peer edits stay mergeable.
        val retrying = field in previousConflicts || (field == DraftField.Entry && previousConflicts.isNotEmpty())
        if (desired == stored || (!retrying && desired == base)) return stored
        if (stored == base) return desired
        conflicts += field
        return stored
    }
    // A default post-send draft has no stored row. Merge its settings normally so a
    // peer's independent selector edit is preserved when clearing the consumed prompt.
    val desired = if (consumesDraft && afterDraft == null) Draft() else afterDraft
    val merged = if (current == null || desired == null || DraftField.Entry in previousConflicts) {
        mergeField(DraftField.Entry, beforeDraft, afterDraft, current)
    } else {
        val baseline = beforeDraft ?: Draft()
        Draft(mergeField(DraftField.Text, baseline.text, desired.text, current.text),
            mergeField(DraftField.Attachments, baseline.attachments, desired.attachments, current.attachments),
            mergeField(DraftField.Search, baseline.search, desired.search, current.search),
            mergeField(DraftField.ImageTool, baseline.imageTool, desired.imageTool, current.imageTool),
            mergeField(DraftField.Stickers, baseline.stickers, desired.stickers, current.stickers))
            .takeUnless { afterDraft == null && it == Draft() }
    }
    if (conflicts.isNotEmpty()) {
        // Saving a new turn while refusing to consume its draft would split a single send.
        check(allowDraftConflict && !layoutChanged) { "The same draft was changed by another editor" }
        // This draft was excluded as a unit. A temporary agreement on just one of
        // its contested fields must not acknowledge that field ahead of the full write.
        return previousConflicts + conflicts
    }
    if (!samePrompt(current, merged)) promptChanged()
    if (current != merged) replaceDraft(after.id, merged)
    return emptySet()
}

internal fun samePrompt(a: Draft?, b: Draft?) =
    a?.text.orEmpty() == b?.text.orEmpty() && a?.attachments.orEmpty() == b?.attachments.orEmpty() &&
        a?.stickers.orEmpty() == b?.stickers.orEmpty()

private fun SQLiteDatabase.replaceDraft(id: String, draft: Draft?) {
    replaceRecord("draft", draft?.let { encodeWorkspace(SavedWorkspace(drafts = mapOf(id to it))).getJSONObject("drafts") })
}

private fun acceptedSendDraft(before: Draft?, clicked: Draft, after: Draft?, current: Draft?,
    previousConflicts: Set<DraftField>): Draft? {
    // Compare the input the user actually pressed Send on, independently of a newer
    // draft in the projected workspace. Matching the post-send (empty) text is insufficient.
    if (!samePrompt(current, before) && !samePrompt(current, clicked)) throw FreshSendRejected(true)
    val base = before ?: Draft()
    val stored = current ?: Draft()
    val desired = after ?: Draft()
    if (DraftField.Entry in previousConflicts && stored != base && stored != clicked) throw FreshSendRejected(true)
    fun selector(field: DraftField, old: String, input: String, next: String, disk: String): String {
        if (disk == old || disk == input) return next
        if (input != old || field in previousConflicts || (next != input && next != disk)) throw FreshSendRejected(true)
        return disk
    }
    val merged = desired.copy(
        search = selector(DraftField.Search, base.search, clicked.search, desired.search, stored.search),
        imageTool = selector(DraftField.ImageTool, base.imageTool, clicked.imageTool, desired.imageTool, stored.imageTool))
    return merged.takeUnless { after == null && it == Draft() }
}

// An editor may preserve a peer's change or converge on it. Conflicting author edits abort the save.
private fun <T> editValue(before: T, after: T, stored: T): T {
    if (before == after || stored == after) return stored
    check(stored == before) { "The same field was changed by another editor" }
    return after
}

private fun SQLiteDatabase.checkRevisionLayout(before: Map<String, RevisionSlot>) {
    query("SELECT source,slot,position,version,selected,turn_id FROM chat_revision").use { rows ->
        var count = 0
        while (rows.moveToNext()) {
            val slot = before[rows.getString(0)]
            check(slot != null && slot.message.id == rows.getString(1) && slot.position == rows.getInt(2) &&
                slot.version == rows.getInt(3) && slot.selected == (rows.getInt(4) == 1) && slot.turn == rows.getString(5)) {
                "Thread revisions changed in another editor"
            }
            count++
        }
        check(count == before.size) { "Thread revisions changed in another editor" }
    }
}

private fun SQLiteDatabase.existingBody(reply: Message): Message? {
    val exists = query("""SELECT 1 FROM chat_revision r WHERE r.source=? AND r.slot=?
        AND NOT EXISTS (SELECT 1 FROM chat_source s WHERE s.source=r.source AND s.deleted=1)""",
        reply.sourceId, reply.id).use { it.moveToFirst() }
    if (!exists) return null
    return readMessage(readJson("body:" + reply.sourceId)).also {
        check(it.sourceId == reply.sourceId && it.id == reply.id && it.role == reply.role)
    }
}

// Only a dispatched generation has a REQUEST. Restoring a second editor can stop its projected
// row without the active owner stopping; the explicit stop records ENTITY_END in this transaction.
private fun SQLiteDatabase.hasOpenRequest(source: String): Boolean =
    query("""SELECT 1 FROM chat_source s JOIN evt g ON g.eid=s.event JOIN evt r ON r.parent=g.eid
        WHERE s.source=? AND s.deleted=0 AND g.kind='GENERATION' AND g.origin='CLIENT'
        AND g.subject=s.source AND g.eid=g.gen AND r.gen=g.eid AND r.turn=g.turn
        AND r.kind='REQUEST' AND r.origin='CLIENT' AND r.clock_run IS NOT NULL AND r.clock_run<>''
        AND NOT EXISTS (SELECT 1 FROM evt e WHERE e.parent=g.eid AND e.kind='ENTITY_END') LIMIT 1""",
        source).use { it.moveToFirst() }

private fun SQLiteDatabase.updateEditorBody(before: Message, after: Message, peerIsGenerating: (String) -> Boolean) {
    val current = existingBody(after) ?: return
    val oldPrompt = Triple(before.promptSourceId, before.prompt, before.attachments)
    val newPrompt = Triple(after.promptSourceId, after.prompt, after.attachments)
    val storedPrompt = Triple(current.promptSourceId, current.prompt, current.attachments)
    val prompt = when {
        before.promptSourceId != null && after.promptSourceId == null && current.promptSourceId == before.promptSourceId -> newPrompt
        before.promptSourceId != null && current.promptSourceId == null && after.promptSourceId == before.promptSourceId -> storedPrompt
        else -> editValue(oldPrompt, newPrompt, storedPrompt)
    }
    val translation = editValue(before.translation, after.translation, current.translation)
    val editsOnly = before.copy(translation = after.translation, promptSourceId = after.promptSourceId,
        prompt = after.prompt, attachments = after.attachments) == after
    val body = when {
        editsOnly -> current
        current.role != Role.Assistant -> after
        !current.status.isActive && (before.status.isActive || after.status.isActive ||
            after.status == Generation.Stopped || hasGenerationEnd("source:" + after.sourceId)) -> current
        current.status.isActive && after.status == Generation.Stopped &&
            (peerIsGenerating(after.sourceId) || hasOpenRequest(after.sourceId)) -> current
        after.status.isActive && hasGenerationEnd("source:" + after.sourceId) -> current
        else -> after
    }
    val updated = body.copy(promptSourceId = prompt.first, prompt = prompt.second, attachments = prompt.third, translation = translation)
    if (updated != current) replaceRecord("body:" + after.sourceId, writeMessage(updated))
}

/** A streaming update may only replace the body of its still-live revision. */
internal fun SQLiteDatabase.writeReplyCheckpoint(reply: Message) {
    val current = existingBody(reply) ?: return
    if (reply.role != Role.Assistant || !reply.status.isActive || !current.status.isActive ||
        hasGenerationEnd("source:" + reply.sourceId)) return
    val updated = reply.copy(prompt = current.prompt, promptSourceId = current.promptSourceId,
        attachments = current.attachments, translation = current.translation)
    if (updated != current) replaceRecord("body:" + reply.sourceId, writeMessage(updated))
}
