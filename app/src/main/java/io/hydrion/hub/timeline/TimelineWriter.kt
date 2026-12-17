package io.hydrion.hub.timeline

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject
import io.hydrion.hub.timeline.FactKind.*
import io.hydrion.hub.timeline.TimelineFact as F

internal fun SQLiteDatabase.query(sql: String, vararg args: Any): Cursor =
    rawQuery(sql, args.map { it.toString() }.toTypedArray())
internal fun Cursor.string(column: String): String? = getString(getColumnIndexOrThrow(column))
internal fun Cursor.long(column: String): Long? = getColumnIndexOrThrow(column).let { if (isNull(it)) null else getLong(it) }
internal fun JSONObject.optional(key: String): String? = if (isNull(key)) null else getString(key)
internal fun json(vararg pairs: Pair<String, Any?>) = JSONObject().also { obj ->
    for ((key, value) in pairs) if (value != null) obj.put(key, value)
}

internal data class Stored(val head: EventHead, val subject: String?, val data: JSONObject)
private const val FIRST_RESPONSE = "firstObservedResponse"

private fun Cursor.head(data: JSONObject): EventHead {
    val kind = FactKind.valueOf(string("kind")!!)
    // Older deliveries put their dispatch in data only. Expose the same identity on both formats.
    val subject = string("subject") ?: if (kind == TOOL_DELIVERY) data.getString("dispatch") else null
    return EventHead(long("seq")!!, string("eid")!!, kind, string("turn")!!, string("gen"), string("parent"),
        long("ordinal"), long("observed")!!, Origin.valueOf(string("origin")!!), string("clock_run"),
        long("elapsed"), subject, data.optional("outcome"), data.optional("ended")?.toLong(), data.optional(FIRST_RESPONSE))
}
internal fun Cursor.head() = head(JSONObject(string("data")!!))
internal fun Cursor.stored(): Stored {
    val data = JSONObject(string("data")!!)
    val head = head(data)
    // Provenance belongs to the first observation; it is not part of logical replay equality.
    data.remove(FIRST_RESPONSE)
    return Stored(head, head.subject, data)
}
internal fun SQLiteDatabase.findEvent(id: String): Stored? =
    query("SELECT * FROM evt WHERE eid=coalesce((SELECT canonical FROM evt_alias WHERE alias=?),?)", id, id)
        .use { if (it.moveToFirst()) it.stored() else null }

/** A single SQLite write transaction. Immutable references are resolved inside this transaction. */
internal class TimelineWriter(private val db: SQLiteDatabase, private val dir: ThreadDirectory) {
    private val recent = android.util.LruCache<String, Stored>(96)
    private val revisions = mutableMapOf<String, TimelineSettings>()

    private fun event(id: String, vararg types: FactKind): Stored {
        val row = recent.get(id) ?: requireNotNull(db.findEvent(id)) { "Unknown event reference" }.also { recent.put(id, it) }
        require(types.isEmpty() || row.head.kind in types) { "Invalid reference kind" }
        return row
    }

    private fun settings(rev: String) = revisions.getOrPut(rev) { dir.settings(rev) }

    private fun storeText(text: String): String {
        val bytes = text.toByteArray()
        val hash = digest(bytes)
        if (db.query("SELECT 1 FROM text_body WHERE hash=?", hash).use { it.moveToFirst() }) return hash
        db.execSQL("INSERT INTO text_body VALUES(?)", arrayOf(hash))
        val chunk = 128 * 1024
        for (start in bytes.indices step chunk) {
            db.execSQL("INSERT INTO text_chunk VALUES(?,?,?)", arrayOf(hash, start / chunk,
                bytes.copyOfRange(start, minOf(start.toLong() + chunk, bytes.size.toLong()).toInt())))
        }
        return hash
    }

    private data class Fact(
        val kind: FactKind, val owner: Stored? = null, val subject: String? = null,
        val data: JSONObject = JSONObject(), val numbered: Boolean = false, val singleton: Boolean = false,
        val slices: List<JSONObject> = emptyList(), val sourceNumber: Long? = null,
    )

    private fun canonicalResponse(id: String): Stored {
        val link = event(id, RESPONSE)
        return db.query("SELECT * FROM evt WHERE kind='RESPONSE' AND gen=? AND subject=? ORDER BY seq LIMIT 1",
            link.head.generation!!, link.subject!!).use { it.moveToFirst(); it.stored() }
    }

    private fun dispatch(f: F.Dispatch): Fact {
        val req = event(f.request, REQUEST)
        require(event(f.attempt, ATTEMPT).head.generation == req.head.generation)
        val config = settings(f.settings)
        require(config.provider != null && config.model != null) { "Dispatch requires a bound route" }
        val inputs = f.inputs.map { input ->
            val row = event(input.event, INPUT, ITEM_END, TOOL_RESULT, OPAQUE, COMPACTION_APPLIED, ASSET, REQUEST_CONTEXT)
            if (row.head.kind == TOOL_RESULT) require(row.head.isConfirmedToolResult)
            if (row.head.kind == INPUT && row.data.getBoolean("steer") && row.head.generation != req.head.generation) {
                require(db.query("SELECT 1 FROM evt WHERE kind='STEER_APPLIED' AND parent=? LIMIT 1", row.head.id)
                    .use { it.moveToFirst() }) { "Unapplied steer belongs to its original generation" }
            }
            val value = if (input.text != null) {
                require(row.head.kind != OPAQUE && row.head.kind != ASSET)
                if (row.head.kind == COMPACTION_APPLIED) {
                    event(event(row.head.parent!!, COMPACTION_PRODUCED).data.getString("artifact"), ITEM_END)
                }
                json("event" to row.head.id, "text" to storeText(input.text))
            } else if (row.head.kind == ASSET) {
                json("event" to row.head.id, "asset" to row.data.getString("hash"))
            } else {
                val opaque = if (row.head.kind == COMPACTION_APPLIED)
                    event(event(row.head.parent!!, COMPACTION_PRODUCED).data.getString("artifact"), OPAQUE)
                    else event(input.event, OPAQUE)
                require(f.compatibilityContext != null && opaque.data.optional("context") == f.compatibilityContext &&
                    opaque.data.getString("model") == config.model && opaque.data.getString("provider") == config.provider)
                json("event" to row.head.id, "opaque" to opaque.data.getString("hash"))
            }
            value
        }
        val receipts = f.observedResults.map { id ->
            val result = event(id, TOOL_RESULT)
            require(result.head.isConfirmedToolResultFor(req.head.generation))
            result.head.id
        }
        val data = json("attempt" to f.attempt, "settings" to f.settings)
        if (receipts.isEmpty()) {
            data.put("inputDigest", digest(JSONArray(inputs).toString().toByteArray()))
            data.put("inputCount", inputs.size)
        } else {
            require(inputs.isEmpty() && receipts.distinct().size == receipts.size)
            data.put("observedResults", JSONArray(receipts))
        }
        f.compatibilityContext?.let { data.put("context", it) }
        return Fact(DISPATCH, req, data = data, numbered = true, slices = inputs)
    }

    private fun response(f: F.Response): Fact {
        checkId(f.providerResponseId)
        val send = event(f.dispatch, DISPATCH)
        val config = settings(send.data.getString("settings"))
        val key = JSONArray().put(config.provider).put(f.providerResponseId).toString()
        db.query("SELECT parent FROM evt WHERE kind='RESPONSE' AND gen=? AND subject=? LIMIT 1",
            send.head.generation!!, key).use {
            if (it.moveToFirst()) require(event(it.getString(0), DISPATCH).head.parent == send.head.parent) {
                "A provider response cannot be reassigned to a different logical request"
            }
        }
        return Fact(RESPONSE, send, key, numbered = true, singleton = true)
    }

    private fun containsInput(send: Stored, id: String): Boolean {
        return db.query("SELECT 1 FROM sent_ref WHERE dispatch=? AND event_id=? LIMIT 1",
            send.head.id, event(id).head.id).use { it.moveToFirst() }
    }

    private fun appliedSteer(inputId: String, send: Stored, response: Stored? = null): Fact {
        val input = event(inputId, INPUT)
        require(input.data.getBoolean("steer") && input.head.generation == send.head.generation)
        if (response == null) require(containsInput(send, input.head.id))
        // A provider acknowledgement may corroborate the dispatch after either one has been observed.
        db.query("SELECT data FROM evt WHERE kind='STEER_APPLIED' AND parent=?", input.head.id).use { rows ->
            while (rows.moveToNext()) {
                val previous = JSONObject(rows.getString(0))
                val previousSend = previous.optional("dispatch") ?:
                    event(previous.getString("response"), RESPONSE).head.parent!!
                require(event(previousSend, DISPATCH).head.parent == send.head.parent) { "Conflicting steer target" }
            }
        }
        val evidence = if (response == null) "dispatch" else "response"
        return Fact(STEER_APPLIED, input, evidence, json(evidence to (response?.head?.id ?: send.head.id)), singleton = true)
    }

    private fun terminal(outcome: Outcome, endedAt: Long?, origin: Origin): JSONObject {
        require(endedAt == null || endedAt >= 0)
        if (origin == Origin.RECOVERY) require(outcome == Outcome.INTERRUPTED && endedAt == null)
        return json("outcome" to outcome.name, "ended" to endedAt)
    }

    private fun describe(f: F, origin: Origin): Fact = when (f) {
        F.Turn -> Fact(TURN, numbered = true)
        is F.Generation -> Fact(GENERATION, event(f.turn, TURN), numbered = true)
        is F.GenerationSelected -> Fact(GENERATION_SELECTED, event(f.generation, GENERATION))
        is F.SettingsChanged -> {
            settings(f.revision)
            Fact(SETTINGS_CHANGED, event(f.turn, TURN), data = json("revision" to f.revision))
        }
        is F.Attempt -> Fact(ATTEMPT, event(f.generation, GENERATION), numbered = true)
        is F.Request -> Fact(REQUEST, event(f.generation, GENERATION), numbered = true)
        is F.EntityEnd -> {
            val row = event(f.entity, TURN, GENERATION, ATTEMPT, RESPONSE)
            val owner = if (row.head.kind == RESPONSE) canonicalResponse(f.entity) else row
            Fact(ENTITY_END, owner, origin.name, terminal(f.outcome, f.endedAtMs, origin), singleton = true)
        }
        is F.Input -> Fact(INPUT, event(f.generation, GENERATION),
            data = json("text" to storeText(f.text), "steer" to f.steer), numbered = true)
        is F.Asset -> {
            dir.verifyAsset(f.content)
            Fact(ASSET, event(f.input, INPUT), data = json("hash" to f.content.hash, "size" to f.content.size))
        }
        is F.RequestContext -> Fact(REQUEST_CONTEXT, event(f.request, REQUEST), f.type.name,
            json("text" to storeText(f.text)))
        is F.Dispatch -> dispatch(f)
        is F.Response -> response(f)
        is F.ItemBegin -> {
            checkId(f.itemId)
            val link = canonicalResponse(f.response)
            require(event(f.boundary, INPUT).head.generation == link.head.generation)
            Fact(ITEM_BEGIN, link, f.itemId, json("boundary" to f.boundary, "type" to f.type.name), numbered = true, singleton = true)
        }
        is F.ItemEnd -> {
            checkId(f.itemId)
            val data = terminal(f.outcome, f.endedAtMs, origin)
            f.visibleText?.let { data.put("text", storeText(it)) }
            Fact(ITEM_END, canonicalResponse(f.response), f.itemId, data, singleton = true)
        }
        is F.ToolProposed -> {
            checkId(f.callId); checkId(f.name)
            Fact(TOOL_PROPOSED, canonicalResponse(f.response), f.callId, json("name" to f.name), numbered = true, singleton = true)
        }
        is F.ToolExecution -> Fact(TOOL_EXECUTION, event(f.proposal, TOOL_PROPOSED), singleton = true)
        is F.ToolOutput -> {
            require(f.chunkNumber > 0 && f.text.isNotEmpty() && f.text.toByteArray().size <= 64 * 1024)
            val text = when (f.display) {
                OutputDisplay.REDACTED, OutputDisplay.TRUNCATED -> f.display.name
                else -> f.text
            }
            Fact(TOOL_OUTPUT, event(f.execution, TOOL_EXECUTION), f.chunkNumber.toString(),
                json("channel" to f.channel.name, "text" to storeText(text), "display" to f.display?.name), singleton = true, sourceNumber = f.chunkNumber)
        }
        is F.ToolResult -> {
            val subject = f.outcome.resultSubject(f.fullOutput != null || f.displayJson != null)
            Fact(TOOL_RESULT, event(f.execution, TOOL_EXECUTION),
                subject,
                json("outcome" to f.outcome.name, "text" to f.fullOutput?.let(::storeText)).apply {
                    f.displayJson?.let { put("display", storeText(it)) }
                }, singleton = true)
        }
        is F.ToolDelivery -> {
            val result = event(f.result, TOOL_RESULT)
            val send = event(f.dispatch, DISPATCH)
            val receipts = send.data.optJSONArray("observedResults")
            val delivery = toolDeliveryKey(result.head, send.head) { key ->
                val observed = receipts != null && (0 until receipts.length()).any { receipts.getString(it) == key.resultId }
                observed || containsInput(send, key.resultId)
            }
            Fact(TOOL_DELIVERY, result, delivery.dispatchId, json("dispatch" to delivery.dispatchId), singleton = true)
        }
        is F.SteerAccepted -> {
            val input = event(f.input, INPUT)
            require(input.data.getBoolean("steer"))
            Fact(STEER_ACCEPTED, input, singleton = true)
        }
        is F.SteerApplied -> appliedSteer(f.input, event(f.dispatch, DISPATCH))
        is F.SteerAppliedToResponse -> {
            require(origin == Origin.PROVIDER)
            val response = canonicalResponse(f.response)
            appliedSteer(f.input, event(response.head.parent!!, DISPATCH), response)
        }
        is F.Opaque -> {
            checkId(f.type)
            val response = canonicalResponse(f.response)
            val send = event(response.head.parent!!, DISPATCH)
            val config = settings(send.data.getString("settings"))
            val hash = digest(f.bytes)
            db.execSQL("INSERT OR IGNORE INTO provider_body VALUES(?,?)", arrayOf(hash, f.bytes))
            Fact(OPAQUE, response, data = json("hash" to hash, "type" to f.type, "provider" to config.provider,
                "model" to config.model, "context" to f.compatibilityContext))
        }
        is F.CompactionProduced -> {
            require(event(f.first).head.seq <= event(f.last).head.seq)
            val generation = event(f.generation, GENERATION)
            require(event(f.artifact, OPAQUE, ITEM_END).head.generation == generation.head.id)
            Fact(COMPACTION_PRODUCED, generation,
                data = json("first" to f.first, "last" to f.last, "artifact" to f.artifact))
        }
        is F.CompactionApplied -> Fact(COMPACTION_APPLIED, event(f.product, COMPACTION_PRODUCED))
        is F.CursorMoved -> {
            event(f.boundary, INPUT, ITEM_BEGIN, COMPACTION_APPLIED)
            Fact(CURSOR_MOVED, event(f.generation, GENERATION), f.boundary)
        }
    }

    fun append(observation: Observation): Long {
        val (id, value, observed, origin, remote, run, elapsed) = observation
        checkId(id)
        require(observed >= 0 && (run == null) == (elapsed == null) && (elapsed == null || elapsed >= 0))
        run?.let(::checkId)
        val fact = describe(value, origin)
        val owner = fact.owner?.head
        val turn = owner?.turn ?: id
        val gen = if (fact.kind == GENERATION) id else owner?.generation
        val encoded = fact.data.toString()
        if (remote != null) {
            checkId(remote)
            require(origin == Origin.PROVIDER && owner?.kind == RESPONSE)
        }
        val remoteId = remote?.let {
            db.query("SELECT canonical FROM delivery_key WHERE response=? AND source_key=?", owner!!.id, it)
                .use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
        }
        fun rememberDelivery(canonical: String) {
            if (remote != null && remoteId == null) db.execSQL("INSERT INTO delivery_key VALUES(?,?,?)",
                arrayOf(owner!!.id, remote, canonical))
        }
        fun reuse(row: Stored): Long {
            require(remoteId == null || remoteId == row.head.id) { "Conflicting source event identity" }
            require(row.head.kind == fact.kind && row.head.origin == origin && row.head.parent == owner?.id &&
                row.subject == fact.subject && row.data.toString() == encoded) { "Conflicting event identity" }
            rememberDelivery(row.head.id)
            if (id != row.head.id) db.execSQL("INSERT OR IGNORE INTO evt_alias VALUES(?,?)", arrayOf(id, row.head.id))
            return row.head.seq
        }
        db.findEvent(id)?.let { return reuse(it) }
        if (remoteId != null) return reuse(event(remoteId))
        if (fact.singleton) {
            val subjectMatch = when {
                // At most one legacy (NULL-subject) delivery exists per result.
                fact.kind == TOOL_DELIVERY -> "(subject=? OR subject IS NULL)"
                fact.subject == null -> "subject IS NULL"
                else -> "subject=?"
            }
            val originMatch = if (fact.kind == ITEM_END) " AND origin=?" else ""
            val args = mutableListOf(fact.kind.name, owner!!.id)
            fact.subject?.let(args::add)
            if (originMatch.isNotEmpty()) args.add(origin.name)
            db.query("SELECT * FROM evt WHERE kind=? AND parent=? AND $subjectMatch$originMatch",
                *args.toTypedArray()).use { rows ->
                while (rows.moveToNext()) {
                    val row = rows.stored()
                    if (row.subject == fact.subject) return reuse(row)
                }
            }
        }
        val number = if (fact.numbered) db.query("""SELECT ordinal FROM evt WHERE kind=? AND ifnull(parent,'')=?
            AND ordinal IS NOT NULL ORDER BY ordinal DESC LIMIT 1""", fact.kind.name, owner?.id.orEmpty()).use {
            if (it.moveToFirst()) it.getLong(0) + 1 else 1L
        } else fact.sourceNumber
        val binding = if (value is F.ResponseContent && origin == Origin.PROVIDER)
            event(value.response, RESPONSE).head.id else null
        val persisted = if (binding == null) encoded else JSONObject(encoded).put(FIRST_RESPONSE, binding).toString()
        db.execSQL("""INSERT INTO evt(eid, kind, turn, gen, parent, subject, ordinal, observed, origin, clock_run,
            elapsed, source_event, data) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)""", arrayOf<Any?>(id, fact.kind.name, turn, gen,
            owner?.id, fact.subject, number, observed, origin.name, run, elapsed, remote, persisted))
        val seq = db.query("SELECT seq FROM evt WHERE eid=?", id).use { check(it.moveToFirst()); it.getLong(0) }
        rememberDelivery(id)
        for ((pos, slice) in fact.slices.withIndex()) db.execSQL("INSERT INTO sent_ref VALUES(?,?,?,?,?,?)",
            arrayOf<Any?>(id, pos, slice.getString("event"), slice.optional("text"), slice.optional("opaque"), slice.optional("asset")))
        val head = EventHead(seq, id, fact.kind, turn, gen, owner?.id, number, observed, origin, run, elapsed, fact.subject,
            fact.data.optional("outcome"), fact.data.optional("ended")?.toLong(), binding)
        recent.put(id, Stored(head, fact.subject, fact.data))
        return seq
    }
}
