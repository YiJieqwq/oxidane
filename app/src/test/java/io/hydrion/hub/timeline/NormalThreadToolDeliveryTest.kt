package io.hydrion.hub.timeline

import android.os.Looper
import androidx.compose.ui.test.*
import io.hydrion.hub.R
import io.hydrion.hub.model.*
import io.hydrion.hub.provider.*
import io.hydrion.hub.timeline.preview.page
import io.hydrion.hub.ui.composer.QuestionPeer
import io.hydrion.hub.ui.openConversationTimeline
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.WebSocket
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf

class NormalThreadToolDeliveryTest : PlainChatFixture() {
    private data class ObservedWrite(val request: String, val write: String, val writeSeq: Long, val slots: List<Int>)

    private fun until(condition: () -> Boolean) = screen.waitUntil(20_000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }

    private fun enableQuestions(vm: HubViewModel) {
        val model = ProviderModel("fixture-model", "Fixture", profile = ModelProfile(abilities = setOf("tools"), budget = 3))
        screen.runOnIdle {
            vm.providers.save(Provider("fixture", Mode.Chat, "Fixture", ChatProtocol.ResponsesHttp.label,
                "https://questions-a.invalid/v1", listOf(model)), "synthetic-key", model.id)
            vm.setManualPanelTool(vm.state.value.current.assistantId, ManualPanelTool.AskUser, true)
        }
    }

    private fun send(prompt: String) {
        screen.onNodeWithContentDescription("消息输入框").performClick().performTextReplacement(prompt)
        screen.onNodeWithContentDescription("发送消息").performClick()
    }

    private fun choose(value: String) {
        screen.onNode(hasText(value) and hasClickAction() and hasAnyAncestor(hasTestTag("ask-form")))
            .performScrollTo().performClick()
        screen.onNodeWithTag("ask-submit").performScrollTo().assertIsEnabled().performClick()
    }

    @Test fun failedFollowupTerminalSaveKeepsFinalTextAndNeverReplaysTheTool() {
        val app = isolatedApp()
        val peer = QuestionPeer()
        var vm = attach(app, null, peer.transport)
        try {
            enableQuestions(vm)
            val thread = vm.state.value.current.id
            val store = requireNotNull(vm.threadStore)
            send("Fixture")
            until { vm.questions.pending.value.size == 1 }
            store.rejectRequestEnd(thread)
            choose("Blue")
            until { vm.state.value.current.messages.last().status == Generation.Error }
            val reply = vm.state.value.current.messages.last()
            assertEquals("Finished Fixture", reply.text)
            assertEquals(app.getString(R.string.chat_timeline_save_failed), reply.error)
            assertEquals(ToolCallState.Completed, reply.toolCalls.single().state)
            until { store.database(thread).use { it.readChat(thread).first.messages.last().status == Generation.Error } }
            screen.runOnIdle { owner.viewModelStore.clear() }
            vm = attach(app, null, peer.transport)
            screen.runOnIdle { vm.openConversation(thread) }
            val cold = vm.state.value.current.messages.last()
            assertEquals(reply.text, cold.text)
            assertEquals(reply.error, cold.error)
            assertEquals(reply.toolCalls, cold.toolCalls)
            assertTrue(vm.questions.pending.value.isEmpty())
            assertEquals(2, peer.sent.size)
            val requests = runBlocking {
                requireNotNull(vm.threadStore!!.openRecordedThread(thread)).use { it.page(TurnWindow.After(0), 1).turns.single().requests }
            }
            assertEquals(listOf(ProviderResponseEnd(ProviderResult.COMPLETED), null), requests.map { it.responseEnd })
            assertEquals(listOf(RequestEvidence.WRITTEN, RequestEvidence.WRITTEN), requests.map { it.evidence })
        } finally {
            screen.runOnIdle { owner.viewModelStore.clear() }
        }
    }

    @Test fun twoFollowupsRecordTheSameFirstAnswerAgainstTheirOwnWrites() {
        val app = isolatedApp()
        val peer = QuestionPeer(secondResponsesCallId = "second-call")
        var vm = attach(app, null, peer.transport)
        val thread = vm.state.value.current.id
        fun checkRequestEnds(store: ThreadChatStore, expected: Int, finished: Boolean) = runBlocking {
            val requests = requireNotNull(store.openRecordedThread(thread)).use {
                it.page(TurnWindow.After(0), 1).turns.single().requests
            }
            assertEquals(expected, requests.size)
            val completed = ProviderResponseEnd(ProviderResult.COMPLETED)
            assertEquals(List(expected) { completed }, requests.map { it.responseEnd })
            val ends = store.database(thread).use { db ->
                db.query("SELECT * FROM evt WHERE kind='ENTITY_END' ORDER BY seq").use { rows ->
                    buildList { while (rows.moveToNext()) add(rows.head()) }
                }
            }
            assertEquals(requests.map { it.id }, ends.filter { it.origin == Origin.PROVIDER }.map { it.parent })
            assertEquals(if (finished) listOf(requests.first().generation) else emptyList<String>(),
                ends.filter { it.origin != Origin.PROVIDER }.map { it.parent })
            val card = store.page(thread, null, Long.MAX_VALUE, app.resources, ZoneOffset.UTC).cards.single()
            assertEquals(if (finished) Outcome.COMPLETED else null, card.outcome)
        }
        fun answer(call: String, slot: Int, value: String) {
            until { vm.questions.pending.value.keys.singleOrNull()?.callId == call }
            val ticket = vm.questions.pending.value.keys.single()
            assertEquals(slot, ticket.slot)
            checkRequestEnds(requireNotNull(vm.threadStore), slot + 1, finished = false)
            choose(value)
            screen.runOnIdle { vm.questions.submit(ticket) } // Redeliver this same UI callback.
        }
        fun storedReceipts(store: ThreadChatStore, source: String): List<ObservedWrite> =
            store.database(thread).use { db ->
                db.query("""SELECT r.eid,r.gen,r.data,w.eid,w.seq,w.gen,w.data,w.kind FROM evt r
                    LEFT JOIN evt w ON w.parent=r.eid AND w.kind IN ('REQUEST_WRITTEN','TOOL_RESULTS_WRITTEN')
                    WHERE r.kind='REQUEST' ORDER BY r.seq,w.seq""").use { rows ->
                    buildList {
                        while (rows.moveToNext()) {
                            assertEquals("source:$source", rows.getString(1))
                            val data = JSONObject(rows.getString(2))
                            assertEquals(setOf("delivery"), data.keys().asSequence().toSet())
                            assertEquals("unconfirmed", data.getString("delivery"))
                            assertFalse("Each HTTP request had a completed body write", rows.isNull(3))
                            assertEquals("REQUEST_WRITTEN", rows.getString(7))
                            assertEquals(rows.getString(1), rows.getString(5))
                            val write = JSONObject(rows.getString(6))
                            val slots = if (write.length() == 0) emptyList() else {
                                assertEquals(setOf("toolResultSlots"), write.keys().asSequence().toSet())
                                val items = write.getJSONArray("toolResultSlots")
                                assertTrue(items.length() > 0)
                                List(items.length(), items::getInt)
                            }
                            add(ObservedWrite(rows.getString(0), rows.getString(3), rows.getLong(4), slots))
                        }
                    }
                }
            }
        try {
            enableQuestions(vm)
            send("Synthetic prompt")
            answer("shared-call", 0, "Blue")
            until { vm.questions.pending.value.keys.singleOrNull()?.callId == "second-call" }
            val store = requireNotNull(vm.threadStore)
            val firstFollowup = storedReceipts(store, vm.state.value.current.messages.last().sourceId)
            assertEquals(listOf(emptyList(), listOf(0)), firstFollowup.map { it.slots })
            val firstWrite = firstFollowup.last().writeSeq
            answer("second-call", 1, "Green")
            until { vm.state.value.current.messages.last().status == Generation.Completed }
            val reply = vm.state.value.current.messages.last()
            until { store.database(thread).use { it.readChat(thread).first.messages.last().status == Generation.Completed } }
            val receipts = storedReceipts(store, reply.sourceId)
            assertEquals(3, receipts.map { it.request }.distinct().size)
            assertEquals(3, receipts.map { it.write }.distinct().size)
            assertEquals(2, receipts.count { it.slots.isNotEmpty() })
            assertEquals(listOf(emptyList(), listOf(0), listOf(0, 1)), receipts.map { it.slots })
            assertEquals(firstFollowup, receipts.take(2))

            // The saved reply now acknowledges both answers. Frozen Timeline readers can only see
            // the writes committed at their watermarks, even when reading after the final response.
            val secondWrite = receipts[2].writeSeq
            val line = "source:" + reply.sourceId + ":tool:"
            fun checkFrozenWrites(reader: ThreadChatStore) {
                checkRequestEnds(reader, 3, finished = true)
                runBlocking {
                    val card = reader.page(thread, firstWrite, Long.MAX_VALUE, app.resources, ZoneOffset.UTC).cards.single()
                    assertNull(card.outcome)
                    assertNotNull(card.labels.lines.single { it.id == receipts.first().request }.requestResult)
                    assertNull(card.labels.lines.single { it.id == receipts[1].request }.requestResult)
                }
                fun writtenLines(at: Long) = runBlocking {
                    val page = reader.page(thread, at, Long.MAX_VALUE, app.resources, ZoneOffset.UTC)
                    assertEquals(at, page.at)
                    page.cards.single().labels.lines.filter { it.call?.delivered == true }.map { it.id }
                }
                assertEquals(emptyList<String>(), writtenLines(firstWrite - 1))
                assertEquals(listOf(line + "0"), writtenLines(firstWrite))
                assertEquals(listOf(line + "0"), writtenLines(secondWrite - 1))
                assertEquals(listOf(line + "0", line + "1"), writtenLines(secondWrite))
            }
            checkFrozenWrites(store)

            val writes = peer.sent.map { exchange ->
                val input = exchange.body.getJSONArray("input")
                List(input.length()) { input.getJSONObject(it) }.filter { it.optString("type") == "function_call_output" }
                    .map { it.getString("call_id") to it.getString("output") }
            }
            assertEquals(listOf(emptyList(), listOf("shared-call"), listOf("shared-call", "second-call")),
                writes.map { write -> write.map { it.first } })
            assertEquals(writes[1].single(), writes[2].first())
            assertEquals(listOf("Blue", "Green"), writes.last().map { (_, output) ->
                JSONObject(output).getJSONObject("answers").getJSONObject("pick").getString("value")
            })
            assertEquals(listOf(0, 1), reply.toolCalls.map { it.slot })
            assertTrue(reply.toolCalls.all { it.state == ToolCallState.Completed && it.delivery == ToolResultDelivery.Acknowledged })

            screen.runOnIdle { owner.viewModelStore.clear() }
            val recoveryConnections = AtomicInteger()
            vm = attach(app, null, ResponsesTransport {
                recoveryConnections.incrementAndGet()
                error("Reopening a completed chat attempted transport")
            })
            screen.runOnIdle { vm.openConversation(thread) }
            val reopened = requireNotNull(vm.threadStore)
            assertNotSame(store, reopened)
            checkFrozenWrites(reopened)
            assertTrue(vm.questions.pending.value.isEmpty())
            assertEquals(reply.toolCalls, vm.state.value.current.messages.last().toolCalls)
            assertEquals(receipts, storedReceipts(reopened, reply.sourceId))
            assertEquals(0, recoveryConnections.get())

            fun transfer(name: String): ThreadChatStore {
                val archive = File(app.filesDir, "$name.hydrion")
                val restored = ThreadChatStore(File(app.filesDir, "$name-restored"), "fixture-import")
                runBlocking {
                    ThreadTransfer(app, reopened).export(thread, archive)
                    val (chat, _) = ThreadTransfer(app, restored).importThread(archive)
                    assertEquals(thread, chat.id)
                }
                return restored
            }
            val liveCopy = transfer("live")
            checkRequestEnds(liveCopy, 3, finished = true)
            assertEquals(receipts, storedReceipts(liveCopy, reply.sourceId))
            liveCopy.database(thread).use { db ->
                assertEquals(reply.toolCalls, db.readChat(thread).first.messages.single { it.sourceId == reply.sourceId }.toolCalls)
            }

            screen.runOnIdle { vm.deleteChatMessage(reply.id) }
            until { reopened.database(thread).use { db -> db.query("SELECT deleted FROM chat_source WHERE source=?", reply.sourceId)
                .use { it.moveToFirst() && it.getInt(0) == 1 } } }
            val deletedCopy = transfer("tombstone")
            assertEquals(receipts, storedReceipts(deletedCopy, reply.sourceId))
            deletedCopy.database(thread).use { db ->
                assertFalse(db.readChat(thread).first.messages.any { it.sourceId == reply.sourceId })
                assertNull(db.readOptionalJson("body:" + reply.sourceId))
                db.query("SELECT eid, data FROM evt WHERE kind='GENERATION' AND subject=?", reply.sourceId).use {
                    assertTrue(it.moveToFirst())
                    assertEquals("source:" + reply.sourceId, it.getString(0))
                    assertEquals(setOf("deleted"), JSONObject(it.getString(1)).keys().asSequence().toSet())
                    assertTrue(JSONObject(it.getString(1)).getBoolean("deleted"))
                    assertFalse(it.moveToNext())
                }
                db.query("SELECT parent FROM evt WHERE kind='VERSION_DELETED' AND subject=?", reply.sourceId).use {
                    assertTrue(it.moveToFirst())
                    assertEquals("source:" + reply.sourceId, it.getString(0))
                    assertFalse(it.moveToNext())
                }
            }
            assertEquals(3, peer.sent.size)
            assertEquals(0, recoveryConnections.get())
        } finally {
            screen.runOnIdle { owner.viewModelStore.clear() }
        }
    }

    @Test fun ordinaryTimelineSeparatesASavedAnswerFromAWrittenAnswerWithoutAnAcknowledgment() {
        val app = isolatedApp()
        val questions = QuestionPeer()
        val attempts = AtomicInteger()
        val written = ByteArrayOutputStream()
        val failingFollowup = ResponsesTransport { url ->
            check(url.host == "questions-a.invalid")
            val attempt = attempts.incrementAndGet()
            check(attempt in 1..2)
            object : HttpURLConnection(url) {
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy() = false
                override fun getOutputStream(): ByteArrayOutputStream {
                    if (attempt == 1) throw IOException("Fixture stopped before writing the answer")
                    return written
                }
                override fun getResponseCode(): Int = throw IOException("Fixture disconnected before a response")
            }
        }
        val stream: ChatStream = { _, prepared, message ->
            val input = prepared.body.getJSONArray("input")
            val continuation = (0 until input.length()).any { input.getJSONObject(it).optString("type") == "function_call_output" }
            (if (continuation) failingFollowup else questions.transport).stream(prepared, message)
        }
        var vm = attach(app, null, stream)
        try {
            enableQuestions(vm)
            fun submit(prompt: String, answer: String): String {
                val thread = vm.state.value.current.id
                send(prompt)
                until { vm.questions.pending.value.size == 1 }
                choose(answer)
                val store = requireNotNull(vm.threadStore)
                until { vm.state.value.current.messages.last().status == Generation.Error && store.database(thread).use {
                    it.readChat(thread).first.messages.last().status == Generation.Error
                } }
                return thread
            }
            val saved = submit("First fixture question", "Green")
            assertEquals(0, written.size())
            screen.onNodeWithContentDescription("New conversation").performClick()
            val sent = submit("Second fixture question", "Blue")
            assertNotEquals(saved, sent)
            val input = JSONObject(written.toString("UTF-8")).getJSONArray("input")
            val output = (0 until input.length()).map(input::getJSONObject).single { it.optString("type") == "function_call_output" }
            assertEquals("shared-call", output.getString("call_id"))
            fun answer(value: String) = JSONObject(value).getJSONObject("answers").getJSONObject("pick").getString("value")
            assertEquals("Blue", answer(output.getString("output")))

            screen.runOnIdle { owner.viewModelStore.clear() }
            vm = attach(app, null, stream)
            fun inspect(thread: String, expectedAnswer: String, wasWritten: Boolean) {
                screen.runOnIdle { vm.openConversation(thread) }
                val reply = vm.state.value.current.messages.last()
                val call = reply.toolCalls.single()
                assertEquals(ToolCallState.Completed, call.state)
                assertEquals(ToolResultDelivery.Unconfirmed, call.delivery)
                assertEquals(expectedAnswer, answer(requireNotNull(call.result)))
                assertTrue(vm.questions.pending.value.isEmpty())
                screen.openConversationTimeline()
                val turnToggle = "preview-toggle:turn:" + vm.state.value.current.messages.first().id
                until { screen.onAllNodesWithTag(turnToggle, true).fetchSemanticsNodes().size == 1 }
                screen.onNodeWithTag(turnToggle, true).performClick()
                val line = hasAnyAncestor(hasTestTag("preview-step:source:" + reply.sourceId + ":tool:0"))
                val state = app.getString(R.string.recorded_tool_completed)
                val delivery = app.getString(if (wasWritten) R.string.recorded_tool_written else R.string.recorded_tool_no_delivery)
                until { screen.onAllNodes(line and hasText(delivery), true).fetchSemanticsNodes().size == 1 }
                screen.onNode(line and hasText(state), true).assertExists()
                screen.onNodeWithTag("header-previous-page", true).performClick()
                screen.onNodeWithTag("message-timeline").assertIsDisplayed()
            }
            inspect(saved, "Green", false)
            inspect(sent, "Blue", true)
            assertEquals(2, questions.sent.size)
            assertEquals(2, attempts.get())
        } finally {
            screen.runOnIdle { owner.viewModelStore.clear() }
        }
    }

    private enum class QueueBoundary { BeforeEnqueue, Rejected, ReceiptFailed, Accepted }

    @Test fun savedResultSurvivesAClosedSocketBeforeEnqueue() = checkSocketReceipt(QueueBoundary.BeforeEnqueue)
    @Test fun rejectedFrameKeepsTheResultWithoutAQueueReceipt() = checkSocketReceipt(QueueBoundary.Rejected)
    @Test fun acceptedFrameKeepsItsExactResultEvenWithoutAProviderResponse() = checkSocketReceipt(QueueBoundary.Accepted)

    @Test fun acceptedFrameWithFailedReceiptCommitRemainsUnconfirmed() = checkSocketReceipt(QueueBoundary.ReceiptFailed)

    private fun checkSocketReceipt(boundary: QueueBoundary) {
        val app = isolatedApp()
        val questions = QuestionPeer(options = listOf("18°C", "20°C"))
        val opens = AtomicInteger()
        val attempts = AtomicInteger()
        val socket = ResponsesWebSocketTransport(open = { request, listener ->
            opens.incrementAndGet()
            val peer = ResponsesWebSocketTransportTest.Socket(request, listener) {
                // The frame can already be queued by the listener when the local receipt fails.
                // No response result may be inferred from a frame the reducer never consumed.
                if (boundary == QueueBoundary.ReceiptFailed) {
                    text("""{"type":"response.completed","response":{"status":"completed","output":[]}}""")
                } else disconnect()
            }
            if (boundary == QueueBoundary.BeforeEnqueue) peer.disconnect() else peer.open()
            object : WebSocket by peer {
                override fun send(text: String): Boolean {
                    attempts.incrementAndGet()
                    val frame = JSONObject(text)
                    check(frame.getString("type") == "response.create")
                    val inputs = frame.getJSONArray("input")
                    val output = List(inputs.length(), inputs::getJSONObject).single { it.optString("type") == "function_call_output" }
                    check(output.getString("call_id") == "shared-call")
                    check(JSONObject(output.getString("output")).getJSONObject("answers").getJSONObject("pick").getString("value") == "18°C")
                    return boundary != QueueBoundary.Rejected && peer.send(text)
                }
            }
        })
        // Ask via the supported HTTP UI. Route just its prepared, saved follow-up through the
        // real WebSocket adapter; the product's protocol/tool availability is unchanged.
        val stream: ChatStream = { _, prepared, reply ->
            if (prepared.questions?.hasSubmittedAnswers == true) {
                socket.stream(LocalModelRequest(prepared.model, prepared.headers, prepared.body, prepared.parameters,
                    "https://api.openai.com/v1/responses", prepared.questions), reply)
            } else questions.transport.stream(prepared, reply)
        }
        var vm = attach(app, null, stream)
        try {
            enableQuestions(vm)
            val thread = vm.state.value.current.id
            send("Synthetic temperature")
            until { vm.questions.pending.value.size == 1 }
            if (boundary == QueueBoundary.ReceiptFailed) {
                requireNotNull(vm.threadStore).database(thread).use { db ->
                    db.execSQL("""CREATE TRIGGER hub.synthetic_queue_failure BEFORE INSERT ON s_evt
                        WHEN NEW.kind='REQUEST_ENQUEUED' BEGIN SELECT RAISE(ABORT,'synthetic receipt failure'); END""")
                }
            }
            choose("18°C")
            until { vm.state.value.current.messages.last().status == Generation.Error }
            val accepted = boundary == QueueBoundary.Accepted
            fun verify(store: ThreadChatStore) = runBlocking {
                val reply = store.database(thread).use { it.readChat(thread).first.messages.last() }
                val tool = reply.toolCalls.single()
                assertEquals(ToolCallState.Completed, tool.state)
                assertEquals(ToolResultDelivery.Unconfirmed, tool.delivery)
                assertEquals("18°C", JSONObject(requireNotNull(tool.result)).getJSONObject("answers").getJSONObject("pick").getString("value"))
                val requests = requireNotNull(store.openRecordedThread(thread)).use {
                    it.page(TurnWindow.After(0), 1).turns.single().requests
                }
                val evidence = when (boundary) {
                    QueueBoundary.BeforeEnqueue -> listOf(RequestEvidence.WRITTEN)
                    QueueBoundary.Rejected, QueueBoundary.ReceiptFailed -> listOf(RequestEvidence.WRITTEN, RequestEvidence.UNCONFIRMED)
                    QueueBoundary.Accepted -> listOf(RequestEvidence.WRITTEN, RequestEvidence.ENQUEUED)
                }
                assertEquals(evidence, requests.map { it.evidence })
                assertEquals(ProviderResponseEnd(ProviderResult.COMPLETED), requests.first().responseEnd)
                assertTrue(requests.drop(1).all { it.responseEnd == null })
                assertTrue(requests.first().enqueuedToolSlots.isEmpty())
                assertEquals(if (accepted) setOf(0) else emptySet(), requests.last().enqueuedToolSlots)
                store.database(thread).use { db ->
                    db.query("SELECT parent,gen,data FROM evt WHERE kind='REQUEST_ENQUEUED'").use { rows ->
                        assertEquals(if (accepted) 1 else 0, rows.count)
                        if (accepted) {
                            assertTrue(rows.moveToFirst())
                            assertEquals(requests.last().id, rows.getString(0))
                            assertEquals("source:" + reply.sourceId, rows.getString(1))
                            assertEquals("""{"toolResultSlots":[0]}""", rows.getString(2))
                        }
                    }
                }
                val card = store.page(thread, null, Long.MAX_VALUE, app.resources, ZoneOffset.UTC).cards.single()
                val call = card.labels.lines.mapNotNull { it.call }.single()
                assertFalse(call.delivered)
                assertEquals(if (accepted) 0 else null, call.queuedSlot)
            }
            screen.runOnIdle { owner.viewModelStore.clear() }
            vm = attach(app, null, stream)
            screen.runOnIdle { vm.openConversation(thread) }
            val reopened = requireNotNull(vm.threadStore)
            verify(reopened)
            if (accepted) {
                val archive = File(app.filesDir, "queued-thread.zip")
                val restored = ThreadChatStore(File(app.filesDir, "restored"), "queue-import")
                runBlocking {
                    ThreadTransfer(app, reopened).export(thread, archive)
                    ThreadTransfer(app, restored).importThread(archive)
                }
                verify(restored)
                screen.openConversationTimeline()
                val toggle = "preview-toggle:turn:" + vm.state.value.current.messages.first().id
                until { screen.onAllNodesWithTag(toggle, true).fetchSemanticsNodes().size == 1 }
                screen.onNodeWithTag(toggle, true).performClick()
                screen.onNodeWithText(app.getString(R.string.chat_request_enqueued)).assertExists()
                screen.onNodeWithText(app.getString(R.string.chat_request_queued_results, "#1")).assertExists()
                screen.onNodeWithText(app.getString(R.string.recorded_tool_enqueued, 1)).assertExists()
            }
            assertTrue(vm.questions.pending.value.isEmpty())
            assertEquals(1, questions.sent.size)
            assertEquals(1, opens.get())
            assertEquals(if (boundary == QueueBoundary.BeforeEnqueue) 0 else 1, attempts.get())
        } finally {
            screen.runOnIdle { owner.viewModelStore.clear() }
        }
    }

    @Test fun reproposingTheSameCallIdInANewExchangeKeepsOnlyTheOriginalReceipt() {
        val app = isolatedApp()
        // The second response has a new output item ID but reuses the call ID already answered.
        val peer = QuestionPeer(secondResponsesCallId = "shared-call")
        var vm = attach(app, null, peer.transport)
        val thread = vm.state.value.current.id
        try {
            enableQuestions(vm)
            send("Repeat a question")
            until { vm.questions.pending.value.keys.singleOrNull()?.callId == "shared-call" }
            choose("Blue")
            val store = requireNotNull(vm.threadStore)
            until { vm.state.value.current.messages.last().status == Generation.Error && store.database(thread).use {
                it.readChat(thread).first.messages.last().status == Generation.Error
            } }
            fun assertSingleReceipt() {
                val reply = vm.state.value.current.messages.last()
                assertEquals(Generation.Error, reply.status)
                assertEquals(listOf(0), reply.replySteps.filterIsInstance<ReplyStep.Tool>().map { it.slot })
                val call = reply.toolCalls.single()
                assertEquals(0, call.slot)
                assertEquals(ToolCallState.Completed, call.state)
                assertEquals("Blue", JSONObject(requireNotNull(call.result)).getJSONObject("answers").getJSONObject("pick").getString("value"))
                assertTrue(vm.questions.pending.value.isEmpty())
                screen.onNodeWithTag("ask-form").assertDoesNotExist()
            }
            assertSingleReceipt()
            assertEquals(2, peer.sent.size)
            val followup = peer.sent.last().body.getJSONArray("input")
            val outputs = (0 until followup.length()).map(followup::getJSONObject).filter { it.optString("type") == "function_call_output" }
            assertEquals("shared-call", outputs.single().getString("call_id"))
            screen.runOnIdle { owner.viewModelStore.clear() }
            vm = attach(app, null, peer.transport)
            screen.runOnIdle { vm.openConversation(thread) }
            assertSingleReceipt()
            assertEquals(2, peer.sent.size)
        } finally {
            screen.runOnIdle { owner.viewModelStore.clear() }
        }
    }
}
