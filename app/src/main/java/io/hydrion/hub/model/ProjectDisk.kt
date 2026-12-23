package io.hydrion.hub.model

import android.content.Context
import io.hydrion.hub.project.ProjectCopy
import io.hydrion.hub.project.ProjectOutcome
import io.hydrion.hub.project.ProjectReceipt
import io.hydrion.hub.project.projectFileName
import io.hydrion.hub.project.recoverProjectCopy
import io.hydrion.hub.runtime.isRuntimeId
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardOpenOption.*
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.CoroutineContext

internal class ProjectSourceChanged : IOException()
internal class ProjectAccessChanged : IOException()
internal class ProjectFileChanged : IOException()

internal data class ProjectContent(val bytes: Long, val digest: String)
internal data class StagedCopy(val source: Map<String, Any>, val temporary: Map<String, Any>)

internal fun MessageDigest.projectHex() = digest().joinToString("") {
    (it.toInt() and 255).toString(16).padStart(2, '0')
}

private fun Path.identity(links: Int): Map<String, Any> {
    if (!Files.isRegularFile(this, NOFOLLOW_LINKS)) throw ProjectFileChanged()
    val attrs = Files.readAttributes(this, "unix:fileKey,dev,ino,nlink,size,lastModifiedTime", NOFOLLOW_LINKS)
    if (attrs["fileKey"] == null || (attrs["nlink"] as Number).toInt() != links ||
        (attrs["size"] as Number).toLong() !in 0..MAX_THREAD_ATTACHMENT_BYTES) throw ProjectFileChanged()
    return attrs
}

/** Hash exactly the stream being copied. Never open a symlink, pipe or external provider. */
internal fun Path.projectContent(job: CoroutineContext, links: Int = 1,
                                 consume: (ByteArray, Int) -> Unit = { _, _ -> }): ProjectContent {
    val before = identity(links)
    val hash = MessageDigest.getInstance("SHA-256")
    var total = 0L
    Files.newInputStream(this, READ, NOFOLLOW_LINKS).use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            job.ensureActive()
            val n = input.read(buffer)
            if (n < 0) break
            total += n
            if (total > MAX_THREAD_ATTACHMENT_BYTES) throw ProjectFileChanged()
            hash.update(buffer, 0, n)
            consume(buffer, n)
        }
    }
    if (identity(links) != before || total != (before["size"] as Number).toLong()) throw ProjectFileChanged()
    return ProjectContent(total, hash.projectHex())
}

private fun Path.syncDirectory() {
    FileChannel.open(this, READ, NOFOLLOW_LINKS).use { it.force(true) }
}

private fun Path.directory(name: String): Path {
    val child = resolve(name)
    try {
        Files.createDirectory(child)
        syncDirectory()
    } catch (_: FileAlreadyExistsException) {
        if (!Files.isDirectory(child, NOFOLLOW_LINKS)) throw ProjectFileChanged()
    }
    return child
}

/** Nothing here shares a directory with a legacy environment, a provider or a container. */
internal class ProjectDisk(context: Context, project: String, private val job: CoroutineContext) {
    private val root = context.noBackupFilesDir.toPath().directory("file-projects-v1")
        .directory(project.also { require(isRuntimeId(it)) })
    private val files = root.directory("workspace")
    private fun part(op: String) = root.resolve(".${op.also { require(isRuntimeId(it)) }}.part")
    private fun proof(op: String) = root.resolve(".${op.also { require(isRuntimeId(it)) }}.proof")
    private fun target(name: String) = files.resolve(projectFileName(name))

    fun <T> locked(action: () -> T): T =
        FileChannel.open(root.resolve(".publish"), WRITE, CREATE, NOFOLLOW_LINKS).use { channel ->
            channel.lock().use { job.ensureActive(); action() }
        }

    fun absent(name: String): Boolean = try {
        Files.readAttributes(target(name), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        false
    } catch (_: NoSuchFileException) {
        true
    }

    fun checkNewOperation(op: String) {
        // Never adopt or clean up an unrelated staging name on a fresh reservation.
        if (!Files.notExists(part(op), NOFOLLOW_LINKS) || !Files.notExists(proof(op), NOFOLLOW_LINKS))
            throw ProjectFileChanged()
    }

    fun stage(source: Path, plan: ProjectCopy): StagedCopy {
        val before = source.identity(1)
        FileChannel.open(part(plan.operationId), CREATE_NEW, WRITE, NOFOLLOW_LINKS).use { output ->
            val actual = source.projectContent(job) { buffer, count ->
                val chunk = ByteBuffer.wrap(buffer, 0, count)
                while (chunk.hasRemaining()) output.write(chunk)
            }
            if (actual != ProjectContent(plan.bytes, plan.digest)) throw ProjectSourceChanged()
            output.force(true)
        }
        root.syncDirectory()
        return StagedCopy(before, part(plan.operationId).identity(1))
    }

    // Persist a witness outside the transaction that commits the receipt. A rename
    // consumes the staging name but preserves the file's identity and modification time.
    private fun witness(receipt: ProjectReceipt, attrs: Map<String, Any>): ByteArray {
        val modified = (attrs.getValue("lastModifiedTime") as FileTime).to(TimeUnit.NANOSECONDS)
        val fields = listOf("publish-v1", receipt.operationId, receipt.environmentId, receipt.generation,
            receipt.sourceRef, receipt.name, receipt.bytes, receipt.digest, receipt.savedAt,
            attrs.getValue("dev"), attrs.getValue("ino"), attrs.getValue("size"), modified)
        return MessageDigest.getInstance("SHA-256").digest(fields.joinToString("\u0000").encodeToByteArray())
    }

    private fun matches(receipt: ProjectReceipt, attrs: Map<String, Any>): Boolean {
        val marker = proof(receipt.operationId)
        val before = marker.identity(1)
        val expected = witness(receipt, attrs)
        if (before["size"] != expected.size.toLong()) return false
        val bytes = ByteBuffer.allocate(expected.size)
        FileChannel.open(marker, READ, NOFOLLOW_LINKS).use { input ->
            while (bytes.hasRemaining()) if (input.read(bytes) <= 0) return false
        }
        return marker.identity(1) == before && expected.contentEquals(bytes.array())
    }

    private fun syncMove() {
        files.syncDirectory()
        root.syncDirectory()
    }

    fun publish(receipt: ProjectReceipt, source: Path, copy: StagedCopy) {
        val staged = part(receipt.operationId)
        if (source.identity(1) != copy.source) throw ProjectSourceChanged()
        if (staged.identity(1) != copy.temporary ||
            !Files.isDirectory(root, NOFOLLOW_LINKS) || !Files.isDirectory(files, NOFOLLOW_LINKS)) throw ProjectFileChanged()
        FileChannel.open(proof(receipt.operationId), CREATE_NEW, WRITE, NOFOLLOW_LINKS).use { out ->
            val bytes = ByteBuffer.wrap(witness(receipt, copy.temporary))
            while (bytes.hasRemaining()) out.write(bytes)
            out.force(true)
        }
        root.syncDirectory()
        if (source.identity(1) != copy.source) throw ProjectSourceChanged()
        if (staged.identity(1) != copy.temporary) throw ProjectFileChanged()
        job.ensureActive()
        val destination = target(receipt.name)
        ProjectPublisher.publish(staged, destination)
        syncMove()
        if (destination.identity(1) != copy.temporary) throw ProjectFileChanged()
    }

    fun recover(receipt: ProjectReceipt): ProjectOutcome {
        return try {
            val op = receipt.operationId
            val noProof = Files.notExists(proof(op), NOFOLLOW_LINKS)
            if (absent(receipt.name)) {
                // Once armed, a missing staging file could mean a lost destination.
                if (!noProof && !matches(receipt, part(op).identity(1))) return ProjectOutcome.Unknown
                return recoverProjectCopy(targetAbsent = true, publicationProved = false)
            }
            val destination = target(receipt.name)
            val content = ProjectContent(receipt.bytes, receipt.digest)
            val proved = if (noProof) {
                // Check an earlier pending hard-link publication without creating any new links.
                linked(receipt) && destination.projectContent(job, 2) == content
            } else {
                val attrs = destination.identity(1)
                Files.notExists(part(op), NOFOLLOW_LINKS) && matches(receipt, attrs) &&
                    destination.projectContent(job) == content && destination.identity(1) == attrs
            }
            if (proved) syncMove()
            recoverProjectCopy(targetAbsent = false, publicationProved = proved)
        } catch (_: IOException) {
            ProjectOutcome.Unknown
        }
    }

    private fun linked(receipt: ProjectReceipt): Boolean {
        val stage = part(receipt.operationId)
        val destination = target(receipt.name)
        return Files.isRegularFile(stage, NOFOLLOW_LINKS) && Files.isRegularFile(destination, NOFOLLOW_LINKS) &&
            Files.isSameFile(stage, destination)
    }

    fun cleanup(receipt: ProjectReceipt, state: ProjectOutcome) {
        if (state != ProjectOutcome.Saved && state != ProjectOutcome.Cancelled) return
        try {
            cleanupTerminal(receipt, state)
        } catch (_: IOException) {
            // The outcome is already committed. Leave unverifiable evidence alone.
            // A missing file must not hide this receipt or block other project files.
        }
    }

    private fun cleanupTerminal(receipt: ProjectReceipt, state: ProjectOutcome) {
        val stage = part(receipt.operationId)
        val marker = proof(receipt.operationId)
        if (!Files.notExists(marker, NOFOLLOW_LINKS)) {
            val owned = when (state) {
                ProjectOutcome.Saved -> if (Files.notExists(stage, NOFOLLOW_LINKS)) target(receipt.name) else return
                ProjectOutcome.Cancelled -> if (absent(receipt.name)) stage else return
                else -> return
            }
            if (!matches(receipt, owned.identity(1))) return
            Files.delete(marker)
            root.syncDirectory()
        }
        if (Files.notExists(stage, NOFOLLOW_LINKS)) return
        when (state) {
            ProjectOutcome.Saved -> if (!linked(receipt)) return
            ProjectOutcome.Cancelled -> if (!absent(receipt.name) || !Files.isRegularFile(stage, NOFOLLOW_LINKS)) return
            else -> return
        }
        Files.delete(stage)
        root.syncDirectory()
    }

    fun leftovers(): Set<String> = Files.newDirectoryStream(root, ".*.{part,proof}").use { stream ->
        stream.map { it.fileName.toString().removePrefix(".").substringBeforeLast('.') }
            .filterTo(mutableSetOf(), ::isRuntimeId)
    }

    fun preview(receipt: ProjectReceipt): String? {
        val buffer = if (receipt.bytes in 0..(128L * 1024)) ByteArrayOutputStream() else null
        val actual = target(receipt.name).projectContent(job) { data, count -> buffer?.write(data, 0, count) }
        if (actual != ProjectContent(receipt.bytes, receipt.digest)) throw ProjectFileChanged()
        return try {
            buffer?.toByteArray()?.decodeToString(throwOnInvalidSequence = true)?.takeIf { text ->
                // Keep Compose text layout bounded even for small files with very long lines.
                var lines = 0
                text.none { it.isISOControl() && it !in "\n\r\t" } &&
                    text.lineSequence().all { ++lines <= 2000 && it.length <= 2048 }
            }
        } catch (_: java.nio.charset.CharacterCodingException) {
            null
        }
    }
}
