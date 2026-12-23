package io.hydrion.hub.model

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import io.hydrion.hub.project.CopyResult
import io.hydrion.hub.project.ProjectAttachment
import io.hydrion.hub.project.ProjectBinding
import io.hydrion.hub.project.ProjectCopy
import io.hydrion.hub.project.ProjectOutcome
import io.hydrion.hub.project.ProjectReceipt
import io.hydrion.hub.project.projectFileName
import io.hydrion.hub.runtime.isRuntimeId
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray

internal enum class ProjectPhase { Reserved, Staged, Linked, Committed }
internal data class ProjectFilePreview(val receipt: ProjectReceipt, val text: String?)

/** A persisted, selected user attachment is the only entry point for a file write.
 * Lock order: process mutex, project file lock, chat publication, SQLite. Neither
 * publication nor a database transaction is held while streaming file contents. */
internal class FileProjectStore(
    private val context: Context,
    private val threads: ThreadChatStore,
    private val checkpoint: (ProjectPhase) -> Unit = {},
) {
    private companion object { val writers = Mutex() }

    val revision get() = threads.projectRevision

    suspend fun binding(threadId: String) = withContext(Dispatchers.IO) { threads.projectBinding(threadId) }

    private fun sourcePath(selected: ProjectAttachment) =
        localThreadFile(context, selected.attachment.uri ?: throw ProjectSourceChanged()).toPath()

    suspend fun prepare(binding: ProjectBinding, selected: ProjectAttachment,
                        permitted: () -> Boolean): ProjectCopy = withContext(Dispatchers.IO) {
        projectFileName(selected.attachment.name)
        threads.projectTransaction(binding, permitted) { it.requireAttachment(binding, selected) }
        val content = sourcePath(selected).projectContent(currentCoroutineContext())
        threads.projectTransaction(binding, permitted) { it.requireAttachment(binding, selected) }
        ProjectCopy(binding, newId(), selected, content.bytes, content.digest)
    }

    /** A version token includes the actual instance and content, not just the displayed name.
     * No attachment URI, user message body or authority is stored in the receipt. */
    private fun ProjectCopy.sourceRef(): String {
        val value = JSONArray().put(binding.instance).put(source.slot).put(source.revision).put(source.ordinal)
            .put(source.attachment.id).put(source.attachment.name).put(source.attachment.uri).put(bytes).put(digest)
        val hash = MessageDigest.getInstance("SHA-256")
        hash.update(value.toString().encodeToByteArray())
        return "v_" + hash.projectHex()
    }

    private inner class Access(val binding: ProjectBinding, private val permitted: () -> Boolean) {
        val project get() = binding.environmentId
        fun <T> transaction(action: (SQLiteDatabase) -> T) = threads.projectTransaction(binding, permitted, action)
        fun row(op: String) = transaction { it.copyRecords(project, op).singleOrNull() }
        fun rows() = transaction { it.copyRecords(project) }
        fun recover(disk: ProjectDisk) {
            val pending = rows().filter { it.state == ProjectOutcome.Pending }
            for (row in pending) {
                val decision = disk.recover(row.receipt)
                transaction { it.finishCopy(row.receipt, decision) }
            }
            // Includes crashes after a commit but before staging cleanup. Only act on
            // a recorded operation in this project with a known terminal outcome.
            for (op in disk.leftovers()) {
                val record = row(op) ?: continue
                disk.cleanup(record.receipt, record.state)
            }
        }
    }

    private suspend fun <T> exclusive(binding: ProjectBinding, permitted: () -> Boolean,
                                      block: Access.(ProjectDisk) -> T): T = withContext(Dispatchers.IO) {
        val job = currentCoroutineContext()
        val access = Access(binding) { job.ensureActive(); permitted() }
        writers.withLock {
            access.transaction { }
            val disk = ProjectDisk(context, binding.environmentId, job)
            disk.locked {
                access.recover(disk)
                access.block(disk)
            }
        }
    }

    suspend fun list(binding: ProjectBinding, permitted: () -> Boolean): List<ProjectRecord> =
        exclusive(binding, permitted) { rows() }

    suspend fun preview(binding: ProjectBinding, operation: String, permitted: () -> Boolean): ProjectFilePreview =
        exclusive(binding, permitted) { disk ->
            val saved = row(operation)?.takeIf { it.state == ProjectOutcome.Saved } ?: throw ProjectAccessChanged()
            val text = disk.preview(saved.receipt)
            transaction { }
            ProjectFilePreview(saved.receipt, text)
        }

    suspend fun copy(plan: ProjectCopy, keepBoth: Boolean, permitted: () -> Boolean): CopyResult =
        exclusive(plan.binding, permitted) { disk ->
            require(isRuntimeId(plan.operationId))
            val source = plan.sourceRef()
            row(plan.operationId)?.let { previous ->
                val receipt = previous.receipt
                if (previous.keepBoth != keepBoth || receipt.generation != binding.generation || receipt.sourceRef != source)
                    throw ProjectSourceChanged()
                return@exclusive when (previous.state) {
                    ProjectOutcome.Saved -> CopyResult.Saved(receipt)
                    ProjectOutcome.Cancelled -> throw ProjectSourceChanged()
                    else -> CopyResult.Uncertain
                }
            }
            val records = rows()
            if (records.any { it.state == ProjectOutcome.Unknown && it.receipt.sourceRef == source })
                return@exclusive CopyResult.Uncertain
            val names = records.mapTo(mutableSetOf()) { it.receipt.name }
            val original = plan.source.attachment.name
            var number = 1
            var name = projectFileName(original)
            while (name in names || !disk.absent(name)) {
                if (!keepBoth) return@exclusive CopyResult.NameTaken
                name = projectFileName(original, ++number)
            }
            disk.checkNewOperation(plan.operationId)
            val receipt = ProjectReceipt(plan.operationId, project, binding.generation, source, name,
                plan.bytes, plan.digest, System.currentTimeMillis())
            transaction {
                it.requireAttachment(binding, plan.source)
                it.reserveCopy(receipt, keepBoth)
            }
            checkpoint(ProjectPhase.Reserved)
            val proof = disk.stage(sourcePath(plan.source), plan)
            checkpoint(ProjectPhase.Staged)
            transaction {
                it.requireAttachment(binding, plan.source)
                disk.publish(receipt, sourcePath(plan.source), proof)
                checkpoint(ProjectPhase.Linked)
                it.finishCopy(receipt, ProjectOutcome.Saved)
            }
            checkpoint(ProjectPhase.Committed)
            disk.cleanup(receipt, ProjectOutcome.Saved)
            CopyResult.Saved(receipt)
        }
}
