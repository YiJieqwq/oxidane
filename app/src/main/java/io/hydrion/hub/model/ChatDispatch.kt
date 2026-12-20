package io.hydrion.hub.model

import android.database.sqlite.SQLiteDatabase
import io.hydrion.hub.timeline.FactKind
import io.hydrion.hub.timeline.Outcome
import io.hydrion.hub.timeline.ProviderResponseEnd
import io.hydrion.hub.timeline.query
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import org.json.JSONArray
import org.json.JSONObject

/** One locally observed generation outcome. The request IDs were reserved by this exact dispatch. */
internal class ChatTerminal(val thread: String, private val instance: String, private val source: String, private val process: String,
    private val requests: List<String>, private val outcome: Outcome, private val observed: Long, private val elapsed: Long) {
    fun write(db: SQLiteDatabase, finalReply: Message? = null) {
        if (db.threadInstance(thread) != instance) return
        val gen = "source:" + source
        if (db.hasGenerationEnd(gen)) return
        if (requests.none { id -> db.query("""SELECT 1 FROM evt r JOIN evt g ON r.parent=g.eid AND r.gen=g.eid
            JOIN chat_source s ON s.event=g.eid WHERE r.eid=? AND r.kind='REQUEST' AND r.origin='CLIENT'
            AND r.clock_run=? AND r.turn=g.turn AND g.eid=? AND g.kind='GENERATION' AND g.origin='CLIENT' AND g.gen=g.eid
            AND g.subject=s.source AND s.source=? AND s.deleted=0""", id, process, gen, source).use { it.moveToFirst() } }) return
        if (finalReply != null) {
            check(finalReply.sourceId == source && finalReply.status == Generation.Stopped && outcome == Outcome.INTERRUPTED)
            val saved = readMessage(db.readJson("body:" + source))
            check(saved.id == finalReply.id && saved.sourceId == source)
            // Metadata edited or scrubbed after dispatch still belongs to the stored revision.
            db.replaceRecord("body:" + source, writeMessage(finalReply.copy(prompt = saved.prompt,
                promptSourceId = saved.promptSourceId, attachments = saved.attachments, translation = saved.translation)))
        }
        db.execSQL("""INSERT INTO evt(eid,kind,turn,gen,parent,observed,origin,data,clock_run,elapsed)
            SELECT ?, 'ENTITY_END', turn, eid, eid, ?, 'CLIENT', ?, ?, ? FROM evt WHERE eid=?""",
            arrayOf<Any>("end:" + source, observed, JSONObject().put("outcome",outcome.name).toString(), process, elapsed, gen))
    }
}

internal fun SQLiteDatabase.hasGenerationEnd(gen: String) =
    query("SELECT 1 FROM evt WHERE kind='ENTITY_END' AND parent=? LIMIT 1", gen).use { it.moveToFirst() }

/** The transport holds references to app-owned revisions. No HTTP body or credential is copied.
 * A crash between arming and recording write success leaves explicit uncertainty. */
internal class ChatDispatch(private val store: ThreadChatStore, private val thread: String,
    private val reply: Message, private val scope: RequestContext? = null,
    val socketTurn: ResponsesSocketSession.Turn? = null, private val flush: suspend () -> Boolean) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ChatDispatch>
    var inputs: List<Message> = emptyList()
    @Volatile var verifyStickers: (() -> Unit)? = null
    private val requests = mutableListOf<String>()
    private var instance = store.editorInstance(thread)
    private var closed = false
    private var terminal: ChatTerminal? = null
    private var historyOwnsTerminal: Boolean? = null

    data class RequestContext(val start: String?)

    // A chat request may spend time preparing attachments or waiting for a handshake.
    // Recheck before opening a transport and when arming each actual request.
    suspend fun verifyTransportContext(armedRequest: String? = null) {
        if (verifyStickers != null) withContext(Dispatchers.IO) { verifyStickerGrants(armedRequest) }
        if (scope == null) return
        if (!withContext(Dispatchers.IO) { store.contextIsCurrent(thread, scope.start, instance) })
            throw changedContext(armedRequest)
    }

    fun enqueueWebSocket(request: String, enqueue: () -> Boolean): Boolean {
        fun checked(): Boolean {
            verifyStickerGrants(request)
            return enqueue()
        }
        val context = scope ?: return checked()
        return store.enqueueWithContext(thread, context.start, instance, ::checked) ?: throw changedContext(request)
    }

    // After a tool round trip the original prompt has left the device. Revocation
    // must still stop this request, but must not put that sent prompt back in the draft.
    private fun verifyStickerGrants(armedRequest: String? = null) {
        try {
            verifyStickers?.invoke()
        } catch (revoked: StickerSendFailure) {
            if (beforeFirstRequest(armedRequest)) throw revoked
            throw StickerSendFailure(revoked.message.orEmpty(), beforeFirstRequest = false)
        }
    }

    @Synchronized private fun beforeFirstRequest(armedRequest: String?) =
        requests.isEmpty() || (armedRequest != null && requests.singleOrNull() == armedRequest)

    private fun changedContext(armedRequest: String? = null) = ChangedChatContext(beforeFirstRequest(armedRequest))

    fun observeTerminal(outcome: Outcome): ChatTerminal? = seal(outcome, forHistory = true)

    fun ownerClosed(reply: Message) {
        observeTerminal(Outcome.INTERRUPTED)?.let { store.queueOwnerEnd(it, reply) }
    }

    @Synchronized private fun seal(outcome: Outcome, forHistory: Boolean): ChatTerminal? {
        if (historyOwnsTerminal == null && (!closed || forHistory)) {
            closed = true
            historyOwnsTerminal = forHistory
            if (requests.isNotEmpty()) terminal = ChatTerminal(thread, checkNotNull(instance), reply.sourceId, store.processId,
                requests.toList(), outcome, System.currentTimeMillis(), elapsed())
        }
        return terminal.takeIf { historyOwnsTerminal == forHistory }
    }

    @Synchronized fun close() { closed = true }

    @Synchronized private fun bindEditorInstance(current: String?): String? {
        check(!closed) { "Generation already ended" }
        // A new draft may first acquire its registry row when the initial history flush commits.
        if (instance == null) instance = current
        check(instance == current) { "Conversation instance changed" }
        return current
    }

    suspend fun beforeWrite(local: Boolean = false): String {
        val expected = withContext(Dispatchers.Main.immediate) {
            bindEditorInstance(store.editorInstance(thread))
            check(flush()) { "Chat could not be saved before dispatch" }
            checkNotNull(bindEditorInstance(store.editorInstance(thread))) { "Conversation is no longer available" }
        }
        val key = newId()
        withContext(Dispatchers.IO) {
            verifyStickerGrants()
            store.thread(thread) { db ->
                if (scope != null && !store.contextMatches(db, thread, expected, scope.start)) throw changedContext()
                check(db.threadInstance(thread) == expected) { "Conversation instance changed" }
                check(!db.hasGenerationEnd("source:" + reply.sourceId)) { "Generation already ended" }
                synchronized(this@ChatDispatch) {
                    check(!closed) { "Generation already ended" }
                    requests += key
                }
                val now = System.currentTimeMillis()
                inputs.forEach { db.publishSource(it.sourceId) }
                val gen = db.publishSource(reply.sourceId)
                db.execSQL("""INSERT INTO evt(eid,kind,turn,gen,parent,observed,origin,data,clock_run)
                    SELECT ?, 'REQUEST', turn, eid, eid, ?, 'CLIENT', ?, ? FROM evt WHERE eid=?""",
                    arrayOf<Any>(key, now, JSONObject().put("delivery", if (local) "local" else "unconfirmed").toString(), store.processId, gen))
                inputs.forEachIndexed { n, message -> db.execSQL("INSERT INTO chat_input_ref VALUES(?,?,?)",
                    arrayOf<Any>(key, n, message.sourceId)) }
            }
        }
        return key
    }

    suspend fun written(request: String, resultSlots: Set<Int> = emptySet()) =
        recordReceipt(request, FactKind.REQUEST_WRITTEN, "request-written:", resultSlots)

    suspend fun enqueued(request: String, resultSlots: Set<Int>) =
        recordReceipt(request, FactKind.REQUEST_ENQUEUED, "request-enqueued:", resultSlots)

    private suspend fun recordReceipt(request: String, kind: FactKind, prefix: String, resultSlots: Set<Int>) = withContext(Dispatchers.IO + NonCancellable) {
        require(resultSlots.all { it >= 0 })
        val expected = synchronized(this@ChatDispatch) { if (request in requests) instance else null } ?: return@withContext
        store.finishIfPresent(thread) { db ->
            if (db.threadInstance(thread) != expected) return@finishIfPresent
            val declaration = db.query("""SELECT r.data FROM evt r WHERE r.eid=? AND r.kind='REQUEST'
                AND r.parent=? AND r.gen=r.parent AND r.clock_run=? AND NOT EXISTS (
                    SELECT 1 FROM evt w WHERE w.kind IN ('REQUEST_WRITTEN','REQUEST_ENQUEUED') AND w.parent=r.eid)""",
                request, "source:" + reply.sourceId, store.processId).use {
                if (it.moveToFirst()) JSONObject(it.getString(0)).optString("delivery") else null
            }
            if (declaration != "unconfirmed") return@finishIfPresent
            // One sequence binds this observation to the results in that specific frame or body.
            val payload = JSONObject()
            if (resultSlots.isNotEmpty()) payload.put(TOOL_RESULT_SLOTS, JSONArray(resultSlots.sorted()))
            db.execSQL("""INSERT INTO evt(eid,kind,turn,gen,parent,observed,origin,data,clock_run,elapsed)
                SELECT ?, ?, turn, gen, eid, ?, 'CLIENT', ?, clock_run, ?
                FROM evt WHERE eid=?""", arrayOf<Any>(prefix + request, kind.name, System.currentTimeMillis(),
                payload.toString(), elapsed(), request))
        }
    }

    /** A tool continuation can reserve the next request only after this one has ended.
     * Do not seal the generation, and do not turn a late frame into a result for a retry. */
    suspend fun recordResponseEnd(request: String, end: ProviderResponseEnd) {
        currentCoroutineContext().ensureActive()
        val observed = System.currentTimeMillis()
        val time = elapsed()
        val gen = "source:" + reply.sourceId
        withContext(Dispatchers.IO) {
            val context = currentCoroutineContext()
            store.finishIfPresent(thread) { db ->
                context.ensureActive()
                val expected = synchronized(this@ChatDispatch) {
                    if (!closed && requests.lastOrNull() == request) instance else null
                } ?: return@finishIfPresent
                if (db.threadInstance(thread) != expected || db.hasGenerationEnd(gen)) return@finishIfPresent
                db.execSQL("""INSERT INTO evt(eid,kind,turn,gen,parent,subject,observed,origin,data,clock_run,elapsed)
                    SELECT ?, 'ENTITY_END', r.turn, r.gen, r.eid, ?, ?, 'PROVIDER', ?, r.clock_run, ?
                    FROM evt r JOIN chat_source s ON s.event=r.gen AND s.deleted=0
                    WHERE r.eid=? AND r.kind='REQUEST' AND r.parent=r.gen AND r.gen=? AND r.clock_run=?
                    AND EXISTS (SELECT 1 FROM evt w WHERE w.parent=r.eid AND w.kind IN ('REQUEST_WRITTEN','REQUEST_ENQUEUED'))
                    AND NOT EXISTS (SELECT 1 FROM evt e WHERE e.parent=r.eid AND e.kind='ENTITY_END')""",
                    arrayOf<Any?>("request-end:" + request, end.reason, observed,
                        JSONObject().put("outcome", end.result.format1Outcome.name).toString(), time, request, gen, store.processId))
            }
        }
    }

    suspend fun finish(outcome: Outcome?) {
        val end = outcome?.let { seal(it, forHistory = false) } ?: return
        withContext(NonCancellable + Dispatchers.IO) {
            store.finishIfPresent(thread, end::write)
        }
    }
}

/** Only revision-local slot numbers are portable. The call ID and wire answer stay in memory. */
internal const val TOOL_RESULT_SLOTS = "toolResultSlots"

internal fun JSONObject.writtenToolSlots(kind: FactKind): Set<Int> {
    if (!has(TOOL_RESULT_SLOTS)) {
        require(kind == FactKind.REQUEST_WRITTEN || kind == FactKind.REQUEST_ENQUEUED) { "Missing tool result slots" }
        return emptySet()
    }
    val slots = getJSONArray(TOOL_RESULT_SLOTS)
    require(slots.length() > 0)
    return buildSet {
        for (index in 0 until slots.length()) {
            val value = slots.get(index)
            val slot = (value as? Number)?.toString()?.toIntOrNull()
            require(slot != null && slot >= 0 && add(slot)) { "Invalid tool result slot" }
        }
    }
}

internal val chatProcessClock = newId()
private fun elapsed() = android.os.SystemClock.elapsedRealtime()

internal fun SQLiteDatabase.hasForkIndex(): Boolean =
    hasSharedForkIndex() ?: query("SELECT 1 FROM sqlite_master WHERE type='table' AND name='chat_fork_turn'").use { it.moveToFirst() }

internal fun SQLiteDatabase.reserveForkTurn(turn: String): Long {
    execSQL("INSERT OR IGNORE INTO chat_fork_turn(turn) VALUES(?)", arrayOf(turn))
    return query("SELECT number FROM chat_fork_turn WHERE turn=?", turn).use { check(it.moveToFirst()); it.getLong(0) }
}

private fun SQLiteDatabase.publishSource(source: String): String {
    val eid = "source:" + source
    query("SELECT deleted FROM chat_source WHERE source=?", source).use {
        if (it.moveToFirst()) { check(it.getInt(0) == 0); return eid }
    }
    val turn = query("SELECT turn_id FROM chat_revision WHERE source=?", source).use { check(it.moveToFirst()); it.getString(0) }
    val msg = readMessage(readJson("body:" + source))
    val forkedThread = hasForkIndex()
    val copied = forkedThread && query("SELECT 1 FROM chat_fork_source WHERE source=?", source).use { it.moveToFirst() }
    val root = turn.removePrefix("turn:")
    if (!query("SELECT 1 FROM evt WHERE eid=?", turn).use { it.moveToFirst() }) {
        val rootSource = query("SELECT source FROM chat_revision WHERE slot=? ORDER BY version LIMIT 1", root)
            .use { if (it.moveToFirst()) it.getString(0) else null }
        val copiedRoot = forkedThread && rootSource != null &&
            query("SELECT 1 FROM chat_fork_source WHERE source=?", rootSource).use { it.moveToFirst() }
        val stamp = if (copiedRoot) System.currentTimeMillis() else rootSource?.let { readMessage(readJson("body:" + it)).createdAt } ?: msg.createdAt
        val number = if (forkedThread) reserveForkTurn(turn) else null
        execSQL("""INSERT INTO evt(eid,kind,turn,ordinal,observed,origin,data)
            SELECT ?, 'TURN', ?, coalesce(?,max(ordinal)+1,1), ?, 'CLIENT','{}' FROM evt WHERE kind='TURN'""",
            arrayOf<Any?>(turn,turn,number,stamp))
    }
    val kind = if (msg.role == Role.User) "INPUT" else "GENERATION"
    execSQL("""INSERT INTO evt(eid,kind,turn,gen,parent,subject,observed,origin,data,clock_run,elapsed)
        VALUES(?,?,?,?,?,?,?,'CLIENT',?,?,?)""", arrayOf<Any?>(eid, kind, turn, if (msg.role == Role.Assistant) eid else null, turn,
        source, if (copied) System.currentTimeMillis() else msg.sourceCreatedAt,
        if (copied) JSONObject().put("localCopy", true).toString() else "{}",
        if (copied) null else chatProcessClock, if (copied) null else elapsed()))
    execSQL("INSERT INTO chat_source(source,event) VALUES(?,?)", arrayOf(source,eid))
    return eid
}

internal fun SQLiteDatabase.retireSource(source: String, at: Long) {
    val event = query("SELECT event FROM chat_source WHERE source=? AND deleted=0", source)
        .use { if (it.moveToFirst()) it.getString(0) else null } ?: return
    execSQL("UPDATE chat_source SET deleted=1 WHERE event=?", arrayOf(event))
    execSQL("UPDATE evt SET data=? WHERE eid=?", arrayOf(JSONObject().put("deleted",true).toString(),event))
    execSQL("""INSERT INTO evt(eid,kind,turn,gen,parent,subject,observed,origin,data)
        SELECT ?, 'VERSION_DELETED', turn, gen, eid, ?, ?, 'CLIENT','{}' FROM evt WHERE eid=?""",
        arrayOf<Any>("delete:" + source, source, at, event))
}
