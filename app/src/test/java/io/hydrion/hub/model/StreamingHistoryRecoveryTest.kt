package io.hydrion.hub.model

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.test.core.app.ApplicationProvider
import io.hydrion.hub.provider.*
import io.hydrion.hub.timeline.PlainChatTimeline
import java.io.File
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class StreamingHistoryRecoveryTest {
    @get:Rule val temp = TemporaryFolder()
    private val app by lazy {
        object : Application() {
            init { attachBaseContext(ApplicationProvider.getApplicationContext()) }
            override fun getApplicationContext(): Context = this
            override fun getFilesDir() = temp.root
            override fun getNoBackupFilesDir() = temp.root
            override fun getSharedPreferences(name: String, mode: Int) = baseContext.getSharedPreferences(temp.root.name + name, mode)
        }
    }
    private val disk by lazy { HistoryFile(app) }
    // This suite inspects the JSON checkpoint files used by the isolated recording variant.
    private val recorder by lazy { PlainChatTimeline(File(temp.root, "recorder")) { throw it } }
    private val owners = mutableListOf<ViewModelStore>()
    private val route = RemoteModel("fixture", "model")
    private val looper = shadowOf(Looper.getMainLooper())

    private fun until(description: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 8_000_000_000L
        while (true) {
            looper.idle()
            if (condition()) return
            if (System.nanoTime() >= deadline) fail(description)
            Thread.sleep(5)
        }
    }

    private fun open(expected: WorkspaceLoad = WorkspaceLoad.Ready, stream: ChatStream): HubViewModel {
        val owner = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }
        owners.add(owner.viewModelStore)
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = HubViewModel(app, recorder, stream) as T
        }
        return ViewModelProvider(owner, factory)[HubViewModel::class.java].also { vm ->
            until("Local workspace did not reach $expected") { vm.workspaceLoad.value == expected }
        }
    }

    @After fun close() { owners.forEach { it.clear() }; looper.idle() }

    private fun send(vm: HubViewModel, ask: Boolean = false) {
        val model = ProviderModel(route.modelId, "Fixture", profile = ModelProfile(abilities = setOf("tools")))
        val provider = newProvider(Mode.Chat).copy(id = route.providerId, name = "Fixture",
            protocol = ChatProtocol.ChatCompletionsHttp.label, baseUrl = "https://fixture.invalid/v1", models = listOf(model))
        vm.providers.save(provider, "fixture-only", null)
        if (ask) vm.setManualPanelTool(vm.state.value.current.assistantId, ManualPanelTool.AskUser, true)
        vm.setDraft("Synthetic survey")
        vm.send("Fixture", remoteModel = route)
    }

    private fun persisted() = HistoryFile(app).load().history.singleOrNull()?.messages?.lastOrNull()

    @Test fun killingAnActiveReplyRestoresOnlyCommittedTextAndReceiptsWithoutReplay() {
        val requests = AtomicInteger()
        val executions = AtomicInteger()
        val showB = CompletableDeferred<Unit>()
        val vm = open { _, _, request -> flow {
            requests.incrementAndGet()
            val ping = ReplyToolCall("ping", ToolCallState.Completed, result = "pong", slot = 0)
            executions.incrementAndGet()
            val partial = request.copy(text = "A", status = Generation.Generating,
                toolCalls = listOf(ping, ReplyToolCall("pending", ToolCallState.Running, slot = 1)))
            emit(partial)
            showB.await()
            emit(partial.copy(text = "AB"))
            awaitCancellation()
        } }
        send(vm)
        until("A and its receipt did not reach disk") { persisted()?.toolCalls?.firstOrNull()?.result == "pong" }
        val id = vm.state.value.current.id
        showB.complete(Unit)
        until("B did not reach the live reply") { vm.state.value.current.messages.last().text == "AB" }
        assertEquals("A", persisted()!!.text)
        owners.single().clear() // Destroy the generation without calling the application's Stop or finalizing its reply.
        val reopened = open { _, _, _ -> requests.incrementAndGet(); error("Unexpected recovery transport") }
        reopened.openConversation(id)
        val reply = reopened.state.value.current.messages.last()
        assertEquals("A", reply.text)
        assertEquals(Generation.Stopped, reply.status)
        assertEquals(ToolCallState.Completed, reply.toolCalls.first().state)
        assertEquals("pong", reply.toolCalls.first().result)
        assertEquals(ToolCallState.Incomplete, reply.toolCalls.last().state)
        assertNull(reply.toolCalls.last().result)
        assertFalse(reopened.state.value.isGenerating)
        assertTrue(reopened.questions.pending.value.isEmpty())
        until("Recovered terminal state was not saved") { persisted()?.status == Generation.Stopped }
        assertEquals(1, requests.get())
        assertEquals(1, executions.get())
    }

    @Test fun temporaryCheckpointFailureRecoversWithoutRewritingTheBaseOrLosingFinalSave() {
        val first = CompletableDeferred<Unit>()
        val second = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val vm = open { _, _, request -> flow {
            first.await()
            emit(request.copy(text = "A", status = Generation.Generating))
            second.await()
            emit(request.copy(text = "AB", status = Generation.Generating))
            finish.await()
            emit(request.copy(text = "ABC", status = Generation.Completed))
        } }
        send(vm)
        until("Initial full save") { persisted()?.status == Generation.Sending }
        val base = disk.path.readBytes()
        val blocked = File(temp.root, disk.path.name + ".active.pending")
        assertTrue(blocked.mkdir())
        val child = File(blocked, "fixture")
        child.writeText("temporary write fault")
        first.complete(Unit)
        until("First text") { vm.state.value.current.messages.last().text == "A" }
        looper.idleFor(Duration.ofMillis(1100))
        until("The writer did not surface the temporary failure") { vm.notice.value != null }
        assertEquals("", persisted()!!.text)
        assertTrue(vm.state.value.isGenerating)
        assertTrue(child.delete() && blocked.delete())
        second.complete(Unit)
        until("Second text") { vm.state.value.current.messages.last().text == "AB" }
        looper.idleFor(Duration.ofMillis(1100))
        until("Writer did not recover on the next checkpoint") { persisted()?.text == "AB" }
        assertArrayEquals(base, disk.path.readBytes())
        finish.complete(Unit)
        until("Final save did not complete") { persisted()?.status == Generation.Completed }
        assertEquals("ABC", persisted()!!.text)
    }

    @Test fun staleActiveBatchCannotResurrectTerminalReplyEvenWithAnotherWriterHandle() {
        val changes = HistoryChanges()
        val empty = Message(role = Role.Assistant, status = Generation.Sending)
        val chat = Conversation(messages = listOf(empty))
        fun workspace(row: Message) = SavedWorkspace(listOf(chat.copy(messages = listOf(row))))
        val start = changes.full(workspace(empty))
        assertTrue(disk.write(start))
        val stale = changes.checkpoint(chat.id, empty.copy(text = "partial"))!!
        assertTrue(disk.write(stale))
        val oldOverlay = File(temp.root, disk.path.name + ".active").readBytes()
        val terminal = empty.copy(text = "final", status = Generation.Completed)
        assertTrue(disk.write(changes.full(workspace(terminal))))
        assertFalse(HistoryFile(app).write(stale))
        assertEquals(terminal, persisted())
        // A crash can leave the old overlay behind. A retry can also reuse the exact reply ID.
        assertTrue(disk.write(changes.full(workspace(empty))))
        File(temp.root, disk.path.name + ".active").writeBytes(oldOverlay)
        assertEquals(empty, persisted())
    }

    @Test fun unreadableProgressIsPreservedInsteadOfFinalizingFromAnOlderBase() {
        val changes = HistoryChanges()
        val row = Message(role = Role.Assistant, status = Generation.Sending)
        val chat = Conversation(messages = listOf(row))
        assertTrue(disk.write(changes.full(SavedWorkspace(listOf(chat)))))
        assertTrue(disk.write(changes.checkpoint(chat.id, row.copy(text = "A"))!!))
        val originalBase = disk.path.readBytes()
        val overlay = File(temp.root, disk.path.name + ".active")
        val unreadable = "{".toByteArray()
        overlay.writeBytes(unreadable)
        open(WorkspaceLoad.Unavailable) { _, _, _ -> error("Unexpected recovery transport") }
        assertArrayEquals(originalBase, disk.path.readBytes())
        assertArrayEquals(unreadable, overlay.readBytes())
    }

    @Test fun answerWriteFailureDoesNotTransmitAnUncommittedAnswer() {
        val arguments = """{"questions":[{"id":"q","question":"Choose?","options":["Blue"]}]}"""
        val requests = AtomicInteger()
        val vm = open { _, prepared, request -> flow {
            check(requests.incrementAndGet() == 1)
            val call = ReplyToolCall(ASK_USER, ToolCallState.Requested, arguments = arguments, slot = 0)
            val reply = request.copy(toolCalls = listOf(call), status = Generation.Completed)
            prepared.questions!!.completions(listOf(WireQuestion("fixture-call", 0, arguments)), reply)
            emit(reply)
        } }
        send(vm, ask = true)
        until("Question did not reach disk") {
            vm.questions.pending.value.isNotEmpty() && persisted()?.toolCalls?.singleOrNull()?.state == ToolCallState.Running
        }
        val blocked = File(temp.root, disk.path.name + ".active.pending")
        assertTrue(blocked.mkdir())
        File(blocked, "fixture").writeText("persistent checkpoint fault")
        val ticket = vm.questions.pending.value.keys.single()
        vm.questions.choose(ticket, "q", "Blue")
        vm.questions.submit(ticket)
        until("Failure did not finish the turn") { persisted()?.status == Generation.Error }
        val receipt = persisted()!!.toolCalls.single()
        assertEquals(ToolCallState.Completed, receipt.state)
        assertEquals(ToolResultDelivery.Unconfirmed, receipt.delivery)
        assertTrue(receipt.result!!.contains("Blue"))
        assertEquals(1, requests.get())
    }

    @Test fun stoppingAfterTheFirstAnswerKeepsItsReceiptWithoutDeliveringTheBatch() {
        val arguments = """{"questions":[{"id":"q","question":"Choose?","options":["Blue"]}]}"""
        val requests = AtomicInteger()
        val vm = open { _, prepared, request -> flow {
            check(requests.incrementAndGet() == 1)
            val calls = (0..1).map { ReplyToolCall(ASK_USER, ToolCallState.Requested, arguments = arguments, slot = it) }
            val reply = request.copy(toolCalls = calls, status = Generation.Completed)
            prepared.questions!!.completions((0..1).map { WireQuestion("question-$it", it, arguments) }, reply)
            emit(reply)
        } }
        send(vm, ask = true)
        until("First question missing") { vm.questions.pending.value.isNotEmpty() }
        val ticket = vm.questions.pending.value.keys.single()
        vm.questions.choose(ticket, "q", "Blue")
        vm.questions.submit(ticket)
        vm.stop()
        until("Undelivered answers were not saved") { persisted()?.status == Generation.Stopped }
        val calls = persisted()!!.toolCalls
        assertEquals(ToolCallState.Completed, calls[0].state)
        assertEquals(ToolResultDelivery.Unconfirmed, calls[0].delivery)
        assertTrue(calls[0].result!!.contains("Blue"))
        assertEquals(ToolCallState.Incomplete, calls[1].state)
        assertNull(calls[1].result)
        assertNull(calls[1].delivery)
        assertEquals(1, requests.get())
    }

    @Test fun askReceiptIsDurableBeforeContinuationAndAcknowledgedOnlyByItsResponse() {
        val response = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        val arguments = """{"questions":[{"id":"q","question":"Choose?","options":["Blue"]}]}"""
        val vm = open { _, prepared, request -> flow {
            if (calls.incrementAndGet() == 1) {
                val call = ReplyToolCall(ASK_USER, ToolCallState.Requested, arguments = arguments, slot = 0)
                val reply = request.copy(toolCalls = listOf(call), status = Generation.Completed)
                prepared.questions!!.completions(listOf(WireQuestion("fixture-call", 0, arguments)), reply)
                emit(reply)
            } else {
                val receipt = persisted()!!.toolCalls.single()
                assertEquals(ToolCallState.Completed, receipt.state)
                assertEquals(ToolResultDelivery.Unconfirmed, receipt.delivery)
                assertTrue(receipt.result!!.contains("Blue"))
                emit(request.copy(status = Generation.Generating)) // Initial parser placeholder.
                entered.complete(Unit)
                response.await()
                emit(request.copy(status = Generation.Generating, text = "Received"))
                awaitCancellation()
            }
        } }
        send(vm, ask = true)
        until("Question missing") { vm.questions.pending.value.size == 1 }
        val ticket = vm.questions.pending.value.keys.single()
        vm.questions.choose(ticket, "q", "Blue")
        vm.questions.submit(ticket)
        assertEquals(ToolResultDelivery.Unconfirmed, vm.state.value.current.messages.last().toolCalls.single().delivery)
        until("Continuation did not observe the durable receipt") { entered.isCompleted }
        assertEquals(ToolResultDelivery.Unconfirmed, vm.state.value.current.messages.last().toolCalls.single().delivery)
        response.complete(Unit)
        until("Response acknowledgment missing") { persisted()?.toolCalls?.singleOrNull()?.delivery == ToolResultDelivery.Acknowledged }
        vm.stop()
        until("Stopped reply missing") { persisted()?.status == Generation.Stopped }
        assertEquals(ToolResultDelivery.Acknowledged, persisted()!!.toolCalls.single().delivery)
        assertEquals(2, calls.get())
    }
}
