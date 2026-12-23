package io.hydrion.hub.model

import android.database.sqlite.SQLiteDatabase
import io.hydrion.hub.project.ProjectBinding
import io.hydrion.hub.timeline.ChatHistoryReader
import io.hydrion.hub.timeline.RecordedThreadReader
import io.hydrion.hub.timeline.Outcome
import io.hydrion.hub.timeline.ThreadDirectory
import io.hydrion.hub.timeline.ThreadTurnSnapshot
import io.hydrion.hub.timeline.TimelineSchema
import io.hydrion.hub.timeline.installCaptureJournal
import io.hydrion.hub.timeline.query
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject

internal class ThreadCommitUncertain(cause: Throwable) : Exception("Cannot verify the thread commit", cause)

internal class FreshSendRejected(val draftConflict: Boolean) : IllegalStateException(
    if (draftConflict) "The draft to send changed in another editor" else "The prepared conversation is no longer current"
)

internal class ChangedChatContext(val beforeFirstRequest: Boolean = true) : IllegalStateException("Chat context changed")

internal data class AcceptedChatSend(val threadId: String, val instance: String, val epoch: Long)

internal data class ProjectEnvironment(val binding: ProjectBinding, val containerEnvironmentId: String?)

internal sealed interface ChatWriteResult {
    data class Committed(val conflictingDrafts: Set<String>, val acceptedSend: AcceptedChatSend? = null) : ChatWriteResult
    data object Superseded : ChatWriteResult
    data object Replaced : ChatWriteResult
}

internal fun Message.chatTurnId(): String = "turn:" + id

/** The catalog and thread facts share one commit. A private filesystem generation is made
 * reachable only by its committed catalog row. Legacy directories are never modified. */
internal class ThreadChatStore(val root: File, internal val processId: String = chatProcessClock,
    private val beforeThreadImportCommit: (() -> Unit)? = null) : ChatHistoryReader, io.hydrion.hub.timeline.RecordedTimelineSource {
    override suspend fun openCardView(thread: String, at: Long?) = openAndroidTimelineView(thread, at)

    private val pendingForks = java.util.Collections.synchronizedMap(java.util.WeakHashMap<String, Map<String, List<String>>>())
    fun stageFork(fork: Conversation) {
        pendingForks[fork.id] = fork.slots().values.groupBy({ it.turn }, { it.message.sourceId })
    }

    private class ActiveReply(val writer: ThreadChatStore, val thread: String, val source: String, var instance: String?)

    // Outstanding editors share a publication for this database. A value comparison alone
    // cannot distinguish a peer rewriting X to Y and back to X before a pending Send.
    private data class PromptWrite(val order: Long, val author: Any, val previousOther: Long) {
        fun lastOther(editor: Any) = if (author === editor) previousOther else order
    }
    private val author = Any()
    @Volatile private var seenPrompts = emptyMap<String, Long>()
    fun observedPromptOrder(id: String) = seenPrompts[id] ?: 0L

    private class Publication {
        val ownerEnds = java.util.concurrent.ConcurrentLinkedQueue<Pair<ChatTerminal, Message>>()
        val activeReplies = java.util.Collections.newSetFromMap(java.util.WeakHashMap<ActiveReply, Boolean>())
        val promptWrites = mutableMapOf<String, PromptWrite>()
        var storage: ThreadStoreFiles? = null
        var uncertain: ThreadCommitUncertain? = null
        @Volatile var instances = emptyMap<String, String>()
        val replacementEpoch = MutableStateFlow(0L)
        val revision = MutableStateFlow(0L)
        val projectRevision = MutableStateFlow(0L)
    }
    private companion object { val locks = mutableMapOf<File, Publication>() }
    private val publication = synchronized(locks) { locks.getOrPut(root.canonicalFile) { Publication() } }
    // The SQLite publication lock is shared, but an editor can only remove or update what
    // it previously saw. A read for export/inspection must not silently rebind a live editor.
    @Volatile private var editorBase = SavedWorkspace()
    internal val lastEditorDrafts: Map<String, Draft> get() = editorBase.drafts
    // A transfer-only handle may have seen imported rows before it first opens the whole workspace.
    private var hasWorkspaceSnapshot = false
    // The physical order last observed by this editor. A full backup replacement must still
    // detect another editor's explicit reorder, even if both orders look identical in chat.
    private var observedHistoryOrder: List<String>? = emptyList()
    @Volatile private var bindings: Map<String, String>? = null
    @Volatile private var editorEpoch = publication.replacementEpoch.value
    private var committedOrder = 0L
    private var newestOrder = 0L
    private var committedBaseOrder = 0L
    private var draftConflicts: Map<String, Set<DraftField>> = emptyMap()
    val editorIsReplaced get() = publication.replacementEpoch.value > editorEpoch
    suspend fun awaitEditorReplacement() {
        publication.replacementEpoch.first { it > editorEpoch }
    }
    fun isCurrent(receipt: AcceptedChatSend): Boolean =
        publication.instances[receipt.threadId] == receipt.instance && publication.replacementEpoch.value == receipt.epoch

    internal fun editorInstance(id: String): String? =
        if (!editorIsReplaced) (bindings ?: publication.instances)[id] else null

    // A draft can own local previews before it has a row, and briefly lose that row
    // when its last text is cleared. Only this editor can carry it into a normal first save.
    private val draftStickerScopes = mutableMapOf<String, String>()
    // An actual history deletion grants one cleanup, never a draft to reopen.
    private val deletedStickerScopes = mutableMapOf<String, String>()

    // A standalone shelf must not create a workspace just to read local choices.
    private fun stickerRegistry(): SQLiteDatabase? {
        if (publication.storage == null && !File(root, sharedStoreFolder).exists()) return null
        recoverReplacement()
        return shared.admin()
    }

    // Unbound catalog readers follow the published row. An editor must still own
    // the observed instance, including when a peer has since removed the row.
    private fun ownsStickerScope(id: String, current: StickerOwner?): Boolean =
        bindings == null || (!editorIsReplaced && editorInstance(id) == current?.instance)

    // Always acquire publication before the private sticker DB, never in reverse order.
    internal fun <T> withStickerScope(id: String, use: (String) -> T): T = synchronized(publication) {
        val current = stickerRegistry()?.use { it.stickerOwner(id) }
        check(ownsStickerScope(id, current)) { "This conversation is no longer current" }
        val scope = current?.scope ?: if (bindings == null) "unbound"
            else draftStickerScopes.getOrPut(id) { java.util.UUID.randomUUID().toString() }
        use(scope)
    }

    // A conflicting clear can detach us before another window empties its draft.
    // Two missing instances say nothing about who owns the parked preview.
    internal fun cleanStickerScopes(ids: Set<String>, purge: (Map<String, StickerCleanup>) -> Unit) = synchronized(publication) {
        if (editorIsReplaced) return@synchronized
        if (bindings == null) return@synchronized purge(ids.associateWith { StickerCleanup.Only("unbound") })
        val db = stickerRegistry() ?: return@synchronized
        db.use {
            db.transaction {
                val eligible = buildMap {
                    for (id in ids) {
                        val current = db.stickerOwner(id)
                        val local = deletedStickerScopes[id] ?: draftStickerScopes[id]
                        when {
                            current != null && current.instance == editorInstance(id) ->
                                put(id, StickerCleanup.ExceptLive(current.scope))
                            local != null && local != current?.scope ->
                                put(id, StickerCleanup.Only(local))
                        }
                    }
                }
                if (eligible.isNotEmpty()) {
                    draftStickerScopes.keys.removeAll(eligible.keys)
                    deletedStickerScopes.keys.removeAll(eligible.keys)
                    purge(eligible)
                }
            }
        }
    }

    fun contextMatches(db: SQLiteDatabase, id: String, instance: String?, start: String?): Boolean =
        !editorIsReplaced && instance != null && db.threadInstance(id) == instance && shared.threadMetadata(db, id).contextStart == start

    fun contextIsCurrent(id: String, start: String?, instance: String? = editorInstance(id)): Boolean = synchronized(publication) {
        recover()
        shared.admin().use { db -> contextMatches(db, id, instance, start) }
    }

    // Every window commits context changes under this publication monitor. Keep it through
    // the synchronous OkHttp queue insertion only. The SQLite read handle is already closed.
    fun enqueueWithContext(id: String, start: String?, instance: String?, enqueue: () -> Boolean): Boolean? =
        synchronized(publication) {
            if (contextIsCurrent(id, start, instance)) enqueue() else null
        }

    /** A scheduled send can already be visible to another editor before its first REQUEST. */
    internal fun registerActiveReply(thread: String, source: String): java.io.Closeable {
        val active = publication.activeReplies
        val reply = synchronized(active) { ActiveReply(this, thread, source, editorInstance(thread)).also(active::add) }
        return java.io.Closeable { synchronized(active) { active.remove(reply) } }
    }

    internal fun hasOtherActiveReply(thread: String, source: String): Boolean {
        val instance = editorInstance(thread) ?: return false
        val active = publication.activeReplies
        return synchronized(active) { active.any {
            it.writer !== this && it.writer.processId == processId && it.thread == thread && it.source == source &&
                it.instance == instance && it.writer.editorInstance(thread) == instance
        } }
    }

    val revision get() = publication.revision
    internal val projectRevision get() = publication.projectRevision

    // Private projects are never resolved by a thread ID alone. The same publication
    // monitor and SQLite write transaction cover editor changes and the final file link.
    // A pre-fix row may have both a container and an enabled project. Never advertise
    // a file grant while the conversation still selects a container.
    private fun SQLiteDatabase.projectEnvironment(id: String, instance: String): ProjectEnvironment? {
        val binding = fileBinding(id)?.takeIf { it.instance == instance } ?: return null
        val legacy = shared.threadMetadata(this, id).environmentId
        return ProjectEnvironment(if (legacy == null) binding else binding.copy(enabled = false), legacy)
    }

    internal fun projectEnvironment(id: String): ProjectEnvironment? = synchronized(publication) {
        recoverReplacement()
        val instance = editorInstance(id) ?: return@synchronized null
        shared.admin().use { db -> db.transaction { db.projectEnvironment(id, instance) } }
    }

    internal fun projectBinding(id: String) = projectEnvironment(id)?.binding

    // Paired with ChatSession.adoptEnvironment under the editor's historyLock.
    // A later draft or message save must not replay a selection observed from a peer.
    internal fun adoptProjectEnvironment(selection: ProjectEnvironment) = synchronized(publication) {
        val id = selection.binding.threadId
        if (editorInstance(id) != selection.binding.instance) throw ProjectAccessChanged()
        fun Conversation.reflect() = if (this.id == id) copy(environmentId = selection.containerEnvironmentId) else this
        val base = editorBase
        editorBase = when {
            base.unsent?.id == id -> base.copy(unsent = base.unsent?.reflect())
            base.otherUnsent.any { it.id == id } -> base.copy(otherUnsent = base.otherUnsent.map { it.reflect() })
            else -> base.copy(history = base.history.map { it.reflect() })
        }
    }

    internal fun <T> projectTransaction(binding: ProjectBinding, permitted: () -> Boolean,
                                       action: (SQLiteDatabase) -> T): T = synchronized(publication) {
        recoverReplacement()
        val id = binding.threadId
        if (editorInstance(id) != binding.instance) throw ProjectAccessChanged()
        shared.admin().use { db -> db.transaction {
            val live = db.fileBinding(id)
            if (live != binding || !binding.permits(shared.threadMetadata(db, id), live) || !permitted())
                throw ProjectAccessChanged()
            action(db)
        } }
    }

    // A selection is an explicit edit, even if this window still shows the target
    // value. Commit against the live owner and generation, never a cached chat.
    internal fun selectProjectEnvironment(expected: ProjectBinding, environmentId: String?, filesOnly: Boolean) =
        synchronized(publication) {
            require(!filesOnly || environmentId == null)
            recoverReplacement()
            val id = expected.threadId
            if (editorInstance(id) != expected.instance) throw ProjectAccessChanged()
            val selected = shared.admin().use { db -> db.transaction {
                if (db.projectEnvironment(id, expected.instance)?.binding != expected) throw ProjectAccessChanged()
                val chat = shared.threadMetadata(db, id)
                if (chat.archived || chat.panelActionsDenied) throw ProjectAccessChanged()
                if (chat.environmentId != environmentId) {
                    shared.scope(db, id)
                    db.replaceRecord("thread", writeConversation(chat.copy(environmentId = environmentId)))
                }
                db.changeProjectGeneration(expected.instance, filesOnly)
                val next = expected.copy(enabled = filesOnly, generation = expected.generation + 1)
                if (db.fileBinding(id) != next || shared.threadMetadata(db, id).environmentId != environmentId)
                    throw ProjectAccessChanged()
                ProjectEnvironment(next, environmentId)
            } }
            publication.projectRevision.value++
            publication.revision.value++
            selected
        }

    internal fun invalidateProjectConfirmation(id: String, enabled: Boolean? = null, expected: ProjectBinding? = null) = synchronized(publication) {
        if (enabled != null) {
            require(expected != null && expected.threadId == id)
            selectProjectEnvironment(expected, null, enabled)
            return@synchronized
        }
        recoverReplacement()
        val instance = editorInstance(id)
        if (instance == null && expected == null) return@synchronized
        shared.admin().use { db -> db.transaction {
            if (instance == null || db.threadInstance(id) != instance ||
                (expected != null && expected != db.fileBinding(id))) throw ProjectAccessChanged()
            db.changeProjectGeneration(instance)
        } }
        publication.projectRevision.value++
    }

    private val storage get() = publication.storage ?: openSharedGeneration(root, SavedWorkspace().index()).also {
        it.shared.ensureStickerAliases()
        it.shared.ensureFileProjects()
        publication.storage = it
    }
    private val shared get() = storage.shared
    private val decision get() = File(storage.folder,"replacement.json")

    fun load(): SavedWorkspace = synchronized(publication) {
        recover()
        val index = shared.admin().use { db ->
            publication.instances = db.threadInstances()
            db.workspaceIndex()
        }
        val base = decodeWorkspace(index.getJSONObject("settings"))
        val history = mutableListOf<Conversation>()
        val parked = mutableListOf<Conversation>()
        val drafts = mutableMapOf<String, Draft>()
        var unsent: Conversation? = null
        for (entry in index.getJSONArray("threads").rows()) {
            val id = entry.getString("id")
            val (chat, draft) = shared.database(id).use { it.readChat(id, recoverFor = processId) }
            if (draft != null) drafts[id] = draft
            when (entry.getString("collection")) {
                "history" -> history += chat
                "unsent" -> { check(unsent == null); unsent = chat }
                "parked" -> parked += chat
                else -> error("Invalid thread collection")
            }
        }
        base.copy(history = history, drafts = drafts, unsent = unsent, otherUnsent = parked).also {
            if (!hasWorkspaceSnapshot) {
                // A first full read supersedes a transfer-only projection. Its queued writes
                // cannot describe edits against the newer rows returned by this read.
                if (editorBase.history.isNotEmpty()) committedBaseOrder = nextHistoryOrder()
                editorBase = it
                hasWorkspaceSnapshot = true
                observedHistoryOrder = history.map { chat -> chat.id }
                seenPrompts = publication.promptWrites.mapValues { it.value.order }
                bindings = publication.instances
            }
        }
    }

    fun write(batch: HistoryWrite, fromChat: Boolean = false): Boolean =
        persist(batch, fromChat, allowDraftConflict = false) is ChatWriteResult.Committed

    fun writeChat(batch: HistoryWrite): ChatWriteResult = persist(batch, fromChat = true, allowDraftConflict = true)

    /** A successful acceptance owns the prepared user input and its exact reply row in one transaction. */
    fun acceptFreshSend(batch: HistoryWrite, prepared: PreparedChatSend, observedPrompt: Long): ChatWriteResult =
        persist(batch, fromChat = true, allowDraftConflict = true, prepared = prepared, observedPrompt = observedPrompt)

    private fun persist(batch: HistoryWrite, fromChat: Boolean, allowDraftConflict: Boolean,
        prepared: PreparedChatSend? = null, observedPrompt: Long = 0): ChatWriteResult = synchronized(publication) {
        recover()
        if (editorIsReplaced) return@synchronized ChatWriteResult.Replaced
        if (batch.order < newestOrder || batch.baseOrder < committedBaseOrder) return@synchronized ChatWriteResult.Superseded
        if (prepared != null && (batch.order == committedOrder || batch.baseOrder == committedBaseOrder))
            return@synchronized ChatWriteResult.Superseded
        if (!allowDraftConflict && batch.baseOrder == committedBaseOrder) check(draftConflicts.isEmpty()) { "Unresolved draft conflict" }
        if (batch.order == committedOrder) return@synchronized ChatWriteResult.Committed(draftConflicts.keys.toSet())
        // A rejected prepared send was never published by its actor. It cannot supersede
        // that actor's already queued workspace saves.
        if (prepared == null) newestOrder = batch.order
        val freshBase = batch.baseOrder != committedBaseOrder
        val previous = editorBase
        var updated: EditorRegistry? = null
        var receipt: AcceptedChatSend? = null
        val unresolved = mutableMapOf<String, Set<DraftField>>()
        val changedPrompts = mutableSetOf<String>()
        var projectChanged = false
        val ends = batch.terminals?.through(batch.baseOrder).orEmpty()
        shared.admin().use { db -> db.transaction {
            for (end in ends) if (shared.contains(db, end.thread)) {
                shared.scope(db, end.thread)
                end.write(db)
            }
            if (prepared != null && (publication.promptWrites[prepared.before.id]?.lastOther(author) ?: 0) > observedPrompt)
                throw FreshSendRejected(true)
            if (freshBase) updated = applyEditorBase(db, previous, batch.base, fromChat, allowDraftConflict,
                unresolved, prepared, changedPrompts) { projectChanged = true }
            val nextBindings = updated?.bound ?: bindings.orEmpty()
            if (prepared != null) {
                val id = prepared.before.id
                // The proposed and live context must agree after merging any of this
                // window's own pending edits, in the same transaction as the new turn.
                if (!contextMatches(db, id, nextBindings[id], prepared.before.contextStart)) throw ChangedChatContext()
                receipt = AcceptedChatSend(id, checkNotNull(nextBindings[id]), editorEpoch)
            }
            // Conflation can attach several replies to one uncommitted base. A checkpoint
            // addresses existing revisions only and has no authority over the catalog.
            for ((id, reply) in batch.replies) {
                val instance = nextBindings[id] ?: continue
                if (db.threadInstance(id) != instance) continue
                shared.scope(db, id)
                db.writeReplyCheckpoint(reply)
            }
        } }
        batch.terminals?.committed(batch.baseOrder)
        updated?.let {
            val order = publication.revision.value + 1
            if (changedPrompts.isNotEmpty()) {
                val seen = seenPrompts.toMutableMap()
                for (id in changedPrompts) {
                    if (id in it.live) {
                        val previousOther = publication.promptWrites[id]?.lastOther(author) ?: 0
                        publication.promptWrites[id] = PromptWrite(order, author, previousOther)
                        seen[id] = order
                    } else {
                        publication.promptWrites.remove(id)
                        seen.remove(id)
                    }
                }
                seenPrompts = seen
            }
            for ((id, scope) in it.removedStickers) {
                if (id == previous.unsent?.id || previous.otherUnsent.any { it.id == id }) draftStickerScopes[id] = scope
                else deletedStickerScopes[id] = scope
            }
            draftStickerScopes.keys.removeAll { id -> id in it.bound }
            deletedStickerScopes.keys.removeAll { id -> id in it.bound }
            bindings = it.bound
            // A first send can create its thread in this commit. Bind the original lease once.
            val active = publication.activeReplies
            synchronized(active) {
                for (reply in active) if (reply.writer === this && reply.instance == null) reply.instance = it.bound[reply.thread]
            }
            publication.instances = it.live
            draftConflicts = unresolved
            // Keep the author's comparison base for drafts excluded from this commit.
            editorBase = if (unresolved.isEmpty()) batch.base else batch.base.copy(
                drafts = (batch.base.drafts - unresolved.keys) + previous.drafts.filterKeys { id -> id in unresolved })
            hasWorkspaceSnapshot = true
            observedHistoryOrder = it.observedOrder
            committedBaseOrder = batch.baseOrder
            if (pendingForks.isNotEmpty()) batch.base.history.forEach { pendingForks.remove(it.id) }
        }
        newestOrder = batch.order
        committedOrder = batch.order
        if (projectChanged) publication.projectRevision.value++
        publication.revision.value++
        ChatWriteResult.Committed(draftConflicts.keys.toSet(), receipt)
    }

    private data class EditorRegistry(val bound: Map<String, String>, val live: Map<String, String>,
        val observedOrder: List<String>?, val removedStickers: Map<String, String>)

    private fun applyEditorBase(db: SQLiteDatabase, before: SavedWorkspace, after: SavedWorkspace, fromChat: Boolean,
        allowDraftConflict: Boolean, unresolved: MutableMap<String, Set<DraftField>>, prepared: PreparedChatSend?,
        changedPrompts: MutableSet<String>, projectChanged: () -> Unit): EditorRegistry {
        val bound = bindings.orEmpty().toMutableMap()
        val live = db.threadInstances().toMutableMap()
        val editable = mutableSetOf<String>()
        val removedStickers = mutableMapOf<String, String>()
        val old = before.threads().associateBy { it.id }
        val next = after.threads().associateBy { it.id }
        val target = prepared?.before?.id
        if (prepared != null) {
            val id = prepared.before.id
            val proposed = after.history.firstOrNull { it.id == id } ?: throw FreshSendRejected(false)
            val expectedInstance = bound[id]
            val liveInstance = live[id]
            val hasOldThread = id in old
            if ((hasOldThread && (expectedInstance == null || liveInstance != expectedInstance)) ||
                (!hasOldThread && (expectedInstance != null || liveInstance != null))) throw FreshSendRejected(false)
            val count = proposed.messages.size
            if (count < 2 || proposed.messages[count - 2] != prepared.user || proposed.messages[count - 1] != prepared.reply ||
                prepared.reply.promptSourceId != prepared.user.sourceId) throw FreshSendRejected(false)
            if (hasOldThread) {
                val anchor = shared.threadMetadata(db, id).contextStart
                if (anchor != old.getValue(id).contextStart && anchor != prepared.before.contextStart)
                    throw ChangedChatContext()
                shared.scope(db, id)
                // A second batch with the same preparation cannot authorize a second dispatch.
                if (db.query("SELECT 1 FROM chat_revision WHERE source IN (?,?) LIMIT 1",
                        prepared.user.sourceId, prepared.reply.sourceId).use { it.moveToFirst() }) throw FreshSendRejected(false)
            }
        }
        for ((id, prior) in old) {
            val instance = bound[id]
            if (instance == null || instance != live[id]) {
                // A peer removed this incarnation. Skipping the write cannot acknowledge
                // a draft we already reported as unsaved while the editor still holds it.
                if (id in next) draftConflicts[id]?.let {
                    check(allowDraftConflict) { "Unresolved draft conflict" }
                    unresolved[id] = it
                }
                continue
            }
            editable += id
            val chat = next[id]
            if (chat == null) {
                // An absent local pending editor may mean its draft was cleared. If a peer
                // edited that draft, the clear must not delete the newer contents.
                if (allowDraftConflict || id == before.unsent?.id || before.otherUnsent.any { it.id == id }) {
                    shared.scope(db, id)
                    val draft = db.readOptionalJson("draft")?.let { decodeWorkspace(JSONObject().put("drafts", it)).drafts[id] }
                    if (allowDraftConflict && (id == before.unsent?.id || before.otherUnsent.any { it.id == id }) &&
                        (draft != before.drafts[id] || id in draftConflicts ||
                            (publication.promptWrites[id]?.lastOther(author) ?: 0) > observedPromptOrder(id) ||
                            db.query("SELECT 1 FROM chat_revision LIMIT 1").use { it.moveToFirst() })) {
                        // New Chat discarded only this local unsent editor. Preserve the
                        // peer's thread and remove our authority to change its membership.
                        editable.remove(id)
                        bound.remove(id)
                        continue
                    }
                    check(draft == before.drafts[id]) { "Pending draft changed in another editor" }
                }
                removedStickers[id] = checkNotNull(db.stickerOwner(id)).scope
                shared.removeThread(db, id)
                projectChanged()
                changedPrompts += id
                bound.remove(id)
                live.remove(id)
            } else if (id == target || prior !== chat || before.drafts[id] != after.drafts[id] || id in draftConflicts) {
                shared.scope(db, id)
                val conflicts = db.applyEditorDelta(delta(prior, chat, after.drafts[id]), prior, chat,
                    before.drafts[id], after.drafts[id], allowDraftConflict, draftConflicts[id].orEmpty(),
                    preparedDraft = if (id == target) prepared.draft else null, promptChanged = { changedPrompts += id }) { source ->
                    hasOtherActiveReply(id, source)
                }
                if (conflicts.isNotEmpty()) unresolved[id] = conflicts
                if (prior.environmentId != chat.environmentId || prior.assistantId != chat.assistantId ||
                    prior.panelActionsDenied != chat.panelActionsDenied || prior.archived != chat.archived) {
                    db.changeProjectGeneration(instance)
                    projectChanged()
                }
            }
        }

        val additions = mutableMapOf<String, Conversation>()
        for ((id, chat) in next) {
            if (id in old) continue
            check(id !in live) { "Conversation already exists" }
            if (id in bound) continue // A peer deleted this incarnation.
            additions[id] = chat
            editable += id
        }
        // Validate catalog ownership and draft conflicts before allocating any new files.
        val current = db.workspaceIndex()
        // A chat snapshot includes its sorted display list. Only locally changed activity or
        // membership may move a catalog row. Other writers may explicitly request a reorder.
        val activity = recentEditorThreads(before.history, after.history, editable, fromChat)
        val recent = activity.takeIf { fromChat || it.isNotEmpty() }
        val merged = mergeEditorIndex(current, before.index(), after.index(), editable, recent) { id ->
            additions[id] ?: shared.threadMetadata(db, id)
        }
        for ((id, chat) in additions) {
            storage.register(db, id, storage.prepare(chat))
            val instance = checkNotNull(db.threadInstance(id))
            if (fromChat && chat.environmentId == null) {
                db.allocateProject(instance)
                projectChanged()
            }
            draftStickerScopes[id]?.let { scope ->
                db.execSQL("INSERT INTO hub.sticker_alias(thread_id,instance,scope) VALUES(?,?,?)",
                    arrayOf(id, instance, scope))
            }
            bound[id] = instance
            live[id] = instance
            shared.scope(db, id)
            db.applyDelta(delta(null, chat, after.drafts[id]))
            if (!samePrompt(null, after.drafts[id])) changedPrompts += id
        }
        var observedOrder = observedHistoryOrder
        if (merged.toString() != current.toString()) {
            db.setWorkspaceIndex(merged)
            observedOrder = observedOrder?.let { known ->
                if (current.historyOrder() == known) merged.historyOrder() else null
            }
        }
        return EditorRegistry(bound, live, observedOrder, removedStickers)
    }

    private fun JSONObject.historyOrder() = getJSONArray("threads").rows()
        .filter { it.getString("collection") == "history" }.map { it.getString("id") }

    private fun applyReplacement(plan: JSONObject) {
        val transactionId = plan.getString("id")
        shared.admin().use { db -> db.transaction {
            if (db.query("SELECT 1 FROM hub.replacement_decision WHERE id=?", transactionId).use { it.moveToFirst() }) return@transaction
            for (delta in plan.getJSONArray("writes").rows()) {
                val chat = readConversation(delta.getJSONObject("thread"))
                if (!shared.contains(db, chat.id)) storage.register(db, chat.id, storage.prepare(chat))
                else db.changeProjectGeneration(checkNotNull(db.threadInstance(chat.id)))
                shared.scope(db, chat.id)
                db.applyDelta(delta)
            }
            for (id in plan.getJSONArray("removed").strings()) shared.removeThread(db, id)
            db.setWorkspaceIndex(plan.getJSONObject("index"))
            db.execSQL("DELETE FROM hub.replacement_decision")
            db.execSQL("INSERT INTO hub.replacement_decision VALUES(?)", arrayOf(transactionId))
        } }
    }

    internal class Replacement(private val publish: (() -> Unit) -> Unit, private val discard: () -> Unit) : java.io.Closeable {
        fun commit(beforeDecision: () -> Unit = {}) = publish(beforeDecision)
        override fun close() = discard()
    }

    fun prepareReplacement(next: SavedWorkspace, expected: SavedWorkspace? = null, fromChat: Boolean = false): Replacement = synchronized(publication) {
        recover()
        val before = load()
        if (expected != null) {
            // Equal projected text does not identify a deleted and reimported thread.
            val unchangedInstances = expected.threads().all { chat ->
                val known = bindings?.get(chat.id)
                known == null || known == publication.instances[chat.id]
            }
            // Compare in display order only while the original physical order is still accounted for.
            val physicalOrder = before.history.map { it.id }
            if (fromChat) check(physicalOrder == observedHistoryOrder) { "The workspace order changed in another editor" }
            val comparable = if (fromChat && physicalOrder != expected.history.map { it.id }) {
                before.copy(history = before.history.sortedByDescending { it.updatedAt })
            } else before
            check(!editorIsReplaced && unchangedInstances &&
                (comparable == expected || decodeWorkspace(encodeWorkspace(comparable)) == decodeWorkspace(encodeWorkspace(expected)))) {
                "The workspace changed in another editor"
            }
        }
        val old = before.threads().associateBy { it.id }
        val current = next.threads()
        val changes = current.filter { it != old[it.id] || before.drafts[it.id] != next.drafts[it.id] }
        val removed = old.keys - current.map { it.id }.toSet()
        val released = if (removed.isEmpty()) emptyMap() else shared.admin().use { db ->
            removed.associateWith { checkNotNull(db.stickerOwner(it)).scope }
        }
        val pending = File.createTempFile(".restore-", ".pending", storage.folder)
        try {
            val plan = JSONObject().put("id", java.util.UUID.randomUUID().toString()).put("index",next.index()).put("writes",JSONArray(changes.map {
                delta(old[it.id],it,next.drafts[it.id])
            })).put("removed",JSONArray(removed.toList()))
            pending.writeSynced(plan.toString().toByteArray(Charsets.UTF_8))
        } catch (failure: Throwable) { pending.delete(); throw failure }
        val revision = publication.revision.value
        Replacement(publish = { beforeDecision ->
            synchronized(publication) {
                check(!decision.exists() && revision == publication.revision.value)
                beforeDecision()
                Files.move(pending.toPath(),decision.toPath(),ATOMIC_MOVE)
                editorEpoch = publication.replacementEpoch.value + 1
                publication.promptWrites.clear()
                seenPrompts = emptyMap()
                editorBase = SavedWorkspace()
                draftConflicts = emptyMap()
                hasWorkspaceSnapshot = false
                observedHistoryOrder = null
                bindings = null
                deletedStickerScopes.putAll(released)
                publication.replacementEpoch.value = editorEpoch
                publication.projectRevision.value++
                publication.revision.value++
            }
        }, discard = { pending.delete() })
    }

    // Enqueue before onCleared returns. A same-process reader can finish the handoff even if
    // it runs ahead of the old owner's IO writer. Neither path waits for a cancelled coroutine.
    fun queueOwnerEnd(end: ChatTerminal, reply: Message) {
        publication.ownerEnds.add(end to reply)
    }

    fun flushOwnerEnds() {
        if (publication.ownerEnds.isNotEmpty()) synchronized(publication) { recover() }
    }

    private fun recover() {
        recoverReplacement()
        while (true) {
            val (end, reply) = publication.ownerEnds.peek() ?: break
            if (shared.contains(end.thread)) shared.database(end.thread).use { db ->
                db.transaction { end.write(db, reply) }
            }
            publication.ownerEnds.remove()
            publication.revision.value++
        }
    }

    private fun recoverReplacement() {
        publication.uncertain?.let { throw it }
        if (!decision.exists()) return
        val plan = JSONObject(decision.readText())
        applyReplacement(plan)
        check(decision.delete())
        publication.instances = shared.admin().use { it.threadInstances() }
    }

    internal fun database(id: String): SQLiteDatabase = synchronized(publication) { recover(); shared.database(id) }

    // Read the already published generation. Opening a reader never initializes a store,
    // migrates a legacy workspace or drains another owner's pending terminal records.
    private fun publishedDatabase(): SharedThreadDatabase? {
        val files = publication.storage ?: ThreadStoreFiles(File(root, sharedStoreFolder))
        publication.uncertain?.let { throw it }
        check(!File(files.folder, "replacement.json").exists()) { "Workspace replacement is pending" }
        return files.shared.takeIf { files.folder.exists() }
    }

    // On cold direct open, prepare the published generation on a separate writer before
    // handing out a read view. Never initialize an absent store or drain pending terminals.
    internal fun preparePublishedCardStore() = synchronized(publication) {
        if (publication.storage == null) publishedDatabase()?.takeIf { it.file.isFile }?.ensureForkRoles()
    }

    private fun SQLiteDatabase.historyIds() = workspaceIndex().getJSONArray("threads").rows()
        .filter { it.getString("collection") == "history" }.map { it.getString("id") }

    override suspend fun threadIds(): List<String> = withContext(Dispatchers.IO) {
        synchronized(publication) { publishedDatabase()?.admin()?.use { it.historyIds() }.orEmpty() }
    }

    override suspend fun readChat(threadId: String): Conversation? = withContext(Dispatchers.IO) {
        synchronized(publication) {
            val source = publishedDatabase() ?: return@synchronized null
            if (!source.contains(threadId)) return@synchronized null
            source.database(threadId, readOnly = true).use { it.readChat(threadId).first }
        }
    }

    override suspend fun openRecordedThread(threadId: String): RecordedThreadReader? {
        var handle: SQLiteDatabase? = null
        try {
            return withContext(Dispatchers.IO) {
                synchronized(publication) {
                    val source = publishedDatabase() ?: return@synchronized null
                    if (!source.contains(threadId)) return@synchronized null
                    val db = source.database(threadId, readOnly = true)
                    handle = db
                    RecordedChatHistory(threadId, db.historyIds(), ThreadTurnSnapshot.fromConnection(db, null))
                }
            }
        } catch (failure: Throwable) {
            withContext(NonCancellable + Dispatchers.IO) { handle?.close() }
            throw failure
        }
    }

    internal fun snapshot(id: String, at: Long? = null): ThreadTurnSnapshot? = synchronized(publication) {
        recover()
        if (!shared.contains(id)) return@synchronized null
        val db = shared.database(id,readOnly = true)
        try { ThreadTurnSnapshot.fromConnection(db, at) }
        catch (failure: Throwable) { db.close(); throw failure }
    }

    // The watermark and mutable selection must describe the same publication. Only capture
    // selection IDs on open; each page owns its short-lived connection for reading card bodies.
    internal fun cardSnapshot(id: String, at: Long?, previous: TimelinePageSelection?):
        Pair<ThreadTurnSnapshot, TimelinePageSelection>? = synchronized(publication) {
        val published = publishedDatabase() ?: return@synchronized null
        if (!published.contains(id)) return@synchronized null
        val db = published.database(id, readOnly = true)
        try {
            val instance = checkNotNull(db.threadInstance(id))
            // A revision refresh drops the old reader. Check the editor binding even
            // on the first page, before reading counts or bodies from a reused ID.
            check((bindings == null || editorInstance(id) == instance) &&
                (previous == null || previous.thread == id && previous.instance == instance)) {
                "Timeline thread changed"
            }
            val reader = ThreadTurnSnapshot.fromConnection(db, at)
            val selection = previous ?: TimelinePageSelection(id, instance, db.selectedRevisionsByTurn())
            reader to selection
        } catch (failure: Throwable) {
            db.close()
            throw failure
        }
    }

    fun <T> thread(id: String, block: (SQLiteDatabase) -> T): T = synchronized(publication) {
        recover()
        shared.database(id).use { db -> db.transaction { block(db) } }.also { publication.revision.value++ }
    }
    fun finishIfPresent(id: String, block: (SQLiteDatabase) -> Unit) = synchronized(publication) {
        recover()
        if (shared.contains(id)) thread(id, block)
    }

    /** The rejected editor will reopen to read the new context. Save only its explicit
     * reply edit, without rebinding its stale workspace or publishing its draft. */
    fun saveRecoveredReply(chat: Conversation, source: Message, text: String) = thread(chat.id) { db ->
        val instance = editorInstance(chat.id)
        check(instance != null && db.threadInstance(chat.id) == instance)
        require(source.role == Role.Assistant && !source.status.isActive && text.isNotBlank())
        check(db.query("SELECT 1 FROM chat_revision WHERE slot=? AND source=? AND selected=1",
            source.id, source.sourceId).use { it.moveToFirst() })
        check(readMessage(db.readJson("body:" + source.sourceId)) == source)
        if (source.text != text) {
            val edited = chat.appendEdit(source, text, System.currentTimeMillis())
            // Use the ordinary version/delta writer, including its compare against the
            // persisted revision layout. The unchanged draft and metadata are out of scope.
            db.applyEditorDelta(delta(chat, edited, null), chat, edited, null, null,
                allowDraftConflict = false, previousConflicts = emptySet(), promptChanged = { error("Reply edit changed a draft") }) { id ->
                hasOtherActiveReply(chat.id, id)
            }
        }
        Unit
    }

    internal fun stageExport(id: String, stage: File) = synchronized(publication) {
        recover()
        shared.admin().use { db -> db.transaction {
            // A document picker may return after the selected thread was deleted and reimported.
            // An unbound transfer reader deliberately addresses the current catalog by logical ID.
            bindings?.let { bound ->
                check(!editorIsReplaced && bound[id] != null && bound[id] == db.threadInstance(id)) {
                    "The selected conversation is no longer available in this editor"
                }
            }
            require(db.workspaceIndex().getJSONArray("threads").rows().any {
                it.getString("id") == id && it.getString("collection") == "history"
            }) { "Save a conversation before exporting it" }
            shared.scope(db,id)
            val (chat, _) = db.readChat(id)
            if (chat.messages.any { it.status.isActive } || chat.versions.values.any { versions ->
                versions.others.any { it.status.isActive }
            }) throw ThreadExportActive()
            // Current message and draft media are collected separately by ThreadBackupMedia.
            copySidecars(storage.files(db,id), stage, assetHashes = db.effectiveTimelineAssets().keys)
            val meta = JSONObject(File(stage,"manifest.json").readText())
            SQLiteDatabase.openOrCreateDatabase(File(stage,"timeline.db"),null).use { out ->
                out.setForeignKeyConstraintsEnabled(true)
                out.transaction {
                    TimelineSchema.install(out)
                    out.execSQL("INSERT INTO thread_meta VALUES(?,?)", arrayOf(id,meta.getString("initialSettings")))
                    out.installChatTables()
                    out.installCaptureJournal()
                    copyThreadRows(db,out,fromShared = true)
                    out.version = 1
                }
            }
        } }
    }

    internal fun checkImportId(id: String, reserved: Set<String>) = synchronized(publication) {
        recover()
        check(!editorIsReplaced) { "The workspace changed in another editor" }
        if (id in reserved || shared.contains(id)) throw ThreadIdConflict()
    }

    internal fun publishImported(stage: File, id: String, reserved: Set<String>,
        validate: (Conversation) -> Unit): Pair<Conversation,Draft?> = synchronized(publication) {
        recover()
        check(!editorIsReplaced) { "The workspace changed in another editor" }
        if (id in reserved || shared.contains(id)) throw ThreadIdConflict()
        val source = ThreadDirectory.read(stage,id)
        // This random generation remains unreachable if publication is interrupted.
        val dir = storage.adoptFiles(stage)
        var stagedState: Pair<Conversation, Draft?>? = null
        lateinit var instance: String
        val result = try {
            shared.admin().use { db -> db.transaction {
                if (shared.contains(db,id)) throw ThreadIdConflict()
                storage.register(db,id,dir)
                shared.scope(db,id)
                openDb(File(stage,"timeline.db")).use { input ->
                    source.verifyDatabase(input)
                    copyThreadRows(input,db,fromShared = false)
                }
                // A portable thread carries no right to bind to a matching local legacy ID.
                val imported = db.readChat(id)
                val state = if (imported.first.environmentId == null) imported else {
                    val detached = imported.first.copy(environmentId = null)
                    db.replaceRecord("thread", writeConversation(detached.copy(messages = emptyList(), versions = emptyMap())))
                    detached to imported.second
                }
                validate(state.first)
                db.indexScopedForkRoles(state.first)
                val index = db.workspaceIndex()
                index.getJSONArray("threads").put(JSONObject().put("id",id).put("collection","history"))
                db.setWorkspaceIndex(index)
                instance = checkNotNull(db.threadInstance(id))
                stagedState = state
                beforeThreadImportCommit?.invoke()
                state
            } }
        } catch (failure: Throwable) {
            val committed = try {
                shared.admin().use { db -> shared.contains(db, id) && storage.files(db, id) == dir }
            } catch (probe: Exception) {
                failure.addSuppressed(probe)
                throw ThreadCommitUncertain(failure).also { publication.uncertain = it }
            }
            if (!committed) {
                dir.deleteRecursively()
                throw failure
            }
            checkNotNull(stagedState)
        }
        // The importing editor has observed exactly these rows. A peer may edit them before
        // the editor's first asynchronous save, so that later disk state cannot serve as its base.
        val (chat, draft) = result
        editorBase = editorBase.copy(
            history = editorBase.history.filterNot { it.id == id } + chat,
            drafts = if (draft == null) editorBase.drafts - id else editorBase.drafts + (id to draft),
            unsent = editorBase.unsent?.takeUnless { it.id == id },
            otherUnsent = editorBase.otherUnsent.filterNot { it.id == id },
        )
        committedBaseOrder = nextHistoryOrder()
        publication.promptWrites.remove(id)
        seenPrompts = seenPrompts - id
        draftConflicts = draftConflicts - id
        observedHistoryOrder = observedHistoryOrder?.let { it.filterNot { prior -> prior == id } + id }
        draftStickerScopes.remove(id)
        deletedStickerScopes.remove(id)
        bindings = bindings.orEmpty() + (id to instance)
        publication.instances = publication.instances + (id to instance)
        publication.projectRevision.value++
        publication.revision.value++
        result
    }

    private fun SavedWorkspace.threads() = history + listOfNotNull(unsent) + otherUnsent
    private fun SavedWorkspace.index(): JSONObject {
        val entries = JSONArray()
        fun entry(c: Conversation, collection: String) { entries.put(JSONObject().put("id", c.id).put("collection", collection)) }
        history.forEach { entry(it, "history") }
        unsent?.let { entry(it, "unsent") }
        otherUnsent.forEach { entry(it, "parked") }
        return JSONObject().put("settings", encodeWorkspace(copy(history = emptyList(), drafts = emptyMap(), unsent = null, otherUnsent = emptyList())))
            .put("threads", entries)
    }

    private fun delta(old: Conversation?, chat: Conversation, draft: Draft?): JSONObject {
        val data = JSONObject().put("thread", writeConversation(chat.copy(messages = emptyList(), versions = emptyMap())))
        draft?.let { data.put("draft", encodeWorkspace(SavedWorkspace(drafts = mapOf(chat.id to it))).getJSONObject("drafts")) }
        val changes = JSONArray()
        val removed = JSONArray()
        if (old?.messages !== chat.messages || old?.versions !== chat.versions) {
            val previous = old?.slots().orEmpty()
            val current = chat.slots()
            previous.keys.filterNot(current::containsKey).forEach(removed::put)
            for ((id, slot) in current) {
                val prior = previous[id]
                if (prior == slot) continue
                changes.put(JSONObject().put("source", id).put("slot", slot.message.id).put("position", slot.position)
                    .put("version", slot.version).put("selected", if (slot.selected) 1 else 0).put("turn", slot.turn)
                    .apply { if (slot.message != prior?.message) put("body", writeMessage(slot.message)) })
            }
        }
        pendingForks[chat.id]?.let { prefix ->
            val turns = JSONArray()
            prefix.forEach { (turn, sources) -> turns.put(JSONObject().put("turn", turn).put("sources", JSONArray(sources))) }
            data.put("forkPrefix", turns)
        }
        return data.put("changes", changes).put("removed", removed).put("observed", System.currentTimeMillis())
    }
}

// The original sticker DB used a hash of the portable ID. Snapshot the owners of
// those addresses once, in the main DB, before any catalog edits. Never infer a
// legacy owner from leftover image rows after a delete or a crash.
private fun SharedThreadDatabase.ensureStickerAliases() = admin().use { db ->
    db.transaction {
        if (!db.query("SELECT 1 FROM hub.sqlite_master WHERE type='table' AND name='sticker_alias'")
                .use { it.moveToFirst() }) {
            db.execSQL("""CREATE TABLE hub.sticker_alias(
                thread_id TEXT PRIMARY KEY NOT NULL REFERENCES thread_registry(thread_id) ON DELETE CASCADE,
                instance TEXT NOT NULL, scope TEXT NOT NULL)""")
            db.execSQL("""INSERT INTO hub.sticker_alias(thread_id,instance,scope)
                SELECT thread_id,instance,'' FROM hub.thread_registry""")
        }
    }
}

internal sealed interface StickerCleanup {
    data class Only(val scope: String) : StickerCleanup
    data class ExceptLive(val scope: String) : StickerCleanup
}

// The usual owner is the registry UUID. An alias can only name that exact instance.
private data class StickerOwner(val instance: String, val scope: String)

private fun SQLiteDatabase.stickerOwner(id: String): StickerOwner? =
    query("""SELECT r.instance, coalesce(a.scope,r.instance) FROM hub.thread_registry r
        LEFT JOIN hub.sticker_alias a ON a.thread_id=r.thread_id AND a.instance=r.instance
        WHERE r.thread_id=?""", id).use { if (it.moveToFirst()) StickerOwner(it.getString(0), it.getString(1)) else null }

internal fun SQLiteDatabase.threadInstance(id: String): String? =
    query("SELECT instance FROM hub.thread_registry WHERE thread_id=?", id).use { if (it.moveToFirst()) it.getString(0) else null }

private fun SQLiteDatabase.threadInstances(): Map<String, String> =
    query("SELECT thread_id,instance FROM hub.thread_registry").use { rows ->
        buildMap { while (rows.moveToNext()) put(rows.getString(0), rows.getString(1)) }
    }

internal inline fun <T> SQLiteDatabase.transaction(block: () -> T): T {
    beginTransaction()
    try { return block().also { setTransactionSuccessful() } } finally { endTransaction() }
}
private fun JSONArray.rows(): List<JSONObject> = List(length(), ::getJSONObject)
private fun JSONArray.strings(): List<String> = List(length(), ::getString)

internal fun SQLiteDatabase.replaceRecord(owner: String, json: JSONObject?) {
    execSQL("DELETE FROM saved_part WHERE owner=?", arrayOf(owner))
    if (json != null) writeJson(owner, json)
}

internal fun SQLiteDatabase.applyDelta(data: JSONObject) = transaction {
    data.optString("transaction").takeIf(String::isNotEmpty)?.let {
        replaceRecord("applied", JSONObject().put("transaction", it))
    }
    replaceRecord("thread", data.getJSONObject("thread"))
    replaceRecord("draft", data.optJSONObject("draft"))
    applyRevisionChanges(data, data.getJSONArray("changes"))
}

internal fun SQLiteDatabase.applyRevisionChanges(data: JSONObject, changes: JSONArray) {
    for (id in data.getJSONArray("removed").strings()) {
        retireSource(id, data.getLong("observed"))
        if (hasSharedForkIndex() == true) execSQL("""DELETE FROM hub.fork_role WHERE source=?
            AND (thread_id,instance) IN (SELECT thread_id,instance FROM thread_scope)""", arrayOf(id))
        execSQL("DELETE FROM chat_revision WHERE source=?", arrayOf(id))
        replaceRecord("body:" + id, null)
    }
    for (row in changes.rows()) {
        val id = row.getString("source")
        check(!query("SELECT 1 FROM chat_source WHERE source=? AND deleted=1", id).use { it.moveToFirst() }) { "Deleted revision cannot be restored" }
        execSQL("INSERT OR REPLACE INTO chat_revision VALUES(?,?,?,?,?,?)", arrayOf(id, row.getString("slot"), row.getInt("position"),
            row.getInt("version"), row.getInt("selected"), row.getString("turn")))
        row.optJSONObject("body")?.let { body ->
            replaceRecord("body:" + id, body)
        }
    }
    data.optJSONArray("forkPrefix")?.let { turns ->
        // This navigation index contains only the new thread's IDs. Copied text is not a dispatch.
        installForkIndex()
        for (turn in turns.rows()) {
            reserveForkTurn(turn.getString("turn"))
            for (source in turn.getJSONArray("sources").strings()) execSQL(
                "INSERT OR IGNORE INTO chat_fork_source SELECT source FROM chat_revision WHERE source=?", arrayOf(source))
        }
        if (hasSharedForkIndex() == true) indexScopedForkRoles()
    }
}

private fun SQLiteDatabase.reconcileInterrupted(chat: Conversation, processId: String): Boolean {
    val candidates = chat.allStoredMessages().filter {
        it.role == Role.Assistant && (it.status.isActive || it.status == Generation.Stopped)
    }.iterator()
    if (!candidates.hasNext()) return false
    return transaction {
        var bodyChanged = false
        for (row in candidates) {
            val gen = "source:" + row.sourceId
            // Only ChatDispatch arms these requests. A generic timeline's generation or an old
            // Stopped projection is insufficient evidence of either a dispatch or a user stop.
            val recovery = query("""SELECT r.clock_run,r.data FROM evt g JOIN chat_source s ON s.event=g.eid
                JOIN evt r ON r.gen=g.eid AND r.parent=g.eid AND r.turn=g.turn
                WHERE g.eid=? AND g.kind='GENERATION' AND g.origin='CLIENT' AND g.gen=g.eid AND g.subject=s.source
                AND s.source=? AND s.deleted=0 AND r.kind='REQUEST' AND r.origin='CLIENT'
                AND r.clock_run IS NOT NULL AND r.clock_run<>''
                AND NOT EXISTS (SELECT 1 FROM evt e WHERE e.kind='ENTITY_END' AND e.parent=g.eid)""",
                gen, row.sourceId).use { requests ->
                row.status.recoverOrphan(processId, sequence {
                    while (requests.moveToNext()) {
                        val delivery = try { JSONObject(requests.getString(1)).optString("delivery") }
                            catch (_: org.json.JSONException) { continue }
                        yield(RecordedRequest(requests.getString(0), delivery))
                    }
                })
            } ?: continue
            execSQL("""INSERT INTO evt(eid,kind,turn,gen,parent,observed,origin,data)
                SELECT ?, 'ENTITY_END', turn, eid, eid, ?, 'RECOVERY', ? FROM evt WHERE eid=?""",
                arrayOf<Any>("end:" + row.sourceId, System.currentTimeMillis(), JSONObject().put("outcome",checkNotNull(recovery.outcome).name).toString(), gen))
            if (row.status != recovery.status) {
                replaceRecord("body:" + row.sourceId, writeMessage(row.endUnanswered(recovery.status)))
                bodyChanged = true
            }
        }
        bodyChanged
    }
}

/** Only a normal store load supplies a process identity and reconciles an abandoned dispatch. */
internal fun SQLiteDatabase.readChat(id: String, recoverFor: String? = null): Pair<Conversation,Draft?> {
    val chat = readConversation(readJson("thread"))
    check(chat.id == id)
    val draft = readOptionalJson("draft")?.let { decodeWorkspace(JSONObject().put("drafts", it)).drafts.getValue(id) }
    val visible = mutableListOf<Message>()
    val stoppedSources = mutableListOf<String>()
    val revisions = mutableMapOf<String, MessageVersions>()
    val group = mutableListOf<Message>()
    var selected = -1
    fun flush() {
        if (group.isEmpty()) return
        val row = group.removeAt(selected)
        visible += row
        if (group.isNotEmpty()) revisions[row.id] = MessageVersions(selected, group.toList())
        group.clear()
        selected = -1
    }
    query("""SELECT r.source,r.position,r.version,r.selected,p.part,p.bytes FROM chat_revision r
        LEFT JOIN saved_part p ON p.owner=('body:' || r.source) ORDER BY r.position,r.version,p.part""").use { rows ->
        while (rows.moveToNext()) {
            if (rows.isNull(4) || rows.getInt(4) != 0) error("Missing first revision chunk")
            if (rows.getInt(2) == 0) flush()
            check(visible.size == rows.getInt(1) && group.size == rows.getInt(2))
            if (rows.getInt(3) == 1) { check(selected == -1); selected = group.size }
            val source = rows.getString(0)
            val bytes = java.io.ByteArrayOutputStream()
            var part = 0
            do {
                check(rows.getInt(4) == part++)
                bytes.write(rows.getBlob(5))
            } while (rows.moveToNext() && rows.getString(0) == source)
            rows.moveToPrevious()
            val message = readMessage(JSONObject(bytes.toString(Charsets.UTF_8.name())))
            check(message.sourceId == source)
            if (chat.mode == Mode.Chat && message.role == Role.Assistant && message.imageInvocation == null &&
                message.status == Generation.Stopped)
                stoppedSources += source
            group += message
        }
    }
    flush()
    val loaded = chat.copy(messages = visible, versions = revisions)
    if (recoverFor != null && reconcileInterrupted(loaded, recoverFor)) return readChat(id)
    val interrupted = recoveredInterruptedSources(stoppedSources)
    return (if (interrupted.isEmpty()) loaded else loaded.copy(recoveredInterruptedSources = interrupted)) to draft
}

private fun SQLiteDatabase.recoveredInterruptedSources(stoppedSources: List<String>): Set<String> = buildSet {
    // The read connection is already scoped to one thread. Each batch looks up exact source/event keys.
    for (batch in stoppedSources.chunked(128)) {
        val placeholders = batch.joinToString(",") { "?" }
        query("""SELECT s.source,e.data FROM chat_source s
            CROSS JOIN evt g ON g.eid=s.event AND g.eid=('source:' || s.source) AND g.kind='GENERATION'
                AND g.origin='CLIENT' AND g.gen=g.eid AND g.subject=s.source
            CROSS JOIN evt e ON e.eid=('end:' || s.source) AND e.kind='ENTITY_END' AND e.origin IN ('CLIENT','RECOVERY')
                AND e.turn=g.turn AND e.gen=g.eid AND e.parent=g.eid
            WHERE s.deleted=0 AND s.source IN ($placeholders)""", *batch.toTypedArray()).use { rows ->
            while (rows.moveToNext()) {
                val outcome = try { JSONObject(rows.getString(1)).optString("outcome") }
                    catch (_: org.json.JSONException) { continue }
                if (outcome == Outcome.INTERRUPTED.name) add(rows.getString(0))
            }
        }
    }
}
