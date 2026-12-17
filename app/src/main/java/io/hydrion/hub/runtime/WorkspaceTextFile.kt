package io.hydrion.hub.runtime

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.channels.FileChannel
import java.nio.charset.CharacterCodingException
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SecureDirectoryStream
import java.nio.file.StandardOpenOption.*
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID

internal data class WorkspaceFileTarget(val environmentId: String, val workspaceId: String, val guestPath: String)
internal class WorkspaceFileConflict : IOException()
internal class WorkspaceTextLimit : IOException()

private const val maxBytes = 128 * 1024
private const val specialPermissionBits = 0xE00 // setuid, setgid and sticky bits aren't ordinary POSIX rwx permissions.
private val writeBits = PosixFilePermissions.fromString("-w--w--w-")
private val previewOnlyFormats = setOf("html", "htm", "svg", "csv", "tsv", "png", "jpg", "jpeg", "gif", "bmp", "webp")

internal class WorkspaceTextSnapshot(
    val target: WorkspaceFileTarget,
    val text: String,
    val writable: Boolean,
    internal val original: ByteArray,
    internal val fileKey: Any?,
    internal val parentKey: Any?,
    internal val modified: FileTime,
    private val lineEnding: String,
    private val bom: Boolean,
) {
    fun encode(draft: String): ByteBuffer {
        if (draft.length > maxBytes || !plainText(draft) || !fitsEditor(draft)) throw WorkspaceTextLimit()
        val body = if (lineEnding == "\n") draft else draft.replace("\n", lineEnding)
        val encoded = Charsets.UTF_8.newEncoder().encode(CharBuffer.wrap(if (bom) "\uFEFF$body" else body))
        if (encoded.remaining() > maxBytes) throw WorkspaceTextLimit()
        return encoded
    }
}

private fun plainText(value: String) = value.none { it.isISOControl() && it !in "\n\r\t" }
private fun fitsEditor(value: String): Boolean {
    var lines = 0
    return value.lineSequence().all { ++lines <= 2000 && it.length <= 2048 }
}

/** Walk from the app-owned root by directory handles. A renamed parent or a link cannot redirect
 * a read, staging file, or rename to a different tree after path validation. */
internal fun <T> withSelectedWorkspaceFile(root: Path, file: Path, action: (WorkspaceTextFile) -> T): T {
    require(file != root && file.startsWith(root) && file.normalize() == file)
    val stream = Files.newDirectoryStream(root)
    if (stream !is SecureDirectoryStream<Path>) {
        stream.close()
        throw IOException("Directory handles unavailable")
    }
    var dir: SecureDirectoryStream<Path> = stream
    try {
        for (part in root.relativize(file.parent)) {
            val child = dir.newDirectoryStream(part, NOFOLLOW_LINKS)
            val previous = dir
            dir = child
            previous.close()
        }
        return action(WorkspaceTextFile(dir, file))
    } finally {
        dir.close()
    }
}

internal class WorkspaceTextFile(private val dir: SecureDirectoryStream<Path>, private val path: Path) {
    private val name = path.fileName
    private fun attributes(leaf: Path) = dir.getFileAttributeView(leaf, PosixFileAttributeView::class.java, NOFOLLOW_LINKS)
    private fun parentAttributes() = dir.getFileAttributeView(PosixFileAttributeView::class.java).readAttributes()

    // Numeric Unix metadata and effective access apply to Android's private filesystem.
    // Check the live path still names the directory entry pinned by the directory handle.
    private fun liveMode(attr: PosixFileAttributes): Int? {
        val live = Files.readAttributes(path, "unix:mode,nlink,fileKey", NOFOLLOW_LINKS)
        if (attr.fileKey() == null || live["fileKey"] != attr.fileKey() || (live["nlink"] as Number).toLong() != 1L) return null
        return (live["mode"] as Number).toInt()
    }

    private fun writable(file: PosixFileAttributes, parent: PosixFileAttributes, mode: Int) =
        name.toString().substringAfterLast('.', "").lowercase() !in previewOnlyFormats &&
            mode and specialPermissionBits == 0 && file.permissions().any { it in writeBits } && parent.permissions().any { it in writeBits } &&
            Files.isWritable(path) && Files.isWritable(path.parent)

    private fun bytes(): ByteArray {
        val buffer = ByteBuffer.allocate(maxBytes + 1)
        dir.newByteChannel(name, setOf(READ, NOFOLLOW_LINKS)).use { channel ->
            while (buffer.hasRemaining() && channel.read(buffer) != -1) { /* bounded even if the file grows */ }
        }
        if (!buffer.hasRemaining()) throw WorkspaceTextLimit()
        return buffer.array().copyOf(buffer.position())
    }

    /** Null leaves a binary, oversized or multiply linked entry in its metadata-only preview. */
    fun preview(target: WorkspaceFileTarget): WorkspaceTextSnapshot? {
        val parent = parentAttributes()
        val before = attributes(name).readAttributes()
        if (!before.isRegularFile || before.size() > maxBytes) return null
        val mode = liveMode(before) ?: return null
        val raw = bytes()
        val after = attributes(name).readAttributes()
        if (before.fileKey() != after.fileKey() || before.lastModifiedTime() != after.lastModifiedTime() ||
            raw.size.toLong() != after.size() || liveMode(after) != mode) throw WorkspaceFileConflict()
        val source = try { Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(raw)).toString() }
            catch (_: CharacterCodingException) { return null }
        if (!plainText(source)) return null
        val body = source.removePrefix("\uFEFF")
        val ending = when {
            '\r' !in body -> "\n"
            '\n' !in body -> "\r"
            body.replace("\r\n", "").none { it == '\r' || it == '\n' } -> "\r\n"
            else -> "\n" // Leave mixed endings verbatim.
        }
        if (!fitsEditor(body)) return null
        return WorkspaceTextSnapshot(target, body.replace(ending, "\n"), writable(after, parent, mode),
            raw, after.fileKey(), parent.fileKey(), after.lastModifiedTime(), ending, source.startsWith('\uFEFF'))
    }

    private fun checkOriginal(snapshot: WorkspaceTextSnapshot): PosixFileAttributes {
        val attr = attributes(name).readAttributes()
        val parent = parentAttributes()
        if (!attr.isRegularFile || attr.fileKey() != snapshot.fileKey || parent.fileKey() != snapshot.parentKey ||
            attr.lastModifiedTime() != snapshot.modified || attr.size() != snapshot.original.size.toLong()) throw WorkspaceFileConflict()
        val mode = liveMode(attr) ?: throw WorkspaceFileConflict()
        if (!writable(attr, parent, mode)) throw AccessDeniedException(name.toString())
        if (!bytes().contentEquals(snapshot.original)) throw WorkspaceFileConflict()
        val after = attributes(name).readAttributes()
        if (after.fileKey() != attr.fileKey() || after.lastModifiedTime() != attr.lastModifiedTime() ||
            after.permissions() != attr.permissions() || liveMode(after) != mode) throw WorkspaceFileConflict()
        return attr
    }

    fun save(snapshot: WorkspaceTextSnapshot, draft: String, permitted: () -> Boolean) {
        if (!snapshot.writable || !permitted()) throw AccessDeniedException(name.toString())
        val data = snapshot.encode(draft)
        val original = checkOriginal(snapshot)
        val temporary = name.fileSystem.getPath(".hydrion-edit-" + UUID.randomUUID())
        val ownerOnly = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
        val staged = dir.newByteChannel(temporary, setOf(CREATE_NEW, WRITE, NOFOLLOW_LINKS), ownerOnly)
        var published = false
        try {
            staged.use { channel ->
                while (data.hasRemaining()) channel.write(data)
                (channel as FileChannel).force(true)
            }
            val stagedAttributes = attributes(temporary)
            val stagedOwner = stagedAttributes.readAttributes()
            if (original.owner() != stagedOwner.owner() || original.group() != stagedOwner.group()) throw AccessDeniedException(name.toString())
            stagedAttributes.setPermissions(original.permissions())
            val current = checkOriginal(snapshot)
            if (current.permissions() != original.permissions() || current.owner() != original.owner() ||
                current.group() != original.group()) throw WorkspaceFileConflict()
            if (!permitted()) throw AccessDeniedException(name.toString())
            dir.move(temporary, dir, name)
            published = true
        } finally {
            if (!published) dir.deleteFile(temporary)
        }
    }
}
