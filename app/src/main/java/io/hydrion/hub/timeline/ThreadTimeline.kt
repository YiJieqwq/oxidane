package io.hydrion.hub.timeline

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File

/** All projections are over immutable events. A captured sequence can be reused across pages
 * while another connection is streaming. Reads and writes are confined to the IO dispatcher. */
internal class ThreadTimeline private constructor(
    private val directory: ThreadDirectory,
    private val db: SQLiteDatabase,
) : Closeable {
    val threadId get() = directory.id
    val initialSettings get() = directory.initialSettings

    companion object {
        suspend fun create(parent: File, threadId: String, settings: TimelineSettings) = withContext(Dispatchers.IO) {
            connect(ThreadDirectory.create(parent, threadId, settings))
        }

        suspend fun open(directory: File, expectedThread: String? = null) = withContext(Dispatchers.IO) { connect(ThreadDirectory.read(directory, expectedThread)) }

        private fun connect(dir: ThreadDirectory): ThreadTimeline {
            val db = SQLiteDatabase.openDatabase(File(dir.root, "timeline.db").path, null,
                SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING)
            try {
                db.setForeignKeyConstraintsEnabled(true)
                dir.verifyDatabase(db)
                return ThreadTimeline(dir, db)
            } catch (error: Throwable) {
                db.close()
                throw error
            }
        }
    }

    override fun close() = db.close()
    suspend fun registerSettings(settings: TimelineSettings) = withContext(Dispatchers.IO) { directory.register(settings) }

    suspend fun registerAsset(input: java.io.InputStream): AppAsset = withContext(Dispatchers.IO) { directory.registerAsset(input) }

    /** Flushes a batch atomically. Retrying identical facts returns their canonical sequences. */
    suspend fun append(batch: Iterable<Observation>): List<Long> = withContext(Dispatchers.IO) {
        db.beginTransactionNonExclusive()
        try {
            val writer = TimelineWriter(db, directory)
            val sequences = batch.map(writer::append)
            db.setTransactionSuccessful()
            sequences
        } finally {
            db.endTransaction()
        }
    }

    private suspend fun captureTransaction(block: SQLiteDatabase.() -> Unit) = withContext(Dispatchers.IO) {
        db.beginTransactionNonExclusive()
        try { db.block(); db.setTransactionSuccessful() } finally { db.endTransaction() }
    }

    suspend fun beginCapture(turn: String, process: PlainChatProcess, facts: List<Observation>) = captureTransaction {
        installCaptureJournal()
        recoverDeadCaptures(directory, process)
        val writer = TimelineWriter(this, directory)
        facts.forEach(writer::append)
        execSQL("INSERT INTO capture_owner VALUES(?,?,?)", arrayOf<Any>(turn, process.pid, process.incarnation))
    }

    suspend fun checkpoint(turn: String, last: Map<String, String>, text: Map<String, String>) = captureTransaction {
        for ((item, value) in text) stageText(turn, item, last[item], value)
    }

    suspend fun finishCapture(turn: String, facts: List<Observation>) = captureTransaction {
        val writer = TimelineWriter(this, directory)
        facts.forEach(writer::append)
        delete("capture_owner", "turn=?", arrayOf(turn))
    }

    suspend fun recoverCaptures(process: PlainChatProcess) = captureTransaction { recoverDeadCaptures(directory, process) }

    suspend fun watermark(): Long = withContext(Dispatchers.IO) {
        db.query("SELECT ifnull(max(seq),0) FROM evt").use { it.moveToFirst(); it.getLong(0) }
    }

    suspend fun turns(at: Long, beforeSeq: Long = Long.MAX_VALUE, limit: Int = 32): List<EventHead> =
        withContext(Dispatchers.IO) { db.olderTurns(at, beforeSeq, limit) }

    suspend fun events(turn: String, at: Long, after: Long = 0, limit: Int = 64): List<EventHead> =
        withContext(Dispatchers.IO) {
            require(limit in 1..128)
            db.query("SELECT * FROM evt WHERE turn=? AND seq>? AND seq<=? ORDER BY seq LIMIT ?",
                turn, after, at, limit).use { it.mapRows(Cursor::head) }
        }

    private fun text(hash: String?): String? = hash?.let {
        val out = ByteArrayOutputStream()
        db.query("SELECT bytes FROM text_chunk WHERE hash=? ORDER BY part", it).use { rows ->
            while (rows.moveToNext()) out.write(rows.getBlob(0))
        }
        out.toString(Charsets.UTF_8.name())
    }

    /** The input event is the message boundary. No additional message identity is allocated.
     * Terminal observations can arrive before their begin, or after an inferred interruption. */
    suspend fun chat(generation: String, at: Long, after: Long = 0, limit: Int = 32): List<ChatPart> =
        withContext(Dispatchers.IO) {
            require(limit in 1..128)
            db.query(CHAT_PAGE_SQL, generation, after, at, limit).use { rows ->
                rows.mapRows { cursor ->
                    val row = cursor.stored()
                    if (row.head.kind == FactKind.INPUT) {
                        ChatPart(row.head.seq, row.head.id, true, ItemType.TEXT, text(row.data.getString("text")),
                            null, null, null)
                    } else {
                        val end = db.query("""SELECT * FROM evt WHERE kind='ITEM_END' AND parent=? AND subject=?
                            AND seq<=? ORDER BY CASE origin WHEN 'PROVIDER' THEN 0 WHEN 'CLIENT' THEN 1 ELSE 2 END, seq DESC
                            LIMIT 1""", row.head.parent!!, row.subject!!, at).use { if (it.moveToFirst()) it.stored() else null }
                        ChatPart(row.head.seq, row.data.getString("boundary"), false,
                            ItemType.valueOf(row.data.getString("type")), text(end?.data?.optional("text")),
                            end?.data?.getString("outcome")?.let(Outcome::valueOf),
                            end?.data?.optional("ended")?.toLong(), end?.head?.origin)
                    }
                }
            }
        }

    /** Link actual sent text only to an identified source. Never import an unknown legacy generation. */
    suspend fun sentTextReference(ownerId: String, user: Boolean, text: String, stopped: Boolean): String? = withContext(Dispatchers.IO) {
        val hash = digest(text.toByteArray())
        if (user) {
            val row = db.findEvent(ownerId)
            row?.head?.id?.takeIf { row.head.kind == FactKind.INPUT && row.data.optional("text") == hash }
        } else {
            db.query("SELECT * FROM evt WHERE gen=? AND kind='ITEM_END' ORDER BY seq LIMIT 2", ownerId).use { rows ->
                if (!rows.moveToFirst()) return@use null
                val row = rows.stored()
                if (rows.moveToNext()) return@use null
                val recorded = row.data.optional("text")
                if (recorded == hash) return@use row.head.id
                // The two stores checkpoint independently. Freeze the actual sent slice under its
                // known, recovered item without changing that item or importing edited history.
                if (!stopped || row.head.origin != Origin.RECOVERY) return@use null
                val prefix = this@ThreadTimeline.text(recorded)
                row.head.id.takeIf { prefix == null || text.startsWith(prefix) || prefix.startsWith(text) }
            }
        }
    }

    private fun known(id: String, kind: FactKind, at: Long) =
        db.findEvent(id)?.takeIf { it.head.kind == kind && it.head.seq <= at }

    suspend fun steer(inputId: String, at: Long): SteerState? = withContext(Dispatchers.IO) {
        val input = known(inputId, FactKind.INPUT, at) ?: return@withContext null
        if (!input.data.getBoolean("steer")) return@withContext null
        var accepted = false
        var applied: String? = null
        var response: String? = null
        db.query("SELECT kind,data FROM evt WHERE parent=? AND kind IN ('STEER_ACCEPTED','STEER_APPLIED') AND seq<=?",
            input.head.id, at).use {
            while (it.moveToNext()) {
                if (it.getString(0) == "STEER_ACCEPTED") accepted = true
                else {
                    val data = JSONObject(it.getString(1))
                    data.optional("dispatch")?.let { target -> applied = target }
                    data.optional("response")?.let { target -> response = target }
                }
            }
        }
        SteerState(true, accepted, applied, response)
    }

    suspend fun tool(proposal: String, at: Long): ToolState? = withContext(Dispatchers.IO) {
        val p = known(proposal, FactKind.TOOL_PROPOSED, at) ?: return@withContext null
        val (execution, result, deliveries) = db.toolObservations(p.head.id, at)
        ToolState(p.head.id, p.data.getString("name"), execution?.head?.id,
            result?.data?.getString("outcome")?.let(ToolOutcome::valueOf), text(result?.data?.optional("text")), deliveries)
    }

    private fun readChunk(row: Cursor): OutputChunk {
        val data = JSONObject(row.string("data")!!)
        return OutputChunk(row.long("ordinal")!!, OutputChannel.valueOf(data.getString("channel")),
            text(data.getString("text"))!!, data.optional("display")?.let(OutputDisplay::valueOf))
    }

    /** A running view tails commit sequence and places each chunk at its source number.
     * A late chunk can therefore be inserted before a chunk already on screen. */
    suspend fun outputChanges(execution: String, afterSeq: Long, at: Long, limit: Int = 16): List<CommittedOutput> =
        withContext(Dispatchers.IO) {
            require(limit in 1..128)
            val run = known(execution, FactKind.TOOL_EXECUTION, at) ?: return@withContext emptyList()
            db.query("""SELECT seq,ordinal,data FROM evt WHERE kind='TOOL_OUTPUT' AND parent=?
                AND seq>? AND seq<=? ORDER BY seq LIMIT ?""", run.head.id, afterSeq, at, limit).use { rows ->
                rows.mapRows { CommittedOutput(it.long("seq")!!, readChunk(it)) }
            }
        }

    suspend fun output(execution: String, at: Long, afterNumber: Long = 0, limit: Int = 16): RecordedToolOutput? =
        withContext(Dispatchers.IO) {
            require(limit in 1..128)
            val run = known(execution, FactKind.TOOL_EXECUTION, at) ?: return@withContext null
            val chunks = db.query("""SELECT ordinal,data FROM evt WHERE kind='TOOL_OUTPUT'
                AND ifnull(parent,'')=? AND ordinal>? AND seq<=? ORDER BY ordinal LIMIT ?""",
                run.head.id, afterNumber, at, limit).use { rows -> rows.mapRows(::readChunk) }
            val final = db.query("""SELECT data FROM evt WHERE kind='TOOL_RESULT' AND parent=? AND subject='confirmed'
                AND seq<=? LIMIT 1""", run.head.id, at).use { if (it.moveToFirst()) JSONObject(it.getString(0)) else null }
            recordedToolOutput(chunks, final?.getString("outcome")?.let(ToolOutcome::valueOf),
                final?.optional("text") != null)
        }

    suspend fun dispatch(id: String, at: Long): FrozenDispatch? = withContext(Dispatchers.IO) {
        val row = known(id, FactKind.DISPATCH, at) ?: return@withContext null
        val receipts = row.data.optJSONArray("observedResults")
        FrozenDispatch(row.head.parent!!, row.data.getString("attempt"), row.data.getString("settings"),
            if (receipts == null) row.data.getInt("inputCount") else null,
            receipts?.let { ids -> List(ids.length()) { ids.getString(it) } }.orEmpty())
    }

    suspend fun inputs(dispatch: String, at: Long, afterPosition: Int = -1, limit: Int = 32): List<FrozenInput> =
        withContext(Dispatchers.IO) {
            require(limit in 1..128)
            val row = known(dispatch, FactKind.DISPATCH, at) ?: return@withContext emptyList()
            db.query("""SELECT pos,event_id,text_hash,opaque_hash,asset_hash FROM sent_ref WHERE dispatch=? AND pos>?
                ORDER BY pos LIMIT ?""", row.head.id, afterPosition, limit).use { cursor ->
                cursor.mapRows { FrozenInput(it.getInt(0), it.getString(1), text(it.getString(2)), it.getString(3), it.getString(4)) }
            }
        }

    suspend fun selectedGeneration(turn: String, at: Long): String? = withContext(Dispatchers.IO) {
        db.query("""SELECT gen FROM evt WHERE turn=? AND kind IN ('GENERATION','GENERATION_SELECTED')
            AND seq<=? ORDER BY seq DESC LIMIT 1""", turn, at).use { if (it.moveToFirst()) it.getString(0) else null }
    }

    suspend fun context(generation: String, at: Long): ContextSelection = withContext(Dispatchers.IO) {
        fun latest(kind: FactKind): Stored? = db.query(
            "SELECT * FROM evt WHERE gen=? AND kind=? AND seq<=? ORDER BY seq DESC LIMIT 1", generation, kind.name, at)
            .use { if (it.moveToFirst()) it.stored() else null }
        ContextSelection(latest(FactKind.CURSOR_MOVED)?.subject, latest(FactKind.COMPACTION_APPLIED)?.head?.parent)
    }

    suspend fun settingsAt(at: Long): TimelineSettings = withContext(Dispatchers.IO) {
        val rev = db.query("SELECT data FROM evt WHERE kind='SETTINGS_CHANGED' AND seq<=? ORDER BY seq DESC LIMIT 1", at)
            .use { if (it.moveToFirst()) JSONObject(it.getString(0)).getString("revision") else initialSettings }
        directory.settings(rev)
    }
}

private inline fun <T> Cursor.mapRows(read: (Cursor) -> T): List<T> = buildList {
    while (moveToNext()) add(read(this@mapRows))
}

internal fun SQLiteDatabase.olderTurns(at: Long, beforeSeq: Long, limit: Int): List<EventHead> {
    require(limit in 1..128)
    // Event sequences start at one. Check before subtracting so even Long.MIN_VALUE is an empty page.
    if (at < 1 || beforeSeq <= 1) return emptyList()
    val upper = minOf(at, beforeSeq - 1)
    return turnHeads(TURN_PAGE_SQL, upper, limit)
}

internal fun SQLiteDatabase.turnHeads(sql: String, vararg args: Any): List<EventHead> =
    query(sql, *args).use { it.mapRows(Cursor::head) }

internal const val TURN_PAGE_SQL =
    "SELECT * FROM evt WHERE kind='TURN' AND seq<=? ORDER BY seq DESC LIMIT ?"
internal const val CHAT_PAGE_SQL =
    "SELECT * FROM evt WHERE gen=? AND kind IN ('INPUT','ITEM_BEGIN') AND seq>? AND seq<=? ORDER BY seq LIMIT ?"

/** Metadata for one call at one read horizon. No output or protocol payload is materialized. */
internal data class ToolObservations(val execution: Stored?, val result: Stored?, val deliveries: List<String>)

internal fun SQLiteDatabase.toolObservations(proposal: String, at: Long): ToolObservations {
    val execution = query("SELECT * FROM evt WHERE kind='TOOL_EXECUTION' AND parent=? AND seq<=? LIMIT 1",
        proposal, at).use { if (it.moveToFirst()) it.stored() else null }
    val result = execution?.let {
        query("""SELECT * FROM evt WHERE kind='TOOL_RESULT' AND parent=? AND seq<=?
            ORDER BY CASE subject WHEN 'confirmed' THEN 0 ELSE 1 END LIMIT 1""", it.head.id, at).use { rows ->
            if (rows.moveToFirst()) rows.stored() else null
        }
    }
    val deliveries = result?.let {
        query("SELECT data FROM evt WHERE kind='TOOL_DELIVERY' AND parent=? AND seq<=? ORDER BY seq", it.head.id, at)
            .use { rows -> rows.mapRows { c -> JSONObject(c.getString(0)).getString("dispatch") } }
    }.orEmpty()
    return ToolObservations(execution, result, deliveries)
}
