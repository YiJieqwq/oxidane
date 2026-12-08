package io.oxidane.reader

import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import io.hydrion.hub.model.*
import java.io.File
import java.io.InputStreamReader
import java.security.MessageDigest
import java.util.zip.ZipFile

// This small read-only consumer accepts a bounded subset of the portable format.
// Entry names are logical identifiers only; nothing is extracted to the filesystem.
internal const val MAX_PACKAGE_BYTES = 32 * 1024 * 1024
private const val MAX_RECORDS = 100_000
private val hash = Regex("[0-9a-f]{64}")
private val side = Regex("assets/[0-9a-f]{64}|settings/[0-9a-f]{64}\\.json")

internal fun identifier(value: String) = value.also {
    require(it.isNotBlank() && it.length <= 512 && it.none(Char::isISOControl))
}

internal fun fields(bytes: ByteArray, manifest: Boolean = false): JsonObject {
    val decoder = Charsets.UTF_8.newDecoder()
    return JsonReader(InputStreamReader(bytes.inputStream(), decoder)).use { reader ->
        reader.strictness = Strictness.STRICT
        fun readObject(): JsonObject {
            val obj = JsonObject()
            val keys = mutableSetOf<String>()
            reader.beginObject()
            while (reader.hasNext()) {
                val key = reader.nextName()
                require(keys.add(key))
                when {
                    manifest && key == "sha256" && reader.peek() == JsonToken.BEGIN_OBJECT -> {
                        val sums = JsonObject()
                        reader.beginObject()
                        while (reader.hasNext()) {
                            val name = reader.nextName()
                            require(!sums.has(name) && reader.peek() == JsonToken.STRING)
                            sums.addProperty(name, reader.nextString())
                        }
                        reader.endObject()
                        obj.add(key, sums)
                    }
                    reader.peek() == JsonToken.STRING -> obj.addProperty(key, reader.nextString())
                    manifest && key == "version" && reader.peek() == JsonToken.NUMBER -> {
                        require(reader.nextString() == THREAD_PACKAGE_VERSION.toString()) { "Unsupported thread package version" }
                        obj.add(key, JsonPrimitive(THREAD_PACKAGE_VERSION))
                    }
                    else -> { require(!manifest); reader.skipValue() }
                }
            }
            reader.endObject()
            return obj
        }
        readObject().also { require(reader.peek() == JsonToken.END_DOCUMENT) }
    }
}

internal fun sha(bytes: ByteArray): String = java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

internal fun readPackage(file: File, includeReplyText: Boolean = false): PackageTimeline {
    require(file.length() <= MAX_PACKAGE_BYTES.toLong()) { "Package exceeds the 32 MiB limit" }
    return ZipFile(file).use { zip ->
        require(zip.size() in 3..8192)
        val entries = zip.entries().asSequence().associateBy { it.name }
        require(entries.size == zip.size())
        var available = MAX_PACKAGE_BYTES.toLong()
        for (entry in entries.values) {
            require(!entry.isDirectory && entry.size >= 0)
            require(entry.size <= available) { "Expanded package exceeds the 32 MiB limit" }
            available -= entry.size
        }
        fun bytes(name: String): ByteArray {
            val entry = entries.getValue(name)
            return zip.getInputStream(entry).use {
                it.readNBytes(entry.size.toInt() + 1).also { data -> require(data.size.toLong() == entry.size) }
            }
        }
        require(entries.getValue("manifest.json").size in 1..2_000_000)
        val meta = fields(bytes("manifest.json"), manifest = true)
        require(meta.keySet() == setOf("format","version","thread","initialSettings","sha256"))
        require(meta["format"].asString == THREAD_PACKAGE_FORMAT && meta["version"].asJsonPrimitive.isNumber &&
            meta["version"].asInt == THREAD_PACKAGE_VERSION) { "Unsupported thread package format" }
        val thread = identifier(meta["thread"].asString)
        val initial = meta["initialSettings"].asString
        val sums = meta["sha256"].asJsonObject
        require(hash.matches(initial) && "settings/$initial.json" in sums.keySet())
        require(sums.keySet() == entries.keys - "manifest.json")
        val tables = ThreadPackageWire.packageTables(sums.keySet().filter { it.startsWith("rows/") }.toSet())
            .associateBy { it.path }
        val projection = PackageProjection(thread, "rows/chat_fork_turn" in tables, includeReplyText)
        var count = 0
        for ((name, digest) in sums.entrySet()) {
            val table = tables[name]
            require(table != null || side.matches(name))
            val data = bytes(name)
            require(sha(data) == digest.asString)
            if (table == null) {
                require(name.substringAfter('/').removeSuffix(".json") == digest.asString)
                if (name.startsWith("settings/")) require(data.size <= 8192)
            } else ThreadPackageWire.read(table, data.inputStream()) { row ->
                require(++count <= MAX_RECORDS) { "CLI record limit exceeded" }
                projection.add(table, row)
            }
        }
        projection.finish()
    }
}
