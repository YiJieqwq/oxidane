package io.hydrion.hub.model

import io.hydrion.hub.provider.IMAGE_MODEL_REQUIRED
import io.hydrion.hub.timeline.Outcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.time.Clock

fun Message.retriesImage(mode: Mode, original: Message?): Boolean =
    mode == Mode.Image || imageInvocation != null ||
        original?.tool?.contains("图片生成") == true || !original?.imageKeys.isNullOrEmpty()

/** A fresh send owns the same two stable source IDs from the click through acknowledgement. */
class PreparedChatSend internal constructor(
    internal val incarnation: Any,
    val before: Conversation,
    val draft: Draft,
    val chat: Conversation,
    val draftAfterSend: Draft,
    internal val restoreDraftOnError: Boolean,
    internal val wasInHistory: Boolean,
) {
    val user: Message get() = chat.messages[chat.messages.lastIndex - 1]
    val reply: Message get() = chat.messages.last()
    internal var accepted = false
}

/** The owner serializes commands and stream emissions on the supplied scope. */
abstract class ChatSession(
    private val scope: CoroutineScope,
    private val persist: (SavedWorkspace) -> Unit,
    private val now: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    private val newRoutes: () -> Map<Mode, RemoteModel>? = { null },
    private val showRoutes: (Map<Mode, RemoteModel>?, RemoteModel?) -> Unit = { _, _ -> },
    private val allowSearch: () -> Boolean = { true },
    private val onGenerationError: (conversationId: String, detail: String) -> Unit = { _, _ -> },
    private val checkpoint: ((String, Message) -> Unit)? = null,
    private val durableThreads: Boolean = false,
    private val stageFork: (Conversation) -> Unit = {},
) {
    protected abstract fun prepareTurn(request: SessionRequest): SessionExchange
    protected open fun canAcceptStickerDraft(send: PreparedChatSend): Boolean = true
    protected open fun errorMessage(failure: Exception): String? = failure.message
    protected open fun describeFailure(failure: Exception) = SessionFailure(errorMessage(failure)?.takeIf { it.isNotBlank() } ?: "生成中断，请重新生成。")
    protected open fun permissionsChanged() {}
    protected open fun clearReadings() {}
    protected open fun forgetReading(threadId: String) {}

    private fun newChat(owner: String = LocalAssistant.Default.id) =
        Conversation(assistantId = owner, modelRoutes = newRoutes())

    private val mutable = MutableStateFlow(HubState(current = Conversation(modelRoutes = newRoutes())))
    val state: StateFlow<HubState> = mutable.asStateFlow()
    private val screen get() = mutable.value
    protected fun permitsQuestions(threadId: String, replyId: String): Boolean {
        val chat = conversation(threadId)
        return chat != null && !chat.panelActionsDenied && chat.messages.any { it.id == replyId && it.status.isActive } &&
            assistant(chat.assistantId)?.manualPanelTools?.contains(ManualPanelTool.AskUser) == true
    }
    private val drafts = mutableMapOf<String, Draft>()
    // Present only while a dictated send is active and its cleared draft is still untouched.
    private data class SubmittedDraft(val input: Draft, val restoreOnError: Boolean)
    private val submittedDrafts = mutableMapOf<String, SubmittedDraft>()
    private class GenerationAttempt(val run: ReplyGeneration, val job: Job, val startingMessages: List<Message>,
        val exchange: SessionExchange) {
        var checkpointTimer: Job? = null
        fun discard() {
            run.discard()
            exchange.discard()
            checkpointTimer?.cancel()
            job.cancel()
        }
    }
    private val attempts = mutableMapOf<String, GenerationAttempt>()
    // A deleted/reimported logical ID must not receive an acknowledgement for its predecessor.
    private val sendIncarnations = mutableMapOf<String, Any>()
    private var closed = false
    // Keep a stable base for history estimates during a stream. Only the active row changes.
    fun contextMessages(chat: Conversation): List<Message> =
        attempts[chat.id]?.startingMessages?.takeIf { it.size == chat.messages.size } ?: chat.messages
    // Each assistant has at most one unsent conversation. Sent drafts remain keyed by thread ID.
    private val parked = mutableMapOf<String, Conversation>()
    private val lastThreads = mutableMapOf<String, String>()
    private val owner get() = screen.current.assistantId
    private val hasSeveral get() = screen.assistants.size > 1

    private var restoredUnsentId: String? = null

    private fun stoppedHistory(item: Conversation): Conversation {
        fun stopActive(message: Message) = if (message.status.isActive) message.endUnanswered(Generation.Stopped) else message
        val versions = if (!durableThreads) item.versions else item.versions.mapValues { (_, group) ->
            if (group.others.any { it.status.isActive }) group.copy(others = group.others.map(::stopActive)) else group
        }
        return item.copy(messages = item.messages.map(::stopActive), versions = versions)
    }

    fun restore(saved: SavedWorkspace) {
        // A fast first send can complete before disk I/O returns.
        val liveIds = screen.history.mapTo(mutableSetOf()) { it.id }
        val restored = saved.history.filterNot { it.id in liveIds }.map(::stoppedHistory)
        saved.drafts.forEach { (id, draft) -> if (id !in drafts) drafts[id] = draft }
        val untouched = liveIds.isEmpty() && restoredUnsentId == null && !screen.modeLocked && screen.draft == Draft() &&
            screen.current.mode == Mode.Chat && !screen.current.hasToolPanelSettings
        mutable.value = screen.copy(history = (screen.history + restored).sortedByDescending { it.updatedAt },
            assistants = saved.assistants)
        restoreLocations(saved)
        if (restoredUnsentId == null) restoredUnsentId = saved.unsent?.id
        if (untouched && (durableThreads || hasSeveral || saved.unsent != null || assistant(saved.selectedAssistant)?.chatModel != null)) {
            choose(rememberedLocation(saved.selectedAssistant) ?: newChat(saved.selectedAssistant))
        }
    }

    private fun restoreLocations(saved: SavedWorkspace) {
        val archivedIds = saved.history.filter { it.archived }.mapTo(mutableSetOf()) { it.id }
        lastThreads.putAll(saved.lastThreads.filterValues { it !in archivedIds })
        saved.pending.associateByTo(parked) { it.assistantId }
    }

    private fun rememberedLocation(assistantId: String): Conversation? =
        lastThreads[assistantId]?.let { id -> screen.history.find { !it.archived && it.id == id && it.assistantId == assistantId } }
            ?: parked[assistantId]

    private fun recentOrNew(assistantId: String, history: List<Conversation> = screen.history): Conversation =
        history.firstOrNull { !it.archived && it.assistantId == assistantId } ?: parked[assistantId] ?: newChat(assistantId)

    private fun keepsPending(item: Conversation, includeUnsent: Boolean = false): Boolean =
        item.hasToolPanelSettings || (durableThreads || hasSeveral || includeUnsent || item.id == restoredUnsentId) &&
            (item.id in drafts || item.id == restoredUnsentId || (hasSeveral && item.mode != Mode.Chat))

    fun snapshot(includeUnsent: Boolean = false): SavedWorkspace {
        val history = screen.history
        val savedDrafts = history.mapNotNull { item -> drafts[item.id]?.let { item.id to it } }.toMap().toMutableMap()
        val emptyThreads = parked.toMutableMap()
        if (!screen.modeLocked) emptyThreads[owner] = screen.current
        val pending = emptyThreads.values.filter { keepsPending(it, includeUnsent) }
        pending.forEach { savedDrafts[it.id] = drafts[it.id] ?: Draft() }
        val resume = if (durableThreads || hasSeveral || includeUnsent || pending.isNotEmpty()) history.filter { lastThreads[it.assistantId] == it.id }
            .associate { it.assistantId to it.id } else emptyMap()
        return SavedWorkspace(history, savedDrafts, pending.find { it.assistantId == owner }, screen.assistants,
            owner, pending.filter { it.assistantId != owner }.sortedBy { it.assistantId }, resume)
    }

    /** Even an empty parked editor still owns its identity until the session discards it. */
    fun editorThreadIds(): Set<String> = parked.values.mapTo(mutableSetOf(screen.current.id)) { it.id }

    /** Called after the import has committed. Another window may have deleted a thread still shown here. */
    fun adoptImportedThread(chat: Conversation, draft: Draft?) {
        val item = stoppedHistory(chat)
        val id = item.id
        sendIncarnations.remove(id)
        val replacing = screen.history.any { it.id == id }
        if (replacing) {
            discardThreadWork(id)
            lastThreads.entries.removeAll { it.value == id && (it.key != item.assistantId || item.archived) }
        }
        if (draft == null) drafts.remove(id) else drafts[id] = draft
        val history = (screen.history.filterNot { it.id == id } + item).sortedByDescending { it.updatedAt }
        if (screen.current.id == id) {
            choose(if (item.archived) recentOrNew(owner, history) else item, history)
        } else {
            mutable.value = screen.copy(history = history)
        }
        if (replacing) permissionsChanged()
    }

    /** Apply a verified local import/undo while keeping an existing open thread selected. */
    fun adoptBackup(saved: SavedWorkspace) {
        val oldId = screen.current.id
        clearReadings()
        sendIncarnations.clear()
        parked.clear()
        lastThreads.clear()
        drafts.clear()
        drafts.putAll(saved.drafts)
        restoreLocations(saved)
        restoredUnsentId = saved.unsent?.id
        mutable.value = HubState(history = saved.history, assistants = saved.assistants)
        val previous = saved.history.find { !it.archived && it.id == oldId }
        choose(previous ?: rememberedLocation(saved.selectedAssistant) ?: newChat(saved.selectedAssistant))
    }

    fun addAssistant(name: String, group: String? = null): Boolean {
        val clean = name.trim()
        if (!LocalAssistant.validName(clean) || (group != null && !LocalAssistant.validName(group))) return false
        mutable.value = screen.copy(assistants = screen.assistants + LocalAssistant(newId(), clean, group))
        save()
        return true
    }

    fun copyAssistant(id: String, name: String): Boolean {
        val source = assistant(id) ?: return false
        if (!LocalAssistant.validName(name.trim())) return false
        // The new ID has separate chats, notes and tool grants.
        mutable.value = screen.copy(assistants = screen.assistants + source.copy(id = newId(), name = name.trim(), manualPanelTools = emptySet()))
        save()
        return true
    }

    private fun assistant(id: String) = screen.assistants.find { it.id == id }

    fun updateAssistant(id: String, name: String, avatar: String, prompt: String, chatModel: RemoteModel?, contextLimit: Int? = null): Boolean {
        val previous = assistant(id) ?: return false
        if (!LocalAssistant.validName(name.trim()) || !LocalAssistant.validAvatar(avatar.trim()) || !LocalAssistant.validPrompt(prompt)) return false
        if (contextLimit != null && contextLimit !in LocalAssistant.ContextLimits) return false
        val next = previous.copy(contextLimit = contextLimit, name = name.trim(), avatarText = avatar.trim(), systemPrompt = prompt, chatModel = chatModel)
        if (next != previous) {
            mutable.value = screen.copy(assistants = screen.assistants.map { if (it.id == id) next else it })
            if (id == owner) showRoutes(screen.current.modelRoutes, chatModel)
            save()
        }
        return true
    }

    fun setManualPanelTool(assistantId: String, tool: ManualPanelTool, enabled: Boolean) {
        if (assistantId != owner) return
        val assistant = assistant(assistantId) ?: return
        val choices = assistant.manualPanelTools
        if ((tool in choices) == enabled) return
        val updated = assistant.copy(manualPanelTools = if (enabled) choices + tool else choices - tool)
        mutable.value = screen.copy(assistants = screen.assistants.map { if (it.id == assistantId) updated else it })
        if (tool == ManualPanelTool.AskUser && !enabled) permissionsChanged()
        save()
    }

    fun renameAssistant(id: String, name: String): Boolean {
        val clean = name.trim()
        if (!LocalAssistant.validName(clean) || screen.assistants.none { it.id == id }) return false
        mutable.value = screen.copy(assistants = screen.assistants.map { if (it.id == id) it.copy(name = clean) else it })
        save()
        return true
    }

    fun groupAssistant(id: String, value: String): Boolean {
        val group = value.trim().ifEmpty { null }
        if (screen.assistants.none { it.id == id } || (group != null && !LocalAssistant.validName(group))) return false
        mutable.value = screen.copy(assistants = screen.assistants.map { if (it.id == id) it.copy(sidebarGroup = group) else it })
        save()
        return true
    }

    fun canRemoveAssistant(id: String): Boolean {
        if (id == LocalAssistant.Default.id || screen.assistants.none { it.id == id }) return false
        if (screen.history.any { it.assistantId == id }) return false
        val pending = if (id == owner) screen.current else parked[id]
        return pending == null || (pending.id !in drafts && pending.id != restoredUnsentId &&
            pending.mode == Mode.Chat && !pending.hasToolPanelSettings && (pending.modelRoutes.isNullOrEmpty() || pending.modelRoutes == newRoutes()))
    }

    fun removeEmptyAssistant(id: String) {
        if (!canRemoveAssistant(id)) return
        // Going from two assistants to one must not drop the remaining assistant's saved unsent draft.
        if (screen.assistants.size == 2) {
            val remaining = if (owner != id && !screen.modeLocked) screen.current else parked[LocalAssistant.Default.id]
            if (remaining != null && (remaining.id in drafts || remaining.mode != Mode.Chat || remaining.hasToolPanelSettings)) {
                restoredUnsentId = remaining.id
            }
        }
        if (id == owner) choose(rememberedLocation(LocalAssistant.Default.id)
            ?: recentOrNew(LocalAssistant.Default.id))
        parked.remove(id)
        lastThreads.remove(id)
        mutable.value = screen.copy(assistants = screen.assistants.filterNot { it.id == id })
        save()
    }

    fun selectAssistant(id: String) {
        if (owner == id || screen.assistants.none { it.id == id }) return
        rememberCurrent()
        choose(rememberedLocation(id) ?: recentOrNew(id))
        save()
    }

    private fun rememberCurrent() {
        if (screen.modeLocked) {
            lastThreads[owner] = screen.current.id
        } else {
            parked[owner] = screen.current
            lastThreads.remove(owner)
        }
    }

    private fun save() = persist(snapshot())

    private fun conversation(id: String): Conversation? =
        if (screen.current.id == id) screen.current else screen.history.firstOrNull { !it.archived && it.id == id }

    private fun List<Conversation>.withThread(item: Conversation, activity: Boolean): List<Conversation> {
        val index = indexOfFirst { it.id == item.id }
        val updated = when {
            index >= 0 -> toMutableList().apply { set(index, item) }
            activity -> listOf(item) + this
            else -> this
        }
        return if (activity) updated.sortedByDescending { it.updatedAt } else updated
    }

    private fun update(item: Conversation, activity: Boolean = false, draft: Draft? = null) {
        val s = screen
        if (draft != null) rememberDraft(item.id, draft)
        mutable.value = s.copy(current = if (s.current.id == item.id) item else s.current,
            draft = if (s.current.id == item.id && draft != null) draft else s.draft,
            history = s.history.withThread(item, activity))
    }

    private fun touch(item: Conversation, draft: Draft? = null) {
        update(item.copy(updatedAt = now()), activity = true, draft = draft)
    }

    private fun choose(item: Conversation, history: List<Conversation> = screen.history) {
        if (parked[item.assistantId]?.id == item.id) parked.remove(item.assistantId)
        if (history.any { it.id == item.id }) lastThreads[item.assistantId] = item.id
        else lastThreads.remove(item.assistantId)
        showRoutes(item.modelRoutes, assistant(item.assistantId)?.chatModel)
        mutable.value = screen.copy(history = history, current = item, draft = drafts[item.id] ?: Draft())
    }

    fun selectModel(mode: Mode, route: RemoteModel?) {
        val current = screen.current
        val routes = current.modelRoutes.orEmpty()
        if (routes[mode] == route) return
        val next = if (route == null) routes - mode else routes + (mode to route)
        if (!screen.modeLocked) restoredUnsentId = current.id
        update(current.copy(modelRoutes = next))
        showRoutes(next, assistant(owner)?.chatModel)
        save()
    }

    fun newConversation() {
        // Even a newly typed draft can already be on disk. Check before removing its evidence.
        val current = screen.current.takeUnless { screen.modeLocked }
        val discardPending = current != null && keepsPending(current)
        if (current != null) {
            drafts.remove(current.id)
            if (current.id == restoredUnsentId) restoredUnsentId = null
        }
        val pending = parked[owner]
        choose(pending ?: newChat(owner))
        if (hasSeveral || discardPending || pending != null) save()
    }

    fun openConversation(id: String) {
        val item = screen.history.firstOrNull { !it.archived && it.id == id } ?: return
        if (id == screen.current.id) return
        val keepPending = !screen.modeLocked && (screen.draft != Draft() || screen.current.mode != Mode.Chat ||
            screen.current.hasToolPanelSettings || screen.current.id == restoredUnsentId)
        // Visiting history parks a single assistant's pending work just as switching assistants does.
        if (keepPending && !hasSeveral) restoredUnsentId = screen.current.id
        if (screen.modeLocked || keepPending || item.assistantId != owner) rememberCurrent()
        choose(item)
        if (hasSeveral || owner in parked) save()
    }

    fun setMode(mode: Mode) {
        if (mode != Mode.Chat && screen.draft.stickers.isNotEmpty()) return
        if (!screen.modeLocked) {
            update(screen.current.copy(mode = mode))
            if (hasSeveral) save()
        }
    }

    fun setPanelActionsDenied(conversationId: String, denied: Boolean) {
        val chat = screen.current
        if (chat.id != conversationId || chat.mode != Mode.Chat || chat.panelActionsDenied == denied) return
        if (!screen.modeLocked) restoredUnsentId = chat.id
        update(chat.copy(panelActionsDenied = denied))
        if (denied) permissionsChanged()
        save()
    }

    fun bindEnvironment(conversationId: String, environmentId: String?) {
        val item = requireNotNull(conversation(conversationId)) { "会话已不存在。" }
        if (item.environmentId == environmentId) return
        update(item.copy(environmentId = environmentId))
        save()
    }

    /** The host already committed this selection. Preserve local edits and navigation during I/O. */
    fun adoptEnvironment(conversationId: String, environmentId: String?) {
        val pending = parked.entries.firstOrNull { it.value.id == conversationId }
        if (pending != null) {
            pending.setValue(pending.value.copy(environmentId = environmentId))
            return
        }
        val item = screen.current.takeIf { it.id == conversationId }
            ?: screen.history.firstOrNull { it.id == conversationId } ?: return
        if (item.environmentId != environmentId) update(item.copy(environmentId = environmentId))
    }

    fun rename(id: String, title: String) {
        val cleaned = title.trim()
        if (cleaned.isEmpty()) return
        val item = conversation(id) ?: return
        update(item.copy(title = cleaned, titleSourceId = null))
        save()
    }

    fun setArchived(id: String, archived: Boolean) {
        val item = screen.history.find { it.id == id } ?: return
        if (item.archived == archived || item.messages.any { it.status.isActive }) return
        val history = screen.history.map { if (it.id == id) it.copy(archived = archived) else it }
        if (archived) lastThreads.entries.removeAll { it.value == id }
        if (screen.current.id == id) choose(recentOrNew(item.assistantId, history), history)
        else mutable.value = screen.copy(history = history)
        save()
    }

    fun togglePin(id: String) {
        val item = screen.history.firstOrNull { !it.archived && it.id == id } ?: return
        update(item.copy(pinned = !item.pinned))
        save()
    }

    fun hasDraft(id: String): Boolean = drafts[id]?.hasInput == true

    fun setPinned(ids: Set<String>, pinned: Boolean) {
        val history = screen.history.map { if (!it.archived && it.id in ids) it.copy(pinned = pinned) else it }
        if (history == screen.history) return
        mutable.value = screen.copy(history = history, current = history.find { it.id == screen.current.id } ?: screen.current)
        save()
    }

    fun duplicateConversation(id: String, title: String) {
        val source = screen.history.find { !it.archived && it.id == id } ?: return
        if (source.messages.any { it.status.isActive } || title.isBlank()) return
        val copy = source.copyThrough(source.messages.lastIndex, title, now(), keepVersions = true)
        mutable.value = screen.copy(history = listOf(copy) + screen.history)
        save()
    }

    fun moveConversations(ids: Set<String>, target: String) {
        if (screen.assistants.none { it.id == target }) return
        val moving = screen.history.filter { !it.archived && it.id in ids && it.assistantId != target }
        if (moving.isEmpty() || moving.any { item -> item.messages.any { it.status.isActive } }) return
        val moved = moving.mapTo(mutableSetOf()) { it.id }
        val previousOwner = owner
        lastThreads.entries.removeAll { it.value in moved }
        val history = screen.history.map { if (it.id in moved) it.copy(assistantId = target) else it }
        if (screen.current.id in moved) {
            choose(recentOrNew(previousOwner, history), history)
        } else mutable.value = screen.copy(history = history)
        save()
    }

    fun deleteConversation(id: String) = deleteConversations(setOf(id))

    fun deleteConversations(ids: Set<String>) {
        if (ids.isEmpty()) return
        // Ignore a selection made before a thread was archived.
        val removable = screen.history.filter { !it.archived && it.id in ids }.mapTo(mutableSetOf()) { it.id }
        if (screen.current.id in ids) removable += screen.current.id
        if (removable.isEmpty()) return
        removable.forEach { id ->
            discardThreadWork(id)
            drafts.remove(id)
            sendIncarnations.remove(id)
        }
        lastThreads.entries.removeAll { it.value in removable }
        parked.entries.removeAll { it.value.id in removable }
        val history = screen.history.filterNot { it.id in removable }
        if (screen.current.id in removable) choose(parked[owner] ?: newChat(owner), history)
        else mutable.value = screen.copy(history = history)
        save()
    }

    private fun discardThreadWork(id: String) {
        forgetReading(id)
        attempts.remove(id)?.discard()
        submittedDrafts.remove(id)
    }

    private fun rememberDraft(id: String, draft: Draft) {
        if (draft == Draft()) drafts.remove(id) else drafts[id] = draft
    }

    private fun changeDraft(draft: Draft) {
        if (draft == screen.draft) return
        if (draft.stickers.isNotEmpty()) {
            if (screen.current.mode != Mode.Chat) return
            if (!durableThreads && !hasSeveral && !screen.modeLocked) restoredUnsentId = screen.current.id
        }
        submittedDrafts.remove(screen.current.id)
        rememberDraft(screen.current.id, draft)
        mutable.value = screen.copy(draft = draft)
        if (durableThreads || hasSeveral || screen.modeLocked || screen.current.id == restoredUnsentId) save()
    }

    fun setDraft(text: String) = changeDraft(screen.draft.copy(text = text))

    /** Restore only the picker source and its draft, keeping live conversations and messages. */
    fun restoreModelPickerDraft(id: String, draft: Draft): Boolean {
        if (screen.current.id != id) {
            val target = screen.history.find { it.id == id }
            if (target != null) {
                if (target.archived || target.assistantId != owner) return false
                openConversation(id)
            } else {
                val pending = parked[owner]?.takeIf { it.id == id } ?: return false
                choose(pending)
            }
        }
        // Restoring the picker can reintroduce the exact object captured before a later edit.
        changeDraft(draft.copy())
        return true
    }

    fun setSearch(value: String) = changeDraft(screen.draft.copy(search = value))
    fun setImageTool(value: String) = changeDraft(screen.draft.copy(imageTool = value))
    fun addAttachment(attachment: Attachment) {
        if (screen.draft.attachments.none { it.id == attachment.id })
            changeDraft(screen.draft.copy(attachments = screen.draft.attachments + attachment))
    }
    fun removeAttachment(id: String) = changeDraft(screen.draft.copy(attachments = screen.draft.attachments.filterNot { it.id == id }))
    fun addSticker(sticker: MessageSticker) {
        val draft = screen.draft
        if (!closed && screen.current.mode == Mode.Chat && draft.stickers.none { it.id == sticker.id })
            changeDraft(draft.copy(stickers = draft.stickers + sticker))
    }
    fun removeSticker(id: String) {
        val draft = screen.draft
        if (!closed && screen.current.mode == Mode.Chat && draft.stickers.any { it.id == id })
            changeDraft(draft.copy(stickers = draft.stickers.filterNot { it.id == id }))
    }
    fun referenceImage(key: String, width: Int? = null, height: Int? = null) {
        if (screen.draft.attachments.none { it.imageKey == key })
            addAttachment(Attachment(newId(), "参考图", imageKey = key, mimeType = "image/png",
                width = width, height = height))
    }

    fun send(model: String, parameters: Map<String, String>, search: String?, imageTool: String?,
             image: ImageInvocation? = null, remoteModel: RemoteModel? = null, restoreDraftOnError: Boolean = false) {
        prepareSend(model, parameters, search, imageTool, image, remoteModel, restoreDraftOnError)?.let { acceptSend(it) }
    }

    fun prepareSend(model: String, parameters: Map<String, String>, search: String?, imageTool: String?,
                    image: ImageInvocation? = null, remoteModel: RemoteModel? = null, restoreDraftOnError: Boolean = false): PreparedChatSend? {
        val s = screen
        if (closed || s.isGenerating || (s.current.mode != Mode.Chat && s.draft.stickers.isNotEmpty())) return null
        val draft = s.draft.copy(search = search ?: s.draft.search, imageTool = imageTool ?: s.draft.imageTool)
        val (user, response) = OutgoingTurn.prepare(draft, model, parameters, image, remoteModel, now) {
            selectedTool(s.current.mode, draft, allowSearch())
        } ?: return null
        val inHistory = s.modeLocked
        val nameFromInput = !inHistory && s.current.title == "新会话"
        val title = if (nameFromInput) user.text.ifBlank {
            user.attachments.firstOrNull()?.name ?: user.stickers.first().let { it.emoji.ifBlank { it.code } }
        }.lineSequence().first().take(32) else s.current.title
        val chat = s.current.copy(title = title, titleSourceId = if (nameFromInput) user.sourceId else s.current.titleSourceId,
            messages = s.current.messages + user + response, updatedAt = now())
        return PreparedChatSend(sendIncarnations.getOrPut(chat.id, ::Any), s.current, s.draft, chat,
            draft.copy(text = "", attachments = emptyList(), stickers = emptyList()), restoreDraftOnError, inHistory)
    }

    private fun sendTarget(before: Conversation): Conversation? =
        if (screen.current.id == before.id) screen.current else screen.history.find { it.id == before.id }
            ?: parked[before.assistantId]?.takeIf { it.id == before.id }

    private fun owns(send: PreparedChatSend) = !send.accepted && sendIncarnations[send.before.id] === send.incarnation

    private fun Conversation.canDispatch(before: Conversation) = !archived && mode == before.mode &&
        assistantId == before.assistantId && messages == before.messages && versions == before.versions &&
        contextStart == before.contextStart && panelActionsDenied == before.panelActionsDenied

    private fun appendPrepared(live: Conversation, send: PreparedChatSend): Conversation {
        val before = send.before
        if (live === before) return send.chat
        val keepTitle = live.title != before.title || live.titleSourceId != before.titleSourceId
        return live.copy(messages = live.messages + send.user + send.reply, updatedAt = maxOf(live.updatedAt, send.chat.updatedAt),
            title = if (keepTitle) live.title else send.chat.title,
            titleSourceId = if (keepTitle) live.titleSourceId else send.chat.titleSourceId)
    }

    private fun draftAt(id: String): Draft? = if (screen.current.id == id) screen.draft else drafts[id]

    // An edit away and back has equal content but is still a new draft to keep.
    private fun remainingDraft(send: PreparedChatSend): Draft {
        val current = draftAt(send.before.id)
        return if (current === send.draft) send.draftAfterSend else current ?: Draft()
    }

    private fun rememberSentThread(chat: Conversation) = screen.current.id == chat.id ||
        (owner != chat.assistantId && lastThreads[chat.assistantId] == null && parked[chat.assistantId]?.id == chat.id)

    /** Build the candidate from the current editor state without publishing the turn or touching the draft. */
    fun projectSend(prepared: PreparedChatSend): SavedWorkspace? {
        if (closed || !owns(prepared)) return null
        val live = sendTarget(prepared.before) ?: return null
        if (!live.canDispatch(prepared.before)) return null
        val chat = appendPrepared(live, prepared)
        val saved = snapshot()
        val remaining = remainingDraft(prepared)
        return saved.copy(history = saved.history.withThread(chat, activity = true),
            drafts = if (remaining == Draft()) saved.drafts - chat.id else saved.drafts + (chat.id to remaining),
            unsent = saved.unsent?.takeUnless { it.id == chat.id },
            otherUnsent = saved.otherUnsent.filterNot { it.id == chat.id },
            lastThreads = if (rememberSentThread(chat)) saved.lastThreads + (chat.assistantId to chat.id) else saved.lastThreads)
    }

    /** Publish after the host accepts the two rows. A stopped send never creates an exchange. */
    fun acceptSend(prepared: PreparedChatSend, start: Boolean = true): Boolean {
        if (!owns(prepared)) return false
        if (prepared.draft.stickers.isNotEmpty() && !canAcceptStickerDraft(prepared)) return false
        // New Chat can leave the first, just-committed turn off screen before the acknowledgement.
        // Explicit deletion or reimport invalidates the incarnation even when the texts match.
        val live = sendTarget(prepared.before) ?: if (!prepared.wasInHistory) prepared.before else return false
        val canDispatch = live.canDispatch(prepared.before)
        val chat = appendPrepared(live, prepared)
        val remaining = remainingDraft(prepared)
        prepared.accepted = true
        if (!chat.archived && rememberSentThread(chat)) lastThreads[chat.assistantId] = chat.id
        if (parked[chat.assistantId]?.id == chat.id) parked.remove(chat.assistantId)
        if (restoredUnsentId == chat.id) restoredUnsentId = null
        if (start && !closed && canDispatch) {
            if (draftAt(chat.id) === prepared.draft) submittedDrafts[chat.id] = SubmittedDraft(prepared.draft, prepared.restoreDraftOnError)
            else submittedDrafts.remove(chat.id)
            generate(chat, prepared.reply, draftAfterSend = remaining)
        } else {
            val stopped = prepared.reply.endUnanswered(Generation.Stopped)
            update(chat.copy(messages = chat.messages.dropLast(1) + stopped), activity = true, draft = remaining)
            save()
        }
        return true
    }

    private fun generate(chat: Conversation, response: Message, retry: Boolean = false, openBranch: Boolean = false,
                         draftAfterSend: Draft? = null) {
        if (closed) return
        val id = chat.id
        val mode = chat.mode
        val profile = assistant(chat.assistantId).takeIf { mode == Mode.Chat && response.imageInvocation == null }
        val history = replyHistory(chat.messages, response, chat.contextStart, profile?.contextLimit)
        val exchange = prepareTurn(SessionRequest(chat, response, history, retry, profile, freshSend = draftAfterSend != null))
        val run = ReplyGeneration(id, response)
        val job = scope.launch(exchange.context, start = CoroutineStart.LAZY) {
            var cancelled = false
            try {
                run.collect(open = {
                    exchange.stream { receipt ->
                        if (attempts[id]?.run === run) run.receive(receipt)?.let { publishReply(run, it) }
                    }
                }) { message ->
                    if (attempts[id]?.run === run) publishReply(run, message, fromStream = true)
                }
            } catch (failure: CancellationException) {
                cancelled = true
                throw failure
            } catch (failure: Exception) {
                if (attempts[id]?.run !== run) return@launch
                val partial = conversation(id)?.messages?.find { it.id == response.id } ?: return@launch
                val reason = describeFailure(failure)
                val terminal = if (reason.reported) {
                    run.receive(partial.endUnanswered(Generation.Error).copy(error = reason.detail))
                } else run.interrupt(reason.detail, partial)
                terminal?.let { publishReply(run, it, restoreUnsentInput = reason.restoreUnsentInput) }
            } finally {
                val cancellation = when {
                    !cancelled -> null
                    attempts[id]?.run === run -> Outcome.INTERRUPTED
                    else -> Outcome.CANCELLED // An explicitly discarded attempt.
                }
                exchange.finish(run.outcome ?: cancellation)
            }
        }
        // Publish Sending only after installing the attempt: an observer may immediately stop or retry.
        exchange.scheduled()
        attempts[id] = GenerationAttempt(run, job, chat.messages, exchange)
        // Clearing an unsent draft and adding its first turn share one published workspace.
        if (openBranch) choose(chat, listOf(chat) + screen.history)
        else if (draftAfterSend != null) update(chat, activity = true, draft = draftAfterSend)
        else touch(chat)
        save()
        job.start()
    }

    private fun publishReply(run: ReplyGeneration, snapshot: Message, fromStream: Boolean = false, ownerClosed: Boolean = false,
        restoreUnsentInput: Boolean = false) {
        val conversationId = run.threadId
        val item = conversation(conversationId) ?: return
        val index = item.messages.indexOfFirst { it.id == snapshot.id && it.sourceId == snapshot.sourceId }
        if (index < 0) return
        val previous = item.messages[index]
        if (!previous.status.isActive) return
        val attempt = attempts[conversationId]
        val reply = attempt?.exchange?.observe(snapshot, fromStream) ?: snapshot
        val terminal = run.outcome
        val updated = item.copy(messages = item.messages.toMutableList().apply { set(index, reply) })
        if (terminal == null) {
            update(updated)
            if (attempt != null && attempts[conversationId] === attempt && item.mode == Mode.Chat)
                checkpointProgress(conversationId, attempt, previous, reply)
        } else {
            // Release this attempt before observers can start another one for the same reply.
            attempts.remove(conversationId)
            attempt?.checkpointTimer?.cancel()
            val restoredDraft = submittedDrafts.remove(conversationId)?.takeIf {
                restoreUnsentInput || (it.restoreOnError && reply.status == Generation.Error)
            }?.input
            val savedByOwner = if (ownerClosed) attempt?.exchange?.ownerClosed(reply) == true else {
                attempt?.exchange?.terminal(reply, terminal)
                false
            }
            touch(updated, restoredDraft)
            if (!savedByOwner) save()
            if ((restoreUnsentInput || reply.status == Generation.Error) && conversation(conversationId)?.messages?.getOrNull(index) === reply)
                onGenerationError(conversationId, reply.error ?: "消息生成失败。")
        }
    }

    private fun checkpointProgress(chatId: String, attempt: GenerationAttempt, previous: Message, reply: Message) {
        val record = checkpoint ?: return
        val toolsChanged = previous.toolCalls != reply.toolCalls
        if (toolsChanged) {
            // New calls, state transitions and recorded results are durable milestones.
            // Incremental arguments on a running call can share the body checkpoint timer.
            val milestone = previous.toolCalls.size != reply.toolCalls.size || reply.toolCalls.indices.any { index ->
                val before = previous.toolCalls[index]
                val after = reply.toolCalls[index]
                before.slot != after.slot || before.state != after.state || before.delivery != after.delivery ||
                    (before.result != after.result && after.state.hasConfirmedResult)
            }
            if (milestone) {
                attempt.checkpointTimer?.cancel()
                attempt.checkpointTimer = null
                record(chatId, reply)
                return
            }
        }
        if (attempt.checkpointTimer != null || (!toolsChanged && previous.text == reply.text &&
            previous.thought == reply.thought && previous.stickers == reply.stickers)) return
        val replyId = reply.id
        attempt.checkpointTimer = scope.launch {
            delay(1_000)
            if (attempts[chatId] !== attempt) return@launch
            attempt.checkpointTimer = null
            conversation(chatId)?.messages?.find { it.id == replyId && it.status.isActive }?.let {
                record(chatId, it)
                attempt.exchange.checkpoint()
            }
        }
    }

    /** Release this owner's attempts, including background threads and jobs which have not started. */
    fun close() {
        if (closed) return
        closed = true
        for (attempt in attempts.values.toList()) {
            val run = attempt.run
            val current = conversation(run.threadId)?.messages?.find { it.sourceId == run.reply.sourceId }
            if (current != null) run.ownerClosed(current)?.let { publishReply(run, it, ownerClosed = true) }
            attempt.job.cancel()
        }
    }

    fun stop() {
        if (closed) return
        val item = screen.current
        val response = item.messages.find { it.status.isActive } ?: return
        val attempt = attempts[item.id]
        val run = attempt?.run ?: ReplyGeneration(item.id, response)
        run.stop(response)?.let { publishReply(run, it) }
        attempt?.job?.cancel()
    }

    fun preparePrompt(id: String) {
        val chat = screen.current
        val message = chat.messages.find { it.id == id } ?: return
        val text = if (message.role == Role.User) message.text else message.prompt
        // Stickers on an answer are its own output. Only reuse the exact question revision, if retained.
        val question = if (message.role == Role.User) message else message.promptSourceId?.let { source ->
            chat.allStoredMessages().firstOrNull { it.role == Role.User && it.id == message.replyTo && it.sourceId == source }
        }
        changeDraft(screen.draft.copy(text = text, attachments = message.attachments,
            stickers = question?.stickers.orEmpty().map { it.copy(id = newId()) }))
    }

    fun forkMessage(id: String, title: String = screen.nextBranchTitle()): Boolean {
        val source = screen.current
        val end = source.messages.indexOfFirst { it.id == id }
        if (source.mode != Mode.Chat || screen.isGenerating || end < 0 || title.isBlank()) return false
        val fork = source.copyThrough(end, title, now(), keepVersions = false)
        stageFork(fork)
        choose(fork, listOf(fork) + screen.history)
        save()
        return true
    }

    fun forkEditedMessage(
        chatId: String, messageId: String, text: String, title: String,
        model: String, parameters: Map<String, String>, image: ImageInvocation?, remoteModel: RemoteModel?,
    ): Boolean {
        val source = screen.current
        if (closed || source.id != chatId || source.mode != Mode.Chat || screen.isGenerating || title.isBlank() || model.isBlank()) return false
        val end = source.messages.indexOfFirst { it.id == messageId && it.role == Role.User }
        if (end < 0 || end == source.messages.lastIndex) return false
        val target = source.messages[end]
        if (text.isBlank() && target.attachments.isEmpty() && target.stickers.isEmpty()) return false

        val branch = source.copyThrough(end, title.trim(), now(), keepVersions = false)
        val question = branch.messages.last().copy(text = text, model = model, remoteModel = remoteModel,
            parameters = parameters.toMap(), imageInvocation = image?.copy(parameters = image.parameters.toMap()))
        val draft = screen.draft.copy(text = text, attachments = question.attachments, stickers = question.stickers)
        val reply = question.pendingReply(now) { selectedTool(Mode.Chat, draft, allowSearch()) }
        val ready = branch.copy(messages = branch.messages.dropLast(1) + question + reply)
        generate(ready, reply, openBranch = true)
        return true
    }

    fun setContextStart(id: String?) {
        val item = screen.current
        if (item.mode != Mode.Chat || screen.isGenerating || item.contextStart == id ||
            (id != null && item.messages.none { it.id == id })) return
        update(item.copy(contextStart = id))
        save()
    }

    fun chooseMessageVersion(id: String, ordinal: Int) {
        val item = screen.current
        if (item.mode != Mode.Chat || screen.isGenerating) return
        val next = item.withVersion(id, ordinal)
        if (next != item) { update(next); save() }
    }

    fun editMessage(id: String, text: String): Boolean {
        val item = screen.current
        val target = item.messages.find { it.id == id } ?: return false
        val cleaned = if (item.mode == Mode.Chat) text else text.trim()
        if (target.status.isActive || (item.mode == Mode.Chat && screen.isGenerating) ||
            (cleaned.isBlank() && ((target.attachments.isEmpty() && target.stickers.isEmpty()) ||
                (item.mode == Mode.Chat && target.role != Role.User)))) return false
        if (cleaned == target.text) return true
        if (item.mode == Mode.Chat) touch(item.appendEdit(target, cleaned, now()))
        else touch(item.copy(messages = item.messages.map { if (it.id == id) it.copy(text = cleaned) else it }))
        save()
        return true
    }

    fun continueEditedReply(chatId: String, source: Message, text: String, model: String,
        parameters: Map<String, String>, route: RemoteModel?): Boolean {
        val chat = screen.current
        if (closed || chat.id != chatId || screen.isGenerating || text.isBlank() || model.isBlank() || !chat.canContinueAfter(source)) return false
        val edited = chat.appendEdit(source, text, now())
        val reply = Message(role = Role.Assistant, status = Generation.Sending, prompt = text, promptSourceId = edited.messages.first { it.id == source.id }.sourceId, model = model,
            parameters = parameters.toMap(), remoteModel = route, replyTo = source.replyTo, continuesAssistant = true, createdAt = now())
        val messages = edited.messages.toMutableList()
        messages.add(messages.indexOfFirst { it.id == source.id } + 1, reply)
        generate(edited.copy(messages = messages), reply)
        return true
    }

    fun setTranslation(chatId: String, source: Message, translation: ReplyTranslation?): Boolean {
        val chat = screen.current
        if (chat.id != chatId || source.status.isActive || source.role != Role.Assistant ||
            chat.messages.none { it === source }) return false
        update(chat.copy(messages = chat.messages.map { if (it === source) it.copy(translation = translation) else it }))
        save()
        return true
    }

    fun deleteSelectedVersions(conversationId: String, ids: Set<String>, allVersions: Boolean) {
        val item = screen.current
        if (item.id != conversationId) return
        val next = item.deleteSelection(ids, allVersions)
        if (next !== item) { touch(next.removeDeletedReferences(item)); save() }
    }

    fun deleteChatVersion(id: String, otherVersions: Boolean = false, expectedGroup: MessageVersions? = null) {
        val item = screen.current
        if (item.mode != Mode.Chat || screen.isGenerating) return
        val group = item.versions[id]
        if (otherVersions) {
            if (group == null || (expectedGroup != null && group != expectedGroup)) return
            touch(item.copy(versions = item.versions - id).removeDeletedReferences(item))
        } else if (group != null) {
            touch(item.withVersion(id, group.selected.coerceAtMost(group.others.lastIndex), deleteCurrent = true).removeDeletedReferences(item))
        } else {
            deleteMessage(id)
            return
        }
        save()
    }

    fun deleteMessage(id: String) {
        val item = screen.current
        val removed = item.messages.filter { it.id == id || it.replyTo == id }
        if (removed.isEmpty() || (item.mode == Mode.Chat && removed.any { it.id == item.contextStart })) return
        if (removed.any { it.status.isActive }) {
            attempts.remove(item.id)?.discard()
            submittedDrafts.remove(item.id)
        }
        touch(item.copy(messages = item.messages.filterNot { it.id == id || it.replyTo == id }, versions = item.versions - removed.map { it.id }.toSet()).removeDeletedReferences(item))
        save()
    }

    fun regenerate(id: String, validateImage: (ImageInvocation, String, List<Attachment>) -> Unit = { _, _, _ -> },
                   resolveImage: (String, Int?) -> ImageInvocation = { _, _ ->
        throw IllegalArgumentException(IMAGE_MODEL_REQUIRED)
    }) {
        val item = screen.current
        if (closed || screen.isGenerating) return
        val target = item.messages.find { it.id == id } ?: return
        if (item.mode == Mode.Chat && !item.canRetryChatMessage(target)) return
        if (target.continuesAssistant && item.mode == Mode.Chat && target.role == Role.Assistant) {
            val previous = item.messages[item.messages.indexOf(target) - 1]
            val response = Message(id = target.id, role = Role.Assistant, status = Generation.Sending, sourceId = newId(), prompt = previous.text, promptSourceId = previous.sourceId,
                model = target.model, parameters = target.parameters, remoteModel = target.remoteModel,
                replyTo = target.replyTo, continuesAssistant = true, createdAt = now())
            generate(item.appendVersion(target, response), response, retry = true)
            return
        }
        val user = if (target.role == Role.User) target else item.messages.find { it.id == target.replyTo } ?: return
        val original = if (target.role == Role.Assistant) target else item.messages.find {
            it.role == Role.Assistant && it.replyTo == user.id
        }
        val response = prepareRetry(item, user, original, original?.id ?: newId(), validateImage, resolveImage) ?: return
        val next = if (item.mode == Mode.Chat && original != null) {
            item.appendVersion(original, response)
        } else {
            val messages = item.messages.filterNot { it.id == response.id }.toMutableList()
            messages.add(messages.indexOfFirst { it.id == user.id } + 1, response)
            item.copy(messages = messages)
        }
        generate(next, response, retry = true)
    }

    private fun prepareRetry(
        item: Conversation, user: Message, original: Message?, replyId: String,
        validateImage: (ImageInvocation, String, List<Attachment>) -> Unit,
        resolveImage: (String, Int?) -> ImageInvocation,
    ): Message? {
        val image = if (user.retriesImage(item.mode, original)) {
            val parentLimit = if (item.mode == Mode.Chat) user.parameters["image_budget"]?.toIntOrNull() else null
            try {
                val previous = original?.imageInvocation ?: user.imageInvocation
                val invocation = previous?.takeIf { it.remoteModel != null } ?: resolveImage(user.text, parentLimit)
                validateImage(invocation, user.text, user.attachments)
                invocation
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                onGenerationError(item.id, errorMessage(failure)?.takeIf { it.isNotBlank() } ?: "请检查图像生成模型的配置。")
                return null
            }
        } else null
        return Message(id = replyId, role = Role.Assistant, status = Generation.Sending, sourceId = newId(),
            remoteModel = if (image == null) original?.remoteModel ?: user.remoteModel else null,
            model = image?.model ?: original?.model ?: user.model,
            parameters = image?.parameters ?: original?.parameters ?: user.parameters,
            prompt = user.text, promptSourceId = user.sourceId, attachments = user.attachments, replyTo = user.id, imageInvocation = image,
            imageKeys = if (original?.id == replyId && image?.remoteModel != null && original.imageInvocation == image)
                original.imageKeys else emptyList(),
            tool = if (image != null && item.mode == Mode.Chat) "图片生成 · $CUSTOM_IMAGE_TOOL" else original?.tool?.takeUnless {
                !allowSearch() && it.startsWith("网络搜索 · ")
            },
            createdAt = now())
    }
}
