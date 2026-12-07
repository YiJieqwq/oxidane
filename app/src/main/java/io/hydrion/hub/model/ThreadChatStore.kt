package io.hydrion.hub.model

import android.database.sqlite.SQLiteDatabase
import io.hydrion.hub.timeline.Outcome
import io.hydrion.hub.timeline.ThreadDirectory
import io.hydrion.hub.timeline.ThreadTurnSnapshot
import io.hydrion.hub.timeline.TimelineSchema
import io.hydrion.hub.timeline.installCaptureJournal
import io.hydrion.hub.timeline.query
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject

internal class ThreadCommitUncertain(cause: Throwable) : Exception("Cannot verify the thread commit", cause)

internal fun Message.chatTurnId(): String = "turn:" + id

/** The catalog and thread facts share one commit. A private filesystem generation is made
 * reachable only by its committed catalog row. Legacy directories are never modified. */
internal class ThreadChatStore(val root: File, internal val processId: String = chatProcessClock,
    private val beforeThreadImportCommit: (() -> Unit)? = null) {
    private val pendingForks = java.util.Collections.synchronizedMap(java.util.WeakHashMap<String, Map<String, List<String>>>())
    fun stageFork(fork: Conversation) {
        pendingForks[fork.id] = fork.slots().values.groupBy({ it.turn }, { it.message.sourceId })
    }

    private class Publication {
        val ownerEnds = java.util.concurrent.ConcurrentLinkedQueue<Pair<ChatTerminal, Message>>()
        var storage: ThreadStoreFiles? = null
        var uncertain: ThreadCommitUncertain? = null
        var saved: SavedWorkspace? = null
        var order = 0L
        var newest = 0L
        val revision = MutableStateFlow(0L)
    }
    private companion object { val locks = mutableMapOf<File, Publication>() }
    private val publication = synchronized(locks) { locks.getOrPut(root.canonicalFile) { Publication() } }
    val revision get() = publication.revision
    private val storage get() = publication.storage ?: openSharedGeneration(root,SavedWorkspace().index()).also { publication.storage = it }
    private val shared get() = storage.shared
    private val decision get() = File(storage.folder,"replacement.json")

    fun load(): SavedWorkspace = synchronized(publication) {
        recover()
        val index = shared.admin().use { it.workspaceIndex() }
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
        base.copy(history = history, drafts = drafts, unsent = unsent, otherUnsent = parked).also { publication.saved = it }
    }

    fun write(batch: HistoryWrite): Boolean = synchronized(publication) {
        recover()
        if (batch.order < publication.newest) return@synchronized false
        if (batch.order == publication.order) return@synchronized true
        publication.newest = batch.order
        val snapshot = if (batch.replies.isEmpty()) batch.base else batch.base.copy(history = batch.base.history.map { chat ->
            val reply = batch.replies[chat.id] ?: return@map chat
            chat.copy(messages = chat.messages.map { if (it.sourceId == reply.sourceId && it.status.isActive) reply else it })
        })
        val before = publication.saved ?: load()
        val old = before.threads().associateBy { it.id }
        val current = snapshot.threads()
        val changed = current.filter { it !== old[it.id] || before.drafts[it.id] != snapshot.drafts[it.id] }
        val removed = old.keys - current.map { it.id }.toSet()
        val index = snapshot.index()
        val terminals = batch.terminals?.through(batch.baseOrder).orEmpty()
        if (terminals.isNotEmpty() || changed.isNotEmpty() || removed.isNotEmpty() || index.toString() != before.index().toString()) {
            applyChanges(index, changed.asSequence().map { delta(old[it.id],it,snapshot.drafts[it.id]) }, removed, terminals = terminals)
        }
        batch.terminals?.committed(batch.baseOrder)
        changed.forEach { pendingForks.remove(it.id) }
        publication.order = batch.order
        publication.saved = snapshot
        publication.revision.value++
        true
    }

    private fun applyChanges(index: JSONObject, deltas: Sequence<JSONObject>, removed: Collection<String>, replacement: String? = null,
        terminals: List<ChatTerminal> = emptyList()) {
        shared.admin().use { db -> db.transaction {
            if (replacement != null && db.query("SELECT 1 FROM hub.replacement_decision WHERE id=?", replacement).use { it.moveToFirst() }) return@transaction
            // A conflated edit may also retire the stopped revision. Record its observed end while it still owns its source.
            for (end in terminals) if (shared.contains(db, end.thread)) {
                shared.scope(db, end.thread)
                end.write(db)
            }
            for (delta in deltas) {
                val chat = readConversation(delta.getJSONObject("thread"))
                if (!shared.contains(db,chat.id)) storage.register(db,chat.id,storage.prepare(chat))
                shared.scope(db,chat.id)
                db.applyDelta(delta, preserveOwnerEnds = replacement == null)
            }
            for (id in removed) shared.removeThread(db,id)
            db.setWorkspaceIndex(index)
            if (replacement != null) {
                db.execSQL("DELETE FROM hub.replacement_decision")
                db.execSQL("INSERT INTO hub.replacement_decision VALUES(?)", arrayOf(replacement))
            }
        } }
    }

    internal class Replacement(val commit: () -> Unit, private val discard: () -> Unit) : java.io.Closeable {
        override fun close() = discard()
    }

    fun prepareReplacement(next: SavedWorkspace): Replacement = synchronized(publication) {
        recover()
        val before = publication.saved ?: load()
        val old = before.threads().associateBy { it.id }
        val current = next.threads()
        val changes = current.filter { it != old[it.id] || before.drafts[it.id] != next.drafts[it.id] }
        val pending = File.createTempFile(".restore-", ".pending", storage.folder)
        try {
            val plan = JSONObject().put("id", java.util.UUID.randomUUID().toString()).put("index",next.index()).put("writes",JSONArray(changes.map {
                delta(old[it.id],it,next.drafts[it.id])
            })).put("removed",JSONArray((old.keys - current.map { it.id }.toSet()).toList()))
            pending.writeSynced(plan.toString().toByteArray(Charsets.UTF_8))
        } catch (failure: Throwable) { pending.delete(); throw failure }
        val revision = publication.revision.value
        Replacement(commit = {
            synchronized(publication) {
                check(!decision.exists() && revision == publication.revision.value)
                Files.move(pending.toPath(),decision.toPath(),ATOMIC_MOVE)
                publication.saved = null
                publication.revision.value++
            }
        }, discard = { pending.delete(); Unit })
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
        applyChanges(plan.getJSONObject("index"),plan.getJSONArray("writes").rows().asSequence(),plan.getJSONArray("removed").strings(), plan.getString("id"))
        check(decision.delete())
        publication.saved = null
    }

    internal fun database(id: String): SQLiteDatabase = synchronized(publication) { recover(); shared.database(id) }

    internal fun snapshot(id: String, at: Long? = null): ThreadTurnSnapshot? = synchronized(publication) {
        recover()
        if (!shared.contains(id)) return@synchronized null
        val db = shared.database(id,readOnly = true)
        try { ThreadTurnSnapshot.fromConnection(db, at) }
        catch (failure: Throwable) { db.close(); throw failure }
    }

    fun <T> thread(id: String, block: (SQLiteDatabase) -> T): T = synchronized(publication) {
        recover()
        shared.database(id).use { db -> db.transaction { block(db) } }.also { publication.revision.value++ }
    }
    fun finishIfPresent(id: String, block: (SQLiteDatabase) -> Unit) = synchronized(publication) {
        recover()
        if (shared.contains(id)) thread(id, block)
    }

    internal fun stageExport(id: String, stage: File) = synchronized(publication) {
        recover()
        shared.admin().use { db -> db.transaction {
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
        if (id in reserved || shared.contains(id)) throw ThreadIdConflict()
    }

    internal fun publishImported(stage: File, id: String, reserved: Set<String>,
        validate: (Conversation) -> Unit): Pair<Conversation,Draft?> = synchronized(publication) {
        recover()
        if (id in reserved || shared.contains(id)) throw ThreadIdConflict()
        val source = ThreadDirectory.read(stage,id)
        // This random generation remains unreachable if publication is interrupted.
        val dir = storage.adoptFiles(stage)
        var stagedState: Pair<Conversation, Draft?>? = null
        val result = try {
            shared.admin().use { db -> db.transaction {
                if (shared.contains(db,id)) throw ThreadIdConflict()
                storage.register(db,id,dir)
                shared.scope(db,id)
                openDb(File(stage,"timeline.db")).use { input ->
                    source.verifyDatabase(input)
                    copyThreadRows(input,db,fromShared = false)
                }
                val state = db.readChat(id)
                validate(state.first)
                val index = db.workspaceIndex()
                index.getJSONArray("threads").put(JSONObject().put("id",id).put("collection","history"))
                db.setWorkspaceIndex(index)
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
        publication.saved = null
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

    private data class Slot(val message: Message, val position: Int, val version: Int, val selected: Boolean, val turn: String)
    private fun Conversation.slots(): Map<String, Slot> = buildMap {
        var turn = ""
        messages.forEachIndexed { position, row ->
            if (position == 0 || row.role == Role.User) turn = row.chatTurnId()
            val revisions = versions[row.id]
            (revisions?.ordered(row) ?: listOf(row)).forEachIndexed { n, revision ->
                check(put(revision.sourceId, Slot(revision, position, n, (revisions?.selected ?: 0) == n, turn)) == null)
            }
        }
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

internal fun SQLiteDatabase.applyDelta(data: JSONObject, preserveOwnerEnds: Boolean = false) = transaction {
    data.optString("transaction").takeIf(String::isNotEmpty)?.let {
        replaceRecord("applied", JSONObject().put("transaction", it))
    }
    replaceRecord("thread", data.getJSONObject("thread"))
    replaceRecord("draft", data.optJSONObject("draft"))
    for (id in data.getJSONArray("removed").strings()) {
        retireSource(id, data.getLong("observed"))
        execSQL("DELETE FROM chat_revision WHERE source=?", arrayOf(id))
        replaceRecord("body:" + id, null)
    }
    for (row in data.getJSONArray("changes").rows()) {
        val id = row.getString("source")
        check(!query("SELECT 1 FROM chat_source WHERE source=? AND deleted=1", id).use { it.moveToFirst() }) { "Deleted revision cannot be restored" }
        execSQL("INSERT OR REPLACE INTO chat_revision VALUES(?,?,?,?,?,?)", arrayOf(id, row.getString("slot"), row.getInt("position"),
            row.getInt("version"), row.getInt("selected"), row.getString("turn")))
        row.optJSONObject("body")?.let { body ->
            val next = if (preserveOwnerEnds) preserveClosedReply(id, body) else body
            replaceRecord("body:" + id, next)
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
    }
}

/** A checkpoint or another editor's earlier Stopped projection may arrive after the owner
 * committed its last stream update. Only translation and prompt deletion can edit that revision
 * in place. Editing the response itself allocates a different source. */
private fun SQLiteDatabase.preserveClosedReply(source: String, body: JSONObject): JSONObject {
    if (body.optString("role") != Role.Assistant.name) return body
    val status = body.getString("status")
    if (status != Generation.Stopped.name && status != Generation.Sending.name && status != Generation.Generating.name) return body
    val ended = query("""SELECT data FROM evt WHERE eid=? AND kind='ENTITY_END' AND origin='CLIENT'
        AND gen=? AND parent=gen""", "end:$source", "source:$source").use {
        it.moveToFirst() && JSONObject(it.getString(0)).optString("outcome") == Outcome.INTERRUPTED.name
    }
    if (!ended) return body
    val saved = readOptionalJson("body:$source") ?: return body
    if (saved.optString("status") != Generation.Stopped.name) return body
    if (status != Generation.Stopped.name) return saved
    val current = readMessage(saved)
    val incoming = readMessage(body)
    val translation = if (incoming.text == current.text) incoming.translation else current.translation
    val scrubbed = current.promptSourceId != null && incoming.promptSourceId == null
    return writeMessage(if (scrubbed) current.copy(translation = translation, prompt = "",
        promptSourceId = null, attachments = emptyList()) else current.copy(translation = translation))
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
