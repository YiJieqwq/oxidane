package io.hydrion.hub.stickers

import io.hydrion.hub.model.packageJson
import io.hydrion.hub.model.writeSynced
import io.hydrion.hub.timeline.digest
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject

private const val FORMAT = "oxidane.sticker-library"
private const val MANIFEST = "library.json"
private const val MAX_ITEMS = 4096
private const val MAX_METADATA = 8 * 1024 * 1024
private const val MAX_MEDIA = 256L * 1024 * 1024
internal const val MAX_STICKER_ZIP = MAX_MEDIA + MAX_METADATA + 4 * 1024 * 1024

internal data class BackupSticker(
    val item: Sticker, val note: StickerNote, val sha: String, val posterSha: String?, val address: BackupAddress?,
) {
    val original get() = "original." + item.format.extension
    val path get() = "stickers/" + item.key + "/"

    fun encode(): JSONObject = item.metadata().put("key", item.key).put("name", item.filename)
        .put("caption", note.caption).put("favorite", note.favorite)
        .put("sha256", sha).put("posterSha256", posterSha ?: JSONObject.NULL)
        .put("address", address?.let {
            JSONObject().put("id", it.uuid).put("packId", it.pack.uuid).put("origin", it.pack.origin)
                .put("zone", it.pack.zone).put("slot", it.slot)
        } ?: JSONObject.NULL)
}

private fun JSONObject.text(name: String, limit: Int): String = (get(name) as String).also {
    require(it.length <= limit && Charsets.UTF_8.newEncoder().canEncode(it))
}

private fun JSONObject.sticker(key: String): Sticker {
    require(storageKey.matches(key))
    val item = Sticker(key, text("pack", 64), text("title", 160), get("number") as Int, text("emoji", 64),
        StickerFormat.valueOf(text("format", 16)), get("width") as Int, get("height") as Int, get("size") as Int)
    require(item.size in 1..MAX_STICKER_BYTES)
    if (item.pack == LOCAL_STICKER_PACK) {
        require(item.number == 0 && !item.format.usePoster && item.width in 1..16384 && item.height in 1..16384)
    } else {
        require(storageKey.matches(item.pack) && item.number in 1..200 && item.title.isNotBlank())
        require(item.format.usePoster || item.format == StickerFormat.WebP)
        require(item.width in 1..4096 && item.height in 1..4096)
    }
    return item
}

private fun JSONObject.note(): StickerNote {
    val caption = text("caption", 640)
    require(caption.codePointCount(0, caption.length) <= 320)
    return StickerNote(caption, get("favorite") as Boolean)
}

private fun decodeEntry(obj: JSONObject): BackupSticker {
    val item = obj.sticker(obj.text("key", 64))
    require(obj.text("name", 96) == item.filename)
    val address = obj.get("address").takeUnless { it === JSONObject.NULL }?.let {
        val data = it as JSONObject
        require(data.length() == 5)
        BackupAddress(data.text("id", 36),
            BackupPack(data.text("packId", 36), data.text("origin", 80), data.get("zone") as Int),
            data.get("slot") as Int)
    }
    val poster = if (item.format.usePoster) obj.text("posterSha256", 64)
        else null.also { require(obj.get("posterSha256") === JSONObject.NULL) }
    val entry = BackupSticker(item, obj.note(), obj.text("sha256", 64), poster, address)
    require(obj.length() == entry.encode().length())
    return entry
}

private fun File.bounded(limit: Int): ByteArray {
    require(Files.isRegularFile(toPath(), NOFOLLOW_LINKS) && length() in 1L..limit.toLong())
    return inputStream().use { it.readStickerBytes(limit) }
}

private fun ZipOutputStream.add(name: String, data: ByteArray) {
    // The artwork is already encoded. Store it without another compression pass.
    putNextEntry(ZipEntry(name).apply {
        method = ZipEntry.STORED
        size = data.size.toLong()
        crc = CRC32().apply { update(data) }.value
    })
    write(data)
    closeEntry()
}

private fun StickerStore.checkArtwork(entry: BackupSticker, bytes: ByteArray, poster: ByteArray?) {
    val item = entry.item
    require(bytes.size == item.size && digest(bytes) == entry.sha && poster?.let(::digest) == entry.posterSha)
    if (item.pack == LOCAL_STICKER_PACK) {
        require(item.key == entry.sha)
        val info = imageInfo(bytes)
        require(info.outWidth == item.width && info.outHeight == item.height)
    }
    validateMedia(item, bytes, poster)
}

internal class EmptyStickerShelf : Exception()

// Use the installed manifest, not the forgiving UI scan which omits damaged originals.
internal fun StickerStore.packLibrary(file: File, book: ChatStickerStore) = synchronized(stickerShelfLock) {
    publication.settle()
    if (Files.notExists(root.toPath(), NOFOLLOW_LINKS)) throw EmptyStickerShelf()
    check(Files.isDirectory(root.toPath(), NOFOLLOW_LINKS))
    val folders = checkNotNull(root.listFiles()).filter { storageKey.matches(it.name) }
        .sortedByDescending { it.lastModified() }
    if (folders.isEmpty()) throw EmptyStickerShelf()
    require(folders.size <= MAX_ITEMS)
    val addresses = book.readAddresses { it.stickerBackupAddresses(folders.mapTo(hashSetOf()) { f -> f.name }) }
    var total = 0L
    ZipOutputStream(file.outputStream().buffered()).use { zip ->
        val entries = folders.map { dir ->
            require(Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS))
            val meta = packageJson(dir.resolve("item.json").bounded(16 * 1024))
            val item = meta.sticker(dir.name)
            require(meta.length() == item.metadata().length())
            val personal = dir.resolve("note.json")
            val note = if (Files.notExists(personal.toPath(), NOFOLLOW_LINKS)) StickerNote()
                else packageJson(personal.bounded(16 * 1024)).also { require(it.length() == 2) }.note()
            val bytes = original(item).bounded(MAX_STICKER_BYTES)
            val poster = if (item.format.usePoster) dir.resolve("poster.webp").bounded(MAX_STICKER_BYTES) else null
            total += bytes.size + (poster?.size ?: 0)
            require(total <= MAX_MEDIA)
            val entry = BackupSticker(item, note, digest(bytes), poster?.let(::digest), addresses[item.key])
            checkArtwork(entry, bytes, poster)
            zip.add(entry.path + entry.original, bytes)
            if (poster != null) zip.add(entry.path + "poster.webp", poster)
            entry
        }
        checkStickerIdentities(entries)
        val data = JSONObject().put("format", FORMAT).put("version", 1)
            .put("items", JSONArray().apply { entries.forEach { put(it.encode()) } }).toString().toByteArray()
        require(data.size <= MAX_METADATA)
        zip.add(MANIFEST, data)
        zip.add("library.sha256", digest(data).toByteArray())
    }
    require(file.length() in 1..MAX_STICKER_ZIP)
}

private fun ZipFile.bytes(name: String, limit: Int): ByteArray {
    val entry = requireNotNull(getEntry(name))
    require(!entry.isDirectory && entry.size in 1L..limit.toLong())
    val data = getInputStream(entry).use { it.readStickerBytes(entry.size.toInt()) }
    require(data.size.toLong() == entry.size && CRC32().apply { update(data) }.value == entry.crc)
    return data
}

internal data class StickerManifest(val sha: String, val entries: List<BackupSticker>)

// Preview and commit read the same private copy. No ZIP member name is used as a filesystem path.
internal fun StickerStore.unpackLibrary(file: File, expected: String? = null, stage: File? = null): StickerManifest {
    require(Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) && file.length() in 1..MAX_STICKER_ZIP)
    return ZipFile(file).use { zip ->
        require(zip.size() in 3..(MAX_ITEMS * 2 + 2))
        val names = hashSetOf<String>()
        var total = 0L
        for (entry in zip.entries()) {
            require(!entry.isDirectory && names.add(entry.name))
            if (entry.name != MANIFEST && entry.name != "library.sha256") {
                require(entry.size in 1L..MAX_STICKER_BYTES.toLong())
                total += entry.size
                require(total <= MAX_MEDIA)
            }
        }
        val data = zip.bytes(MANIFEST, MAX_METADATA)
        val sha = digest(data)
        require(zip.bytes("library.sha256", 64).contentEquals(sha.toByteArray()))
        require(expected == null || sha == expected)
        val manifest = packageJson(data)
        require(manifest.length() == 3 && manifest.get("format") == FORMAT && manifest.get("version") == 1)
        val array = manifest.getJSONArray("items")
        require(array.length() in 1..MAX_ITEMS)
        val entries = List(array.length()) { decodeEntry(array.getJSONObject(it)) }
        checkStickerIdentities(entries)
        require(names.size == 2 + entries.size + entries.count { it.item.format.usePoster })
        val installed = System.currentTimeMillis()
        entries.forEachIndexed { i, entry ->
            val item = entry.item
            val bytes = zip.bytes(entry.path + entry.original, item.size)
            val poster = if (item.format.usePoster) zip.bytes(entry.path + "poster.webp", MAX_STICKER_BYTES) else null
            checkArtwork(entry, bytes, poster)
            if (stage != null) {
                val folder = Files.createDirectory(stage.resolve(item.key).toPath()).toFile()
                folder.resolve(entry.original).writeSynced(bytes)
                if (poster != null) folder.resolve("poster.webp").writeSynced(poster)
                folder.resolve("item.json").writeSynced(item.metadata().toString().toByteArray())
                if (entry.note != StickerNote()) folder.resolve("note.json").writeSynced(entry.note.json().toString().toByteArray())
                // Preserve library order, including unnumbered local images, across a cold scan.
                check(folder.setLastModified(installed - i * 1000L))
            }
        }
        StickerManifest(sha, entries)
    }
}
