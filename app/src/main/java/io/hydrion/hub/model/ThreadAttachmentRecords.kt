package io.hydrion.hub.model

import android.database.sqlite.SQLiteDatabase
import io.hydrion.hub.timeline.digest
import io.hydrion.hub.timeline.query
import java.net.URI
import org.json.JSONObject

internal const val THREAD_BLOB = "thread-blob:"
internal const val THREAD_IMAGE = "thread-image:"
internal const val THREAD_MEDIA_LIMIT = 1024
internal val threadMediaHash = Regex("[0-9a-f]{64}")
private val demoImageKey = Regex("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}-[0-9]+")
private val capabilityId = Regex("(?i)^(?:[a-z][a-z0-9+.-]*://|(?:content|file):|[a-z]:[/\\\\]|[/\\\\])")

internal fun portableImageKey(wire: String): Pair<String, String> {
    require(wire.startsWith(THREAD_IMAGE))
    val hash = wire.removePrefix(THREAD_IMAGE).substringBefore(':')
    require(threadMediaHash.matches(hash))
    val key = wire.removePrefix(THREAD_IMAGE + hash + ":")
    GeneratedImageStore.dimensions(key)
    return hash to key
}

internal fun portableBlobHash(wire: String): String {
    require(wire.startsWith(THREAD_BLOB))
    return wire.removePrefix(THREAD_BLOB).also { require(threadMediaHash.matches(it)) }
}

private fun guestReference(raw: String, id: String): Boolean {
    // The runtime's guest paths are labels. They are never inputs to a file/content reader.
    val own = "/workspace-" + id
    val path = if (raw.startsWith("workspace:/")) {
        val ref = URI(raw)
        require((ref.rawAuthority == null || ref.rawAuthority == id) && ref.rawQuery == null && ref.rawFragment == null)
        ref.path
    } else {
        if (raw != "/workspace" && !raw.startsWith("/workspace/") && raw != own && !raw.startsWith(own + "/")) return false
        raw
    }
    require(path.length <= 4096 && path.none { it.isISOControl() || it == '\\' } &&
        path.drop(1).split('/').none { it.isEmpty() || it == "." || it == ".." })
    return true
}

internal class PortableThreadMedia(val picked: Set<String>, val generated: Map<String, String>) {
    val hashes: Set<String> get() = picked + generated.values
}

internal fun portableThreadMedia(db: SQLiteDatabase, threadId: String): PortableThreadMedia {
    val picked = linkedSetOf<String>()
    val generated = linkedMapOf<String, String>()
    mapThreadAttachments(db, threadId, rewrite = false, portableIds = false,
        picked = { uri, _ ->
            picked.add(portableBlobHash(uri))
            require(picked.size + generated.size <= THREAD_MEDIA_LIMIT)
            uri
        }, image = { wire ->
            val (hash, key) = portableImageKey(wire)
            val prior = generated.put(key, hash)
            require(prior == null || prior == hash) { "Conflicting generated image identity" }
            require(picked.size + generated.size <= THREAD_MEDIA_LIMIT)
            wire
        })
    return PortableThreadMedia(picked, generated)
}

internal fun referencedThreadMedia(db: SQLiteDatabase, threadId: String): Set<String> = portableThreadMedia(db, threadId).hashes

/** Read one selected thread's records in revision order. Preserve other JSON fields and empty arrays exactly.
 * A read-only pass never writes, and the caller only enables rewriting on a private staging copy. */
internal fun mapThreadAttachments(
    db: SQLiteDatabase, threadId: String, rewrite: Boolean, portableIds: Boolean,
    picked: (String, String) -> String, image: (String) -> String,
): Boolean {
    db.query("SELECT thread FROM thread_meta").use { rows ->
        require(rows.moveToFirst() && rows.getString(0) == threadId && !rows.moveToNext())
    }
    val hasRevisions = db.query("SELECT 1 FROM sqlite_master WHERE type='table' AND name='chat_revision'").use { it.moveToFirst() }
    if (!hasRevisions) {
        // A foundation-only Timeline has no ordinary chat records. A different saved-chat schema is not silently exported.
        require(!db.query("SELECT 1 FROM sqlite_master WHERE type='table' AND name='saved_part'").use { it.moveToFirst() })
        return false
    }
    val header = db.readJson("thread")
    require(header.getString("id") == threadId && header.getJSONArray("messages").length() == 0 &&
        (header.isNull("messageVersions") || header.getJSONObject("messageVersions").length() == 0))
    require(!db.query("""SELECT 1 FROM saved_part p WHERE p.owner NOT IN ('thread','draft','applied')
        AND (substr(p.owner,1,5)<>'body:' OR NOT EXISTS
        (SELECT 1 FROM chat_revision r WHERE r.source=substr(p.owner,6))) LIMIT 1""").use { it.moveToFirst() }) {
        "Unexpected attachment record owner"
    }
    var changed = false
    fun mapImage(value: String): String = if (demoImageKey.matches(value)) value else image(value)
    fun record(owner: String, data: JSONObject, payload: JSONObject) {
        var edited = false
        if (payload.has("attachments")) {
            val rows = payload.getJSONArray("attachments")
            val ids = mutableSetOf<String>()
            for (i in 0 until rows.length()) {
                val row = rows.getJSONObject(i)
                val id = row.getString("id")
                val uri = if (row.isNull("uri")) null else row.getString("uri")
                val key = if (row.isNull("imageKey")) null else row.getString("imageKey")
                val name = row.getString("name")
                if (uri.isNullOrBlank() && key.isNullOrBlank()) throw UnreadableOriginals(setOf(name))
                val capability = id == uri || capabilityId.containsMatchIn(id)
                val newId = if (portableIds && capability) "attachment-" + digest(id.toByteArray(Charsets.UTF_8)) else id
                require((portableIds || !capability) && newId.isNotBlank() && ids.add(newId))
                if (newId != id) { row.put("id", newId); edited = true }
                if (uri != null && !guestReference(uri, threadId)) {
                    val replacement = picked(uri, name)
                    if (replacement != uri) { row.put("uri", replacement); edited = true }
                }
                if (key != null) {
                    val replacement = mapImage(key)
                    if (replacement != key) { row.put("imageKey", replacement); edited = true }
                }
            }
        }
        if (payload.has("imageKeys")) {
            val rows = payload.getJSONArray("imageKeys")
            for (i in 0 until rows.length()) {
                val key = rows.getString(i)
                val replacement = mapImage(key)
                if (replacement != key) { rows.put(i, replacement); edited = true }
            }
        }
        if (rewrite && edited) {
            db.execSQL("DELETE FROM saved_part WHERE owner=?", arrayOf(owner))
            db.writeJson(owner, data)
        }
        changed = changed || edited
    }
    val deletedSources = db.query("SELECT source FROM chat_source WHERE deleted=1").use { rows ->
        buildSet { while (rows.moveToNext()) add(rows.getString(0)) }
    }
    db.query("SELECT source,slot FROM chat_revision ORDER BY position,version").use { rows ->
        while (rows.moveToNext()) {
            val source = rows.getString(0)
            val owner = "body:" + source
            val body = db.readJson(owner)
            val slot = rows.getString(1)
            require(body.getString("id") == slot && body.optString("source", slot) == source)
            if (!body.isNull("promptSource") && body.getString("promptSource") in deletedSources) {
                require(body.optString("prompt").isEmpty() &&
                    (body.isNull("attachments") || body.getJSONArray("attachments").length() == 0)) {
                    "A deleted prompt still has a retained copy"
                }
            }
            record(owner, body, body)
        }
    }
    db.readOptionalJson("draft")?.let { data ->
        require(data.length() == 1 && data.has(threadId))
        record("draft", data, data.getJSONObject(threadId))
    }
    return changed
}
