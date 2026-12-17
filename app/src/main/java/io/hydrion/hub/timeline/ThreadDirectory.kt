package io.hydrion.hub.timeline

import android.database.sqlite.SQLiteDatabase
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.security.DigestInputStream
import java.nio.file.LinkOption
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.security.MessageDigest

private val hexDigits = "0123456789abcdef".toCharArray()
internal fun digest(bytes: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(bytes))
private fun hex(bytes: ByteArray): String = buildString(64) {
    for (b in bytes) {
        append(hexDigits[(b.toInt() and 255) ushr 4])
        append(hexDigits[b.toInt() and 15])
    }
}
internal fun checkId(id: String) {
    require(id.isNotBlank() && id.length <= 512 && id.none { it.isISOControl() }) { "Invalid identifier" }
}
private val revisionPattern = Regex("[a-f0-9]{64}")

/** An explicitly supplied app-owned directory. There is no default path into live chat storage. */
internal class ThreadDirectory private constructor(val root: File, val id: String, val initialSettings: String) {
    fun verifyDatabase(db: SQLiteDatabase) {
        check(db.version == 1)
        db.query("SELECT thread,initial_settings FROM thread_meta").use {
            check(it.moveToFirst() && it.getString(0) == id && it.getString(1) == initialSettings &&
                !it.moveToNext()) { "Manifest and database disagree" }
        }
    }

    fun register(settings: TimelineSettings): String {
        require((settings.provider == null) == (settings.model == null))
        listOfNotNull(settings.assistant, settings.provider, settings.model).forEach(::checkId)
        val bytes = JSONObject().put("assistant", settings.assistant).put("provider", settings.provider)
            .put("model", settings.model).toString().toByteArray()
        val rev = digest(bytes)
        val dir = File(root, "settings")
        val file = File(dir, "$rev.json")
        if (!file.exists()) {
            val tmp = Files.createTempFile(dir.toPath(), ".writing-", ".tmp").toFile()
            try {
                FileOutputStream(tmp).use { it.write(bytes); it.fd.sync() }
                try {
                    Files.move(tmp.toPath(), file.toPath())
                } catch (_: FileAlreadyExistsException) {
                    // Another writer published the same immutable revision.
                }
            } finally {
                tmp.delete()
            }
        }
        check(file.readBytes().contentEquals(bytes)) { "Settings revision mismatch" }
        return rev
    }

    fun settings(revision: String): TimelineSettings {
        require(revisionPattern.matches(revision))
        val bytes = File(File(root, "settings"), "$revision.json").readBytes()
        check(digest(bytes) == revision) { "Corrupt settings revision" }
        val obj = JSONObject(bytes.toString(Charsets.UTF_8))
        return TimelineSettings(obj.getString("assistant"), obj.optional("provider"), obj.optional("model")).also {
            require((it.provider == null) == (it.model == null))
        }
    }

    /** Only bytes explicitly supplied by the caller enter assets/. No workspace paths are accepted. */
    fun registerAsset(input: InputStream): AppAsset {
        val assets = File(root, "assets")
        val tmp = Files.createTempFile(assets.toPath(), ".asset-", ".tmp").toFile()
        val hash = MessageDigest.getInstance("SHA-256")
        try {
            val length = FileOutputStream(tmp).use { out ->
                val size = DigestInputStream(input, hash).copyTo(out)
                out.fd.sync()
                size
            }
            val asset = AppAsset(hex(hash.digest()), length)
            val target = File(assets, asset.hash)
            try {
                Files.move(tmp.toPath(), target.toPath())
            } catch (_: FileAlreadyExistsException) {
                verifyAsset(asset)
            }
            return asset
        } finally {
            tmp.delete()
        }
    }

    fun verifyAsset(asset: AppAsset) {
        require(revisionPattern.matches(asset.hash))
        val file = File(File(root, "assets"), asset.hash)
        require(Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS) && file.length() == asset.size)
        val hash = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                hash.update(buffer, 0, read)
            }
        }
        require(hex(hash.digest()) == asset.hash) { "Asset content mismatch" }
    }

    companion object {
        fun create(parent: File, id: String, settings: TimelineSettings, directoryName: String = id): ThreadDirectory {
            checkId(id)
            require(directoryName.matches(Regex("[a-zA-Z0-9_-]{1,128}")) && parent.isDirectory)
            val dest = File(parent, directoryName)
            require(!dest.exists()) { "Thread already exists" }
            val stage = Files.createTempDirectory(parent.toPath(), ".creating-").toFile()
            try {
                check(File(stage, "settings").mkdir() && File(stage, "assets").mkdir())
                val revision = ThreadDirectory(stage, id, "").register(settings)
                val manifest = JSONObject().put("format", 1).put("thread", id).put("initialSettings", revision)
                FileOutputStream(File(stage, "manifest.json")).use {
                    it.write(manifest.toString().toByteArray()); it.fd.sync()
                }
                SQLiteDatabase.openOrCreateDatabase(File(stage, "timeline.db"), null).use { db ->
                    db.beginTransaction()
                    try {
                        TimelineSchema.install(db)
                        db.execSQL("INSERT INTO thread_meta VALUES (?,?)", arrayOf(id, revision))
                        db.version = 1
                        db.setTransactionSuccessful()
                    } finally {
                        db.endTransaction()
                    }
                }
                Files.move(stage.toPath(), dest.toPath())
                return ThreadDirectory(dest, id, revision)
            } finally {
                if (stage.exists()) stage.deleteRecursively()
            }
        }

        fun read(root: File, expectedThread: String? = null): ThreadDirectory {
            val manifest = JSONObject(File(root, "manifest.json").readText())
            require(manifest.getInt("format") == 1) { "Unsupported thread format" }
            val dir = ThreadDirectory(root, manifest.getString("thread"), manifest.getString("initialSettings"))
            require(expectedThread == null || dir.id == expectedThread) { "Thread identity mismatch" }
            dir.settings(dir.initialSettings)
            require(File(root, "timeline.db").isFile && File(root, "assets").isDirectory)
            return dir
        }
    }
}

internal object TimelineSchema {
    fun install(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE thread_meta(thread TEXT PRIMARY KEY, initial_settings TEXT NOT NULL)")
        db.execSQL("CREATE TABLE text_body(hash TEXT PRIMARY KEY)")
        db.execSQL("""CREATE TABLE text_chunk(hash TEXT NOT NULL REFERENCES text_body(hash),
            part INTEGER NOT NULL, bytes BLOB NOT NULL, PRIMARY KEY(hash,part))""")
        db.execSQL("CREATE TABLE provider_body(hash TEXT PRIMARY KEY, body BLOB NOT NULL)")
        db.execSQL("""CREATE TABLE evt(
            seq INTEGER PRIMARY KEY, eid TEXT NOT NULL UNIQUE, kind TEXT NOT NULL,
            turn TEXT NOT NULL, gen TEXT, parent TEXT, subject TEXT, ordinal INTEGER,
            observed INTEGER NOT NULL, origin TEXT NOT NULL, clock_run TEXT, elapsed INTEGER,
            source_event TEXT, data TEXT NOT NULL,
            FOREIGN KEY(parent) REFERENCES evt(eid))""")
        db.execSQL("""CREATE TABLE sent_ref(dispatch TEXT NOT NULL REFERENCES evt(eid), pos INTEGER NOT NULL,
            event_id TEXT NOT NULL REFERENCES evt(eid), text_hash TEXT REFERENCES text_body(hash),
            opaque_hash TEXT REFERENCES provider_body(hash), asset_hash TEXT,
            CHECK ((text_hash IS NOT NULL) + (opaque_hash IS NOT NULL) + (asset_hash IS NOT NULL) = 1),
            PRIMARY KEY(dispatch,pos))""")
        db.execSQL("CREATE INDEX sent_event ON sent_ref(dispatch,event_id)")
        db.execSQL("CREATE TABLE evt_alias(alias TEXT PRIMARY KEY, canonical TEXT NOT NULL REFERENCES evt(eid))")
        db.execSQL("CREATE UNIQUE INDEX numbered ON evt(kind, ifnull(parent,''), ordinal) WHERE ordinal IS NOT NULL")
        db.execSQL("CREATE INDEX by_turn ON evt(turn, seq)")
        db.execSQL("CREATE INDEX by_generation ON evt(gen, seq)")
        db.execSQL("CREATE INDEX by_parent ON evt(kind, parent, subject, seq)")
        db.execSQL("CREATE INDEX response_alias ON evt(gen, subject, seq) WHERE kind='RESPONSE'")
        db.execSQL("""CREATE TABLE delivery_key(response TEXT NOT NULL REFERENCES evt(eid), source_key TEXT NOT NULL,
            canonical TEXT NOT NULL REFERENCES evt(eid), PRIMARY KEY(response, source_key))""")
        db.execSQL("CREATE INDEX generation_state ON evt(gen,kind,seq)")
        db.execSQL("CREATE INDEX settings_changes ON evt(kind, seq)")
        db.execSQL("CREATE INDEX output_changes ON evt(parent, seq) WHERE kind='TOOL_OUTPUT'")
        db.execSQL("CREATE INDEX chat_page ON evt(gen, seq) WHERE kind IN ('INPUT','ITEM_BEGIN')")
    }
}
