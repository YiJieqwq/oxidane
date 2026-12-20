package io.hydrion.hub.model

import io.hydrion.hub.model.ThreadPackageWire.fork
import io.hydrion.hub.model.ThreadPackageWire.capture
import io.hydrion.hub.model.ThreadPackageWire.specs
import io.hydrion.hub.model.ThreadPackageWire.integers
import io.hydrion.hub.model.ThreadPackageWire.nullable
import io.hydrion.hub.model.ThreadPackageWire.binary
import io.hydrion.hub.model.ThreadPackageWire.MAX_FIELD
import io.hydrion.hub.model.ThreadPackageWire.MAX_ROWS
import io.hydrion.hub.model.ThreadPackageWire.MAX_OWNER
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import io.hydrion.hub.timeline.checkId
import io.hydrion.hub.timeline.query
import org.json.JSONArray
import org.json.JSONObject
import java.io.*

internal object ThreadPackageRows {
    fun packageTables(paths: Set<String>) = ThreadPackageWire.packageTables(paths)

    fun validateSchema(db: SQLiteDatabase): List<ThreadPackageTable> {
        val names = db.query("SELECT name FROM sqlite_master WHERE type='table'").use { rows ->
            buildSet { while (rows.moveToNext()) add(rows.getString(0)) } - "android_metadata"
        }
        val expected = threadRowColumns.keys - fork - capture
        require(names.containsAll(expected) && names.all { it in threadRowColumns })
        require(fork.all { it in names } || fork.none { it in names })
        require(capture.all { it in names } || capture.none { it in names })
        for (name in names) {
            val columns = db.query("PRAGMA table_info($name)").use { rows ->
                buildList { while (rows.moveToNext()) add(rows.getString(1)) }
            }
            require(columns == threadRowColumns.getValue(name)) { "Unsupported thread table version" }
            if (name in capture) require(!db.query("SELECT 1 FROM $name LIMIT 1").use { it.moveToFirst() }) {
                "Finish the active recording before export"
            }
        }
        return specs.filter { it.name in names }
    }

    private fun DataOutputStream.bytes(value: ByteArray, limit: Int = MAX_FIELD) {
        require(value.size <= limit)
        writeInt(value.size)
        write(value)
    }

    fun write(db: SQLiteDatabase, table: ThreadPackageTable, thread: String, sink: OutputStream) {
        val out = DataOutputStream(sink.buffered())
        var count = 0
        fun row() { require(++count <= MAX_ROWS); out.writeByte(1) }
        if (table.name == "saved_part") {
            var owner: String? = null
            val body = ByteArrayOutputStream()
            var part = 0
            fun finish() {
                owner?.let { key ->
                    row()
                    out.bytes(key.toByteArray())
                    out.bytes(portableRecord(key, thread, body.toByteArray(), exporting = true), MAX_OWNER)
                }
            }
            db.query("SELECT owner,part,bytes FROM saved_part WHERE owner<>'applied' ORDER BY owner,part").use { rows ->
                while (rows.moveToNext()) {
                    val key = rows.getString(0)
                    if (key != owner) {
                        finish()
                        body.reset()
                        part = 0
                        owner = key
                    }
                    val chunk = rows.getBlob(2)
                    require(rows.getInt(1) == part++ && chunk.size <= MAX_OWNER - body.size())
                    body.write(chunk)
                }
                finish()
            }
        } else {
            val order = if (table.name == "evt") " ORDER BY seq" else ""
            db.query("SELECT ${table.columns.joinToString(",")} FROM ${table.name}$order").use { rows ->
                while (rows.moveToNext()) {
                    row()
                    table.columns.forEachIndexed { index, name ->
                        val kind = rows.getType(index)
                        if (kind == Cursor.FIELD_TYPE_NULL) require(name in nullable[table.name].orEmpty())
                        out.writeByte(if (kind == Cursor.FIELD_TYPE_NULL) 0 else 1)
                        if (kind != Cursor.FIELD_TYPE_NULL) when (name) {
                            in integers -> { require(kind == Cursor.FIELD_TYPE_INTEGER); out.writeLong(rows.getLong(index)) }
                            in binary -> { require(kind == Cursor.FIELD_TYPE_BLOB); out.bytes(rows.getBlob(index)) }
                            else -> { require(kind == Cursor.FIELD_TYPE_STRING); out.bytes(rows.getString(index).toByteArray()) }
                        }
                    }
                }
            }
        }
        out.writeByte(0)
        out.flush()
    }

    fun read(db: SQLiteDatabase, table: ThreadPackageTable, thread: String, source: InputStream) {
        val columns = table.columns.joinToString(",")
        val marks = table.columns.joinToString(",") { "?" }
        db.compileStatement("INSERT INTO ${table.name}($columns) VALUES($marks)").use { insert ->
            ThreadPackageWire.read(table, source) { fields ->
                if (table.name == "saved_part") {
                    val key = fields[0] as String
                    val body = portableRecord(key, thread, fields[1] as ByteArray, exporting = false)
                    for (i in body.indices step 65536) {
                        insert.bindString(1, key)
                        insert.bindLong(2, (i / 65536).toLong())
                        insert.bindBlob(3, body.copyOfRange(i, minOf(i + 65536, body.size)))
                        insert.execute()
                    }
                } else {
                    fields.forEachIndexed { index, value ->
                        when (value) {
                            null -> insert.bindNull(index + 1)
                            is Long -> insert.bindLong(index + 1, value)
                            is ByteArray -> insert.bindBlob(index + 1, value)
                            is String -> insert.bindString(index + 1, value)
                            else -> error("Unexpected field type")
                        }
                    }
                    insert.execute()
                }
            }
        }
    }

    private fun portableRecord(owner: String, thread: String, bytes: ByteArray, exporting: Boolean): ByteArray {
        val source = packageJson(bytes)
        val canonical = when {
            owner == "thread" -> {
                val chat = readConversation(source)
                require(chat.id == thread && chat.messages.isEmpty() && chat.versions.isEmpty())
                chat.modelRoutes.orEmpty().values.forEach(::checkRoute)
                writeConversation(chat)
            }
            owner == "draft" -> {
                require(source.length() == 1 && source.has(thread))
                // A portable thread carries previews, never this installation's selections.
                val draft = source.getJSONObject(thread)
                if (exporting) draft.remove(DRAFT_STICKER_REGISTRATIONS)
                else require(!draft.has(DRAFT_STICKER_REGISTRATIONS))
                val drafts = decodeWorkspace(JSONObject().put("drafts", source)).drafts
                encodeWorkspace(SavedWorkspace(drafts = drafts)).getJSONObject("drafts")
            }
            owner.startsWith("body:") -> {
                val message = readMessage(source)
                checkId(message.sourceId)
                require(owner == "body:" + message.sourceId && !message.status.isActive)
                listOfNotNull(message.remoteModel, message.imageInvocation?.remoteModel).forEach(::checkRoute)
                val parameters = portableChatParameters(message.parameters::get)
                if (exporting) {
                    source.put("parameters", JSONObject(parameters))
                    source.optJSONObject("imageInvocation")?.put("parameters", JSONObject())
                }
                writeMessage(message.copy(parameters = parameters, imageInvocation = message.imageInvocation?.copy(parameters = emptyMap())))
            }
            else -> error("Unexpected chat record owner")
        }
        require(sameJson(source, canonical)) { "Unsupported chat record field" }
        return source.toString().toByteArray()
    }

    private fun checkRoute(route: RemoteModel) {
        require(route.modelId.isPortableChatModelId() && route.providerId.isPortableChatModelId()) {
            "Unsupported model route identifier"
        }
    }

    private fun sameJson(a: Any?, b: Any?): Boolean = when {
        a is JSONObject && b is JSONObject -> a.length() == b.length() && a.keys().asSequence().all { key ->
            b.has(key) && sameJson(a.get(key), b.get(key))
        }
        a is JSONArray && b is JSONArray -> a.length() == b.length() && (0 until a.length()).all { sameJson(a.get(it), b.get(it)) }
        a is Number && b is Number -> a.toString().toBigDecimal().compareTo(b.toString().toBigDecimal()) == 0
        else -> a == b
    }
}
