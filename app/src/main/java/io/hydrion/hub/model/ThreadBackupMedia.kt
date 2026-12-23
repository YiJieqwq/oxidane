package io.hydrion.hub.model

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Process
import android.provider.DocumentsContract
import androidx.core.content.FileProvider
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.READ
import java.security.DigestOutputStream
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

private const val maxMedia = 256L * 1024 * 1024

internal class ThreadAttachmentUnavailable(val reason: Reason) : IOException(reason.name) {
    enum class Reason { MissingOriginal, MissingPermission, UnsupportedSource }
}

private fun unsupported(): Nothing = throw ThreadAttachmentUnavailable(ThreadAttachmentUnavailable.Reason.UnsupportedSource)

private fun attachmentUri(raw: String): URI {
    if (raw.length !in 1..8192) unsupported()
    val ref = try { URI(raw) } catch (_: java.net.URISyntaxException) { unsupported() }
    if (ref.scheme != "content" || ref.rawAuthority.isNullOrBlank() || ref.rawUserInfo != null ||
        ref.rawFragment != null || ref.port != -1) unsupported()
    return ref
}

internal fun localThreadFile(context: Context, raw: String): File {
    val ref = attachmentUri(raw)
    if (ref.rawAuthority != context.packageName + ".images") unsupported()
    if (ref.rawQuery != null) unsupported()
    val parts = ref.rawPath.orEmpty().removePrefix("/").split('/')
    if (parts.size != 2) unsupported()
    val name = parts[1]
    val dir = when (parts[0]) {
        "camera" -> File(context.filesDir, "camera-attachments").takeIf { name.matches(Regex("Photo-[A-Za-z0-9_-]+\\.jpg")) }
        "generated" -> File(context.cacheDir, "copies").takeIf { name.matches(Regex("HydrionHub-[A-Za-z0-9_-]+\\.png")) }
        "restored" -> File(context.filesDir, "restored-attachments").takeIf {
            threadMediaHash.matches(name) || pickedAttachmentName.matches(name) || name.matches(Regex("thread-[A-Za-z0-9_-]+\\.asset"))
        }
        else -> null
    } ?: unsupported()
    if (!Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS)) throw FileNotFoundException()
    val file = File(dir, name)
    if (!Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) throw FileNotFoundException()
    return file
}

private fun openThreadAttachment(context: Context, raw: String): InputStream {
    val ref = attachmentUri(raw)
    if (ref.rawAuthority == context.packageName + ".images") {
        return Files.newInputStream(localThreadFile(context, raw).toPath(), READ, NOFOLLOW_LINKS)
    }
    val uri = Uri.parse(raw)
    // Only an individual, explicitly granted SAF document. Never enumerate persisted grants or follow a tree.
    if (!DocumentsContract.isDocumentUri(context, uri) || DocumentsContract.isTreeUri(uri)) unsupported()
    if (context.checkUriPermission(uri, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION) !=
        PackageManager.PERMISSION_GRANTED) throw SecurityException()
    return context.contentResolver.openInputStream(uri) ?: throw FileNotFoundException()
}

private suspend fun <T> original(block: suspend () -> T): T = try {
    block()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (specific: ThreadAttachmentUnavailable) {
    throw specific
} catch (_: SecurityException) {
    throw ThreadAttachmentUnavailable(ThreadAttachmentUnavailable.Reason.MissingPermission)
} catch (_: IOException) {
    throw ThreadAttachmentUnavailable(ThreadAttachmentUnavailable.Reason.MissingOriginal)
}

private fun MessageDigest.finishHash() = digest().joinToString("") { "%02x".format(java.util.Locale.ROOT, it.toInt() and 255) }

private suspend fun readVerifiedMedia(file: File, sum: String, output: OutputStream) {
    require(Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) && file.length() <= MAX_THREAD_ATTACHMENT_BYTES)
    val hash = MessageDigest.getInstance("SHA-256")
    var size = 0L
    Files.newInputStream(file.toPath(), READ, NOFOLLOW_LINKS).use { input ->
        val buffer = ByteArray(32 * 1024)
        while (true) {
            currentCoroutineContext().ensureActive()
            val count = input.read(buffer)
            if (count < 0) break
            size += count
            require(size <= MAX_THREAD_ATTACHMENT_BYTES)
            hash.update(buffer, 0, count)
            output.write(buffer, 0, count)
        }
    }
    require(hash.finishHash() == sum) { "Invalid attachment digest" }
}

/** Data outside the selected thread is reached only through its own normal attachment references.
 * All database rewrites are confined to the caller's private disposable staging directory. */
internal class ThreadBackupMedia(
    private val restored: File,
    private val openPicked: (String) -> InputStream,
    private val pickedUri: (File) -> String,
    private val images: GeneratedImageStore,
) {
    constructor(context: Context, images: GeneratedImageStore) : this(File(context.filesDir, "restored-attachments"),
        { openThreadAttachment(context, it) },
        { FileProvider.getUriForFile(context, context.packageName + ".images", it).toString() }, images)

    private fun dbFile(stage: File): File = File(stage, "timeline.db").also {
        require(Files.isDirectory(stage.toPath(), NOFOLLOW_LINKS) && Files.isRegularFile(it.toPath(), NOFOLLOW_LINKS))
    }

    private fun assetDir(stage: File): File = File(stage, "assets").also {
        require(Files.isDirectory(it.toPath(), NOFOLLOW_LINKS))
    }

    suspend fun export(stage: File, threadId: String) {
        val dbFile = dbFile(stage)
        val assets = assetDir(stage)
        val picked = linkedMapOf<String, String>()
        val generated = linkedMapOf<String, String>()
        openDb(dbFile).use { db ->
            mapThreadAttachments(db, threadId, rewrite = false, portableIds = true,
                picked = { raw, _ -> attachmentUri(raw); picked[raw] = ""; require(picked.size + generated.size <= THREAD_MEDIA_LIMIT); raw },
                image = { key -> generated[key] = ""; require(picked.size + generated.size <= THREAD_MEDIA_LIMIT); key })
        }
        val unique = mutableSetOf<String>()
        var total = 0L
        suspend fun stageBlob(write: suspend (OutputStream) -> Unit): String {
            currentCoroutineContext().ensureActive()
            val temp = File.createTempFile(".chat-media-", ".tmp", assets)
            try {
                val hash = MessageDigest.getInstance("SHA-256")
                temp.outputStream().use { file ->
                    val writer = DigestOutputStream(file, hash)
                    val context = currentCoroutineContext()
                    val limited = object : OutputStream() {
                        var bytes = 0L
                        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
                        override fun write(b: ByteArray, offset: Int, length: Int) {
                            context.ensureActive()
                            bytes += length
                            require(bytes <= MAX_THREAD_ATTACHMENT_BYTES) { "Attachment exceeds the size limit" }
                            writer.write(b, offset, length)
                        }
                    }
                    write(limited)
                    file.fd.sync()
                }
                val sum = hash.finishHash()
                if (unique.add(sum)) { total += temp.length(); require(total <= maxMedia) }
                val target = File(assets, sum)
                try {
                    Files.move(temp.toPath(), target.toPath())
                } catch (_: FileAlreadyExistsException) {
                    require(Files.isRegularFile(target.toPath(), NOFOLLOW_LINKS) && sameBackupBytes(temp, target))
                }
                return sum
            } finally { temp.delete() }
        }
        for (raw in picked.keys) {
            picked[raw] = stageBlob { output -> original { openPicked(raw).use { it.copyTo(output) } } }
        }
        for (key in generated.keys) {
            if (!GeneratedImageStore.isStored(key)) unsupported()
            original { GeneratedImageStore.dimensions(key) }
            generated[key] = stageBlob { output -> original { images.copyPng(key, output) } }
        }
        openDb(dbFile, readOnly = false).use { db ->
            db.rawQuery("PRAGMA secure_delete=ON", null).use { check(it.moveToFirst() && it.getInt(0) == 1) }
            val changed = db.transaction {
                mapThreadAttachments(db, threadId, rewrite = true, portableIds = true,
                    picked = { raw, _ -> THREAD_BLOB + picked.getValue(raw) },
                    image = { key -> THREAD_IMAGE + generated.getValue(key) + ":" + key })
            }
            if (changed) db.execSQL("VACUUM")
        }
    }

    /** Publish must throw on failure. Only files with new private names allocated by this attempt
     * are eligible for rollback; another thread/import can never acquire them before publication. */
    suspend fun <T> withRestored(stage: File, threadId: String, publish: suspend () -> T): T {
        val file = dbFile(stage)
        val assets = assetDir(stage)
        val references = openDb(file).use { portableThreadMedia(it, threadId) }
        val picked = linkedMapOf<String, String>()
        val generated = linkedMapOf<String, String>()
        val blobs = references.hashes.associateWith { File(assets, it) }
        var total = 0L
        for (blob in blobs.values) {
            currentCoroutineContext().ensureActive()
            require(Files.isRegularFile(blob.toPath(), NOFOLLOW_LINKS) && blob.length() <= MAX_THREAD_ATTACHMENT_BYTES)
            total += blob.length()
            require(total <= maxMedia)
        }
        val newFiles = mutableListOf<File>()
        val newImages = mutableListOf<String>()
        var keepOutputs = false
        var rewritten = false
        try {
            if (references.picked.isNotEmpty()) {
                Files.createDirectories(restored.toPath())
                require(Files.isDirectory(restored.toPath(), NOFOLLOW_LINKS))
            }
            for (sum in references.picked) {
                currentCoroutineContext().ensureActive()
                val dest = File.createTempFile("thread-", ".asset", restored)
                newFiles += dest
                dest.outputStream().use { output ->
                    readVerifiedMedia(blobs.getValue(sum), sum, output)
                    output.fd.sync()
                }
                picked[sum] = pickedUri(dest)
            }
            for ((before, sum) in references.generated) {
                currentCoroutineContext().ensureActive()
                // saveBatch validates the complete PNG and allocates a fresh immutable batch, even
                // if an existing thread or a concurrent import happens to use the original key.
                val png = ByteArrayOutputStream(blobs.getValue(sum).length().toInt())
                readVerifiedMedia(blobs.getValue(sum), sum, png)
                val key = images.saveBatch(listOf(png.toByteArray())).single()
                newImages += key
                require(GeneratedImageStore.dimensions(key) == GeneratedImageStore.dimensions(before))
                generated[THREAD_IMAGE + sum + ":" + before] = key
            }
            currentCoroutineContext().ensureActive()
            rewritten = openDb(file, readOnly = false).use { db ->
                db.transaction {
                    mapThreadAttachments(db, threadId, rewrite = true, portableIds = false,
                        picked = { raw, _ -> picked.getValue(portableBlobHash(raw)) }, image = generated::getValue)
                }
            }
            currentCoroutineContext().ensureActive()
            return withContext(NonCancellable) { publish().also { keepOutputs = true } }
        } catch (uncertain: ThreadCommitUncertain) {
            // A committed catalog may already reference these private names. Keep its staging
            // references and bytes together until publication can be verified.
            keepOutputs = true
            throw uncertain
        } catch (failure: Throwable) {
            if (rewritten && !keepOutputs) {
                try {
                    // Keep the inspected package reusable when local publication is cancelled or rejected.
                    val priorUris = picked.entries.associate { (sum, uri) -> uri to (THREAD_BLOB + sum) }
                    val priorImages = generated.entries.associate { (wire, key) -> key to wire }
                    openDb(file, readOnly = false).use { db ->
                        db.transaction {
                            mapThreadAttachments(db, threadId, rewrite = true, portableIds = false,
                                picked = { raw, _ -> priorUris.getValue(raw) }, image = priorImages::getValue)
                        }
                    }
                } catch (undo: Throwable) { failure.addSuppressed(undo) }
            }
            throw failure
        } finally {
            if (!keepOutputs) {
                try { images.discard(newImages) } finally { newFiles.forEach(File::delete) }
            }
        }
    }
}
