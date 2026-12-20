package io.hydrion.hub.timeline

import android.os.Looper
import androidx.compose.ui.test.*
import androidx.lifecycle.Lifecycle
import io.hydrion.hub.R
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

    private fun ResponsesWebSocketTransportTest.Socket.begin(n: Int) {
        text("""{"type":"response.created","response":{"id":"resp_$n","status":"in_progress","output":[]}}""")
        text("""{"type":"response.output_item.added","output_index":0,"item":{"id":"msg_$n","type":"message","role":"assistant","content":[]}}""")
    }

    private fun ResponsesWebSocketTransportTest.Socket.delta(n: Int, value: String) {
        text("""{"type":"response.output_text.delta","output_index":0,"item_id":"msg_$n","content_index":0,"delta":"$value"}""")
    }

    private fun ResponsesWebSocketTransportTest.Socket.complete(n: Int, item: Int = n) {
        text("""{"type":"response.completed","response":{"id":"resp_$n","status":"completed","output":[
            {"id":"msg_$item","type":"message","role":"assistant","content":[{"type":"output_text","text":"answer $item"}]}]}}""")
    }

    private fun ResponsesWebSocketTransportTest.Socket.answer(n: Int, withId: Boolean = true) {
        if (withId) begin(n)
        delta(n, "answer $n")
        if (withId) complete(n) else text("""{"type":"response.completed","response":{"status":"completed"}}""")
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
            rows.size >= 2 && rows[rows.lastIndex - 1].text == prompt && !rows.last().status.isActive &&
                store.database(thread).use { it.readChat(thread).first.messages.last() == rows.last() }
        }
        assertEquals(expected, vm.state.value.current.messages.last().status)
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

    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Test fun stickerPageTravelsOnceOnLiveContinuationAndDisablingItInvalidatesThePriorPrefix() {
        start()
        try {
            val vision = model.copy(profile = model.profile.copy(input = setOf("image", "text")))
            screen.runOnIdle { vm.providers.save(provider.copy(models = listOf(vision)), "synthetic-key", model.id) }
            val (sheet, sticker) = vm.grantSampleSticker()
            send("first")
            val first = frames.single().getJSONArray("input").getJSONObject(0).getJSONArray("content")
            assertEquals(3, first.length())
            assertEquals("input_image", first.getJSONObject(1).getString("type"))
            assertTrue(first.getJSONObject(2).getString("text").contains(sticker.code))
            screen.runOnIdle { vm.addSticker(sticker) }
            send("second")
            checkFrame(1, "resp_1", "second\n[sticker:" + sticker.code + "]")
            assertEquals(1, sockets.size)
            val entry = vm.chatStickers.listEnabled(thread).single()
            io.hydrion.hub.stickers.StickerNotes(vm.getApplication<android.app.Application>())
                .setCaption(entry.key, "local change")
            send("third")
            val increment = frames[2]
            assertEquals("resp_2", increment.getString("previous_response_id"))
            assertEquals(1, increment.getJSONArray("input").length())
            assertTrue("local change" in increment.toString())
            assertFalse("input_image" in increment.toString())
            vm.chatStickers.setEnabled(thread, sheet, false)
            send("fourth")
            assertEquals(2, sockets.size)
            val reset = frames[3]
            assertFalse(reset.has("previous_response_id"))
            assertFalse("input_image" in reset.toString())
            assertFalse("local change" in reset.toString())
            assertTrue("remove_stickers" in reset.toString())
        } finally {
            screen.runOnIdle { owner.viewModelStore.clear() }
        }
    }

    @Test fun networkPanelFollowsTheLiveSocketAndDoesNotReconnectWhenOpened() {
        start()
        try {
            fun network() = screen.onNodeWithTag("status-network", true)
            fun checkPanel(state: Int) {
                network().assert(hasStateDescription(screen.activity.getString(state))).performTouchInput { longClick() }
                screen.onNode(hasText(screen.activity.getString(state)) and hasAnyAncestor(hasTestTag("connection-page")),
                    useUnmergedTree = true).assertIsDisplayed()
                screen.onNodeWithTag("status-back", true).performTouchInput { click() }
            }
            checkPanel(R.string.status_idle)
            assertTrue(sockets.isEmpty())
            send("one")
            checkPanel(R.string.status_connected)
            send("two")
            network().performTouchInput { longClick() }
            screen.runOnIdle { sockets.single().disconnect() }
            screen.onNodeWithText(screen.activity.getString(R.string.status_closed)).assertIsDisplayed()
            screen.onNodeWithTag("status-back", true).performTouchInput { click() }
            checkPanel(R.string.status_closed)
            assertEquals(1, sockets.size)
            assertEquals(2, frames.size)
            checkFrame(1, "resp_1", "two")
        } finally {
            screen.runOnIdle { owner.viewModelStore.clear() }
        }
    }

    @Test fun anOpenConnectionPanelTracksTheActiveTurnThroughItsFirstBodyAndClose() = liveConnection(quick = true)

    @Test fun profileTracksTheLiveConnectionWithoutProbingOrReplaying() = liveConnection(quick = false)

    private fun liveConnection(quick: Boolean) {
        start { true } // The peer accepts but deliberately withholds every frame.
        fun awaitReading(label: Int) {
            val text = screen.activity.getString(label)
            val row = hasText(text) and hasAnyAncestor(hasTestTag(if (quick) "connection-page" else "profile-connection"))
            screen.waitUntil(10_000) {
                shadowOf(Looper.getMainLooper()).idle()
                screen.onAllNodes(row, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
            screen.onNode(row, useUnmergedTree = true).assertIsDisplayed()
        }
        try {
            screen.onNodeWithContentDescription("消息输入框").performClick().performTextReplacement("one")
            screen.onNodeWithContentDescription("发送消息").performClick()
            screen.waitUntil(15_000) {
                shadowOf(Looper.getMainLooper()).idle()
                frames.size == 1
            }
            screen.onNodeWithTag("status-network", true).performTouchInput { if (quick) longClick() else click() }
            if (!quick) {
                // A tap now opens the round portrait. Only the quick panel goes straight to the connection.
                screen.onNodeWithTag("profile-portrait", true).assertIsDisplayed()
                screen.onNodeWithTag("profile-connection", true).performScrollTo().assertIsDisplayed()
            }
            awaitReading(R.string.status_in_flight)
            val peer = sockets.single()
            peer.begin(1)
            peer.delta(1, "answer 1")
            awaitReading(R.string.status_receiving)
            peer.complete(1)
            awaitReading(R.string.status_connected)
            peer.disconnect()
            awaitReading(R.string.status_closed)
            assertEquals(1, sockets.size)
            assertEquals(1, frames.size)
            assertEquals("answer 1", vm.state.value.current.messages.last().text)
        } finally {
            screen.runOnIdle { owner.viewModelStore.clear() }
        }
    }

    @Test fun threeAdjacentResponsesAdvanceOnOneSocketWithoutEchoedParentIds() {
        start()
        try {
            send("one")
            send("two")
            send("three")
            assertEquals(1, sockets.size)
            assertEquals(3, frames.size)
            checkFrame(0, null, "one")
            checkFrame(1, "resp_1", "two")
            checkFrame(2, "resp_2", "three")
            val records = requests()
            assertEquals(3, records.map { it.id }.distinct().size)
            assertTrue(records.all { it.evidence == RequestEvidence.ENQUEUED &&
                it.responseEnd == ProviderResponseEnd(ProviderResult.COMPLETED) })
            assertEquals("answer 3", vm.state.value.current.messages.last().text)
        } finally {
            screen.runOnIdle { owner.viewModelStore.clear() }
        }
    }

    @Test fun identityBudgetRetiresTheSocketWithoutForgettingOldIds() {
        start { n ->
            if (n == 1) {
                // One response ID and one message item, with the remaining slots in the final output.
                begin(n)
                delta(n, "answer 1")
                val output = org.json.JSONArray().put(JSONObject().put("id", "msg_1").put("type", "message"))
                repeat(SocketIdentities.MAX_IDS - 2) {
                    output.put(JSONObject().put("id", "rs_$it").put("type", "reasoning"))
                }
                text("""{"type":"response.completed","response":{"id":"resp_1","status":"completed","output":$output}}""")
            } else answer(n)
            true
        }
        try {
            send("one")
            assertEquals(1000, sockets.single().closeCode)
            assertEquals(1, frames.size)
            send("two")
            assertEquals(2, sockets.size)
            checkFrame(1, null, "one", "answer 1", "two")
        } finally {
            screen.runOnIdle { owner.viewModelStore.clear() }
        }
    }

    @Test fun grandparentTerminalCannotCompleteTheThirdRequest() = rejectThird("") {
        complete(1)
    }

    @Test fun grandparentResponseCannotBeDeclaredAgainWithANewItem() = rejectThird("") {
        text("""{"type":"response.created","response":{"id":"resp_1","previous_response_id":"resp_2"}}""")
        complete(1, item = 3)
    }

    @Test fun grandparentTextDeltaCannotPolluteConfirmedText() = rejectThird("kept") {
        begin(3)
        delta(3, "kept")
        delta(1, "stale")
        disconnect()
    }

    @Test fun oldItemCannotBeReboundToTheThirdResponse() = rejectThird("") {
        text("""{"type":"response.created","response":{"id":"resp_3"}}""")
        text("""{"type":"response.output_item.added","output_index":0,"item":{"id":"msg_1","type":"message"}}""")
        delta(1, "stale")
        complete(3, item = 1)
    }

    @Test fun terminalOutputMustAlsoBelongToTheCurrentRequest() = rejectThird("kept") {
        begin(3)
        delta(3, "kept")
        complete(3, item = 1)
    }

    @Test fun reusedSocketRejectsAnonymousTextEvenAfterAValidDelta() = rejectThird("kept") {
        begin(3)
        delta(3, "kept")
        text("""{"type":"response.output_text.delta","output_index":0,"content_index":0,"delta":"anonymous"}""")
        disconnect()
    }

    @Test fun outputItemCannotMoveBetweenIndexes() = rejectThird("kept") {
        begin(3)
        delta(3, "kept")
        text("""{"type":"response.output_text.delta","item_id":"msg_3","output_index":1,"content_index":0,"delta":"wrong slot"}""")
        disconnect()
    }

    @Test fun reusedSocketRequiresAResponseBeforeAnItemCanBind() = rejectThird("") {
        text("""{"type":"response.output_item.added","output_index":0,"item":{"id":"msg_3","type":"message"}}""")
        delta(3, "unverified")
        complete(3)
    }

    @Test fun unknownItemCannotClaimAnOccupiedIndex() = rejectThird("kept") {
        begin(3)
        delta(3, "kept")
        delta(99, "orphan")
        disconnect()
    }

    @Test fun noItemDeclarationCannotBeReplacedByAnIndex() = rejectThird("") {
        text("""{"type":"response.created","response":{"id":"resp_3"}}""")
        delta(3, "unverified")
        disconnect()
    }

    private fun rejectThird(kept: String, inject: ResponsesWebSocketTransportTest.Socket.() -> Unit) {
        start { n -> if (n == 3) inject() else answer(n); true }
        try {
            send("one")
            send("two")
            send("three", Generation.Error)
            assertEquals(kept, vm.state.value.current.messages.last().text)
            assertEquals(3, frames.size)
            checkFrame(2, "resp_2", "three")
            assertTrue(sockets.single().cancelled)
            val records = requests()
            assertEquals(3, records.size)
            assertTrue(records.take(2).all { it.responseEnd == ProviderResponseEnd(ProviderResult.COMPLETED) })
            assertEquals(RequestEvidence.ENQUEUED, records.last().evidence)
            assertNull(records.last().responseEnd)
            val card = runBlocking { store.page(thread, null, Long.MAX_VALUE, screen.activity.resources, ZoneOffset.UTC).cards.last() }
            assertEquals(Outcome.INTERRUPTED, card.outcome)
            assertEquals(Origin.CLIENT, card.terminalOrigin)
            assertEquals(kept, card.labels.lines.singleOrNull { it.stepInk == PhaseInk.TEXT }?.body.orEmpty())
            // Only a new user action can open another connection, without the failed exchange.
            send("four")
            assertEquals(2, sockets.size)
            assertEquals(4, frames.size)
            checkFrame(3, null, "one", "answer 1", "two", "answer 2", "four")
        } finally {
            screen.runOnIdle { owner.viewModelStore.clear() }
        }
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
