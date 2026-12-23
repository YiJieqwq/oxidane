package io.hydrion.hub.model

/** The visible version lives on the timeline. Archived versions share its logical ID and reply links. */
data class MessageVersions(val selected: Int, val others: List<Message>) {
    init { require(others.isNotEmpty() && selected in 0..others.size) }

    fun ordered(visible: Message): List<Message> = others.toMutableList().apply { add(selected, visible) }
}

fun Conversation.allStoredMessages() = messages.asSequence() +
    versions.values.asSequence().flatMap { it.others.asSequence() }

fun Conversation.appendVersion(previous: Message, replacement: Message): Conversation {
    val history = versions[previous.id]?.ordered(previous) ?: listOf(previous)
    val next = if (history.any { it.sourceId == replacement.sourceId }) replacement.copy(sourceId = newId()) else replacement
    return copy(messages = messages.map { if (it.id == previous.id) next else it },
        versions = versions + (previous.id to MessageVersions(history.size, history)))
}

fun Conversation.appendEdit(source: Message, text: String, at: Long): Conversation {
    val edited = if (source.role == Role.User) source.copy(text = text) else source.copy(text = text,
        thought = "", tool = null, totalTokens = null, usage = null, timing = null, requestTimeline = emptyList(),
        toolCalls = emptyList(), replySteps = emptyList(), stickers = emptyList(),
        translation = null, status = Generation.Completed, error = null)
    return appendVersion(source, edited.copy(sourceId = newId(), sourceCreatedAt = at))
}

fun Conversation.withVersion(id: String, ordinal: Int, deleteCurrent: Boolean = false): Conversation {
    val group = versions[id] ?: return this
    val visible = messages.find { it.id == id } ?: return this
    val ordered = group.ordered(visible).toMutableList()
    if (deleteCurrent) ordered.removeAt(group.selected)
    if (ordinal !in ordered.indices) return this
    val next = ordered.removeAt(ordinal)
    return copy(messages = messages.map { if (it.id == id) next else it },
        versions = if (ordered.isEmpty()) versions - id else versions + (id to MessageVersions(ordinal, ordered)))
}

fun Conversation.canRetryChatMessage(message: Message): Boolean {
    val index = messages.indexOfFirst { it.id == message.id }
    if (index < 0) return false
    val start = contextStart?.let { anchor -> messages.indexOfFirst { it.id == anchor } } ?: 0
    if (start < 0 || index < start) return false
    if (message.role == Role.Assistant && message.continuesAssistant) return index > start
    return message.role == Role.User || messages.subList(start, index).any { it.role == Role.User && it.id == message.replyTo }
}

fun HubState.nextBranchTitle(): String {
    val base = current.title.replace(numberedBranches, "")
    val taken = history.mapTo(hashSetOf(), Conversation::title)
    return generateSequence(1) { it + 1 }.map { "$base ($it)" }.first { it !in taken }
}

private val numberedBranches = Regex("""(?: \([1-9]\d*\))+$""")

fun Conversation.canContinueAfter(message: Message): Boolean {
    val index = messages.indexOfFirst { it === message }
    val start = contextStart?.let { anchor -> messages.indexOfFirst { it.id == anchor } } ?: 0
    return mode == Mode.Chat && message.role == Role.Assistant && !message.status.isActive &&
        message.imageKeys.isEmpty() && message.imageInvocation == null && start >= 0 && index >= start
}

fun Conversation.copyThrough(end: Int, name: String, time: Long, keepVersions: Boolean): Conversation {
    val prefix = messages.take(end + 1)
    val ids = prefix.associate { it.id to newId() }
    val sources = prefix.flatMap { row ->
        if (keepVersions) versions[row.id]?.ordered(row) ?: listOf(row) else listOf(row)
    }.associate { row -> row.sourceId to newId() }
    fun independent(m: Message): Message {
        val promptSource = m.promptSourceId?.let(sources::get)
        return m.copy(id = ids.getValue(m.id), sourceId = sources.getValue(m.sourceId), replyTo = ids[m.replyTo],
            promptSourceId = promptSource, prompt = if (m.promptSourceId != null && promptSource == null) "" else m.prompt,
            requestTimeline = emptyList())
    }
    val copied = if (!keepVersions) emptyMap() else versions.filterKeys { it in ids }.map { (id, group) ->
        ids.getValue(id) to group.copy(others = group.others.map(::independent))
    }.toMap()
    return copy(id = newId(), title = name, titleSourceId = null, pinned = false, updatedAt = time, environmentId = null,
        messages = prefix.map(::independent), contextStart = ids[contextStart], versions = copied,
        recoveredInterruptedSources = emptySet())
}

/** Removing a prompt must never orphan or silently remove an unselected reply. */
fun Conversation.canDeleteSelection(ids: Set<String>, allVersions: Boolean): Boolean {
    if (mode != Mode.Chat || ids.isEmpty() || messages.any { it.status.isActive }) return false
    val removedGroups = if (allVersions) ids else ids - versions.keys
    return contextStart !in removedGroups && messages.count { it.id in ids } == ids.size &&
        messages.none { it.replyTo in removedGroups && it.id !in removedGroups }
}

internal fun Conversation.deleteSelection(ids: Set<String>, allVersions: Boolean): Conversation {
    if (!canDeleteSelection(ids, allVersions)) return this
    val revised = versions.toMutableMap()
    val surviving = messages.mapNotNull { msg ->
        if (msg.id !in ids) return@mapNotNull msg
        val group = revised.remove(msg.id)
        if (allVersions || group == null) return@mapNotNull null
        val remaining = group.others.toMutableList()
        val ordinal = group.selected.coerceAtMost(remaining.lastIndex)
        val next = remaining.removeAt(ordinal)
        if (remaining.isNotEmpty()) revised[msg.id] = MessageVersions(ordinal, remaining)
        next
    }
    return copy(messages = surviving, versions = revised)
}


/** A copied prompt and the auto-title are references to a particular revision. Independently
 * authored equal text belongs to its own source. Apply the same rule to non-selected replies. */
internal fun Conversation.removeDeletedReferences(before: Conversation): Conversation {
    val retained = allStoredMessages().mapTo(mutableSetOf()) { it.sourceId }
    val removed = before.allStoredMessages().map { it.sourceId }.filterNot(retained::contains).toSet()
    if (removed.isEmpty()) return this
    fun scrub(row: Message) = if (row.promptSourceId in removed)
        row.copy(prompt = "", attachments = emptyList(), promptSourceId = null) else row
    val clearTitle = titleSourceId in removed
    return copy(title = if (clearTitle) "新会话" else title, titleSourceId = titleSourceId.takeUnless { clearTitle },
        messages = messages.map(::scrub), versions = versions.mapValues { (_, group) -> group.copy(others = group.others.map(::scrub)) })
}
