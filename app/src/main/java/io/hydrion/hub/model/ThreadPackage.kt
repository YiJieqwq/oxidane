package io.hydrion.hub.model

import android.database.sqlite.SQLiteDatabase
import android.util.JsonReader
import android.util.JsonToken
import org.json.JSONArray
import io.hydrion.hub.timeline.ThreadDirectory
import io.hydrion.hub.timeline.TimelineSchema
import io.hydrion.hub.timeline.checkId
import io.hydrion.hub.timeline.query
import org.json.JSONObject
import java.io.*
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.security.DigestInputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** Format 1 contains typed logical rows. The archive never supplies SQL, a database or a filesystem path. */
internal object ThreadPackage {
    private const val MAX_ENTRIES = 8192
    private const val MAX_METADATA = 2_000_000
    private const val MAX_BYTES = 1L shl 30
    const val MAX_FILE_BYTES = MAX_BYTES + MAX_METADATA * 2L
    private const val MANIFEST = "manifest.json"
    private val hash = Regex("[0-9a-f]{64}")
    private val sidecar = Regex("(assets/[0-9a-f]{64}|settings/[0-9a-f]{64}\\.json)")

    /** The caller owns a private, quiescent snapshot. Publish only a ZIP whose central directory is complete. */
    fun pack(stageDir: File, threadId: String, outputFile: File) {
        val dir = ThreadDirectory.read(stageDir, threadId)
        val parent = requireNotNull(outputFile.absoluteFile.parentFile)
        val pending = Files.createTempFile(parent.toPath(), ".thread-", ".partial").toFile()
        try {
            FileOutputStream(pending).use { stream ->
                ZipOutputStream(stream.buffered()).use { zip ->
                    val sums = JSONObject()
                    var remaining = MAX_BYTES
                    fun entry(name: String, write: (OutputStream) -> Unit) {
                        require(sums.length() < MAX_ENTRIES - 1 && !sums.has(name))
                        val sha = MessageDigest.getInstance("SHA-256")
                        zip.putNextEntry(ZipEntry(name))
                        val sink = object : OutputStream() {
                            override fun write(b: Int) { require(remaining-- > 0); zip.write(b) }
                            override fun write(b: ByteArray, off: Int, len: Int) {
                                require(len <= remaining); zip.write(b, off, len); remaining -= len
                            }
                        }
                        write(DigestOutputStream(sink, sha))
                        zip.closeEntry()
                        sums.put(name, sha.digest().packageHex())
                    }
                    openDb(File(stageDir, "timeline.db")).use { db ->
                        dir.verifyDatabase(db)
                        val tables = ThreadPackageRows.validateSchema(db)
                        val references = packageReferences(db, dir)
                        tables.forEach { table ->
                            entry(table.path) { out -> ThreadPackageRows.write(db, table, threadId, out) }
                        }
                        val files = references.settings.map { "settings/$it.json" } + references.assets.map { "assets/$it" }
                        for (name in files.sorted()) {
                            val file = File(stageDir, name)
                            require(Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS))
                            val expected = file.name.removeSuffix(".json")
                            entry(name) { out -> file.inputStream().use { it.copyLimited(out, remaining) } }
                            require(sums.getString(name) == expected) { "Snapshot file changed" }
                        }
                    }
                    val meta = JSONObject().put("format", THREAD_PACKAGE_FORMAT).put("version", THREAD_PACKAGE_VERSION).put("thread", threadId)
                        .put("initialSettings", dir.initialSettings).put("sha256", sums).toString().toByteArray()
                    require(meta.size <= MAX_METADATA)
                    zip.putNextEntry(ZipEntry(MANIFEST)); zip.write(meta); zip.closeEntry()
                    zip.finish()
                    zip.flush()
                    stream.fd.sync()
                }
            }
            require(pending.length() <= MAX_FILE_BYTES)
            Files.move(pending.toPath(), outputFile.toPath(), ATOMIC_MOVE)
        } finally { Files.deleteIfExists(pending.toPath()) }
    }

    /** Input is staged outside the live store. The caller owns [emptyStage] exclusively. */
    fun unpack(inputFile: File, emptyStage: File): String {
        require(inputFile.length() in 1..MAX_FILE_BYTES)
        require(!emptyStage.exists() || emptyStage.isDirectory && emptyStage.list()?.isEmpty() == true)
        val parent = requireNotNull(emptyStage.absoluteFile.parentFile)
        val scratch = Files.createTempDirectory(parent.toPath(), ".thread-import-").toFile()
        try {
            return ZipFile(inputFile).use { zip ->
                require(zip.size() in 3..MAX_ENTRIES)
                val entries = zip.entries().toList()
                require(entries.none { it.isDirectory } && entries.distinctBy { it.name }.size == entries.size)
                var total = 0L
                entries.filter { it.name != MANIFEST }.forEach { require(it.size in 0..MAX_BYTES - total); total += it.size }
                val header = requireNotNull(zip.getEntry(MANIFEST))
                require(header.size in 1..MAX_METADATA.toLong())
                val bytes = ByteArrayOutputStream()
                zip.getInputStream(header).use { require(it.copyLimited(bytes, header.size) == header.size) }
                val meta = packageJson(bytes.toByteArray())
                require(meta.keys().asSequence().toSet() == setOf("format","version","thread","initialSettings","sha256"))
                require(meta.getString("format") == THREAD_PACKAGE_FORMAT && meta.get("version") == THREAD_PACKAGE_VERSION)
                val id = meta.getString("thread").also(::checkId)
                val initial = meta.getString("initialSettings").also { require(hash.matches(it)) }
                val sums = meta.getJSONObject("sha256")
                val names = sums.keys().asSequence().toSet()
                require(names == entries.map { it.name }.toSet() - MANIFEST)
                val tables = ThreadPackageRows.packageTables(names.filter { it.startsWith("rows/") }.toSet())
                val rowPaths = tables.mapTo(hashSetOf(), ThreadPackageTable::path)
                require(names.all { it in rowPaths || sidecar.matches(it) })
                fun read(name: String, consume: (InputStream) -> Unit) {
                    val expected = sums.getString(name)
                    require(hash.matches(expected))
                    val entry = requireNotNull(zip.getEntry(name))
                    val sha = MessageDigest.getInstance("SHA-256")
                    // The bounded stream checks bytes actually inflated, independent of ZIP declarations.
                    val bounded = object : FilterInputStream(zip.getInputStream(entry)) {
                        var left = entry.size
                        override fun read(): Int = super.read().also { if (it >= 0) require(left-- > 0) }
                        override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also {
                            if (it > 0) { require(it <= left); left -= it }
                        }
                    }
                    DigestInputStream(bounded, sha).use { input ->
                        consume(input)
                        require(input.read() == -1 && bounded.left == 0L && sha.digest().packageHex() == expected)
                    }
                }

                val target = File(scratch, "thread").also { check(it.mkdir()) }
                check(File(target,"settings").mkdir() && File(target,"assets").mkdir())
                for (name in names.filter { sidecar.matches(it) }) {
                    require(name.substringAfter('/').removeSuffix(".json") == sums.getString(name))
                    val limit = if (name.startsWith("settings/")) 8192L else MAX_BYTES
                    val file = File(target, name)
                    FileOutputStream(file).use { out ->
                        read(name) { it.copyLimited(out, limit) }
                        out.fd.sync()
                    }
                }
                File(target, MANIFEST).writeSynced(JSONObject().put("format",1).put("thread",id)
                    .put("initialSettings",initial).toString().toByteArray())
                SQLiteDatabase.openOrCreateDatabase(File(target,"timeline.db"), null).use { db ->
                    db.setForeignKeyConstraintsEnabled(true)
                    db.transaction {
                        TimelineSchema.install(db)
                        db.installChatTables()
                        if (tables.any { it.name == "chat_fork_turn" }) db.installForkIndex()
                        db.execSQL("INSERT INTO thread_meta VALUES(?,?)", arrayOf(id,initial))
                        db.version = 1
                        for (table in tables) read(table.path) { ThreadPackageRows.read(db, table, id, it) }
                        val dir = ThreadDirectory.read(target, id)
                        dir.verifyDatabase(db)
                        val refs = packageReferences(db, dir)
                        val sideNames = refs.settings.map { "settings/$it.json" } + refs.assets.map { "assets/$it" }
                        require(names == (tables.map { it.path } + sideNames).toSet())
                    }
                }
                // Windows also requires the newly built database to be closed before this move.
                if (emptyStage.isDirectory) Files.delete(emptyStage.toPath())
                Files.move(target.toPath(), emptyStage.toPath(), ATOMIC_MOVE)
                id
            }
        } finally { scratch.deleteRecursively() }
    }
}

private const val HEX_DIGITS = "0123456789abcdef"
internal fun ByteArray.packageHex() = buildString(size * 2) {
    for (byte in this@packageHex) {
        append(HEX_DIGITS[(byte.toInt() and 255) ushr 4])
        append(HEX_DIGITS[byte.toInt() and 15])
    }
}

internal fun packageJson(bytes: ByteArray): JSONObject {
    val text = Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString()
    val reader = JsonReader(StringReader(text))
    fun value(depth: Int): Any {
        require(depth < 48)
        return when (reader.peek()) {
            JsonToken.BEGIN_OBJECT -> JSONObject().apply {
                reader.beginObject()
                while (reader.hasNext()) {
                    val name = reader.nextName()
                    require(!has(name)) { "Duplicate thread package field" }
                    put(name, value(depth + 1))
                }
                reader.endObject()
            }
            JsonToken.BEGIN_ARRAY -> JSONArray().apply {
                reader.beginArray()
                while (reader.hasNext()) put(value(depth + 1))
                reader.endArray()
            }
            JsonToken.STRING -> reader.nextString()
            JsonToken.NUMBER -> reader.nextString().let { raw ->
                raw.toIntOrNull() ?: raw.toLongOrNull() ?: raw.toDouble().also { require(it.isFinite()) }
            }
            JsonToken.BOOLEAN -> reader.nextBoolean()
            JsonToken.NULL -> { reader.nextNull(); JSONObject.NULL }
            else -> throw IllegalArgumentException("Invalid thread package JSON")
        }
    }
    return reader.use {
        val root = value(0) as JSONObject
        require(reader.peek() == JsonToken.END_DOCUMENT)
        root
    }
}
