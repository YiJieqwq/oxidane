package io.hydrion.hub.model

import android.app.Application
import java.io.File
import io.hydrion.hub.R
import io.hydrion.hub.project.ProjectBinding
import io.hydrion.hub.stickers.ChatStickerStore
import io.hydrion.hub.timeline.PlainChatTimeline
import io.hydrion.hub.ui.messages.MessageStyleStore
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.hydrion.hub.provider.DefaultManualSearchPort
import io.hydrion.hub.provider.ManualSearchPort
import io.hydrion.hub.provider.WebSearchStore
import io.hydrion.hub.provider.ProviderStore
import io.hydrion.hub.provider.responsesImageSources
import io.hydrion.hub.provider.LocalModelRequest
import io.hydrion.hub.provider.imageInvocation
import io.hydrion.hub.provider.prepareOfficialImageGeneration
import io.hydrion.hub.runtime.ProotEnvironmentStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

internal class MissingThreadAssistant : Exception()

internal enum class WorkspaceLoad { Reading, Ready, Unavailable }

class HubViewModel internal constructor(app: Application, internal val timeline: PlainChatTimeline?, stream: ChatStream) : AndroidViewModel(app) {
    internal constructor(app: Application, stream: ChatStream) : this(app, null, stream)
    constructor(app: Application) : this(app, ChatTransports::stream)

    private val historyFile = if (timeline != null) HistoryFile(app) else null
    internal val threadStore = if (timeline == null) ThreadChatStore(AppRestoreStore.current(app).threads(app.filesDir)) else null
    internal val chatStickers by lazy {
        ChatStickerStore(app, legacy = timeline != null, editor = threadStore)
    }
    private val threadDocuments: ThreadDocumentTransfer? by lazy { threadStore?.let { ThreadTransfer(app, it) } }
    // Guarded by historyLock. A scoped import keeps live generations and their receipt waiters intact.
    private var earliestMergedWrite = 0L
    private val replaced = MutableStateFlow(false)
    internal val editorReplaced = replaced.asStateFlow()
    @Volatile private var conflictingDrafts = emptySet<String>()

    // Called under historyLock. A thread export or pre-dispatch flush depends only on
    // its own draft. A whole-workspace operation requires every draft to be committed.
    private fun writeHistory(batch: HistoryWrite, requiredThread: String? = null): Boolean {
        if (batch.order < earliestMergedWrite) return false
        val store = threadStore ?: return requireNotNull(historyFile).write(batch).also {
            if (it) clearCommittedSheets(batch.baseOrder)
        }
        return when (val result = store.writeChat(batch)) {
            ChatWriteResult.Superseded -> false
            ChatWriteResult.Replaced -> {
                replaced.value = true
                false
            }
            is ChatWriteResult.Committed -> {
                clearCommittedSheets(batch.baseOrder)
                val prior = conflictingDrafts
                conflictingDrafts = result.conflictingDrafts
                val current = state.value.current.id
                if (current in conflictingDrafts && current !in prior) showDraftConflict()
                if (requiredThread == null) conflictingDrafts.isEmpty() else requiredThread !in conflictingDrafts
            }
        }
    }

    private fun showDraftConflict() {
        mutableNotice.value = getApplication<Application>().getString(io.hydrion.hub.R.string.chat_draft_conflict)
    }
    private val changes = HistoryChanges()
    private val writes = Channel<Pair<Long, HistoryWrite>>(Channel.CONFLATED)
    private val historyLock = Mutex()
    // Main-thread reservations cover the interval between the click and SQLite's decision.
    private class SendReservation(val promptOrder: Long) {
        var committing = false
        var stopped = false
        var newChatAfterCommit = false
    }
    private val pendingSends = MutableStateFlow<Map<String, SendReservation>>(emptyMap())
    internal val awaitingSends = pendingSends.map { it.keys }.distinctUntilChanged()
    internal fun awaitingSend(id: String) = id in pendingSends.value
    private var importingThread = false
    internal var needsThreadReopen = false
        private set
    @Volatile private var storageEpoch = 0L
    private val load = MutableStateFlow(WorkspaceLoad.Reading)
    internal val workspaceLoad = load.asStateFlow()
    private val loaded get() = load.value == WorkspaceLoad.Ready
    private val initialMediaScan = CompletableDeferred<Unit>()
    private var changedDuringLoad = false
    internal val providers = ProviderStore(app)
    internal val webSearch = WebSearchStore(app)
    internal val manualSearch: ManualSearchPort by lazy { DefaultManualSearchPort(app, webSearch) }
    internal val environments by lazy { ProotEnvironmentStore(app) }
    internal val fileProjects by lazy { threadStore?.let { FileProjectStore(app, it) } }
    internal val appRestores = AppRestoreStore.current(app)
    private val images = GeneratedImageStore(app)
    internal val backups by lazy { LocalChatBackup(getApplication(), images) }
    private val stickerMessenger by lazy { StickerMessenger(app, chatStickers) }
    private val chatGeneration = ChatGenerationRepository({ providers.catalog.value }, providers::sessionKey, app::responsesImageSources, stream)
    private val generation = ImageGenerationRepository(
        chatGeneration,
        ::prepareImage, OpenAiImagesTransport()::generate, images::saveBatch, images::discard
    )
    private val mutableErrors = MutableStateFlow<Map<String, String>>(emptyMap())
    internal val errors = mutableErrors.asStateFlow()
    private val session = ConversationSession(viewModelScope, generation,
        persist = { snapshot -> if (loaded) writes.trySend(storageEpoch to changes.full(snapshot)) else changedDuringLoad = true },
        newRoutes = providers::newThreadRoutes, showRoutes = providers::showRoutes,
        allowSearch = { webSearch.settings.value.localEnabled }, onGenerationError = ::reportError,
        describeAskFailure = { app.getString(it.label) },
        checkpoint = { chat, reply ->
            if (!loaded) changedDuringLoad = true
            else changes.checkpoint(chat, reply)?.let { writes.trySend(storageEpoch to it) }
        }, commitAnswers = ::commitAnswerHistory, textTimeline = timeline, threadStore = threadStore, recordTerminal = changes::recordTerminal,
        timelineSaveFailedMessage = { app.getString(io.hydrion.hub.R.string.chat_timeline_save_failed) },
        contextChangedMessage = { app.getString(io.hydrion.hub.R.string.chat_context_changed) },
        stickers = { stickerMessenger })
    internal val translations = ReplyTranslations(viewModelScope, session, chatGeneration)
    internal val questions get() = session.questions
    val state = session.state
    // Observe binding changes independently of streaming message updates. The host
    // still checks live authority at every operation, including when another editor writes.
    internal val currentProject by lazy {
        val store = threadStore
        combine(state.map { it.current.id }.distinctUntilChanged(), workspaceLoad,
            store?.projectRevision ?: MutableStateFlow(0L)) { id, status, revision ->
            if (status != WorkspaceLoad.Ready || store == null) null
            else try {
                historyLock.withLock {
                    val selection = withContext(Dispatchers.IO) { store.projectEnvironment(id) }
                    if (selection == null || !loaded || state.value.current.id != id ||
                        store.projectRevision.value != revision) return@withLock null
                    withContext(NonCancellable) { adoptProject(store, selection) }
                    selection.binding
                }
            }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { null }
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)
    }
    internal fun contextMessages(chat: Conversation) = session.contextMessages(chat)
    internal fun inputReading(chatId: String, row: Message?) = session.inputReading(chatId, row)
    internal fun addAssistant(name: String) = loaded && session.addAssistant(name)
    internal fun renameAssistant(id: String, name: String) = loaded && session.renameAssistant(id, name)
    internal fun updateAssistant(id: String, name: String, avatar: String, prompt: String, route: RemoteModel?, contextLimit: Int? = null): Boolean {
        val old = state.value.assistants.find { it.id == id } ?: return false
        if (!loaded || (route != null && route != old.chatModel && providers.catalog.value.entries(Mode.Chat).none {
                (m, p) -> p.id == route.providerId && m.id == route.modelId
            })) return false
        return session.updateAssistant(id, name, avatar, prompt, route, contextLimit)
    }
    internal fun setManualPanelTool(assistantId: String, tool: ManualPanelTool, enabled: Boolean) {
        if (loaded) session.setManualPanelTool(assistantId, tool, enabled)
    }
    internal fun selectAssistant(id: String) { if (loaded) session.selectAssistant(id) }
    private val mutableNotice = MutableStateFlow<String?>(null)
    val notice = mutableNotice.asStateFlow()

    init {
        threadStore?.let { store ->
            viewModelScope.launch {
                // Backup publication invalidates peer handles even if they have no queued write.
                store.awaitEditorReplacement()
                replaced.value = true
            }
        }
        val previousRoutes = if (threadStore == null) providers.legacyRoutes() else null
        providers.onModelPicked = session::selectModel
        providers.onAssistantModelPicked = { route ->
            state.value.assistants.find { it.id == state.value.current.assistantId }?.let {
                updateAssistant(it.id, it.name, it.avatarText, it.systemPrompt, route, it.contextLimit)
            }
        }
        providers.showRoutes(state.value.current.modelRoutes, null)
        // The single writer finishes queued atomic saves even if the Activity is closed.
        CoroutineScope(Dispatchers.IO).launch {
            for ((epoch, snapshot) in writes) {
                try {
                    historyLock.withLock { if (epoch == storageEpoch) writeHistory(snapshot) }
                } catch (_: Exception) {
                    mutableNotice.value = if (threadStore != null) app.getString(io.hydrion.hub.R.string.chat_timeline_save_failed)
                        else "本地历史保存失败，请检查设备存储空间。"
                }
            }
            try {
                threadStore?.flushOwnerEnds()
            } catch (_: Exception) {
                mutableNotice.value = app.getString(io.hydrion.hub.R.string.chat_timeline_save_failed)
            }
        }
        viewModelScope.launch {
            try {
                val saved = withContext(Dispatchers.IO) { threadStore?.load() ?: requireNotNull(historyFile).load() }
                val scoped = previousRoutes?.let(saved::withLegacyModelRoutes) ?: saved
                session.restore(scoped)
                val recovered = saved.history.any { chat ->
                    val rows = if (threadStore != null) chat.allStoredMessages() else chat.messages.asSequence()
                    rows.any { it.status.isActive }
                }
                if (changedDuringLoad || scoped != saved || recovered) writes.trySend(storageEpoch to changes.full(session.snapshot()))
                load.value = WorkspaceLoad.Ready
                val retained = saved.imageReferences() + session.snapshot().imageReferences() +
                    state.value.draft.attachments.mapNotNull { it.imageKey }
                try {
                    backups.pruneIfCurrent(retained, appRestores)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // The next startup can reclaim old images after history has been read successfully.
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                load.value = WorkspaceLoad.Unavailable
                mutableNotice.value = "本地历史加载失败，本次会话仅在内存中保留。"
            } finally { initialMediaScan.complete(Unit) }
        }
    }

    private suspend fun commitAnswerHistory(threadId: String): Boolean {
        if (workspaceLoad.first { it != WorkspaceLoad.Reading } != WorkspaceLoad.Ready) return false
        val epoch = storageEpoch
        var retried = false
        while (epoch == storageEpoch) {
            val batch = changes.latest ?: return false
            try {
                if (withContext(Dispatchers.IO) {
                    historyLock.withLock { epoch == storageEpoch && writeHistory(batch, requiredThread = threadId) }
                }) return true
                // A concurrent full save (for example a draft edit) includes the receipt too.
                if (changes.latest === batch) return false
            } catch (_: java.io.IOException) {
                if (retried) return false
                retried = true
            }
        }
        return false
    }

    internal fun draftsForRecovery(screen: HubState): List<Pair<Conversation, Draft>> = buildList {
        add(screen.current to screen.draft)
        if (loaded) {
            val saved = session.snapshot(includeUnsent = true)
            val base = threadStore?.lastEditorDrafts.orEmpty()
            for (thread in saved.history.asSequence() + saved.pending.asSequence()) {
                if (thread.id == screen.current.id) continue
                val draft = saved.drafts[thread.id] ?: continue
                if (draft != base[thread.id] || thread.id in conflictingDrafts) add(thread to draft)
            }
        }
    }.filter { (_, draft) -> draft.text.isNotEmpty() || draft.attachments.isNotEmpty() || draft.stickers.isNotEmpty() }

    internal fun backupSnapshot(): SavedWorkspace {
        check(loaded)
        return session.snapshot(includeUnsent = true)
    }

    internal suspend fun exportThread(id: String, file: File) = withContext(Dispatchers.Main.immediate) {
        val documents = requireNotNull(threadDocuments)
        initialMediaScan.await()
        historyLock.withLock {
            check(loaded && state.value.history.any { it.id == id })
            val pending = changes.full(session.snapshot())
            withContext(Dispatchers.IO) {
                check(writeHistory(pending, requiredThread = id))
                documents.export(id, file)
            }
        }
    }

    internal suspend fun importThread(file: File): String = withContext(Dispatchers.Main.immediate) {
        val documents = requireNotNull(threadDocuments)
        initialMediaScan.await()
        historyLock.withLock {
            check(loaded && !appRestores.pendingRestart())
            val before = session.snapshot()
            val reserved = session.editorThreadIds()
            val pending = changes.full(before)
            // The already committed thread must enter the session even if the picker leaves composition.
            importingThread = true
            try {
                withContext(NonCancellable) {
                    val (chat, draft) = withContext(Dispatchers.IO) {
                        check(writeHistory(pending))
                        documents.importThread(file, reserved) { staged ->
                            if (state.value.assistants.none { it.id == staged.assistantId }) throw MissingThreadAssistant()
                        }.also { (imported, _) ->
                            // A portable thread must never acquire a local sheet through a reused ID.
                            clearLocalSheets(setOf(imported.id))
                        }
                    }
                    translations.retain(chat.id, emptyList())
                    clearError(chat.id)
                    pendingSends.value[chat.id]?.stopped = true
                    session.adoptImportedThread(chat, draft)
                    // Supersede queued pre-import snapshots, leaving the epoch of unrelated
                    // sessions intact so a pending tool receipt can retry the merged snapshot.
                    val merged = changes.full(session.snapshot())
                    earliestMergedWrite = merged.order
                    writes.trySend(storageEpoch to merged)
                    chat.id
                }
            } catch (uncertain: ThreadCommitUncertain) {
                // Do not let a queued snapshot erase a thread whose commit could not be inspected.
                storageEpoch++
                needsThreadReopen = true
                load.value = WorkspaceLoad.Unavailable
                throw uncertain
            } finally {
                importingThread = false
            }
        }
    }

    internal fun appBackupSettings() = AppBackupSettings(providers.backupCatalog().portableCatalog(),
        MessageStyleStore.shared(getApplication()).style.value)

    // Application ZIPs carry the conversation projection, not SQLite events or deletion markers.
    internal val canReplaceFromAppBackup get() = threadStore == null
    internal fun previousAppBackup() = if (canReplaceFromAppBackup) appRestores.previousBackup else null

    internal suspend fun replaceFromAppBackup(preview: InspectedChatArchive) {
        check(canReplaceFromAppBackup) { "Application ZIP cannot restore this thread timeline" }
        initialMediaScan.await()
        val settings = requireNotNull(preview.settings)
        val before = backupSnapshot()
        check(before.history.none { c -> c.messages.any { it.status.isActive } })
        val oldSettings = appBackupSettings()
        withContext(Dispatchers.IO) {
            appRestores.reclaim(getApplication())
            check(!appRestores.pendingRestart())
            val dest = appRestores.stage()
            val scratch = backups.workDirectory()
            try {
                // The rollback ZIP owns its media, even if the old generated files are later pruned.
                val rollback = backups.export(scratch, before, oldSettings)
                rollback.inputStream().use { backups.inspect(scratch, it, application = true) }
                backups.withMedia(preview) { incoming ->
                    appRestores.prepare(dest, incoming, settings, rollback)
                    withContext(Dispatchers.Main.immediate) {
                        check(backupSnapshot() == before && appBackupSettings() == oldSettings)
                        appRestores.publish(dest)
                    }
                }
            } finally {
                dest.deleteRecursively()
                scratch.deleteRecursively()
            }
        }
    }

    internal suspend fun applyBackup(preview: InspectedChatArchive) {
        initialMediaScan.await()
        val before = backupSnapshot()
        val legacyRoutes = providers.legacyRoutes()
        mergeBackup(before, preview.workspace.withLegacyModelRoutes(legacyRoutes)) // Fail on collisions before publishing any files.
        withContext(Dispatchers.IO) {
            var rollback: java.io.File? = null
            try {
                backups.withMedia(preview, beforeWrite = { incoming ->
                    rollback = backups.stageRollback(before, mergeBackup(before, incoming.withLegacyModelRoutes(legacyRoutes)))
                }) { incoming -> commitBackup(before, mergeBackup(before, incoming.withLegacyModelRoutes(legacyRoutes)), requireNotNull(rollback)) }
            } finally { rollback?.delete() }
        }
    }

    internal suspend fun undoBackup() {
        val (before, after) = withContext(Dispatchers.IO) { backups.rollbackPoint() }
        check(backupSnapshot() == after)
        withContext(Dispatchers.IO) { commitBackup(after, before, rollback = null) }
    }

    private suspend fun commitBackup(before: SavedWorkspace, after: SavedWorkspace, rollback: java.io.File?) {
        historyLock.withLock {
            val store = threadStore
            val previousIds = (before.history + before.pending).mapTo(hashSetOf()) { it.id }
            val nextIds = (after.history + after.pending).mapTo(hashSetOf()) { it.id }
            // A merge can reuse an ID from an old local chat, just like a single-thread import.
            val incoming = nextIds - previousIds
            if (store != null) {
                val pending = withContext(Dispatchers.Main.immediate) {
                    check(backupSnapshot() == before)
                    changes.full(before)
                }
                check(writeHistory(pending))
                // Prepare on IO. Publish the small decision file in the same Main turn as
                // the in-memory replacement, so intervening user edits cannot be overwritten.
                val staged = store.prepareReplacement(after, expected = before, fromChat = true)
                try {
                    withContext(Dispatchers.Main.immediate) {
                        check(loaded && backupSnapshot() == before)
                        staged.commit { rollback?.let(backups::publishRollback) }
                        storageEpoch++
                        session.adoptBackup(after)
                    }
                    store.load()
                } finally { staged.close() }
            } else {
                val path = requireNotNull(historyFile).path
                val staged = stageBackupHistory(path, after)
                try {
                    chatStickers.forgetThreads(incoming)
                    withContext(Dispatchers.Main.immediate) {
                        check(loaded && backupSnapshot() == before)
                        rollback?.let(backups::publishRollback)
                        publishBackupFile(staged, path)
                        storageEpoch++
                        session.adoptBackup(after)
                    }
                } finally { staged.delete() }
            }
            val removed = previousIds - nextIds
            clearLocalSheets(if (store == null) removed else removed + incoming)
        }
    }

    fun clearNotice() { mutableNotice.value = null }
    internal fun reportError(id: String, error: String) { mutableErrors.update { it + (id to error) } }
    internal fun clearError(id: String) { mutableErrors.update { it - id } }
    // Sticker choices and local sheets are never serialized in the conversation.
    // A failure in this auxiliary store cannot roll back a committed history change.
    private fun clearLocalSheets(ids: Set<String>) {
        try {
            chatStickers.forgetThreads(ids)
        } catch (_: Exception) {
            mutableNotice.value = getApplication<Application>().getString(R.string.sticker_cleanup_failed)
        }
    }

    // A drawer change is optimistic. Wait for its base (or a conflated successor)
    // to commit, whether the writer or the close notification gets historyLock first.
    private var committedHistoryOrder = 0L
    private val closedSheets = mutableMapOf<String, Long>()

    private fun clearCommittedSheets(order: Long = 0L) {
        committedHistoryOrder = maxOf(committedHistoryOrder, order)
        if (closedSheets.isEmpty()) return
        val ready = closedSheets.filterValues { it <= committedHistoryOrder }.keys
        if (ready.isNotEmpty()) {
            closedSheets.keys.removeAll(ready)
            clearLocalSheets(ready)
        }
    }

    private fun discardClosedSheets(ids: Set<String>) {
        val removed = ids - session.editorThreadIds()
        if (removed.isEmpty()) return
        val orphaned = removed.toMutableSet()
        state.value.history.forEach { orphaned.remove(it.id) }
        val order = changes.latest?.baseOrder ?: 0L
        if (orphaned.isNotEmpty()) viewModelScope.launch(Dispatchers.IO) {
            historyLock.withLock {
                val current = state.value
                orphaned.remove(current.current.id)
                current.history.forEach { orphaned.remove(it.id) }
                for (id in orphaned) closedSheets[id] = maxOf(order, closedSheets[id] ?: 0L)
                clearCommittedSheets()
            }
        }
    }

    fun newConversation() {
        if (!state.value.modeLocked) {
            val id = state.value.current.id
            // New Chat discards an unsent editor. Keep this one recoverable until
            // the decision for its first turn, just as we do for its send button.
            pendingSends.value[id]?.let { it.newChatAfterCommit = true; return }
            clearError(id)
        }
        val previous = state.value.current.id.takeUnless { state.value.modeLocked }
        session.newConversation()
        if (previous != null) discardClosedSheets(setOf(previous))
    }
    fun openConversation(id: String) {
        val previous = state.value.current.id
        val unsent = !state.value.modeLocked
        session.openConversation(id)
        if (unsent) discardClosedSheets(setOf(previous))
        if (state.value.current.id != previous) pendingSends.value[previous]?.newChatAfterCommit = false
        if (state.value.current.id == id && id in conflictingDrafts) showDraftConflict()
    }
    fun setMode(mode: Mode) {
        if (mode != Mode.Chat && state.value.draft.stickers.isNotEmpty()) {
            mutableNotice.value = getApplication<Application>().getString(R.string.sticker_chat_only)
        } else session.setMode(mode)
    }
    internal fun setPanelActionsDenied(chatId: String, denied: Boolean) {
        if (loaded) session.setPanelActionsDenied(chatId, denied)
    }

    // Keep the editor's comparison base and chat projection together. Supersede queued
    // pre-refresh snapshots, including edits made while the selection was committing.
    private suspend fun adoptProject(store: ThreadChatStore, selection: ProjectEnvironment) {
        val id = selection.binding.threadId
        val chat = state.value.current
        if (chat.id == id && chat.environmentId == selection.containerEnvironmentId) return
        withContext(Dispatchers.IO) { store.adoptProjectEnvironment(selection) }
        session.adoptEnvironment(id, selection.containerEnvironmentId)
        if ((changes.latest?.baseOrder ?: 0L) > committedHistoryOrder) {
            val merged = changes.full(session.snapshot())
            earliestMergedWrite = merged.order
            if (writes.trySend(storageEpoch to merged).isFailure)
                withContext(Dispatchers.IO) { writeHistory(merged, requiredThread = id) }
        }
    }

    internal suspend fun bindEnvironment(conversationId: String, environmentId: String?, local: ProjectBinding? = null) =
        bindEnvironment(conversationId, environmentId, local ?: fileProjects?.binding(conversationId), filesOnly = local != null)

    internal suspend fun bindEnvironment(conversationId: String, environmentId: String?, observed: ProjectBinding?,
                                         filesOnly: Boolean) {
        require(observed == null || observed.threadId == conversationId)
        require(!filesOnly || (observed != null && environmentId == null))
        if (environmentId != null) requireNotNull(environments.getEnvironment(environmentId)) { "环境已不存在。" }
        withContext(Dispatchers.Main.immediate) {
            historyLock.withLock {
                val store = threadStore
                if (!loaded || state.value.current.id != conversationId || store?.editorIsReplaced == true)
                    throw ProjectAccessChanged()
                if (observed == null) {
                    // A new editor or an existing container-only thread has no file project.
                    if (store != null && withContext(Dispatchers.IO) { store.projectBinding(conversationId) } != null)
                        throw ProjectAccessChanged()
                    session.bindEnvironment(conversationId, environmentId)
                } else withContext(NonCancellable) {
                    if (store == null) throw ProjectAccessChanged()
                    val selected = withContext(Dispatchers.IO) {
                        store.selectProjectEnvironment(observed, environmentId, filesOnly)
                    }
                    adoptProject(store, selected)
                }
            }
        }
    }
    fun rename(id: String, title: String) = session.rename(id, title)
    internal fun hasDrawerDraft(id: String) = session.hasDraft(id)
    internal fun copyAssistant(id: String, name: String) = loaded && session.copyAssistant(id, name)
    internal fun groupAssistant(id: String, group: String) = loaded && session.groupAssistant(id, group)
    internal fun canRemoveAssistant(id: String) = loaded && !importingThread && session.canRemoveAssistant(id)
    internal fun removeEmptyAssistant(id: String) { if (loaded && !importingThread) session.removeEmptyAssistant(id) }
    internal fun setArchived(id: String, archived: Boolean) { if (loaded) session.setArchived(id, archived) }
    internal fun setPinned(ids: Set<String>, pinned: Boolean) { if (loaded) session.setPinned(ids, pinned) }
    internal fun moveConversations(ids: Set<String>, target: String) { if (loaded) session.moveConversations(ids, target) }
    internal fun duplicateConversation(id: String, title: String) { if (loaded) session.duplicateConversation(id, title) }
    internal fun deleteConversations(ids: Set<String>) {
        if (!loaded) return
        session.deleteConversations(ids)
        discardClosedSheets(ids)
        mutableErrors.update { it - ids }
    }
    fun togglePin(id: String) = session.togglePin(id)
    fun deleteConversation(id: String) {
        session.deleteConversation(id)
        discardClosedSheets(setOf(id))
        clearError(id)
    }
    fun setDraft(text: String) = session.setDraft(text)
    internal fun restoreModelPickerDraft(id: String, draft: Draft) = session.restoreModelPickerDraft(id, draft)
    fun setSearch(value: String) = session.setSearch(value)
    fun setImageTool(value: String) = session.setImageTool(value)
    internal fun addSticker(sticker: MessageSticker) = session.addSticker(sticker)
    internal fun removeSticker(id: String) = session.removeSticker(id)
    fun addAttachment(attachment: Attachment) = session.addAttachment(attachment)
    fun removeAttachment(id: String) = session.removeAttachment(id)
    fun referenceImage(imageKey: String, width: Int? = null, height: Int? = null) =
        session.referenceImage(imageKey, width, height)
    fun send(model: String, parameters: Map<String, String> = emptyMap(), search: String? = null,
             imageTool: String? = null, image: ImageInvocation? = null, remoteModel: RemoteModel? = null,
             restoreDraftOnError: Boolean = false) {
        val id = state.value.current.id
        val store = threadStore
        if (store == null && state.value.draft.stickers.isEmpty()) {
            clearError(id)
            session.send(model, parameters, search, imageTool, image, remoteModel, restoreDraftOnError)
            return
        }
        if (!loaded || store?.editorIsReplaced == true || awaitingSend(id)) return
        if (id in conflictingDrafts) {
            showDraftConflict()
            return
        }
        val prepared = session.prepareSend(model, parameters, search, imageTool, image, remoteModel, restoreDraftOnError) ?: return
        val reservation = SendReservation(store?.observedPromptOrder(id) ?: 0L)
        pendingSends.value += id to reservation
        val epoch = storageEpoch
        viewModelScope.launch {
            try {
                historyLock.withLock {
                    if (!reservation.stopped && epoch == storageEpoch && loaded) {
                        reservation.committing = true
                        commitPreparedSend(store, prepared, reservation, epoch)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: ChangedChatContext) {
                val message = getApplication<Application>().getString(io.hydrion.hub.R.string.chat_context_changed)
                if (state.value.current.id == id) mutableNotice.value = message else reportError(id, message)
            } catch (rejected: StickerSendFailure) {
                val message = rejected.message.orEmpty()
                if (state.value.current.id == id) mutableNotice.value = message else reportError(id, message)
            } catch (rejected: FreshSendRejected) {
                reportSendFailure(id, rejected.draftConflict)
            } catch (_: Exception) {
                reportSendFailure(id)
            } finally {
                if (pendingSends.value[id] === reservation) pendingSends.value -= id
            }
        }
    }

    // Called under historyLock. Keep queued snapshots behind this decision, including
    // when the owner closes while SQLite is committing.
    private suspend fun commitPreparedSend(store: ThreadChatStore?, prepared: PreparedChatSend,
        reservation: SendReservation, epoch: Long) {
        val id = prepared.before.id
        val grants = if (prepared.reply.remoteModel == null && prepared.user.stickers.isEmpty()) emptyMap()
            else withContext(Dispatchers.IO) { stickerMessenger.checkDraft(prepared, providers.catalog.value) }
        if (epoch != storageEpoch || reservation.stopped) return
        val snapshot = session.projectSend(prepared) ?: return
        fun accept() {
            clearError(id)
            val screen = state.value
            val openNew = reservation.newChatAfterCommit && !reservation.stopped &&
                screen.current.id == id && screen.draft === prepared.draft
            if (session.acceptChecked(prepared, start = !reservation.stopped, grants = grants) && openNew &&
                state.value.current.id == id) session.newConversation()
        }
        // The file-backed editor also validates sticker drafts before accepting a turn.
        if (store == null) return accept()
        val proposal = changes.proposal(snapshot)
        store.registerActiveReply(id, prepared.reply.sourceId).use {
            withContext(NonCancellable) {
                when (val result = withContext(Dispatchers.IO) { store.acceptFreshSend(proposal, prepared, reservation.promptOrder) }) {
                    ChatWriteResult.Replaced -> replaced.value = true
                    ChatWriteResult.Superseded -> reportSendFailure(id)
                    is ChatWriteResult.Committed -> {
                        conflictingDrafts = result.conflictingDrafts
                        if (store.isCurrent(checkNotNull(result.acceptedSend))) {
                            accept()
                        } else {
                            reportSendFailure(id)
                        }
                        // Keep edits and navigation made during I/O. Supersede snapshots
                        // created before the editor received the commit.
                        val merged = changes.full(session.snapshot())
                        earliestMergedWrite = merged.order
                        if (writes.trySend(epoch to merged).isFailure)
                            withContext(Dispatchers.IO) { writeHistory(merged, requiredThread = id) }
                    }
                }
            }
        }
    }

    private fun reportSendFailure(id: String, draftConflict: Boolean = false) {
        val message = getApplication<Application>().getString(if (draftConflict) io.hydrion.hub.R.string.chat_draft_conflict
            else io.hydrion.hub.R.string.chat_timeline_save_failed)
        if (state.value.current.id == id) mutableNotice.value = message else reportError(id, message)
    }

    fun stop() {
        val id = state.value.current.id
        pendingSends.value[id]?.let {
            it.stopped = true
            if (!it.committing) pendingSends.value -= id
        }
        session.stop()
    }
    fun editMessage(id: String, text: String) = session.editMessage(id, text)
    internal fun forkMessage(id: String) = session.forkMessage(id)
    // Admit an action on the version the user saw. Flush any pending local anchor edit
    // before comparing with SQLite. The transport checks the same scope again at handoff.
    private suspend fun replyActionIssue(chat: Conversation): Int? {
        val store = threadStore ?: return null
        val issue = try {
            historyLock.withLock {
                val pending = changes.latest
                withContext(Dispatchers.IO) {
                    when {
                        pending != null && !writeHistory(pending, requiredThread = chat.id) -> R.string.chat_timeline_save_failed
                        !store.contextIsCurrent(chat.id, chat.contextStart) -> R.string.chat_context_changed
                        else -> null
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            R.string.chat_timeline_save_failed
        }
        if (issue != null) return issue
        if (state.value.current != chat || state.value.isGenerating || awaitingSend(chat.id))
            return R.string.turn_branch_model_changed
        return null
    }

    internal suspend fun continueEditedReply(chat: Conversation, source: Message, text: String, model: String,
        parameters: Map<String, String>, route: RemoteModel?): String? {
        val selected = providers.catalog.value
        replyActionIssue(chat)?.let { issue ->
            if (issue == R.string.chat_context_changed) throw ChangedChatContext()
            return getApplication<Application>().getString(issue)
        }
        if (selected == providers.catalog.value && session.continueEditedReply(chat.id, source, text, model, parameters, route))
            return null
        return getApplication<Application>().getString(R.string.turn_branch_model_changed)
    }
    internal suspend fun saveRecoveredReply(chat: Conversation, source: Message, text: String): Boolean {
        val store = threadStore ?: return false
        return try {
            historyLock.withLock {
                if (state.value.current != chat || state.value.isGenerating || !loaded) return false
                withContext(Dispatchers.IO) { store.saveRecoveredReply(chat, source, text) }
            }
            mutableNotice.value = getApplication<Application>().getString(R.string.reply_edit_saved_reopen)
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
    }

    internal fun forkEditedMessage(
        chatId: String, messageId: String, text: String, title: String,
        model: String, parameters: Map<String, String>, image: ImageInvocation?, remoteModel: RemoteModel?,
    ) = session.forkEditedMessage(chatId, messageId, text, title, model, parameters, image, remoteModel)

    internal fun setContextStart(id: String?) = session.setContextStart(id)
    // Only live proposals need notification. The editor can close without saving.
    private val timelineEdits = java.util.WeakHashMap<TimelineTarget, Unit>()

    internal fun watchTimelineEdit(target: TimelineTarget) {
        timelineEdits[target] = Unit
    }

    internal fun chooseMessageVersion(id: String, ordinal: Int) {
        val before = state.value.current
        session.chooseMessageVersion(id, ordinal)
        val after = state.value.current
        if (before.id == after.id && before.versions[id]?.selected != after.versions[id]?.selected) {
            // A second selection can restore equal chat state before the next UI frame.
            for (target in timelineEdits.keys) {
                if (target.thread == before.id && target.reply.id == id) target.invalidateSelection()
            }
        }
    }
    internal fun deleteSelectedVersions(chatId: String, ids: Set<String>, allVersions: Boolean) =
        session.deleteSelectedVersions(chatId, ids, allVersions)
    internal fun deleteChatVersion(id: String, otherVersions: Boolean = false, expectedGroup: MessageVersions? = null) =
        session.deleteChatVersion(id, otherVersions, expectedGroup)
    internal fun deleteChatMessage(id: String) {
        if (state.value.current.mode == Mode.Chat && !state.value.isGenerating) session.deleteMessage(id)
    }
    fun deleteMessage(id: String) = session.deleteMessage(id)
    fun regenerate(id: String) {
        if (threadStore?.editorIsReplaced == true) return
        val chat = state.value.current
        val target = chat.messages.find { it.id == id } ?: return
        fun retry() {
            clearError(chat.id)
            session.regenerate(id, ::validateImage, ::resolveRetryImage)
        }
        val user = if (target.role == Role.User) target else chat.messages.find { it.id == target.replyTo }
        val reply = if (target.role == Role.Assistant) target else chat.messages.find { it.replyTo == target.id }
        val retriesImage = reply?.continuesAssistant != true && user?.retriesImage(chat.mode, reply) == true
        if (threadStore == null || chat.mode != Mode.Chat || retriesImage) {
            retry()
            return
        }
        viewModelScope.launch {
            val issue = replyActionIssue(chat)
            if (issue == null) retry() else reportError(chat.id, getApplication<Application>().getString(issue))
        }
    }

    private fun resolveRetryImage(prompt: String, parentImageLimit: Int?) =
        providers.catalog.value.imageInvocation(prompt, parentImageLimit)

    internal fun validateImage(image: ImageInvocation, prompt: String, attachments: List<Attachment>) {
        if (image.remoteModel != null) prepareImage(image, prompt, attachments)
    }

    private fun prepareImage(image: ImageInvocation, prompt: String, attachments: List<Attachment>): LocalModelRequest {
        require(attachments.isEmpty()) { IMAGE_TEXT_ONLY }
        return providers.catalog.value.prepareOfficialImageGeneration(requireNotNull(image.remoteModel), prompt,
            image.parameters, providers::sessionKey)
    }

    fun preparePrompt(id: String) = session.preparePrompt(id)

    internal fun closeIdleSocket() = session.closeIdleSocket()

    override fun onCleared() {
        pendingSends.value.values.forEach { it.stopped = true }
        session.close()
        session.closeIdleSocket()
        writes.close()
        super.onCleared()
    }
}

private fun SavedWorkspace.imageReferences(): Set<String> = buildSet {
    for (conversation in history) for (message in conversation.allStoredMessages()) {
        addAll(message.imageKeys)
        message.attachments.mapNotNullTo(this) { it.imageKey }
    }
    drafts.values.forEach { draft -> draft.attachments.mapNotNullTo(this) { it.imageKey } }
}
