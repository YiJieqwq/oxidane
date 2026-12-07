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

    @Test fun twoFollowupsRecordTheSameFirstAnswerAgainstTheirOwnWrites() {
        val app = isolatedApp()
        val peer = QuestionPeer(secondResponsesCallId = "second-call")
        var vm = attach(app, null, peer.transport)
        val thread = vm.state.value.current.id
        fun answer(call: String, slot: Int, value: String) {
            until { vm.questions.pending.value.keys.singleOrNull()?.callId == call }
            val ticket = vm.questions.pending.value.keys.single()
            assertEquals(slot, ticket.slot)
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
