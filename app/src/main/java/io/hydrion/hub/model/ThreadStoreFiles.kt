package io.hydrion.hub.model

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import io.hydrion.hub.timeline.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.UUID

internal val sharedStoreFolder = "shared-v1"
private val hashName = Regex("[a-f0-9]{64}")
private val tableOrder = mapOf("text_chunk" to "hash,part", "evt" to "seq", "sent_ref" to "dispatch,pos",
    "delivery_key" to "response,source_key", "saved_part" to "owner,part", "chat_input_ref" to "request,position")

private fun SQLiteDatabase.sourceTables(): Set<String> =
    query("SELECT name FROM sqlite_master WHERE type='table'").use { rows ->
        buildSet { while (rows.moveToNext()) add(rows.getString(0)) }
    }

/** Typed copy of app-owned rows. Never execute SQL or identifiers from a file. */
private fun streamTable(source: SQLiteDatabase, table: String, columns: List<String>, target: SQLiteDatabase?): ByteArray {
    val hash = MessageDigest.getInstance("SHA-256")
    val discard = object : OutputStream() { override fun write(b: Int) {}; override fun write(b: ByteArray, off: Int, len: Int) {} }
    val fingerprint = DataOutputStream(DigestOutputStream(discard, hash))
    val fields = columns.joinToString(",")
    val order = tableOrder[table] ?: columns.first()
    val insert = target?.compileStatement("INSERT INTO $table($fields) VALUES(" + columns.joinToString(",") { "?" } + ")")
    try {
        source.query("SELECT $fields FROM $table ORDER BY $order").use { cursor ->
            while (cursor.moveToNext()) {
                insert?.clearBindings()
                for (i in columns.indices) {
                    val k = i + 1
                    val type = cursor.getType(i)
                    fingerprint.writeByte(type)
                    when (type) {
                        Cursor.FIELD_TYPE_NULL -> insert?.bindNull(k)
                        Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(i).let { fingerprint.writeLong(it); insert?.bindLong(k, it) }
                        Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(i).let { fingerprint.writeDouble(it); insert?.bindDouble(k, it) }
                        Cursor.FIELD_TYPE_STRING -> cursor.getString(i).let {
                            val bytes = it.toByteArray(Charsets.UTF_8)
                            fingerprint.writeInt(bytes.size); fingerprint.write(bytes); insert?.bindString(k, it)
                        }
                        Cursor.FIELD_TYPE_BLOB -> cursor.getBlob(i).let {
                            fingerprint.writeInt(it.size); fingerprint.write(it); insert?.bindBlob(k, it)
                        }
                        else -> error("Unsupported thread field")
                    }
                }
                insert?.execute()
            }
        }
    } finally { insert?.close() }
    return hash.digest()
}

private val optionalTables = setOf("capture_owner", "capture_piece", "chat_fork_turn", "chat_fork_source")
internal fun copyThreadRows(source: SQLiteDatabase, target: SQLiteDatabase, fromShared: Boolean, pendingCreation: Boolean = false) {
    val names = if (fromShared) threadRowColumns.keys else source.sourceTables()
    if (!fromShared) check(names.all { it == "android_metadata" || it == "sqlite_sequence" || it in threadRowColumns }) {
        "Unsupported thread table"
    }
    if (source.hasForkIndex()) target.installForkIndex()
    for ((table, columns) in threadRowColumns) {
        if (table == "thread_meta") continue // Set from the verified manifest by the publisher.
        if (table !in names) {
            check(table in optionalTables || pendingCreation && table in setOf("saved_part","chat_revision","chat_source","chat_input_ref"))
            continue
        }
        if (table.startsWith("chat_fork_") && !source.hasForkIndex()) continue
        if (table.startsWith("capture_") && !fromShared && !target.isSharedHandle()) target.installCaptureJournal()
        if (!fromShared) {
            val actual = source.query("PRAGMA table_info($table)").use { row ->
                buildList { while (row.moveToNext()) add(row.getString(1)) }
            }
            check(actual == columns) { "Unsupported thread columns in $table" }
        }
        val original = streamTable(source, table, columns, target)
        check(streamTable(target, table, columns, null).contentEquals(original)) { "Thread copy differs in $table" }
    }
}

private fun SQLiteDatabase.isSharedHandle() = hasSharedForkIndex() != null

/** Files are published under a random private directory; only the SQL catalog makes one reachable. */
internal class ThreadStoreFiles(val folder: File) {
    val shared = SharedThreadDatabase(File(folder, "threads.sqlite"))
    private val owners get() = File(folder, "files")
    fun install() {
        shared.initialize()
        shared.ensureForkRoles()
        check(owners.mkdir())
        shared.admin().use { db -> db.transaction {
            db.execSQL("CREATE TABLE hub.replacement_decision(id TEXT PRIMARY KEY NOT NULL)")
            db.execSQL("CREATE TABLE hub.workspace_catalog(slot INTEGER PRIMARY KEY CHECK(slot=1), json TEXT NOT NULL)")
            db.execSQL("""CREATE TABLE hub.thread_files(thread_id TEXT PRIMARY KEY REFERENCES thread_registry(thread_id)
                ON DELETE CASCADE, folder TEXT NOT NULL UNIQUE)""")
        } }
    }
    fun prepare(chat: Conversation): File {
        val dir = Files.createDirectory(File(owners, UUID.randomUUID().toString()).toPath()).toFile()
        try {
            check(File(dir,"assets").mkdir() && File(dir,"settings").mkdir())
            val route = chat.modelRoutes?.get(chat.mode)
            val data = JSONObject().put("assistant", chat.assistantId).put("provider", route?.providerId).put("model", route?.modelId)
                .toString().toByteArray(Charsets.UTF_8)
            val rev = digest(data)
            File(dir, "settings/$rev.json").writeSynced(data)
            File(dir, "manifest.json").writeSynced(JSONObject().put("format",1).put("thread",chat.id)
                .put("initialSettings",rev).toString().toByteArray(Charsets.UTF_8))
            return dir
        } catch (failure: Throwable) { dir.deleteRecursively(); throw failure }
    }
    fun adoptFiles(source: File): File {
        val dir = Files.createDirectory(File(owners, UUID.randomUUID().toString()).toPath()).toFile()
        try { copySidecars(source, dir); return dir }
        catch (failure: Throwable) { dir.deleteRecursively(); throw failure }
    }
    fun register(db: SQLiteDatabase, id: String, dir: File) {
        val meta = JSONObject(File(dir, "manifest.json").readText())
        check(meta.getString("thread") == id && meta.getInt("format") == 1)
        val revision = meta.getString("initialSettings")
        check(hashName.matches(revision) && digest(File(dir, "settings/$revision.json").readBytes()) == revision)
        shared.createThread(db, id, revision)
        db.execSQL("INSERT INTO hub.thread_files VALUES(?,?)", arrayOf(id, dir.name))
    }
    fun files(db: SQLiteDatabase, id: String): File = db.query("SELECT folder FROM hub.thread_files WHERE thread_id=?",id).use {
        check(it.moveToFirst())
        val name = it.getString(0)
        check(UUID.fromString(name).toString() == name)
        File(owners,name).also { path -> check(Files.isDirectory(path.toPath(), NOFOLLOW_LINKS)) }
    }
}

internal fun copySidecars(source: File, target: File, assetHashes: Set<String>? = null) {
    val manifest = File(source,"manifest.json")
    check(Files.isRegularFile(manifest.toPath(), NOFOLLOW_LINKS) && manifest.length() in 1..65536)
    File(target, "manifest.json").writeSynced(manifest.readBytes())
    for (category in listOf("settings","assets")) {
        val from = File(source,category); val to = File(target,category)
        check(Files.isDirectory(from.toPath(), NOFOLLOW_LINKS) && to.mkdir())
        for (file in requireNotNull(from.listFiles())) {
            if (file.name.startsWith(".")) continue // unpublished temporary asset/settings file
            if (category == "assets" && assetHashes != null && file.name !in assetHashes) continue
            val hash = if (category == "settings") file.name.removeSuffix(".json") else file.name
            check(hashName.matches(hash) && (category != "settings" || file.name == "$hash.json") &&
                Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS))
            val md = MessageDigest.getInstance("SHA-256")
            FileOutputStream(File(to,file.name)).use { out ->
                file.inputStream().use { it.copyTo(DigestOutputStream(out,md)) }; out.fd.sync()
            }
            val expected = ByteArray(32) { n -> hash.substring(n*2,n*2+2).toInt(16).toByte() }
            check(md.digest().contentEquals(expected)) { "Incomplete thread asset or settings" }
        }
    }
}

internal fun SQLiteDatabase.workspaceIndex(): JSONObject = query("SELECT json FROM hub.workspace_catalog WHERE slot=1").use {
    check(it.moveToFirst()); JSONObject(it.getString(0))
}
internal fun SQLiteDatabase.setWorkspaceIndex(index: JSONObject) =
    execSQL("INSERT OR REPLACE INTO hub.workspace_catalog VALUES(1,?)", arrayOf(index.toString()))

/** copySidecars checked the hash of every file it found. Now check for references whose file was absent. */
private fun SQLiteDatabase.verifyLocalFileReferences(folder: File) {
    fun file(category: String, hash: String, suffix: String = ""): File {
        check(hashName.matches(hash))
        return File(folder, "$category/$hash$suffix").also {
            check(Files.isRegularFile(it.toPath(), NOFOLLOW_LINKS)) { "Missing file for a recorded thread event" }
        }
    }
    for ((hash, size) in effectiveTimelineAssets()) {
        check(file("assets", hash).length() == size) { "Invalid live asset size" }
    }
    query("""SELECT e.kind,e.data FROM evt e WHERE e.kind IN ('DISPATCH','SETTINGS_CHANGED')
        AND NOT EXISTS (SELECT 1 FROM chat_source d WHERE d.deleted=1 AND d.event IN (e.eid,e.parent,e.gen))""").use { rows ->
        while (rows.moveToNext()) {
            val data = JSONObject(rows.getString(1))
            if (data.optBoolean("deleted")) continue
            when (rows.getString(0)) {
                "DISPATCH" -> file("settings", data.getString("settings"), ".json")
                "SETTINGS_CHANGED" -> file("settings", data.getString("revision"), ".json")
            }
        }
    }
}

private fun JSONArray.uniqueThreadIds(read: (Any) -> Any = { it }): Set<String> = buildSet {
    for (i in 0 until length()) {
        val id = read(get(i)) as? String ?: error("Invalid thread identifier")
        checkId(id)
        check(add(id)) { "Duplicate thread identifier" }
    }
}

private fun JSONObject.legacyCatalogIds(): Set<String> {
    decodeWorkspace(getJSONObject("settings"))
    var unsent = false
    return getJSONArray("threads").uniqueThreadIds { row ->
        val entry = row as JSONObject
        when (entry.get("collection")) {
            "unsent" -> { check(!unsent); unsent = true }
            "history", "parked" -> Unit
            else -> error("Invalid thread collection")
        }
        entry.get("id")
    }
}

private fun JSONObject.legacyWrites(previous: JSONObject?, target: Set<String>): Set<String> {
    val writes = getJSONArray("writes").uniqueThreadIds()
    val removed = getJSONArray("removed").uniqueThreadIds()
    check(target.containsAll(writes) && removed.none(target::contains)) { "Invalid thread decision membership" }
    // v65 may already have replaced its index before it crashed cleaning up the journal.
    val old = previous?.legacyCatalogIds().orEmpty()
    check(removed.containsAll(old - target) && writes.containsAll(target - old)) { "Incomplete thread decision" }
    if (previous == null) check(removed.isEmpty()) { "A first catalog cannot remove a published thread" }
    return writes
}

/** Publish only after reopening the staged database and checking its complete thread catalog. */
internal fun openSharedGeneration(root: File, empty: JSONObject): ThreadStoreFiles {
    val active = File(root, sharedStoreFolder)
    if (active.exists()) return ThreadStoreFiles(active).also { files ->
        files.shared.admin().use { db -> db.workspaceIndex() }
        files.shared.ensureForkRoles()
    }
    check(root.isDirectory || root.mkdirs())
    val stage = Files.createTempDirectory(root.toPath(), ".single-").toFile()
    try {
        val target = ThreadStoreFiles(stage)
        target.install()
        val journal = legacyRecord(File(root,"commit.json"))
        val oldIndex = legacyRecord(File(root,"index.json"))
        val index = journal?.getJSONObject("index") ?: oldIndex ?: empty
        val ids = index.legacyCatalogIds()
        val pending = journal?.legacyWrites(oldIndex, ids).orEmpty()
        val nonce = journal?.getString("transaction")
        if (nonce != null) check(UUID.fromString(nonce).toString() == nonce)
        if (oldIndex == null && journal == null) {
            check(Files.notExists(File(root, "index.json.writing").toPath(), NOFOLLOW_LINKS)) {
                "A legacy catalog write has no commit decision"
            }
        }
        // A syntactically valid index can also be missing a committed thread. Only a recorded
        // removal or a provably unpublished prepare accounts for an unlisted thread directory.
        val removed = journal?.getJSONArray("removed")?.uniqueThreadIds().orEmpty()
        verifyUncataloguedThreads(root, stage, ids + removed)
        val entries = index.getJSONArray("threads")
        target.shared.admin().use { db -> db.transaction {
            for (n in 0 until entries.length()) {
                val id = entries.getJSONObject(n).getString("id")
                val source = readLegacyThread(File(root,digest(id.toByteArray(Charsets.UTF_8))),id)
                val files = target.adoptFiles(source.root)
                target.register(db,id,files)
                target.shared.scope(db,id)
                withRecoveredLegacyDatabase(source, stage) { old ->
                    val delta = if (id in pending) legacyRecord(File(source.root,"next-$nonce.json")) else null
                    copyThreadRows(old,db,false, pendingCreation = delta != null)
                    if (id in pending) {
                        val applied = db.readOptionalJson("applied")?.getString("transaction") == nonce
                        if (delta != null) {
                            check(delta.getString("transaction") == nonce && delta.getJSONObject("thread").getString("id") == id)
                            if (!applied) db.applyDelta(delta)
                        } else check(applied) { "Missing prepared thread transaction" }
                    }
                }
                db.indexScopedForkRoles(db.readChat(id).first)
                db.verifyLocalFileReferences(files)
            }
            db.setWorkspaceIndex(index)
        } }
        target.shared.admin().use { verify ->
            check(verify.workspaceIndex().toString() == index.toString())
            check(verify.query("SELECT count(*) FROM hub.thread_registry").use { it.moveToFirst(); it.getInt(0) == entries.length() })
            check(!verify.rawQuery("PRAGMA hub.foreign_key_check",null).use { it.moveToFirst() })
            for (n in 0 until entries.length()) {
                val id = entries.getJSONObject(n).getString("id")
                target.shared.scope(verify,id)
                verify.readChat(id)
                target.files(verify,id)
            }
        }
        Files.move(stage.toPath(),active.toPath(),ATOMIC_MOVE)
        return ThreadStoreFiles(active)
    } finally { if (stage.exists()) stage.deleteRecursively() }
}
