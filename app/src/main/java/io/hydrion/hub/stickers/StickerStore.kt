package io.hydrion.hub.stickers

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.os.Process
import android.provider.DocumentsContract
import androidx.core.content.FileProvider
import io.hydrion.hub.model.Attachment
import io.hydrion.hub.timeline.digest
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.util.zip.GZIPInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.max
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal val storageKey = Regex("[a-f0-9]{64}")

internal fun imageInfo(bytes: ByteArray): BitmapFactory.Options {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    require(bounds.outWidth in 1..16384 && bounds.outHeight in 1..16384 &&
        bounds.outWidth.toLong() * bounds.outHeight <= 64_000_000L)
    return bounds
}

internal fun stickerBitmap(bytes: ByteArray, edge: Int): Bitmap {
    val options = imageInfo(bytes)
    val length = max(options.outWidth, options.outHeight)
    if (Build.VERSION.SDK_INT >= 28) {
        return ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { decoder, _, _ ->
            if (length > edge) decoder.setTargetSize(
                max(1, options.outWidth * edge / length), max(1, options.outHeight * edge / length))
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
    }
    options.inJustDecodeBounds = false
    options.inSampleSize = 1
    while (length / options.inSampleSize > edge * 2) options.inSampleSize *= 2
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: throw IOException("Bad sticker")
}

internal fun validateStickerVideo(bytes: ByteArray) {
    require(bytes.size in 33..MAX_STICKER_BYTES && ByteBuffer.wrap(bytes).int == 0x1a45dfa3)
    require("webm" in String(bytes, 0, minOf(256, bytes.size), Charsets.ISO_8859_1))
}

internal fun Sticker.metadata(byteCount: Long = size.toLong()) = JSONObject()
    .put("pack", pack).put("title", title).put("number", number).put("emoji", emoji)
    .put("format", format.name).put("width", width).put("height", height).put("size", byteCount)

/** A sticker becomes visible only when its original, metadata and (if needed) poster are all durable. */
internal class StickerStore(private val context: Context) {
    internal val cacheDirectory get() = context.cacheDir
    internal val root get() = File(context.noBackupFilesDir, "sticker-shelf")
    internal val publication by lazy { StickerPublication(root, stickerIndex(context)) }

    private fun dir(key: String) = File(root, key.also { require(storageKey.matches(it)) })
    fun original(item: Sticker) = File(dir(item.key), "original." + item.format.extension)
    private fun photo(item: Sticker) = if (item.format.usePoster) File(dir(item.key), "poster.webp") else original(item)

    fun load(): List<Sticker> = synchronized(stickerShelfLock) {
        val withheld = publication.settleForRead()
        installed().mapNotNull { if (it.name in withheld) null else readItem(it) }
    }

    internal fun installed() = root.listFiles().orEmpty()
        .filter { storageKey.matches(it.name) && Files.isDirectory(it.toPath(), NOFOLLOW_LINKS) }
        .sortedByDescending { it.lastModified() }

    fun find(key: String): Sticker? {
        val folder = dir(key)
        fun read() = folder.takeIf { Files.isDirectory(it.toPath(), NOFOLLOW_LINKS) }?.let(::readItem)
        // Keep normal lookups lock-free, including those made during index migration.
        if (!publication.active) {
            val found = read()
            if (!publication.active) return found
        }
        return synchronized(stickerShelfLock) {
            if (key in publication.settleForRead()) null else read()
        }
    }

    private fun readItem(folder: File): Sticker? = try {
        val json = JSONObject(File(folder, "item.json").readText())
        val item = Sticker(folder.name, json.getString("pack"), json.getString("title"), json.getInt("number"),
            json.getString("emoji"), StickerFormat.valueOf(json.getString("format")), json.getInt("width"),
            json.getInt("height"), json.getInt("size"))
        require(item.size in 1..MAX_STICKER_BYTES && original(item).length() == item.size.toLong())
        require(Files.isRegularFile(original(item).toPath(), NOFOLLOW_LINKS))
        if (item.format.usePoster) require(Files.isRegularFile(photo(item).toPath(), NOFOLLOW_LINKS) &&
            photo(item).length() in 1L..MAX_STICKER_BYTES.toLong())
        item
    } catch (_: Exception) {
        // An interrupted or damaged entry must not hide another pack.
        null
    }

    internal fun checkDocument(uri: Uri, permission: Int) {
        val path = uri.pathSegments
        require(uri.scheme == "content" && !uri.authority.isNullOrBlank() && uri.fragment == null)
        require(path.isNotEmpty() && !DocumentsContract.isTreeUri(uri) &&
            !(path.first() == "document" && path.size == 3 && path.last() == "children"))
        require(uri.authority?.substringAfterLast('@') != context.packageName + ".images")
        if (context.checkUriPermission(uri, Process.myPid(), Process.myUid(), permission) != PackageManager.PERMISSION_GRANTED)
            throw SecurityException("Missing sticker document grant")
    }

    fun importImage(uri: Uri): Sticker {
        checkDocument(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val bytes = context.contentResolver.openInputStream(uri)?.use { it.readStickerBytes(MAX_STICKER_BYTES) }
            ?: throw IOException("Unreadable image")
        return importImage(bytes)
    }

    internal fun importImage(bytes: ByteArray): Sticker {
        require(bytes.size in 1..MAX_STICKER_BYTES)
        val info = imageInfo(bytes)
        val type = StickerFormat.entries.first { it.mime == info.outMimeType && !it.usePoster }
        val item = Sticker(digest(bytes), LOCAL_STICKER_PACK, "", 0, "", type, info.outWidth, info.outHeight, bytes.size)
        return install(item, bytes, null)
    }

    internal fun validateMedia(item: Sticker, bytes: ByteArray, poster: ByteArray?) {
        require(bytes.size in 1..MAX_STICKER_BYTES && (item.size == 0 || item.size == bytes.size))
        when (item.format) {
            StickerFormat.Video -> validateStickerVideo(bytes)
            StickerFormat.Animated -> {
                val data = GZIPInputStream(bytes.inputStream()).use { it.readStickerBytes(1024 * 1024) }
                require(JSONObject(data.toString(Charsets.UTF_8)).has("layers"))
            }
            else -> {
                require(imageInfo(bytes).outMimeType == item.format.mime)
                stickerBitmap(bytes, 96).recycle()
            }
        }
        if (item.format.usePoster) {
            require(poster != null && imageInfo(poster).outMimeType == StickerFormat.WebP.mime)
            stickerBitmap(poster, 96).recycle()
        }
    }

    fun install(item: Sticker, bytes: ByteArray, poster: ByteArray?): Sticker {
        validateMedia(item, bytes, poster)
        return synchronized(stickerShelfLock) { publish(item.copy(size = bytes.size), bytes, poster) }
    }

    private fun publish(saved: Sticker, bytes: ByteArray, poster: ByteArray?): Sticker {
        publication.settle()
        val target = dir(saved.key)
        if (target.exists()) {
            require(Files.isDirectory(target.toPath(), NOFOLLOW_LINKS))
            readItem(target)?.let { return it }
        }
        Files.createDirectories(root.toPath())
        val stage = Files.createTempDirectory(root.toPath(), ".incoming-").toFile()
        try {
            File(stage, original(saved).name).writeBytes(bytes)
            if (saved.format.usePoster) File(stage, "poster.webp").writeBytes(requireNotNull(poster))
            File(stage, "item.json").writeText(saved.metadata().toString())
            // Permit re-importing a broken entry only once its replacement is ready.
            if (target.exists()) {
                readItem(target)?.let { return it }
                if (!target.deleteRecursively()) throw IOException("Cannot repair sticker")
            }
            Files.move(stage.toPath(), target.toPath(), ATOMIC_MOVE)
        } finally {
            if (stage.exists()) stage.deleteRecursively()
        }
        return saved
    }

    fun thumbnail(item: Sticker, edge: Int) = stickerBitmap(photo(item).readBytes(), edge)

    fun remove(item: Sticker) = synchronized(stickerShelfLock) {
        publication.settle()
        if (!dir(item.key).deleteRecursively()) throw IOException("Cannot remove sticker")
    }

    /** Draft files belong to the chat, so removing a sticker later cannot break a message or backup. */
    suspend fun attach(item: Sticker, accept: (Attachment) -> Boolean) = withContext(Dispatchers.IO) {
        val format = if (item.format.usePoster) StickerFormat.WebP else item.format
        val directory = File(context.filesDir, "restored-attachments")
        Files.createDirectories(directory.toPath())
        require(Files.isDirectory(directory.toPath(), NOFOLLOW_LINKS))
        val copy = File.createTempFile("picked-", ".${format.extension}", directory)
        var accepted = false
        try {
            photo(item).inputStream().use { input -> copy.outputStream().use { input.copyTo(it) } }
            val uri = FileProvider.getUriForFile(context, context.packageName + ".images", copy)
            val label = item.filename.substringBeforeLast('.') + "." + format.extension
            val file = Attachment(item.attachmentId, label, uri = uri.toString(), mimeType = format.mime)
            withContext(Dispatchers.Main.immediate) { accepted = accept(file) }
        } finally {
            if (!accepted) copy.delete()
        }
    }

    internal fun openExportDocument(uri: Uri): OutputStream {
        checkDocument(uri, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        return context.contentResolver.openOutputStream(uri, "wt") ?: throw IOException("No output stream")
    }

    fun export(items: List<Sticker>, uri: Uri, archive: Boolean) {
        openExportDocument(uri).use { writeOriginals(items, it, archive) }
    }

    internal fun writeOriginals(items: List<Sticker>, output: OutputStream, archive: Boolean) {
        require(items.isNotEmpty())
        if (!archive) {
            original(items.single()).inputStream().use { it.copyTo(output) }
            return
        }
        ZipOutputStream(output).use { zip ->
            val contents = JSONArray()
            items.forEachIndexed { index, item ->
                val name = (index + 1).toString().padStart(3, '0') + "." + item.format.extension
                zip.putNextEntry(ZipEntry(name))
                val written = original(item).inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
                contents.put(item.metadata(written).put("file", name).also { it.remove("pack") })
            }
            zip.putNextEntry(ZipEntry("stickers.json"))
            zip.write(contents.toString(2).toByteArray())
            zip.closeEntry()
        }
    }
}
