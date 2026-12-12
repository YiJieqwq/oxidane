package io.hydrion.hub.timeline

import android.os.Looper
import androidx.compose.ui.test.*
import androidx.lifecycle.Lifecycle
import io.hydrion.hub.model.*
import io.hydrion.hub.provider.ChatProtocol
import io.hydrion.hub.provider.Provider
import io.hydrion.hub.provider.ProviderModel
import io.hydrion.hub.timeline.preview.PhaseInk
import io.hydrion.hub.timeline.preview.page
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import okhttp3.WebSocket
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf

class NormalSocketContinuationTest : PlainChatFixture() {
    private val sockets = CopyOnWriteArrayList<ResponsesWebSocketTransportTest.Socket>()
    private val frames = CopyOnWriteArrayList<JSONObject>()
    private val model = ProviderModel("fixture-model", "Fixture")
    private val provider = Provider("fixture", Mode.Chat, "Fixture", ChatProtocol.ResponsesWebSocket.label,
        "https://api.openai.com/v1", listOf(model))
    private lateinit var vm: HubViewModel
    private val thread get() = vm.state.value.current.id
    private val store get() = requireNotNull(vm.threadStore)

    private fun ResponsesWebSocketTransportTest.Socket.answer(n: Int, withId: Boolean = true) {
        val id = if (withId) """"id":"resp_$n",""" else ""
        text("""{"type":"response.output_text.delta","output_index":0,"content_index":0,"delta":"answer $n"}""")
        text("""{"type":"response.completed","response":{$id"status":"completed"}}""")
    }

    private fun start(respond: ResponsesWebSocketTransportTest.Socket.(Int) -> Boolean = { n -> answer(n); true }) {
        val transport = ResponsesWebSocketTransport(open = { request, listener ->
            val peer = ResponsesWebSocketTransportTest.Socket(request, listener) {}
            sockets.add(peer)
            peer.open()
            object : WebSocket by peer {
                override fun send(text: String): Boolean {
                    frames.add(JSONObject(text))
                    return peer.respond(frames.size)
                }
            }
        })
        vm = attach(isolatedApp(), null) { protocol, request, reply ->
            check(protocol == ChatProtocol.ResponsesWebSocket)
            transport.stream(request, reply)
        }
        screen.runOnIdle { vm.providers.save(provider, "synthetic-key", model.id) }
    }

    private fun send(prompt: String, expected: Generation = Generation.Completed) {
        screen.onNodeWithContentDescription("消息输入框").performClick().performTextReplacement(prompt)
        screen.onNodeWithContentDescription("发送消息").performClick()
        screen.waitUntil(15_000) {
            shadowOf(Looper.getMainLooper()).idle()
            val rows = vm.state.value.current.messages
            rows.size >= 2 && rows[rows.lastIndex - 1].text == prompt && rows.last().status == expected &&
                store.database(thread).use { it.readChat(thread).first.messages.last() == rows.last() }
        }
    }

    private fun checkFrame(index: Int, previous: String?, vararg texts: String) {
        val frame = frames[index]
        assertEquals("response.create", frame.getString("type"))
        assertFalse(frame.getBoolean("store"))
        if (previous == null) assertFalse(frame.has("previous_response_id"))
        else assertEquals(previous, frame.getString("previous_response_id"))
        val input = frame.getJSONArray("input")
        assertEquals(texts.toList(), List(input.length()) { input.getJSONObject(it).getString("content") })
        assertEquals("user", input.getJSONObject(input.length() - 1).getString("role"))
    }

    private fun requests() = runBlocking {
        requireNotNull(store.openRecordedThread(thread)).use { reader ->
            reader.page(TurnWindow.After(0), 16).turns.map { turn ->
                turn.requests.single().also { assertEquals(turn.selectedGeneration, it.generation) }
            }
        }
    }

    @Test fun twoComposerSendsShareOnlyTheSocketAndKeepIndependentTimelineRecords() {
        start()
        try {
            send("one")
            send("two")
            assertEquals(1, sockets.size)
            assertEquals(2, frames.size)
            checkFrame(0, null, "one")
            checkFrame(1, "resp_1", "two")
            val requests = requests()
            assertEquals(2, requests.map { it.id }.distinct().size)
            assertEquals(2, requests.map { it.generation }.distinct().size)
            for (request in requests) {
                assertEquals(RequestEvidence.ENQUEUED, request.evidence)
                assertEquals(ProviderResponseEnd(ProviderResult.COMPLETED), request.responseEnd)
            }
            assertEquals(listOf("one", "answer 1", "two", "answer 2"), vm.state.value.current.messages.map { it.text })
            val cards = runBlocking { store.page(thread, null, Long.MAX_VALUE, screen.activity.resources, ZoneOffset.UTC).cards }
            assertEquals(listOf("answer 1", "answer 2"), cards.map { it.labels.lines.single { row -> row.stepInk == PhaseInk.TEXT }.body })
        } finally {
            screen.runOnIdle { owner.viewModelStore.clear() }
        }
        assertEquals(1000, sockets.single().closeCode)
    }

    @Test fun noIdIdleDisconnectKeyRotationAndSwitchingThreadsRequireFreshSockets() {
        start { n -> answer(n, withId = n != 1); true }
        try {
            send("one")
            send("two")
            assertEquals(2, sockets.size)
            checkFrame(1, null, "one", "answer 1", "two")
            sockets.last().disconnect()
            send("three")
            assertEquals(3, sockets.size)
            checkFrame(2, null, "one", "answer 1", "two", "answer 2", "three")
            screen.runOnIdle { vm.providers.save(provider, "synthetic-new-key", model.id) }
            send("four")
            assertEquals(4, sockets.size)
            assertEquals("Bearer synthetic-new-key", sockets.last().request().header("Authorization"))
            checkFrame(3, null, "one", "answer 1", "two", "answer 2", "three", "answer 3", "four")
            val original = thread
            screen.runOnIdle { vm.newConversation(); vm.openConversation(original) }
            send("five")
            assertEquals(5, sockets.size)
            assertFalse(frames.last().has("previous_response_id"))
            assertEquals(9, frames.last().getJSONArray("input").length())
        } finally {
            screen.runOnIdle { owner.viewModelStore.clear() }
        }
    }

    @Test fun identicalTextFromAnotherRevisionAndANarrowerWindowInvalidateThePrefix() {
        start()
        try {
            send("one")
            val first = vm.state.value.current.messages.last()
            screen.runOnIdle {
                assertTrue(vm.editMessage(first.id, "different"))
                assertTrue(vm.editMessage(first.id, first.text))
            }
            assertNotEquals(first.sourceId, vm.state.value.current.messages.last().sourceId)
            send("two")
            checkFrame(1, null, "one", "answer 1", "two")
            screen.runOnIdle { vm.chooseMessageVersion(first.id, 0) }
            assertEquals(first.sourceId, vm.state.value.current.messages[1].sourceId)
            send("three")
            checkFrame(2, null, "one", "answer 1", "two", "answer 2", "three")
            screen.runOnIdle { vm.setContextStart(vm.state.value.current.messages[4].id) }
            send("four")
            checkFrame(3, null, "three", "answer 3", "four")
            send("five")
            checkFrame(4, "resp_4", "five")
            assertEquals(4, sockets.size)
        } finally {
            screen.runOnIdle { owner.viewModelStore.clear() }
        }
    }

    @Test fun changedOptionsAndCustomAuthorizationDoNotReuseThePreviousSocket() {
        start()
        try {
            send("one")
            val adjusted = model.copy(profile = model.profile.copy(requestBody = """{"temperature":0.2}"""))
            screen.runOnIdle {
                vm.providers.save(provider.copy(models = listOf(adjusted)), "synthetic-key", model.id)
            }
            send("two")
            assertEquals(0.2, frames.last().getDouble("temperature"), 0.0)
            checkFrame(1, null, "one", "answer 1", "two")
            // Even the same bearer value supplied by a custom header is outside the API-key path.
            val custom = adjusted.copy(profile = adjusted.profile.copy(headers = mapOf("Authorization" to "Bearer synthetic-key")))
            screen.runOnIdle {
                vm.providers.save(provider.copy(models = listOf(custom)), "synthetic-key", model.id)
            }
            send("three")
            send("four")
            checkFrame(2, null, "one", "answer 1", "two", "answer 2", "three")
            checkFrame(3, null, "one", "answer 1", "two", "answer 2", "three", "answer 3", "four")
            assertEquals(4, sockets.size)
        } finally {
            screen.runOnIdle { owner.viewModelStore.clear() }
        }
    }

    @Test fun backgroundingReleasesTheIdleSocketAndResumingDoesNotSend() {
        start()
        try {
            send("one")
            screen.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
            assertEquals(1000, sockets.single().closeCode)
            screen.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            screen.waitForIdle()
            assertEquals(1, frames.size)
            send("two")
            assertEquals(2, sockets.size)
            checkFrame(1, null, "one", "answer 1", "two")
        } finally {
            screen.runOnIdle { owner.viewModelStore.clear() }
        }
    }

    @Test fun rejectedIncrementDoesNotGetAReceiptOrReplay() = failedIncrement(RequestEvidence.UNCONFIRMED) { false }
    @Test fun disconnectedIncrementIsNotRetried() = failedIncrement { disconnect(); true }
    @Test fun priorTerminalCannotBeCreditedToTheNextRequest() = failedIncrement {
        text("""{"type":"response.completed","response":{"id":"resp_1","status":"completed"}}""")
        true
    }
    @Test fun conflictingResponseIdsCannotCloseTheRequest() = failedIncrement {
        text("""{"type":"response.created","response":{"id":"resp_2"}}""")
        text("""{"type":"response.completed","response":{"id":"resp_other","status":"completed"}}""")
        true
    }
    @Test fun wrongParentCannotBeCreditedToTheIncrement() = failedIncrement {
        text("""{"type":"response.completed","response":{"id":"resp_2","previous_response_id":"resp_other","status":"completed"}}""")
        true
    }
    @Test fun cacheMissIsNotReplayedAsAFullRequest() = failedIncrement {
        text("""{"type":"error","error":{"code":"previous_response_not_found","message":"not found"}}""")
        true
    }

    private fun failedIncrement(evidence: RequestEvidence = RequestEvidence.ENQUEUED,
        fail: ResponsesWebSocketTransportTest.Socket.() -> Boolean) {
        start { n -> if (n == 2) fail() else { answer(n); true } }
        try {
            send("one")
            send("two", Generation.Error)
            assertEquals(1, sockets.size)
            assertEquals(2, frames.size)
            checkFrame(1, "resp_1", "two")
            val requests = requests()
            assertEquals(2, requests.size)
            assertEquals(ProviderResponseEnd(ProviderResult.COMPLETED), requests.first().responseEnd)
            assertEquals(evidence, requests.last().evidence)
            assertNull(requests.last().responseEnd)
            assertTrue(sockets.single().cancelled)
            send("three")
            assertEquals(2, sockets.size)
            assertEquals(3, frames.size)
            checkFrame(2, null, "one", "answer 1", "three")
        } finally {
            screen.runOnIdle { owner.viewModelStore.clear() }
        }
    }
}
