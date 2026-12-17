package io.hydrion.hub.runtime

import io.hydrion.hub.model.LocalAssistant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.UUID

private val threadKey = Regex("[a-zA-Z0-9_-]{1,128}")
private const val format = 1

/** Host metadata. These labels and guest paths confer no operating-system permissions. */
internal data class ThreadWorkspaceBinding(val thread: String, val environment: String, val agent: String) {
    init {
        require(threadKey.matches(thread) && isRuntimeId(environment))
        require(agent.isNotBlank() && agent.length <= 128 && agent.none(Char::isISOControl))
    }
    val executionIdentity get() = "agent-$thread"
    val guestDirectory get() = "/workspace-$thread"
    val guestWorkingDirectory get() = "/workspace"
}

internal data class WorkspaceSessionPlan(val sessionId: String, val binding: ThreadWorkspaceBinding)
internal sealed interface ExecutionResource {
    data class Workspace(val thread: String) : ExecutionResource
    data class TimelineDatabase(val thread: String) : ExecutionResource
    data object HostCredentials : ExecutionResource
}

internal enum class ExecutionDenial { OTHER_THREAD, HOST_ONLY, ISOLATION_UNVERIFIED }

/** This checkpoint can describe the intended scope. It cannot grant execution or return a host handle. */
internal fun executionDenial(session: WorkspaceSessionPlan, target: ExecutionResource): ExecutionDenial = when (target) {
    ExecutionResource.HostCredentials -> ExecutionDenial.HOST_ONLY
    is ExecutionResource.TimelineDatabase ->
        if (target.thread == session.binding.thread) ExecutionDenial.HOST_ONLY else ExecutionDenial.OTHER_THREAD
    is ExecutionResource.Workspace ->
        if (target.thread == session.binding.thread) ExecutionDenial.ISOLATION_UNVERIFIED else ExecutionDenial.OTHER_THREAD
}

/** Explicit trusted allocation root. There is no Context constructor, global catalog, mount or launcher. */
internal class ThreadWorkspaceStore(private val root: Path) {
    init {
        require(root.isAbsolute && Files.isDirectory(root, NOFOLLOW_LINKS)) { "Expected an app-owned allocation root" }
    }

    suspend fun provision(thread: String, environment: ProotEnvironment, agent: LocalAssistant): ThreadWorkspaceBinding =
        withContext(Dispatchers.IO) {
            val binding = ThreadWorkspaceBinding(thread, environment.id, agent.id)
            val target = root.resolve(thread)
            if (Files.exists(target, NOFOLLOW_LINKS)) return@withContext match(target, binding)
            val stage = Files.createTempDirectory(root, ".provisioning-")
            try {
                Files.createDirectory(stage.resolve("files"))
                val record = JSONObject().put("format", format).put("thread", thread)
                    .put("environment", environment.id).put("agent", agent.id)
                FileOutputStream(stage.resolve("binding.json").toFile()).use { out ->
                    out.write(record.toString().toByteArray())
                    out.fd.sync()
                }
                try {
                    // A complete binding directory is nonempty; a competing publisher cannot replace it.
                    Files.move(stage, target)
                } catch (error: IOException) {
                    if (!Files.exists(target, NOFOLLOW_LINKS)) throw error
                    return@withContext match(target, binding)
                }
                binding
            } finally {
                // The private staging area has exactly these entries. Never recurse into a workspace.
                Files.deleteIfExists(stage.resolve("binding.json"))
                Files.deleteIfExists(stage.resolve("files"))
                Files.deleteIfExists(stage)
            }
        }

    private fun match(target: Path, expected: ThreadWorkspaceBinding): ThreadWorkspaceBinding {
        val existing = read(target, expected.thread)
        require(existing == expected) { "Thread is already bound to a different environment or agent" }
        return existing
    }

    private fun read(target: Path, thread: String): ThreadWorkspaceBinding {
        val meta = target.resolve("binding.json")
        require(Files.isDirectory(target, NOFOLLOW_LINKS) && Files.isDirectory(target.resolve("files"), NOFOLLOW_LINKS) &&
            Files.isRegularFile(meta, NOFOLLOW_LINKS) && Files.size(meta) in 1..4096) { "Invalid thread workspace" }
        val json = JSONObject(Files.newBufferedReader(meta).use { it.readText() })
        require(json.getInt("format") == format && json.getString("thread") == thread)
        return ThreadWorkspaceBinding(thread, json.getString("environment"), json.getString("agent"))
    }

    suspend fun session(thread: String): WorkspaceSessionPlan = withContext(Dispatchers.IO) {
        require(threadKey.matches(thread))
        WorkspaceSessionPlan(UUID.randomUUID().toString(), read(root.resolve(thread), thread))
    }
}
