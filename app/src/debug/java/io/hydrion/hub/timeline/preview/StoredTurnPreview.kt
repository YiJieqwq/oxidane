package io.hydrion.hub.timeline.preview

import android.content.res.Resources
import io.hydrion.hub.R
import io.hydrion.hub.model.visibleTurnCount
import io.hydrion.hub.timeline.*
import io.hydrion.hub.ui.TurnTimeFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import java.time.ZoneId

private const val visibleKinds = "'INPUT','GENERATION','ATTEMPT','ITEM_BEGIN','TOOL_PROPOSED'"

/** Debug-only view of one immutable read horizon. There is no writer, transport or tool in this API. */
internal class StoredTurnPreview private constructor(
    private val snapshot: ThreadTurnSnapshot,
    private val connections: Map<String, RecordedPhase>, private val recorded: Boolean,
) : Closeable {
    private val db get() = snapshot.readConnection
    val at get() = snapshot.at
    val firstId get() = snapshot.firstId
    val lastId get() = snapshot.lastId
    fun turnCount() = snapshot.visibleTurnCount(forked = false)

    companion object {
        suspend fun open(root: File, connectionTrace: List<RecordedPhase> = emptyList(), expectedThread: String? = null,
            readAt: Long? = null): StoredTurnPreview {
            val connections = connectionTrace.associateBy { it.event }
            val snapshot = ThreadTurnSnapshot.open(root, expectedThread ?: FieldNotesThread, readAt)
            return StoredTurnPreview(snapshot, connections, expectedThread != null)
        }
    }

    fun needsRecovery(process: PlainChatProcess) = db.deadCaptures(process).isNotEmpty()

    override fun close() = snapshot.close()

    private fun heads(sql: String, vararg args: Any): List<EventHead> = db.query(sql, *args).use { rows ->
        buildList { while (rows.moveToNext()) add(rows.head()) }
    }

    // The fixture is bounded. Only user-visible text is read, never request inputs, raw tool results or provider blobs.
    private fun displayText(hash: String?): String {
        if (hash == null) return ""
        return db.query("SELECT bytes FROM text_chunk WHERE hash=? ORDER BY part", hash).use { rows ->
            val bytes = java.io.ByteArrayOutputStream()
            while (rows.moveToNext()) bytes.write(rows.getBlob(0))
            bytes.toString(Charsets.UTF_8.name())
        }
    }

    /** Older unrestricted output chunks have no display policy. Never materialize their text. */
    private fun displayOutput(execution: String): List<OutputChunk> =
        db.query("""SELECT ordinal,data FROM evt WHERE kind='TOOL_OUTPUT' AND ifnull(parent,'')=?
            AND seq<=? ORDER BY ordinal LIMIT 32""", execution, at).use { rows ->
            buildList {
                while (rows.moveToNext()) {
                    val data = org.json.JSONObject(rows.getString(1))
                    val display = data.optional("display")?.let { policy -> OutputDisplay.entries.find { it.name == policy } } ?: continue
                    add(OutputChunk(rows.getLong(0), OutputChannel.valueOf(data.getString("channel")),
                        if (display == OutputDisplay.TEXT) displayText(data.getString("text")) else "", display))
                }
            }
        }

    private fun visibleRows(turn: String): List<Stored> =
        db.query("SELECT * FROM evt WHERE turn=? AND seq<=? AND kind IN ($visibleKinds) ORDER BY seq", turn, at).use { rows ->
            buildList { while (rows.moveToNext()) add(rows.stored()) }
        }

    // A reused input can also appear in another version only when a recorded dispatch
    // in this turn explicitly references it. No provider payloads or input bodies are read here.
    private fun reusedInputs(turn: String): Map<String, Set<String>> {
        val versions = mutableMapOf<String, MutableSet<String>>()
        db.query("""SELECT DISTINCT i.eid, d.gen FROM evt d JOIN sent_ref r ON r.dispatch=d.eid
            JOIN evt i ON i.eid=r.event_id WHERE d.turn=? AND d.kind='DISPATCH' AND d.seq<=?
            AND i.kind='INPUT' AND i.turn=d.turn AND i.gen<>d.gen AND i.seq<=?""", turn, at, at).use { rows ->
            while (rows.moveToNext()) versions.getOrPut(rows.getString(0)) { mutableSetOf() }.add(rows.getString(1))
        }
        return versions
    }

    private fun itemEnd(begin: Stored) = db.query("""SELECT * FROM evt WHERE kind='ITEM_END'
        AND parent=? AND subject=? AND seq<=? ORDER BY CASE origin WHEN 'PROVIDER' THEN 0 WHEN 'CLIENT' THEN 1 ELSE 2 END,
        seq DESC LIMIT 1""", begin.head.parent!!, begin.subject!!, at).use { if (it.moveToFirst()) it.stored() else null }

    private fun project(head: EventHead, resources: Resources, timestamps: TurnTimeFormatter): StoredTurnCard {
        val rows = visibleRows(head.id)
        val firstInput = rows.firstOrNull { it.head.kind == FactKind.INPUT && !it.data.getBoolean("steer") }
            ?: rows.firstOrNull { it.head.kind == FactKind.INPUT }
        val title = displayText(firstInput?.data?.optional("text")).ifBlank { resources.getString(R.string.timeline_preview_untitled) }
        val stamp = head.startStamp(timestamps)
        val generations = rows.filter { it.head.kind == FactKind.GENERATION }.map { it.head.id }
        val sharedInputs = if (generations.size > 1) reusedInputs(head.id) else emptyMap()
        val selected = db.query("""SELECT gen FROM evt WHERE turn=? AND kind IN ('GENERATION','GENERATION_SELECTED')
            AND seq<=? ORDER BY seq DESC LIMIT 1""", head.id, at).use { if (it.moveToFirst()) it.getString(0) else null }
        val calls = rows.filter { it.head.kind == FactKind.TOOL_PROPOSED }.map { it.head.parent }.toSet()
        val lines = buildList {
            for (row in rows.sortedWith(compareBy({ it.head.observedAtMs }, { it.head.seq }))) {
                val e = row.head
                when (e.kind) {
                    FactKind.INPUT -> if (e.id != firstInput?.head?.id) {
                        val reusedBy = sharedInputs[e.id].orEmpty()
                        val label = when {
                            reusedBy.isNotEmpty() -> R.string.timeline_preview_shared_input
                            row.data.getBoolean("steer") -> R.string.timeline_preview_steer
                            else -> R.string.timeline_preview_input
                        }
                        add(CardLine(e.id, e.generation, resources.getString(label), displayText(row.data.getString("text")),
                            inputAlsoUsedBy = reusedBy))
                    }
                    FactKind.GENERATION -> {
                        val label = if (e.id == selected) R.string.timeline_preview_selected else R.string.timeline_preview_generation
                        add(CardLine(e.id, e.generation, resources.getString(label, e.number)))
                    }
                    FactKind.ATTEMPT -> {
                        val dial = connections[e.id]?.takeIf { recordedMillis(it.start, it.end) != null }
                        add(CardLine(e.id, e.generation, if (recorded) resources.getString(R.string.recorded_connection, e.number) else resources.connectionLabel(requireNotNull(e.number)),
                            stepInk = PhaseInk.CONNECTION, phase = dial))
                    }
                    FactKind.TOOL_PROPOSED -> {
                        val (execution, result, deliveries) = db.toolObservations(e.id, at)
                        val confirmed = result?.takeIf { it.subject == "confirmed" }
                        val phase = RecordedPhase(e.id, execution?.head?.measured(), confirmed?.head?.measured())
                        val details = if (!recorded) null else {
                            val state = when {
                                result != null -> when (ToolOutcome.valueOf(result.data.getString("outcome"))) {
                                    ToolOutcome.SUCCEEDED -> R.string.recorded_tool_completed
                                    ToolOutcome.FAILED -> R.string.recorded_failed
                                    ToolOutcome.UNKNOWN -> R.string.recorded_tool_unknown
                                }
                                execution != null -> R.string.recorded_tool_started
                                else -> R.string.recorded_tool_proposed
                            }
                            RecordedCall(resources.getString(state), confirmed?.data?.optional("display")?.let(::displayText),
                                deliveries.isNotEmpty(), if (row.data.getString("name") == OUTPUT_FIXTURE_TOOL && execution != null)
                                    displayOutput(execution.head.id) else emptyList(), partial = result?.subject == "unknown")
                        }
                        add(CardLine(e.id, e.generation, resources.getString(R.string.timeline_preview_tool),
                            row.data.getString("name"), PhaseInk.TOOL, phase, call = details))
                    }
                    FactKind.ITEM_BEGIN -> {
                        val type = ItemType.valueOf(row.data.getString("type"))
                        // Named proposals supply this response's tool steps. Argument streams are a
                        // fallback only; an item ID cannot be assumed to be a call ID.
                        if (type == ItemType.FUNCTION && e.parent in calls) continue
                        val end = itemEnd(row)
                        val (label, ink) = when (type) {
                            ItemType.REASONING -> R.string.turn_thinking to PhaseInk.REASONING
                            ItemType.TEXT -> R.string.timeline_reply to PhaseInk.TEXT
                            ItemType.FUNCTION -> R.string.timeline_preview_tool to PhaseInk.TOOL
                            ItemType.OTHER -> R.string.timeline_preview_other to PhaseInk.OTHER
                        }
                        val body = if (type == ItemType.TEXT || type == ItemType.REASONING) displayText(end?.data?.optional("text")) else ""
                        add(CardLine(e.id, e.generation, resources.getString(label), body, ink,
                            RecordedPhase(e.id, e.measured(), end?.head?.measured()), outcome = end?.head?.outcome?.let(Outcome::valueOf),
                            terminalOrigin = end?.head?.origin))
                    }
                    else -> Unit
                }
            }
        }
        val labels = TurnLabels(title, stamp, lines)
        val end = heads("""SELECT * FROM evt WHERE kind='ENTITY_END' AND parent=? AND seq<=?
            ORDER BY CASE origin WHEN 'PROVIDER' THEN 0 WHEN 'CLIENT' THEN 1 ELSE 2 END,seq DESC LIMIT 1""", head.id, at).firstOrNull()
        return StoredTurnCard(head, labels, head.measured(), end?.measured(), end?.outcome?.let(Outcome::valueOf),
            end?.origin, generations, selected)
    }

    suspend fun page(edge: Long, older: Boolean, limit: Int, resources: Resources, zone: ZoneId): List<StoredTurnCard> =
        withContext(Dispatchers.IO) {
            val window = if (older) snapshot.older(edge, limit) else snapshot.newer(edge, limit)
            val timestamps = TurnTimeFormatter.from(resources, zone)
            window.map { project(it, resources, timestamps) }
        }

    suspend fun windowAt(turnId: String, limit: Int, resources: Resources, zone: ZoneId): List<StoredTurnCard> =
        withContext(Dispatchers.IO) {
            val timestamps = TurnTimeFormatter.from(resources, zone)
            snapshot.windowAt(turnId, limit).map { project(it, resources, timestamps) }
        }
}

private fun EventHead.measured(): RailTime? {
    if (origin == Origin.RECOVERY) return null
    return RailTime(clockRun ?: return null, elapsedMs ?: return null)
}
