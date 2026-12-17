package io.hydrion.hub.model

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Process
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import io.hydrion.hub.R
import io.hydrion.hub.timeline.digest
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal const val MAX_THREAD_ATTACHMENT_BYTES = 32L * 1024 * 1024
internal val pickedAttachmentName = Regex("""picked-[-_A-Za-z0-9]+\.[A-Za-z0-9]{1,12}""")
private val fileAuthority = Regex("""(?:[0-9]+@)?[A-Za-z0-9_.-]+""")

/** Only a URI just returned by the chat's document picker may enter this path. */
internal suspend fun importPickedAttachment(context: Context, uri: Uri, accept: (Attachment) -> Boolean) =
    withContext(Dispatchers.IO) {
        val authority = uri.encodedAuthority.orEmpty()
        val path = uri.pathSegments
        require(uri.scheme == "content" && authority.matches(fileAuthority) && uri.fragment == null &&
            uri.toString().length <= 8192 && authority.substringAfterLast('@') != context.packageName + ".images" &&
            path.isNotEmpty() && !DocumentsContract.isTreeUri(uri) &&
            !(path.first() == "document" && path.size == 3 && path.last() == "children"))
        val read = Intent.FLAG_GRANT_READ_URI_PERMISSION
        if (context.checkUriPermission(uri, Process.myPid(), Process.myUid(), read) != PackageManager.PERMISSION_GRANTED)
            throw SecurityException("No read grant for the selected file")

        val resolver = context.contentResolver
        val mime = resolver.getType(uri)
        require(mime != DocumentsContract.Document.MIME_TYPE_DIR && mime?.startsWith("vnd.android.cursor.dir/") != true)
        val columns = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        var name: String? = null
        var size: Long? = null
        resolver.query(uri, columns, null, null, null)?.use { row ->
            if (row.moveToFirst()) {
                row.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 }?.let { name = row.getString(it) }
                row.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 && !row.isNull(it) }?.let { size = row.getLong(it).takeIf { n -> n >= 0 } }
                require(!row.moveToNext()) { "Expected one selected file" }
            }
        }
        val label = name?.takeIf { it.isNotBlank() } ?: context.getString(R.string.chat_picked_file)
        val raw = uri.toString()
        val id = "attachment-" + digest(raw.toByteArray(Charsets.UTF_8))
        // Oversized documents were attachable before thread backups. Keep that behavior only
        // when the picker actually grants lasting access; they remain outside the package limit.
        suspend fun retainLargeDocument() {
            resolver.takePersistableUriPermission(uri, read)
            withContext(Dispatchers.Main.immediate) { accept(Attachment(id, label, uri = raw, mimeType = mime)) }
        }
        if ((size ?: 0L) > MAX_THREAD_ATTACHMENT_BYTES) {
            retainLargeDocument()
            return@withContext
        }
        val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)
            ?: label.substringAfterLast('.', "")
        val suffix = ext.takeIf { it.matches(Regex("[A-Za-z0-9]{1,12}")) } ?: "asset"
        val directory = File(context.filesDir, "restored-attachments")
        Files.createDirectories(directory.toPath())
        require(Files.isDirectory(directory.toPath(), NOFOLLOW_LINKS))
        val file = File.createTempFile("picked-", ".$suffix", directory)
        var accepted = false
        try {
            val count = (resolver.openInputStream(uri) ?: throw FileNotFoundException()).use { input ->
                file.outputStream().use { output ->
                    val buffer = ByteArray(32 * 1024)
                    var bytes = 0L
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = input.read(buffer)
                        if (n < 0) break
                        bytes += n
                        if (bytes > MAX_THREAD_ATTACHMENT_BYTES) break
                        output.write(buffer, 0, n)
                    }
                    if (bytes <= MAX_THREAD_ATTACHMENT_BYTES) output.fd.sync()
                    bytes
                }
            }
            if (count > MAX_THREAD_ATTACHMENT_BYTES) {
                retainLargeDocument()
            } else {
                if (size != null && size != count) throw IOException("Incomplete selected document")
                val local = FileProvider.getUriForFile(context, context.packageName + ".images", file)
                withContext(Dispatchers.Main.immediate) {
                    accepted = accept(Attachment(id, label, uri = local.toString(), mimeType = mime))
                }
            }
        } finally {
            if (!accepted) file.delete()
        }
    }
