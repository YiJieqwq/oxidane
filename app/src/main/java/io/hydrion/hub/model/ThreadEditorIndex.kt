package io.hydrion.hub.model

import org.json.JSONArray
import org.json.JSONObject

private data class EditorIndex(val rows: Map<String, String>, val settings: SavedWorkspace) {
    val selected get() = settings.selectedAssistant

    companion object {
        fun read(json: JSONObject): EditorIndex {
            val array = json.getJSONArray("threads")
            val rows = buildMap {
                for (i in 0 until array.length()) {
                    val row = array.getJSONObject(i)
                    val kind = row.getString("collection")
                    check(kind in setOf("history", "unsent", "parked"))
                    check(put(row.getString("id"), kind) == null) { "Duplicate editor thread" }
                }
            }
            check(rows.values.count { it == "unsent" } <= 1) { "Multiple active drafts in one editor" }
            return EditorIndex(rows, decodeWorkspace(json.getJSONObject("settings")))
        }
    }
}

/** Keep the live order unless the editor actually rearranged surviving members of this collection. */
private fun editorOrder(live: List<String>, before: List<String>, after: List<String>, editable: Set<String>): List<String> {
    val common = before.toSet().intersect(after.toSet()).intersect(live.toSet())
    val previous = before.filter { it in common }
    val desired = after.filter { it in common }
    val ordered = if (previous == desired) live else {
        val current = live.filter { it in common }
        check(current == previous || current == desired) { "Thread order changed in another editor" }
        val replacement = desired.iterator()
        live.map { if (it in common) replacement.next() else it }.also { updated ->
            check(updated.filterNot(editable::contains) == live.filterNot(editable::contains)) { "Unowned thread order changed" }
        }
    }
    // Insert new or transferred members before their next surviving neighbor. Foreign rows keep their order.
    val anchors = ordered.toSet()
    val additions = mutableMapOf<String?, MutableList<String>>()
    var anchor: String? = null
    for (id in after.asReversed()) {
        if (id in anchors) anchor = id else additions.getOrPut(anchor) { mutableListOf() }.add(id)
    }
    return buildList {
        for (id in ordered) { additions[id]?.let { addAll(it.asReversed()) }; add(id) }
        additions[null]?.let { addAll(it.asReversed()) }
    }
}

/** ChatSession uses a stable descending sort on activity. An independently specified order still goes through editorOrder. */
internal fun recentEditorThreads(before: List<Conversation>, after: List<Conversation>, editable: Set<String>,
    fromChat: Boolean): Set<String> {
    if (before === after) return emptySet()
    if (!fromChat && (1 until after.size).any { after[it - 1].updatedAt < after[it].updatedAt }) return emptySet()
    val previous = before.associateBy { it.id }
    val active = after.mapNotNullTo(mutableSetOf()) {
        if (it.id in editable && previous[it.id]?.updatedAt != it.updatedAt) it.id else null
    }
    if (fromChat || active.isEmpty()) return active
    val unchanged = after.mapNotNull { if (it.id in previous && it.id !in active) it.id else null }
    val ids = unchanged.toSet()
    val original = before.filter { it.id in ids }
    if (original.map { it.id } == unchanged) return active
    // A cold editor sorts the catalog, which may still have a just-imported row appended.
    // A stable sort may normalize unequal times; a reordered tie still needs explicit conflict checks.
    return if (original.sortedByDescending { it.updatedAt }.map { it.id } == unchanged) active else emptySet()
}

/** Reinsert only this editor's activity into the current order, using timestamps from the same transaction. */
private fun recentOrder(live: List<String>, after: List<String>, active: Set<String>, updatedAt: (String) -> Long): List<String> {
    // Keep the live slots for existing IDs. A new ID gets its editor placement as the tie-breaker.
    val baseline = editorOrder(live, emptyList(), after, emptySet())
    if (active.isEmpty()) return baseline
    val slots = baseline.withIndex().filter { it.value in active }.sortedByDescending { updatedAt(it.value) }
    // A conflated batch can touch several threads in one clock tick. Its final order identifies
    // their sequence; the slots still keep concurrent equal-time peers in their live positions.
    val moved = after.filter { it in active }.sortedByDescending(updatedAt)
    var i = 0
    return buildList {
        for ((slot, id) in baseline.withIndex()) {
            if (id in active) continue
            if (i < moved.size) {
                val time = updatedAt(id)
                while (i < moved.size) {
                    val item = moved[i]
                    val activity = updatedAt(item)
                    if (activity < time || (activity == time && slots[i].index > slot)) break
                    add(item)
                    i++
                }
            }
            add(id)
        }
        while (i < moved.size) add(moved[i++])
    }
}

/** Merge against the live registry. The caller supplies metadata from the same write transaction. */
internal fun mergeEditorIndex(stored: JSONObject, before: JSONObject, after: JSONObject, editable: Set<String>,
    recent: Set<String>?, readThread: (String) -> Conversation): JSONObject {
    val live = EditorIndex.read(stored)
    val old = EditorIndex.read(before)
    val next = EditorIndex.read(after)
    val rows = live.rows.toMutableMap()
    // A change of foreground assistant only reclassifies an existing pending draft.
    fun membership(kind: String?) = if (kind == "parked") "unsent" else kind
    for (id in editable) {
        val was = membership(old.rows[id])
        val wants = membership(next.rows[id])
        if (was == wants || (was != null && id !in rows)) continue
        val actual = membership(rows[id])
        check(actual == was || actual == wants) { "Thread collection changed in another editor" }
        if (wants == null) rows.remove(id) else rows[id] = wants
    }

    val assistants = live.settings.assistants.associateBy { it.id }.toMutableMap()
    val previous = old.settings.assistants.associateBy { it.id }
    val requested = next.settings.assistants.associateBy { it.id }
    for (id in previous.keys + requested.keys) {
        val was = previous[id]
        val wants = requested[id]
        if (was == wants) continue
        check(assistants[id] == was || assistants[id] == wants) { "Assistant changed in another editor" }
        if (wants == null) assistants.remove(id) else assistants[id] = wants
    }
    val selected = if (next.selected == old.selected) live.selected else next.selected
    check(selected in assistants) { "Selected assistant no longer exists" }

    val cache = mutableMapOf<String, Conversation>()
    fun metadata(id: String) = cache.getOrPut(id) { readThread(id).also { check(it.id == id) } }
    if (live.settings.assistants.any { it.id !in assistants } || previous.keys.any { it !in assistants }) {
        check(rows.keys.all { metadata(it).assistantId in assistants }) { "A thread still belongs to the removed assistant" }
    }
    val pendingOwners = mutableSetOf<String>()
    for ((id, kind) in rows) {
        if (kind == "history") continue
        val thread = metadata(id)
        check(!thread.archived && thread.assistantId in assistants) { "Invalid pending thread" }
        check(pendingOwners.add(thread.assistantId)) { "Two independent pending drafts belong to the same assistant" }
        rows[id] = if (thread.assistantId == selected) "unsent" else "parked"
    }

    fun canResume(assistant: String, id: String) = assistant in assistants && rows[id] == "history" &&
        metadata(id).let { it.assistantId == assistant && !it.archived }
    val last = live.settings.lastThreads.toMutableMap()
    for (assistant in old.settings.lastThreads.keys + next.settings.lastThreads.keys) {
        val was = old.settings.lastThreads[assistant]
        val wants = next.settings.lastThreads[assistant]
        if (was == wants || last[assistant] != was) continue
        if (wants == null && was in editable) last.remove(assistant)
        else if (wants != null && wants in editable && canResume(assistant, wants)) last[assistant] = wants
    }
    val validLast = last.filter { (assistant, id) -> canResume(assistant, id) }
    val assistantOrder = editorOrder(live.settings.assistants.map { it.id }.filter { it in assistants },
        previous.keys.toList(), requested.keys.filter { it in assistants }, previous.keys + requested.keys)
    val merged = live.settings.copy(assistants = assistantOrder.map(assistants::getValue), selectedAssistant = selected, lastThreads = validLast)
    val settings = JSONObject(stored.getJSONObject("settings").toString())
    if (merged.assistants != live.settings.assistants) settings.put("assistants", encodeWorkspace(merged).getJSONArray("assistants"))
    if (selected != live.selected) settings.put("selectedAssistant", selected)
    if (validLast != live.settings.lastThreads) settings.put("lastThreads", JSONObject(validLast))
    val entries = JSONArray()
    for (kind in listOf("history", "unsent", "parked")) {
        val existing = live.rows.keys.filter { rows[it] == kind && live.rows[it] == kind }
        val requestedOrder = next.rows.keys.filter { rows[it] == kind }
        val ordered = if (kind == "history" && recent != null) {
            recentOrder(existing, requestedOrder, recent) { metadata(it).updatedAt }
        } else editorOrder(existing, old.rows.filterValues { it == kind }.keys.toList(), requestedOrder, editable)
        // A change of selected assistant can move a foreign draft between active and parked.
        for (id in ordered + (rows.filterValues { it == kind }.keys - ordered.toSet())) {
            entries.put(JSONObject().put("id", id).put("collection", kind))
        }
    }
    return JSONObject().put("settings", settings).put("threads", entries)
}
