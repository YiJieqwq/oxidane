package io.hydrion.hub.runtime

import io.hydrion.hub.model.LocalAssistant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files

class ThreadWorkspaceStoreTest {
    @get:Rule val temp = TemporaryFolder()
    private val runtime = ProotEnvironment(
        "1180e6e8-ab89-4dd5-88cf-bc43a2ba80fb", "262bb682-a55d-4576-a20f-8e726fe215a6",
    )
    private val agent = LocalAssistant("reusable-agent", "Fixture", systemPrompt = "private fixture instruction")

    @Test fun sharedEnvironmentAndAgentProduceDistinctThreadBindingsAndRepeatableSessions() = runBlocking<Unit> {
        val root = temp.newFolder("allocations").toPath()
        val store = ThreadWorkspaceStore(root)
        val first = store.provision("thread-a", runtime, agent)
        val second = store.provision("thread-b", runtime, agent)
        assertEquals(first.environment, second.environment)
        assertEquals(first.agent, second.agent)
        assertNotEquals(first.executionIdentity, second.executionIdentity)
        assertEquals("agent-thread-a", first.executionIdentity)
        assertEquals("/workspace-thread-a", first.guestDirectory)
        assertEquals("/workspace", first.guestWorkingDirectory)
        val marker = root.resolve("thread-a/files/fixture.txt")
        Files.write(marker, "owned by a".toByteArray())
        val sessions = listOf(store.session("thread-a"), ThreadWorkspaceStore(root).session("thread-a"))
        assertNotEquals(sessions[0].sessionId, sessions[1].sessionId)
        assertEquals(first, sessions[0].binding)
        assertEquals(first, sessions[1].binding)
        assertTrue(Files.isRegularFile(marker))
        assertFalse(Files.exists(root.resolve("thread-b/files/fixture.txt")))
        assertFalse(root.resolve("thread-a/binding.json").toFile().readText().contains(agent.systemPrompt))
        val session = sessions[0]
        assertEquals(ExecutionDenial.ISOLATION_UNVERIFIED, executionDenial(session, ExecutionResource.Workspace(first.thread)))
        assertEquals(ExecutionDenial.OTHER_THREAD, executionDenial(session, ExecutionResource.Workspace(second.thread)))
        assertEquals(ExecutionDenial.OTHER_THREAD, executionDenial(session, ExecutionResource.TimelineDatabase(second.thread)))
        assertEquals(ExecutionDenial.HOST_ONLY, executionDenial(session, ExecutionResource.TimelineDatabase(first.thread)))
        assertEquals(ExecutionDenial.HOST_ONLY, executionDenial(session, ExecutionResource.HostCredentials))
    }

    @Test fun racingProvisionersPublishOneBindingAndNeverAdoptOrReplaceUnknownData() = runBlocking<Unit> {
        val root = temp.newFolder("allocations").toPath()
        val agents = listOf(agent, agent.copy(id = "another-agent"))
        val competing = agents.map { candidate ->
            async(Dispatchers.IO) { runCatching { ThreadWorkspaceStore(root).provision("thread", runtime, candidate) } }
        }.awaitAll()
        assertEquals(1, competing.count { it.isSuccess })
        assertTrue(competing.single { it.isFailure }.exceptionOrNull() is IllegalArgumentException)
        val owner = competing.single { it.isSuccess }.getOrThrow()
        val store = ThreadWorkspaceStore(root)
        val matches = (1..6).map {
            async(Dispatchers.IO) { store.provision("thread", runtime, agents.single { it.id == owner.agent }) }
        }.awaitAll()
        assertTrue(matches.all { it == owner })
        assertEquals(owner, store.session("thread").binding)
        val foreign = Files.createDirectory(root.resolve("reserved"))
        val marker = Files.write(foreign.resolve("keep"), byteArrayOf(42))
        assertTrue(runCatching { store.provision("reserved", runtime, agent) }.isFailure)
        assertArrayEquals(byteArrayOf(42), Files.readAllBytes(marker))
        assertEquals(setOf("thread", "reserved"), root.toFile().list()!!.toSet())
    }

    @Test fun invalidAndLinkedFixturePathsCannotBeAdopted() = runBlocking<Unit> {
        val root = temp.newFolder("allocations").toPath()
        val host = temp.newFolder("host-only-fixtures").toPath()
        val marker = Files.write(host.resolve("marker"), byteArrayOf(1))
        val store = ThreadWorkspaceStore(root)
        assertTrue(runCatching { store.provision("../elsewhere", runtime, agent) }.isFailure)
        assertTrue(runCatching { store.session("thread-a/../thread-b") }.isFailure)
        store.provision("thread-a", runtime, agent)
        Files.createSymbolicLink(root.resolve("alternate"), root.resolve("thread-a"))
        assertTrue(runCatching { store.provision("alternate", runtime, agent) }.isFailure)
        Files.delete(root.resolve("thread-a/files"))
        Files.createSymbolicLink(root.resolve("thread-a/files"), host)
        assertTrue(runCatching { store.session("thread-a") }.isFailure)
        assertArrayEquals(byteArrayOf(1), Files.readAllBytes(marker))
    }
}
