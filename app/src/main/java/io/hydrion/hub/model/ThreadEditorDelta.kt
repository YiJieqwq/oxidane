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

/** Apply only this editor's changes inside the caller's scoped transaction. A conflicting layout
 * aborts the transaction before a source can be retired, recreated or moved to the wrong slot. */
internal fun SQLiteDatabase.applyEditorDelta(delta: JSONObject, before: Conversation, after: Conversation,
    beforeDraft: Draft?, afterDraft: Draft?, peerIsGenerating: (String) -> Boolean) {
    val changes = delta.getJSONArray("changes")
    val removed = delta.getJSONArray("removed")
    if (changes.length() != 0 || removed.length() != 0) {
        val previous = before.slots()
        val next = after.slots()
        val placements = JSONArray()
        for (i in 0 until changes.length()) {
            val row = changes.getJSONObject(i)
            val old = previous[row.getString("source")]
            if (old == null) {
                placements.put(row)
            } else {
                check(old.message.id == row.getString("slot"))
                if (old.position != row.getInt("position") || old.version != row.getInt("version") ||
                    old.selected != (row.getInt("selected") == 1) || old.turn != row.getString("turn"))
                    placements.put(JSONObject(row, arrayOf("source", "slot", "position", "version", "selected", "turn")))
            }
        }
        if (placements.length() != 0 || removed.length() != 0) {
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
    if (beforeDraft != afterDraft) {
        val current = readOptionalJson("draft")?.let { decodeWorkspace(JSONObject().put("drafts", it)).drafts.getValue(after.id) }
        val merged = if (current != null && afterDraft != null) {
            val baseline = beforeDraft ?: Draft()
            Draft(editValue(baseline.text, afterDraft.text, current.text),
                editValue(baseline.attachments, afterDraft.attachments, current.attachments),
                editValue(baseline.search, afterDraft.search, current.search),
                editValue(baseline.imageTool, afterDraft.imageTool, current.imageTool))
        } else editValue(beforeDraft, afterDraft, current)
        if (current != merged) replaceRecord("draft", merged?.let {
            encodeWorkspace(SavedWorkspace(drafts = mapOf(after.id to it))).getJSONObject("drafts")
        })
    }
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
