package io.hydrion.hub.timeline.preview

import android.database.sqlite.SQLiteDatabase
import android.os.Looper
import androidx.compose.ui.test.*
import io.hydrion.hub.R
import io.hydrion.hub.model.*
import io.hydrion.hub.provider.ChatProtocol
import io.hydrion.hub.provider.Provider
import io.hydrion.hub.provider.ProviderModel
import io.hydrion.hub.timeline.*
import io.hydrion.hub.ui.returnFromTimeline
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.HttpURLConnection
import java.time.ZoneOffset
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf

class RecordedCaptureRecoveryTest : PlainChatFixture() {
    private fun tag(id: String) = screen.onNodeWithTag(id, useUnmergedTree = true)
    private fun timeline() {
        screen.onNodeWithContentDescription(screen.activity.getString(R.string.conversation_timeline)).performClick()
    }
    private fun home() {
        screen.returnFromTimeline()
    }
    private fun send(prompt: String) {
        screen.onNodeWithContentDescription("消息输入框").performClick().performTextReplacement(prompt)
        screen.onNodeWithContentDescription("发送消息").performClick()
    }

    @Test fun interruptedWriterRecoversCommittedTextOnceAndTheNextSendRemainsIndependent() {
        val app = isolatedApp()
        val root = File(app.filesDir, "recording").apply { check(mkdir()) }
        val image = File(app.filesDir, "at-death").apply { check(mkdir()) }
        val firstProcess = PlainChatProcess(901, "first") { false }
        val secondProcess = PlainChatProcess(902, "second") { it == 901 }
        fun recorder(dir: File, process: PlainChatProcess) = PlainChatTimeline(dir, process) { fail("Unexpected capture error") }
        val requests = AtomicInteger()
        val input = PipedInputStream(32 * 1024)
        val wire = PipedOutputStream(input)
        val transport = ResponsesTransport { url ->
            val n = requests.incrementAndGet()
            require(n <= 3) { "Unexpected request during recovery" }
            object : HttpURLConnection(url) {
                override fun connect() = Unit
                override fun usingProxy() = false
                override fun disconnect() { if (n == 2) wire.close() }
                override fun getResponseCode() = 200
                override fun getContentType() = "text/event-stream"
                override fun getOutputStream() = ByteArrayOutputStream()
                override fun getInputStream(): InputStream = if (n == 2) input else frames("Finished $n", true).byteInputStream()
            }
        }
        fun configure(vm: HubViewModel) {
            val model = ProviderModel("fixture-model", "Fixture text")
            screen.runOnIdle { vm.providers.save(Provider("fixture-provider", Mode.Chat, "Local fixture",
                ChatProtocol.ResponsesHttp.label, "https://fixture.invalid/v1", listOf(model)), "test-only", model.id) }
        }
        fun at(dir: File, thread: String) = runBlocking { ThreadTimeline.open(File(dir, thread)).use { it.watermark() } }
        val vm = attach(app, recorder(root, firstProcess), transport)
        try {
            configure(vm)
            send("Normal orchard")
            screen.waitUntil(15_000) { shadowOf(Looper.getMainLooper()).idle(); vm.state.value.current.messages.lastOrNull()?.status == Generation.Completed }
            val normal = vm.state.value.current.id
            val normalAt = at(root, normal)
            newChatFromHeader()
            val interrupted = vm.state.value.current.id
            wire.write(frames("Saved", false).toByteArray())
            wire.flush()
            send("Interrupted meadow")
            fun awaitBody(text: String) {
                screen.waitUntil(15_000) { shadowOf(Looper.getMainLooper()).idle(); vm.state.value.current.messages.last().text == text }
            }
            fun awaitDurable(expected: String) {
                awaitBody(expected)
                shadowOf(Looper.getMainLooper()).idleFor(1200, TimeUnit.MILLISECONDS)
                screen.waitUntil(15_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    val complete = HistoryFile(app).load().history.find { it.id == interrupted }?.messages?.lastOrNull()?.text == expected
                    complete && SQLiteDatabase.openDatabase(File(File(root, interrupted), "timeline.db").path, null,
                        SQLiteDatabase.OPEN_READONLY).use { db ->
                        val bytes = ByteArrayOutputStream()
                        db.rawQuery("SELECT bytes FROM capture_piece ORDER BY seq", null).use {
                            while (it.moveToNext()) bytes.write(it.getBlob(0))
                        }
                        bytes.toString("UTF-8") == expected
                    }
                }
            }
            awaitDurable("Saved")
            fun delta(text: String) {
                wire.write(("data: " + JSONObject().put("type", "response.output_text.delta").put("item_id", "item-fixture")
                    .put("delta", text) + "\n\n").toByteArray())
                wire.flush()
            }
            delta(" petals")
            awaitDurable("Saved petals")
            val activeAt = at(root, interrupted)
            fun page(source: PlainChatTimeline, thread: String) = runBlocking {
                source.readPage(thread, null, Long.MAX_VALUE, app.resources, ZoneOffset.UTC)
            }
            // Different recorder in the same process; and a different, still-live/unknown PID.
            assertNull(page(recorder(root, firstProcess), interrupted).cards.single().outcome)
            assertNull(page(recorder(root, PlainChatProcess(902, "other") { false }), interrupted).cards.single().outcome)
            assertEquals(activeAt, at(root, interrupted))
            // Deliver one more UI delta without advancing the main looper to the next checkpoint.
            delta(" in memory")
            awaitBody("Saved petals in memory")
            crashImage(File(root, interrupted), File(image, interrupted))
            crashImage(File(root, normal), File(image, normal))
            screen.runOnIdle { owner.viewModelStore.clear() }

            val source = recorder(image, secondProcess)
            val restored = attach(app, source, transport)
            screen.runOnIdle { restored.openConversation(interrupted) }
            assertEquals(Generation.Stopped, restored.state.value.current.messages.last().status)
            timeline()
            fun visible(label: String) = screen.onAllNodes(hasText(label) and hasAnyAncestor(hasTestTag("thread-timeline")),
                useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            screen.waitUntil(15_000) { visible("Local observation · Interrupted") }
            tag("page-search-editor").performClick().performTextReplacement("Saved petals")
            screen.waitUntil(15_000) { visible("Saved petals") }
            assertFalse(visible("Provider · Completed"))
            assertFalse(visible("Saved petals in memory"))
            val repairedAt = at(image, interrupted)
            val turn = page(source, interrupted).cards.single()
            assertNull(turn.end)
            runBlocking { ThreadTimeline.open(File(image, interrupted)).use { db ->
                val events = db.events(turn.turn.id, repairedAt)
                val repaired = events.filter { it.origin == Origin.RECOVERY }
                assertEquals(5, repaired.size) // item, response, attempt, generation, turn
                assertTrue(repaired.all { it.outcome == Outcome.INTERRUPTED.name && it.endedAtMs == null && it.elapsedMs == null })
                assertFalse(events.any { it.kind.name.startsWith("TOOL_") })
                val gen = requireNotNull(turn.recordedGeneration)
                assertNull(db.chat(gen, activeAt).last().outcome)
                val recoveredItem = repaired.single { it.kind == FactKind.ITEM_END }.id
                for (siblingCheckpoint in listOf("Saved", "Saved petals plus")) {
                    assertEquals(recoveredItem, db.sentTextReference(gen, false, siblingCheckpoint, stopped = true))
                }
                assertNull(db.sentTextReference(gen, false, "unrelated body", stopped = true))
                assertNull(db.sentTextReference(gen, false, "Saved", stopped = false))
            } }
            assertEquals(2, requests.get())
            assertTrue(restored.questions.pending.value.isEmpty())
            assertEquals(normalAt, page(source, normal).at)
            assertEquals(Outcome.COMPLETED, page(source, normal).cards.single().outcome)

            // Second cold reopen. Merely visiting cannot start work or append another repair.
            screen.runOnIdle { owner.viewModelStore.clear() }
            val again = attach(app, recorder(image, secondProcess), transport)
            screen.runOnIdle { again.openConversation(interrupted) }
            timeline()
            screen.waitUntil(15_000) { visible("Local observation · Interrupted") }
            assertEquals(repairedAt, at(image, interrupted))
            assertEquals(2, requests.get())
            home()
            configure(again)
            send("Continue once")
            screen.waitUntil(15_000) { shadowOf(Looper.getMainLooper()).idle(); again.state.value.current.messages.lastOrNull()?.let { it.prompt == "Continue once" && it.status == Generation.Completed } == true }
            val turns = page(source, interrupted).cards
            assertEquals(listOf(1L, 2L), turns.map { it.turn.number })
            assertEquals(listOf(Outcome.INTERRUPTED, Outcome.COMPLETED), turns.map { it.outcome })
            assertEquals("Finished 3", turns.last().labels.lines.last().body)
            assertEquals(3, requests.get())
        } finally {
            wire.close()
            screen.runOnIdle { owner.viewModelStore.clear() }
        }
    }
}
