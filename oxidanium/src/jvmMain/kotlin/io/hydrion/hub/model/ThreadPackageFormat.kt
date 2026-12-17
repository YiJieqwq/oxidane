package io.hydrion.hub.model

import java.io.DataInputStream
import java.io.InputStream
import java.nio.ByteBuffer

/** Version 1 is a ZIP of logical records. Numbers use big-endian encoding, text is UTF-8,
 * and the manifest contains a SHA-256 digest for each payload entry. */
const val THREAD_PACKAGE_FORMAT = "hydrion.thread"
const val THREAD_PACKAGE_VERSION = 1

/** Source-column order is explicit even for optional tables. SQL and paths never come from an archive. */
val threadRowColumns = linkedMapOf(
    "thread_meta" to "thread initial_settings",
    "text_body" to "hash",
    "text_chunk" to "hash part bytes",
    "provider_body" to "hash body",
    "evt" to "seq eid kind turn gen parent subject ordinal observed origin clock_run elapsed source_event data",
    "sent_ref" to "dispatch pos event_id text_hash opaque_hash asset_hash",
    "evt_alias" to "alias canonical",
    "delivery_key" to "response source_key canonical",
    "saved_part" to "owner part bytes",
    "chat_revision" to "source slot position version selected turn_id",
    "chat_source" to "source event deleted",
    "chat_input_ref" to "request position source",
    "chat_fork_turn" to "number turn",
    "chat_fork_source" to "source",
    "capture_owner" to "turn pid incarnation",
    "capture_piece" to "seq turn item bytes",
).mapValues { it.value.split(' ') }

data class ThreadPackageTable(val name: String, val columns: List<String>) {
    val path = "rows/$name"
}

object ThreadPackageWire {
    val fork = setOf("chat_fork_turn", "chat_fork_source")
    val capture = setOf("capture_owner", "capture_piece")
    val specs = threadRowColumns.filterKeys { it !in capture && it != "thread_meta" }.map { ThreadPackageTable(it.key, it.value) }
    val integers = setOf("seq","part","pos","ordinal","observed","elapsed","position","version","selected","deleted","number")
    val binary = setOf("bytes","body")
    val nullable = mapOf(
        "evt" to setOf("gen","parent","subject","ordinal","clock_run","elapsed","source_event"),
        "sent_ref" to setOf("text_hash","opaque_hash","asset_hash")
    )
    const val MAX_ROWS = 2_000_000
    const val MAX_FIELD = 2 * 1024 * 1024
    const val MAX_OWNER = 16 * 1024 * 1024

    fun packageTables(paths: Set<String>): List<ThreadPackageTable> {
        val expected = specs.filter { it.name !in fork || paths.contains("rows/chat_fork_turn") }
        require(paths == expected.map { it.path }.toSet()) { "Unsupported thread row layout" }
        return expected
    }

    private fun DataInputStream.bytes(limit: Int = MAX_FIELD): ByteArray {
        val size = readInt()
        require(size in 0..limit)
        return ByteArray(size).also(::readFully)
    }

    private fun DataInputStream.text() = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes())).toString()

    fun read(table: ThreadPackageTable, source: InputStream, record: (List<Any?>) -> Unit) {
        val input = DataInputStream(source.buffered())
        var count = 0
        while (true) {
            val marker = input.readUnsignedByte()
            if (marker == 0) break
            require(marker == 1 && ++count <= MAX_ROWS)
            if (table.name == "saved_part") {
                record(listOf(input.text(), input.bytes(MAX_OWNER)))
            } else record(table.columns.map { name ->
                when (input.readUnsignedByte()) {
                    0 -> { require(name in nullable[table.name].orEmpty()); null }
                    1 -> when (name) {
                        in integers -> input.readLong()
                        in binary -> input.bytes()
                        else -> input.text()
                    }
                    else -> error("Invalid row field marker")
                }
            })
        }
        require(input.read() == -1)
    }
}
