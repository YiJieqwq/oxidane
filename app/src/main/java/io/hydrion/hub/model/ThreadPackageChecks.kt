package io.hydrion.hub.model

import android.database.sqlite.SQLiteDatabase
import io.hydrion.hub.timeline.*
import io.hydrion.hub.timeline.FactKind.*
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.security.MessageDigest
import org.json.JSONObject

internal data class PackageReferences(val settings: Set<String>, val assets: Set<String>)

private val hashPattern = Regex("[a-f0-9]{64}")
private fun validHash(value: String) = value.also { require(hashPattern.matches(it)) }
private fun SQLiteDatabase.none(sql: String) {
    require(!query(sql).use { it.moveToFirst() }) { "Inconsistent thread records" }
}

private val packageKeys = mapOf(
    GENERATION to setOf("localCopy","deleted"), INPUT to setOf("localCopy","deleted","text","steer"),
    REQUEST to setOf("delivery"), REQUEST_ENQUEUED to setOf(TOOL_RESULT_SLOTS),
    REQUEST_WRITTEN to setOf(TOOL_RESULT_SLOTS), TOOL_RESULTS_WRITTEN to setOf(TOOL_RESULT_SLOTS),
    ASSET to setOf("hash","size"), REQUEST_CONTEXT to setOf("text"),
    DISPATCH to setOf("attempt","settings","inputDigest","inputCount","observedResults","context"),
    ITEM_BEGIN to setOf("boundary","type","firstObservedResponse"),
    ITEM_END to setOf("outcome","ended","text","firstObservedResponse"),
    TOOL_PROPOSED to setOf("name","firstObservedResponse"),
    TOOL_OUTPUT to setOf("channel","text","display"), TOOL_RESULT to setOf("outcome","text","display"),
    TOOL_DELIVERY to setOf("dispatch"), ENTITY_END to setOf("outcome","ended"),
    SETTINGS_CHANGED to setOf("revision"), STEER_APPLIED to setOf("dispatch","response"),
    OPAQUE to setOf("hash","type","provider","model","context","firstObservedResponse"),
    COMPACTION_PRODUCED to setOf("first","last","artifact")
)

/**
 * Project byte ownership before deduplicating digests. Historical ASSET facts and frozen input
 * references survive deletion, but neither grants access to bytes belonging only to a tombstone.
 * A frozen asset slice always names the ASSET event it copied (TimelineWriter.dispatch).
 */
internal fun SQLiteDatabase.effectiveTimelineAssets(): Map<String, Long> {
    fun asset(data: String): AppAsset {
        val record = packageJson(data.toByteArray())
        val size = (record.get("size") as? Number)?.toString()?.toLongOrNull()
        require(size != null && size >= 0)
        return AppAsset(validHash(record.get("hash") as String), size)
    }
    val live = mutableMapOf<String, Long>()
    fun retain(content: AppAsset) {
        val previousSize = live.put(content.hash, content.size)
        require(previousSize == null || previousSize == content.size) { "Conflicting observed asset sizes" }
    }
    query("""SELECT e.data, NOT EXISTS (SELECT 1 FROM chat_source d WHERE d.deleted=1
        AND d.event IN (e.parent,e.gen)),
        owner.kind IS 'INPUT' AND owner.turn=e.turn AND owner.gen IS e.gen
        FROM evt e LEFT JOIN evt owner ON owner.eid=e.parent WHERE e.kind='ASSET'""").use { rows ->
        while (rows.moveToNext()) {
            require(rows.getInt(2) == 1) { "Invalid asset owner" }
            val content = asset(rows.getString(0))
            if (rows.getInt(1) != 0) retain(content)
        }
    }
    // The source event was inspected above, so a live dispatch can never promote a retired
    // source. Conversely, retiring one dispatch cannot erase another owner's live asset.
    query("""SELECT r.asset_hash,item.kind,item.data,send.kind FROM sent_ref r
        LEFT JOIN evt item ON item.eid=r.event_id LEFT JOIN evt send ON send.eid=r.dispatch
        WHERE r.asset_hash IS NOT NULL""").use { rows ->
        while (rows.moveToNext()) {
            require(rows.getString(1) == "ASSET" && rows.getString(3) == "DISPATCH" &&
                rows.getString(0) == asset(rows.getString(2)).hash) { "Invalid frozen asset reference" }
        }
    }
    return live
}

internal fun packageReferences(db: SQLiteDatabase, dir: ThreadDirectory): PackageReferences {
    db.none("PRAGMA foreign_key_check")
    db.none("""SELECT 1 FROM evt e LEFT JOIN evt t ON t.eid=e.turn LEFT JOIN evt g ON g.eid=e.gen
        WHERE e.seq<1 OR e.observed<0 OR e.elapsed<0 OR e.ordinal<1 OR t.kind IS NOT 'TURN' OR
        (e.gen IS NOT NULL AND (g.kind IS NOT 'GENERATION' OR g.turn<>e.turn)) LIMIT 1""")
    db.none("""SELECT 1 FROM evt e JOIN evt p ON p.eid=e.parent WHERE
        e.turn<>p.turn OR e.seq<=p.seq LIMIT 1""")
    // Asset ownership follows INPUT up to its generation or directly to a chat turn.
    // Validate both writer shapes before using this ancestry to select portable bytes.
    db.none("""SELECT 1 FROM evt WHERE
        (kind='TURN' AND (turn IS NOT eid OR parent IS NOT NULL OR gen IS NOT NULL)) OR
        (kind='GENERATION' AND (parent IS NOT turn OR gen IS NOT eid)) LIMIT 1""")
    db.none("""SELECT 1 FROM evt i LEFT JOIN evt p ON p.eid=i.parent
        LEFT JOIN chat_source s ON s.event=i.eid WHERE i.kind='INPUT' AND NOT (
            (p.kind IS 'GENERATION' AND i.gen IS p.eid AND p.turn IS i.turn) OR
            (p.kind IS 'TURN' AND i.parent IS i.turn AND i.gen IS NULL AND s.event IS NOT NULL)
        ) LIMIT 1""")
    db.none("""SELECT 1 FROM chat_source s JOIN evt e ON e.eid=s.event LEFT JOIN chat_revision r ON r.source=s.source
        WHERE s.deleted NOT IN (0,1) OR e.kind NOT IN ('INPUT','GENERATION') OR e.subject IS NOT s.source OR
        (s.deleted=0 AND r.source IS NULL) OR (s.deleted=1 AND r.source IS NOT NULL) OR
        (s.deleted=1)<>(EXISTS(SELECT 1 FROM evt d WHERE d.kind='VERSION_DELETED' AND d.parent=e.eid AND d.subject=s.source)) LIMIT 1""")
    db.none("""SELECT 1 FROM evt e LEFT JOIN chat_source s ON s.event=e.parent AND s.deleted=1
        WHERE e.kind='VERSION_DELETED' AND (s.source IS NULL OR e.subject IS NOT s.source) LIMIT 1""")
    db.none("""SELECT 1 FROM evt WHERE kind='VERSION_DELETED' GROUP BY parent HAVING count(*)<>1 LIMIT 1""")
    db.none("""SELECT 1 FROM sent_ref r JOIN evt e ON e.eid=r.dispatch JOIN evt input ON input.eid=r.event_id
        LEFT JOIN chat_source s ON s.event=input.eid LEFT JOIN chat_source g ON g.event=input.gen
        WHERE e.kind<>'DISPATCH' OR r.pos<0 OR (r.asset_hash IS NULL AND (s.deleted=1 OR g.deleted=1)) LIMIT 1""")
    db.none("""SELECT 1 FROM chat_input_ref r JOIN evt e ON e.eid=r.request
        WHERE e.kind<>'REQUEST' OR r.position<0 LIMIT 1""")
    db.none("""SELECT 1 FROM evt w LEFT JOIN evt r ON r.eid=w.parent LEFT JOIN chat_source s ON s.event=w.gen
        WHERE w.kind IN ('REQUEST_WRITTEN','TOOL_RESULTS_WRITTEN','REQUEST_ENQUEUED') AND
        (w.origin<>'CLIENT' OR w.subject IS NOT NULL OR w.source_event IS NOT NULL OR w.ordinal IS NOT NULL OR
         r.kind IS NOT 'REQUEST' OR r.origin<>'CLIENT' OR s.source IS NULL OR
         w.gen IS NOT r.gen OR r.parent IS NOT w.gen OR r.clock_run IS NULL OR r.clock_run IS NOT w.clock_run)
        LIMIT 1""")
    // Only a receipt on this exact local request may precede its provider terminal.
    // Generation/turn/response terminals in older packages have other parents.
    db.query("""SELECT e.*, r.gen AS request_gen, r.clock_run AS request_clock, w.seq AS receipt_seq
        FROM evt e JOIN evt r ON r.eid=e.parent AND r.kind='REQUEST'
        LEFT JOIN evt w ON w.parent=r.eid AND w.kind IN ('REQUEST_WRITTEN','REQUEST_ENQUEUED')
        WHERE e.kind='ENTITY_END'""").use { rows ->
        val closed = mutableSetOf<String>()
        while (rows.moveToNext()) {
            val end = rows.head()
            require(closed.add(requireNotNull(end.parent)) && end.generation == rows.string("request_gen") &&
                end.clockRun == rows.string("request_clock") && requireNotNull(rows.long("receipt_seq")) < end.seq &&
                end.number == null && rows.string("source_event") == null)
            ProviderResponseEnd.recorded(end)
        }
    }
    db.none("""SELECT 1 FROM chat_revision GROUP BY position HAVING min(position)<0 OR count(DISTINCT slot)<>1 OR
        count(DISTINCT turn_id)<>1 OR sum(selected)<>1 OR min(selected)<0 OR max(selected)>1 OR
        min(version)<>0 OR max(version)<>count(*)-1 OR count(DISTINCT version)<>count(*) LIMIT 1""")
    db.none("SELECT 1 FROM chat_revision GROUP BY slot HAVING count(DISTINCT position)<>1 LIMIT 1")
    db.none("""SELECT 1 FROM (SELECT min(position) AS lo, max(position) AS hi, count(DISTINCT position) AS n
        FROM chat_revision) WHERE n>0 AND (lo<>0 OR hi<>n-1)""")

    val settings = linkedSetOf(dir.initialSettings)
    val timelineAssets = db.effectiveTimelineAssets()
    for ((hash, size) in timelineAssets) {
        val file = File(dir.root,"assets/$hash")
        require(Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) && file.length() == size) { "Missing or invalid live asset" }
    }
    val assets = timelineAssets.keys + referencedThreadMedia(db, dir.id)
    val text = mutableSetOf<String>()
    val providers = mutableSetOf<String>()
    val ids = mutableSetOf<String>()
    val refs = mutableSetOf<String>()
    val opaqueTypes = setOf("reasoning","reasoning_item","compaction","compaction_item","signature","thinking_signature")
    val deleted = db.query("SELECT event FROM chat_source WHERE deleted=1").use { rows ->
        buildSet { while (rows.moveToNext()) add(rows.getString(0)) }
    }
    fun numbers(data: JSONObject, key: String) {
        if (data.has(key)) require((data.get(key) as? Number)?.toString()?.toLongOrNull()?.let { it >= 0 } == true)
    }
    // Slot numbers name receipts on this exact source. A tombstone retains the reference, never the answer.
    val confirmedSlots = mutableMapOf<String, Set<Int>>()
    val receiptKinds = db.query("SELECT parent,kind FROM evt WHERE kind IN ('REQUEST_WRITTEN','TOOL_RESULTS_WRITTEN','REQUEST_ENQUEUED')").use { rows ->
        buildMap {
            while (rows.moveToNext()) require(put(rows.getString(0), FactKind.valueOf(rows.getString(1))) == null) {
                "A request may have only one transport receipt"
            }
        }
    }
    db.query("SELECT eid,kind,origin,data,gen FROM evt ORDER BY seq").use { rows ->
        while (rows.moveToNext()) {
            val id = rows.getString(0).also(::checkId)
            ids.add(id)
            val kind = FactKind.valueOf(rows.getString(1))
            Origin.valueOf(rows.getString(2))
            val data = packageJson(rows.getString(3).toByteArray())
            require(data.keys().asSequence().all { it in packageKeys[kind].orEmpty() })
            require((id in deleted) == data.has("deleted"))
            if (id in deleted) require(data.length() == 1 && data.get("deleted") == true)
            if (!rows.isNull(4) && rows.getString(4) in deleted && kind in setOf(ITEM_END, OPAQUE)) {
                require(!data.has("text") && !data.has("hash")) { "Deleted generation has a retained content reference" }
            }
            for (key in listOf("localCopy","steer")) if (data.has(key)) require(data.get(key) is Boolean)
            for (key in listOf("ended","size","inputCount")) numbers(data, key)
            for (key in listOf("attempt","dispatch","response","boundary","firstObservedResponse","first","last","artifact")) {
                if (data.has(key)) refs.add((data.get(key) as String).also(::checkId))
            }
            if (data.has("observedResults")) {
                val list = data.getJSONArray("observedResults")
                for (i in 0 until list.length()) refs.add((list.get(i) as String).also(::checkId))
            }
            if (data.has("context")) checkId(data.get("context") as String)
            if (data.has("text")) text.add(validHash(data.get("text") as String))
            if (data.has("inputDigest")) validHash(data.get("inputDigest") as String)
            when (kind) {
                DISPATCH -> settings.add(validHash(data.getString("settings")))
                SETTINGS_CHANGED -> settings.add(validHash(data.getString("revision")))
                OPAQUE -> {
                    require(data.get("type") in opaqueTypes)
                    checkId(data.get("provider") as String)
                    checkId(data.get("model") as String)
                    providers.add(validHash(data.getString("hash")))
                }
                TOOL_RESULT -> {
                    ToolOutcome.valueOf(data.getString("outcome"))
                    if (data.has("display")) text.add(validHash(data.getString("display")))
                }
                TOOL_OUTPUT -> {
                    OutputChannel.valueOf(data.getString("channel"))
                    if (data.has("display")) OutputDisplay.valueOf(data.getString("display"))
                }
                ENTITY_END, ITEM_END -> Outcome.valueOf(data.getString("outcome"))
                ITEM_BEGIN -> ItemType.valueOf(data.getString("type"))
                REQUEST -> {
                    val delivery = data.opt("delivery")
                    if (data.has("delivery")) require(delivery in setOf("written","unconfirmed","local"))
                    when (receiptKinds[id]) {
                        REQUEST_WRITTEN, REQUEST_ENQUEUED -> require(delivery == "unconfirmed")
                        TOOL_RESULTS_WRITTEN -> require(delivery == "written")
                        else -> Unit
                    }
                }
                REQUEST_WRITTEN, TOOL_RESULTS_WRITTEN, REQUEST_ENQUEUED -> {
                    val slots = data.writtenToolSlots(kind)
                    val generation = requireNotNull(rows.getString(4))
                    if (slots.isNotEmpty() && generation !in deleted) {
                        val confirmed = confirmedSlots.getOrPut(generation) {
                            val source = db.query("SELECT source FROM chat_source WHERE event=? AND deleted=0", generation).use {
                                require(it.moveToFirst())
                                it.getString(0)
                            }
                            readMessage(db.readJson("body:" + source)).toolCalls
                                .groupBy { it.slot }.values.mapNotNull { calls ->
                                    calls.singleOrNull()?.takeIf { it.delivery != null && it.state.hasConfirmedResult }?.slot
                                }.toSet()
                        }
                        require(confirmed.containsAll(slots)) { "Tool receipt does not belong to this generation" }
                    }
                }
                TOOL_PROPOSED -> checkId(data.get("name") as String)
                else -> Unit
            }
        }
    }
    db.query("SELECT alias FROM evt_alias").use { rows ->
        while (rows.moveToNext()) require(ids.add(rows.getString(0).also(::checkId)))
    }
    require(ids.containsAll(refs)) { "Dangling event reference" }
    db.query("SELECT DISTINCT text_hash FROM sent_ref WHERE text_hash IS NOT NULL").use { rows ->
        while (rows.moveToNext()) text.add(validHash(rows.getString(0)))
    }
    db.query("SELECT DISTINCT opaque_hash FROM sent_ref WHERE opaque_hash IS NOT NULL").use { rows ->
        while (rows.moveToNext()) require(rows.getString(0) in providers)
    }
    db.query("SELECT hash,body FROM provider_body").use { rows ->
        while (rows.moveToNext()) {
            require(providers.remove(rows.getString(0)) && digest(rows.getBlob(1)) == rows.getString(0))
        }
    }
    require(providers.isEmpty())
    db.query("""SELECT b.hash,c.part,c.bytes FROM text_body b LEFT JOIN text_chunk c ON b.hash=c.hash
        ORDER BY b.hash,c.part""").use { rows ->
        var prior: String? = null
        var part = 0
        val sha = MessageDigest.getInstance("SHA-256")
        fun finish() { prior?.let { require(text.remove(it) && sha.digest().packageHex() == it) } }
        while (rows.moveToNext()) {
            val hash = rows.getString(0)
            if (prior != hash) { finish(); prior = hash; part = 0 }
            if (!rows.isNull(1)) { require(rows.getInt(1) == part++); sha.update(rows.getBlob(2)) }
        }
        finish()
    }
    require(text.isEmpty())
    for (revision in settings) {
        val file = File(dir.root, "settings/${validHash(revision)}.json")
        require(Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) && file.length() in 1..8192)
        val json = packageJson(file.readBytes())
        require(json.keys().asSequence().all { it in setOf("assistant","provider","model") && json.get(it) is String })
        val value = dir.settings(revision)
        listOfNotNull(value.assistant,value.provider,value.model).forEach(::checkId)
    }
    return PackageReferences(settings, assets)
}
