package io.hydrion.hub.timeline

import android.os.Looper
import androidx.compose.ui.test.*
import io.hydrion.hub.R
import io.hydrion.hub.model.*
import io.hydrion.hub.provider.*
import io.hydrion.hub.timeline.preview.page
import io.hydrion.hub.ui.composer.QuestionPeer
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf

class NormalRequestWatermarkTest : PlainChatFixture() {
    private data class View(val at: Long, val rows: List<Pair<String, String>>, val origin: Origin?, val outcome: Outcome?)
    private data class Sample(val thread: String, val view: View)

    @Test fun frozenRequestRowsFollowTheirOwnObservedWritesAfterReopen() {
        val app = isolatedApp()
        val pending = app.getString(R.string.chat_request_unconfirmed)
        val written = app.getString(R.string.chat_request_written)
        fun view(store: ThreadChatStore, thread: String, at: Long? = null): View = runBlocking {
            val page = store.page(thread, at, Long.MAX_VALUE, app.resources, ZoneOffset.UTC)
            val card = page.cards.single()
            val rows = card.labels.lines.filter { it.label == pending || it.label == written }.map { it.id to it.label }
            View(page.at, rows, card.terminalOrigin, card.outcome)
        }

        lateinit var vm: HubViewModel
        val connections = AtomicInteger()
        val before = CopyOnWriteArrayList<Sample>()
        val after = CopyOnWriteArrayList<Sample>()
        val bodies = CopyOnWriteArrayList<JSONObject>()
        val partial = ByteArrayOutputStream()
        val questions = QuestionPeer()
        val peer = ResponsesTransport { url ->
            check(url.host == "questions-a.invalid")
            val exchange = connections.incrementAndGet()
            val thread = vm.state.value.current.id
            val store = requireNotNull(vm.threadStore)
            val bytes = ByteArrayOutputStream()
            object : HttpURLConnection(url) {
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy() = false
                override fun getOutputStream(): ByteArrayOutputStream {
                    // The real sender has admitted this request but has not written any of its body.
                    before.add(Sample(thread, view(store, thread)))
                    if (exchange != 4) return bytes
                    return object : ByteArrayOutputStream() {
                        override fun write(buffer: ByteArray, offset: Int, length: Int) {
                            partial.write(buffer, offset, length / 2)
                            throw IOException("Fixture interrupted a partial body write")
                        }
                    }
                }
                override fun getResponseCode(): Int {
                    // The output stream has closed successfully; the peer has not returned even a status code.
                    bodies.add(JSONObject(bytes.toString("UTF-8")))
                    after.add(Sample(thread, view(store, thread)))
                    if (exchange == 3) throw IOException("Fixture disconnected before acknowledging the tool result")
                    return 200
                }
                override fun getContentType() = "text/event-stream"
                override fun getInputStream() = when (exchange) {
                    1 -> frames("Plain reply", true)
                    2 -> questions.response(url.host, bodies.last())
                    else -> error("Unexpected response read")
                }.byteInputStream()
            }
        }
        fun until(condition: () -> Boolean) = screen.waitUntil(20_000) {
            shadowOf(Looper.getMainLooper()).idle()
            condition()
        }
        fun send(prompt: String) {
            screen.onNodeWithContentDescription("消息输入框").performClick().performTextReplacement(prompt)
            screen.onNodeWithContentDescription("发送消息").performClick()
        }
        vm = attach(app, null, peer)
        try {
            val model = ProviderModel("fixture-model", "Fixture", profile = ModelProfile(abilities = setOf("tools")))
            screen.runOnIdle {
                vm.providers.save(Provider("fixture", Mode.Chat, "Fixture", ChatProtocol.ResponsesHttp.label,
                    "https://questions-a.invalid/v1", listOf(model)), "fixture-key", model.id)
                vm.setManualPanelTool(vm.state.value.current.assistantId, ManualPanelTool.AskUser, false)
            }
            send("Plain request")
            until { vm.state.value.current.messages.lastOrNull()?.text == "Plain reply" && !vm.state.value.isGenerating }
            screen.onNodeWithContentDescription("New conversation").performClick()
            screen.runOnIdle { vm.setManualPanelTool(vm.state.value.current.assistantId, ManualPanelTool.AskUser, true) }
            send("Question request")
            until { vm.questions.pending.value.size == 1 }
            screen.onNode(hasText("Blue") and hasClickAction() and hasAnyAncestor(hasTestTag("ask-form")))
                .performScrollTo().performClick()
            screen.onNodeWithTag("ask-submit").performScrollTo().performClick()
            until { vm.state.value.current.messages.lastOrNull()?.status == Generation.Error }
            val answered = vm.state.value.current.messages.last().toolCalls.single()
            assertEquals(ToolCallState.Completed, answered.state)
            assertEquals(ToolResultDelivery.Unconfirmed, answered.delivery)

            screen.onNodeWithContentDescription("New conversation").performClick()
            send("Partial request")
            until { vm.state.value.current.messages.lastOrNull()?.status == Generation.Error }
            assertTrue(partial.size() > 0)
            assertEquals(4, before.size)
            assertEquals(3, after.size)
            assertEquals(4, before.map { it.view.rows.last().first }.distinct().size)
            assertEquals(listOf(listOf(pending), listOf(pending), listOf(written, pending), listOf(pending)),
                before.map { sample -> sample.view.rows.map { it.second } })
            for ((pre, post) in before.zip(after)) {
                val requestId = pre.view.rows.last().first
                assertEquals(pre.thread, post.thread)
                assertEquals(pre.view.rows.dropLast(1) + (requestId to written), post.view.rows)
                assertNull(post.view.origin)
                assertNull(post.view.outcome)
            }
            assertFalse(bodies.first().has("tools") && bodies.first().getJSONArray("tools").toString().contains(ASK_USER))
            val input = bodies.last().getJSONArray("input")
            val result = (0 until input.length()).map(input::getJSONObject).single { it.optString("type") == "function_call_output" }
            assertEquals("shared-call", result.getString("call_id"))
            assertEquals("Blue", JSONObject(result.getString("output")).getJSONObject("answers").getJSONObject("pick").getString("value"))

            fun checkFrozen(store: ThreadChatStore) {
                for ((thread, observed) in before + after) {
                    assertEquals("Frozen request rows at ${observed.at}", observed, view(store, thread, observed.at))
                }
                val failed = before.last()
                val terminal = view(store, failed.thread)
                assertEquals(failed.view.rows, terminal.rows)
                assertEquals(Origin.CLIENT, terminal.origin)
                assertEquals(Outcome.INTERRUPTED, terminal.outcome)
            }
            val originalStore = requireNotNull(vm.threadStore)
            until { view(originalStore, before.last().thread).outcome != null }
            checkFrozen(originalStore)

            screen.runOnIdle { owner.viewModelStore.clear() }
            vm = attach(app, null, peer)
            checkFrozen(requireNotNull(vm.threadStore))
            screen.runOnIdle { vm.openConversation(before[2].thread) }
            assertEquals(listOf(answered), vm.state.value.current.messages.last().toolCalls)
            assertTrue(vm.questions.pending.value.isEmpty())
            assertEquals(1, questions.sent.size)
            assertEquals(4, connections.get())
        } finally {
            screen.runOnIdle { owner.viewModelStore.clear() }
        }
    }
}
