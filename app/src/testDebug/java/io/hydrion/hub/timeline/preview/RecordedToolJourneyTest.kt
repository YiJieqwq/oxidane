package io.hydrion.hub.timeline.preview

import android.database.sqlite.SQLiteDatabase
import android.os.Looper
import androidx.compose.ui.test.*
import io.hydrion.hub.R
import io.hydrion.hub.model.*
import io.hydrion.hub.provider.*
import io.hydrion.hub.timeline.*
import io.hydrion.hub.ui.returnFromTimeline
import java.io.File
import java.io.IOException
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipFile
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf

class RecordedToolJourneyTest : PlainChatFixture() {
    private fun until(predicate: () -> Boolean) = screen.waitUntil(15_000) {
        shadowOf(Looper.getMainLooper()).idle()
        predicate()
    }
    private fun tag(id: String) = screen.onNodeWithTag(id, useUnmergedTree = true)

    @Test fun submittedToolsSurviveDeliveryFailureAndReopenWithoutAnyExecution() {
        val app = isolatedApp()
        val root = File(app.filesDir, "tools").apply { check(mkdir()) }
        val capture = PlainChatTimeline(root) { fail("Unexpected isolated recorder failure") }
        val connections = AtomicInteger()
        val peer = ResponsesTransport { url ->
            when (connections.incrementAndGet()) {
                4 -> throw IOException("Fixture failed before writing the follow-up")
                7 -> object : HttpURLConnection(url) {
                    override fun connect() = Unit
                    override fun disconnect() = Unit
                    override fun usingProxy() = false
                    override fun getOutputStream() = ByteArrayOutputStream()
                    override fun getResponseCode(): Int = throw IOException("Fixture disconnected after writing the body")
                }
                in 1..6 -> timelineFixtureConnection(url)
                else -> error("Recovery started a request")
            }
        }
        val vm = attach(app, capture, peer)
        val credential = "synthetic-session-secret"
        val model = ProviderModel("fixture-model", "Fixture text", profile = ModelProfile(abilities = setOf("tools")))
        screen.runOnIdle {
            vm.providers.save(Provider("fixture-provider", Mode.Chat, "Fixture", ChatProtocol.ResponsesHttp.label,
                "https://fixture.invalid/v1", listOf(model)), credential, model.id)
            vm.setManualPanelTool(vm.state.value.current.assistantId, ManualPanelTool.AskUser, true)
        }
        fun send(): String {
            screen.onNodeWithContentDescription("消息输入框").performClick().performTextReplacement("ask")
            screen.onNodeWithContentDescription("发送消息").performClick()
            until { vm.questions.pending.value.size == 1 }
            return vm.state.value.current.id
        }
        fun answer(value: String) {
            tag("ask-text:note").performScrollTo().performTextReplacement(value)
            val submit = tag("ask-submit").performScrollTo().assertIsEnabled()
            val ticket = screen.runOnIdle {
                val chat = vm.state.value.current
                vm.questions.pending.value.keys.single { it.turn.chatId == chat.id && it.turn.replyId == chat.messages.last().id }
            }
            submit.performClick()
            // The first click can dispose the button. Deliver the duplicate for that same ticket.
            screen.runOnIdle { vm.questions.submit(ticket) }
        }
        fun finished(thread: String, status: Generation) {
            until { HistoryFile(app).load().history.find { it.id == thread }?.messages?.lastOrNull()?.status == status }
            until { runBlocking { ThreadTimeline.open(File(root, thread), thread).use { db ->
                val at = db.watermark()
                val turn = db.turns(at).single()
                db.events(turn.id, at).any { it.kind == FactKind.ENTITY_END && it.parent == turn.id }
            } } }
        }
        fun fresh() = newChatFromHeader()
        try {
            val delivered = send()
            answer("Orchard $credential")
            finished(delivered, Generation.Completed)
            fresh()
            val failed = send()
            answer("Meadow")
            finished(failed, Generation.Error)
            fresh()
            val cancelled = send()
            tag("ask-cancel").performScrollTo().performClick()
            finished(cancelled, Generation.Stopped)
            fresh()
            val unacknowledged = send()
            answer("Harbor")
            finished(unacknowledged, Generation.Error)
            assertEquals(ToolResultDelivery.Unconfirmed, vm.state.value.current.messages.last().toolCalls.single().delivery)
            assertEquals(7, connections.get())
            screen.runOnIdle { owner.viewModelStore.clear() }
            val restarted = attach(app, capture, peer)
            fun inspect(thread: String, value: String?, wasSent: Boolean) = runBlocking {
                ThreadTimeline.open(File(root, thread), thread).use { db ->
                    val at = db.watermark()
                    val turn = db.turns(at).single()
                    val events = db.events(turn.id, at)
                    val proposal = events.single { it.kind == FactKind.TOOL_PROPOSED }
                    val execution = events.single { it.kind == FactKind.TOOL_EXECUTION }
                    val result = events.single { it.kind == FactKind.TOOL_RESULT }
                    assertEquals("fixture-call", proposal.subject)
                    assertEquals(proposal.id, execution.parent)
                    assertEquals(execution.id, result.parent)
                    assertEquals(if (value == null) ToolOutcome.UNKNOWN.name else ToolOutcome.SUCCEEDED.name, result.outcome)
                    val sends = events.filter { it.kind == FactKind.DISPATCH }
                    val deliveries = events.filter { it.kind == FactKind.TOOL_DELIVERY }
                    assertEquals(if (wasSent) 2 else 1, sends.size)
                    assertEquals(if (wasSent) 1 else 0, deliveries.size)
                    if (wasSent) {
                        assertEquals(result.id, deliveries.single().parent)
                        assertEquals(sends.last().id, deliveries.single().subject)
                        val observed = requireNotNull(db.dispatch(sends.last().id, at))
                        assertEquals(listOf(result.id), observed.observedResults)
                        assertNull(observed.inputCount)
                        assertEquals(1, events.count { it.kind == FactKind.GENERATION })
                        assertEquals(2, events.count { it.kind == FactKind.REQUEST })
                        assertEquals(if (thread == unacknowledged) 1 else 2, events.count { it.kind == FactKind.RESPONSE })
                    }
                    assertNull(db.tool(proposal.id, at)!!.fullOutput)
                    val page = capture.readPage(thread, at, Long.MAX_VALUE, app.resources, java.time.ZoneOffset.UTC)
                    val tool = page.cards.single().labels.lines.single { it.body == ASK_USER }.call!!
                    val saved = tool.displayJson?.let { JSONObject(it).getJSONObject("answers").getJSONObject("note").getString("value") }
                    assertEquals(value, saved)
                    assertEquals(wasSent, tool.delivered)
                    at
                }
            }
            fun visit(thread: String, value: String?, status: String, wasSent: Boolean) {
                val at = inspect(thread, value, wasSent)
                screen.runOnIdle { restarted.openConversation(thread) }
                screen.onNodeWithContentDescription(screen.activity.getString(R.string.conversation_timeline)).performClick()
                tag("page-search-editor").performClick().performTextReplacement(ASK_USER)
                fun visible(text: String, partial: Boolean = false) =
                    screen.onAllNodes(hasText(text, substring = partial) and hasAnyAncestor(hasTestTag("thread-timeline")),
                        useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
                until { visible(status) && visible(if (wasSent) "Result written to follow-up request" else "No delivery recorded") }
                if (value != null) assertTrue(visible(value, true))
                assertFalse(visible(credential, true))
                assertTrue(restarted.questions.pending.value.isEmpty())
                screen.returnFromTimeline()
                assertEquals(at, inspect(thread, value, wasSent))
            }
            visit(delivered, "Orchard [redacted]", "Execution completed", true)
            visit(failed, "Meadow", "Execution completed", false)
            visit(cancelled, null, "Interrupted · result unknown", false)
            visit(unacknowledged, "Harbor", "Execution completed", true)
            assertEquals(7, connections.get())
            for (thread in listOf(delivered, failed, cancelled, unacknowledged)) {
                SQLiteDatabase.openDatabase(File(File(root, thread), "timeline.db").path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                    for (sql in listOf("SELECT count(*) FROM text_chunk WHERE instr(CAST(bytes AS TEXT), ?) > 0",
                        "SELECT count(*) FROM evt WHERE instr(data || eid || ifnull(subject,''), ?) > 0")) {
                        db.rawQuery(sql, arrayOf(credential)).use { it.moveToFirst(); assertEquals(0, it.getInt(0)) }
                    }
                }
            }
            val work = File(app.filesDir, "export-test").apply { check(mkdir()) }
            val file = runBlocking { ChatArchive.export(work, HistoryFile(app).load(), { error("No attachments") },
                { _, _ -> error("No images") }) }
            ZipFile(file).use { zip ->
                for (entry in zip.entries()) {
                    assertFalse(entry.name.contains("timeline.db"))
                    val text = zip.getInputStream(entry).bufferedReader().use { it.readText() }
                    assertFalse(text.contains(credential))
                }
            }
        } finally {
            screen.runOnIdle { owner.viewModelStore.clear() }
        }
    }
}
