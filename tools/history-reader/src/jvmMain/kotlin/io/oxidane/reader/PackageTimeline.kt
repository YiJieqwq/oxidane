package io.oxidane.reader

import io.hydrion.hub.model.Role
import io.hydrion.hub.model.ThreadPackageTable
import io.hydrion.hub.timeline.*

internal data class Revision(val selection: SelectedChatRevision, val role: Role, val copied: Boolean, val replyText: String?)
internal data class PackageTurn(val id: String, val cursor: Long, val selected: List<Revision>, val complete: Boolean)
private data class Body(val slot: String, val role: Role, val replyText: String?)
private data class Slot(val source: String, val slot: String, val position: Long, val version: Int, val selected: Boolean, val turn: String)

internal class PackageProjection(private val thread: String, private val fork: Boolean, private val includeReplyText: Boolean) {
    private val turns = mutableMapOf<String, Long>()
    private val branchOrder = mutableMapOf<String, Long>()
    private val copied = mutableSetOf<String>()
    private val bodies = mutableMapOf<String, Body>()
    private val slots = mutableListOf<Slot>()
    private val generations = mutableMapOf<String, MutableList<Pair<String,String?>>>()
    private val ends = mutableMapOf<String, Outcome>()
    private val deleted = mutableSetOf<String>()
    private var threadRecord = false
    private var lastSeq = 0L

    fun add(table: ThreadPackageTable, row: List<Any?>) {
        fun value(name: String) = row[table.columns.indexOf(name)]
        fun id(name: String) = identifier(value(name) as String)
        fun number(name: String) = value(name) as Long
        when (table.name) {
            "chat_fork_turn" -> require(branchOrder.put(id("turn"), number("number")) == null)
            "chat_fork_source" -> require(copied.add(id("source")))
            "chat_source" -> if (number("deleted") == 1L) deleted.add(id("source"))
            "chat_revision" -> {
                val selected = number("selected")
                require(selected in 0..1 && number("version") in 0..Int.MAX_VALUE.toLong())
                slots.add(Slot(id("source"), id("slot"), number("position"), number("version").toInt(), selected == 1L, id("turn_id")))
            }
            "saved_part" -> {
                val key = row[0] as String
                val body = fields(row[1] as ByteArray)
                when {
                    key == "thread" -> { require(!threadRecord && body["id"].asString == thread); threadRecord = true }
                    key == "draft" -> Unit
                    key.startsWith("body:") -> {
                        val source = identifier(body["source"].asString)
                        val role = Role.valueOf(body["role"].asString)
                        val replyText = if (includeReplyText && role == Role.Assistant) body["text"].asString else null
                        require(key == "body:$source" && bodies.put(source,
                            Body(identifier(body["id"].asString), role, replyText)) == null)
                    }
                    else -> error("Unknown saved record")
                }
            }
            "evt" -> {
                val seq = number("seq")
                require(seq > lastSeq)
                lastSeq = seq
                when (FactKind.valueOf(id("kind"))) {
                    FactKind.TURN -> { val turn = id("turn"); require(id("eid") == turn && turns.put(turn, seq) == null) }
                    FactKind.GENERATION -> generations.getOrPut(id("turn")) { mutableListOf() }.add(id("eid") to value("subject") as String?)
                    FactKind.ENTITY_END -> ends[id("parent")] = Outcome.valueOf(fields((value("data") as String).toByteArray())["outcome"].asString)
                    else -> Unit
                }
            }
        }
    }

    fun finish(): PackageTimeline {
        require(threadRecord && slots.map { it.source }.toSet().let { it == bodies.keys && it.size == slots.size })
        require(deleted.none { it in bodies })
        val positions = slots.groupBy { it.position }
        val usedSlots = mutableSetOf<String>()
        for (position in 0 until positions.size) {
            val versions = positions.getValue(position.toLong()).sortedBy { it.version }
            val first = versions.first()
            require(usedSlots.add(first.slot) && versions.count { it.selected } == 1)
            versions.forEachIndexed { index, revision ->
                require(revision.slot == first.slot && revision.turn == first.turn && revision.version == index)
                require(bodies.getValue(revision.source).slot == revision.slot)
            }
        }
        val grouped = slots.groupBy { it.turn }
        val order = if (fork) branchOrder else turns
        require(order.values.all { it > 0 } && order.values.distinct().size == order.size)
        val rows = order.mapNotNull { (turn, cursor) ->
            val revisions = grouped[turn].orEmpty().sortedWith(compareBy({ it.position }, { it.version }))
            val copies = revisions.filter { it.source in copied }
            if (turn !in turns && copies.isEmpty()) return@mapNotNull null
            val selected = revisions.filter { it.selected }.map { slot ->
                val body = bodies.getValue(slot.source)
                Revision(SelectedChatRevision(slot.slot, slot.source, slot.version), body.role, slot.source in copied, body.replyText)
            }
            val subjects = selected.mapTo(mutableSetOf()) { it.selection.sourceId }
            val candidates = linkedSetOf<String>()
            copies.filter { bodies.getValue(it.source).role == Role.Assistant }.forEach { candidates.add("source:${it.source}") }
            var recorded: String? = null
            for ((id, source) in generations[turn].orEmpty()) {
                candidates.add(id)
                if (source in subjects) recorded = id
            }
            val display = selectDisplayGeneration(candidates, copies.isNotEmpty(), subjects, recorded)
            PackageTurn(turn, cursor, selected, ends[display] == Outcome.COMPLETED)
        }.sortedBy { it.cursor }
        return PackageTimeline(thread, rows)
    }
}

internal class PackageTimeline(val thread: String, private val turns: List<PackageTurn>) : TurnPageReader<PackageTurn> {
    override fun cursorOf(turn: PackageTurn) = turn.cursor
    private fun start(key: Long): Int = turns.binarySearchBy(key) { it.cursor }.let { if (it < 0) -it - 1 else it }
    override suspend fun newer(afterCursor: Long, limit: Int): List<PackageTurn> {
        val i = start(afterCursor)
        val from = if (turns.getOrNull(i)?.cursor == afterCursor) i + 1 else i
        return turns.subList(from, minOf(from + limit, turns.size))
    }
    override suspend fun older(beforeCursor: Long, limit: Int): List<PackageTurn> {
        val end = start(beforeCursor)
        return turns.subList(maxOf(0, end - limit), end)
    }
    override suspend fun windowAt(turnId: String, limit: Int): List<PackageTurn> {
        val end = turns.indexOfFirst { it.id == turnId } + 1
        return turns.subList(maxOf(0, end - limit), end)
    }
}
