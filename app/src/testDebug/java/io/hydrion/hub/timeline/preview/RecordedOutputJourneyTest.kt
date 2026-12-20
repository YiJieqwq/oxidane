package io.hydrion.hub.timeline.preview

import android.database.sqlite.SQLiteDatabase
import android.os.Looper
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import io.hydrion.hub.R
import io.hydrion.hub.model.*
import io.hydrion.hub.provider.*
import io.hydrion.hub.timeline.*
import io.hydrion.hub.ui.returnFromTimeline
import java.io.File
import java.io.IOException
import java.io.UncheckedIOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipFile
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.SQLiteMode

// Robolectric's Windows default uses SQLite 3.8.7, which cannot create the Timeline expression index.
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class RecordedOutputJourneyTest : PlainChatFixture() {
    // Keep native SQLite paths outside Robolectric's per-method app cache. Delete only the
    // per-test child, after the Compose activity rule (default order -1) has torn down.
    @get:Rule(order = -2)
    val timelineFiles: TemporaryFolder = TemporaryFolder.builder()
        .parentFolder(System.getenv("HYDRION_TIMELINE_TEST_ROOT")?.takeIf { it.isNotBlank() }?.let(::File))
        .assureDeletion().build()

    private val firstWriteFailure = AtomicReference<Exception?>()

    private fun checkRecorder() {
        firstWriteFailure.get()?.let { throw it }
    }

    private fun until(test: () -> Boolean) = screen.waitUntil(20_000) {
        shadowOf(Looper.getMainLooper()).idle()
        checkRecorder()
        test()
    }
    private fun tag(name: String) = screen.onNodeWithTag(name, useUnmergedTree = true)
    private fun visible(label: String) = screen.onAllNodes(hasText(label) and hasAnyAncestor(hasTestTag("thread-timeline")),
        useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    @Test fun liveBatchesFinalDeliveryAndColdInterruptedReadThroughChat() {
        runJourney(timelineFiles.newFolder("l"))
    }

    @Test fun firstWriteFailureReachesWaitingTestWithOriginalCause() {
        val cause = IOException("Synthetic fixture storage failure")
        val failure = UncheckedIOException("Cannot resolve fixture directory", cause)
        val reported = assertThrows(UncheckedIOException::class.java) {
            runJourney(object : File(timelineFiles.root, "l") {
                override fun getCanonicalFile(): File = throw failure
            })
        }
        assertSame(failure, firstWriteFailure.get())
        assertSame(failure, reported)
        assertSame(cause, reported.cause)
    }

    private fun runJourney(root: File) {
        val app = isolatedApp()
        val image = timelineFiles.newFolder("r")
        fun recorder(dir: File, process: PlainChatProcess) = PlainChatTimeline(dir, process, OUTPUT_FIXTURE_TOOL) { error ->
            firstWriteFailure.compareAndSet(null, error)
        }
        val source = recorder(root, PlainChatProcess(901, "running") { false })
        val paused = AtomicInteger()
        val resume = Channel<Unit>(Channel.UNLIMITED)
        val bodies = CopyOnWriteArrayList<JSONObject>()
        val transport = ResponsesTransport { url -> timelineFixtureConnection(url) { bodies.add(it) } }
        val stream = fixtureToolStream(transport) { paused.incrementAndGet(); resume.receive() }
        val vm = attach(app, source, stream)
        val model = ProviderModel("fixture-model", "Fixture model")
        screen.runOnIdle {
            vm.providers.save(Provider("sample", Mode.Chat, "Offline sample", ChatProtocol.ResponsesHttp.label,
                "https://fixture.invalid/v1", listOf(model)), "test-only", model.id)
        }
        fun send(prompt: String) {
            screen.onNodeWithContentDescription("消息输入框").performClick().performTextReplacement(prompt)
            screen.onNodeWithContentDescription("发送消息").performClick()
        }
        fun expand(turn: String) {
            screen.onNodeWithContentDescription(screen.activity.getString(R.string.conversation_timeline)).performClick()
            val row = "preview-toggle:$turn"
            until { screen.onAllNodesWithTag(row, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            val expanded = screen.activity.getString(R.string.turn_expanded)
            if (tag(row).fetchSemanticsNode().config[SemanticsProperties.StateDescription] != expanded) tag(row).performClick()
            until { tag(row).fetchSemanticsNode().config[SemanticsProperties.StateDescription] == expanded }
        }
        val hidden = listOf("sample-credential-", "violet-731")
        fun assertPrivate(text: String) = hidden.forEach { assertFalse(text.contains(it)) }
        fun checkDatabase(dir: File) {
            SQLiteDatabase.openDatabase(File(dir, "timeline.db").path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                for (sql in listOf("SELECT CAST(bytes AS TEXT) FROM text_chunk", "SELECT data FROM evt")) {
                    db.rawQuery(sql, null).use { rows -> while (rows.moveToNext()) assertPrivate(rows.getString(0)) }
                }
            }
        }
        try {
            send("sample-output")
            until { paused.get() == 1 }
            val first = vm.state.value.current
            expand("turn:" + first.messages.first().id)
            until { visible("stdout · Reading sample") && visible("stderr · Checking sample") }
            assertEquals(1, bodies.size)
            assertFalse(visible("Execution completed"))
            assertTrue(resume.trySend(Unit).isSuccess)
            until { paused.get() == 2 && visible("stderr · Output redacted") && visible("stdout · Output truncated") }
            until { visible("stdout · Sample ready") }
            assertEquals(1, bodies.size)
            assertTrue(visible("Latest output awaiting save"))
            for (part in hidden) screen.onAllNodes(hasText(part, substring = true), useUnmergedTree = true).assertCountEquals(0)
            assertTrue(resume.trySend(Unit).isSuccess)
            until { visible("Execution completed") && visible("Result written to follow-up request") && visible("stdout · Sample ready") }
            assertEquals(2, bodies.size)
            assertTrue(bodies.none { it.has("tools") })
            val follow = bodies.last().getJSONArray("input")
            val final = (0 until follow.length()).map { follow.getJSONObject(it) }.single { it.optString("type") == "function_call_output" }
            assertEquals("""{"status":"ready"}""", final.getString("output"))
            assertTrue(listOf("Reading sample", "Checking sample", "Sample ready", "REDACTED", "TRUNCATED")
                .none { follow.toString().contains(it) })
            assertPrivate(follow.toString())
            checkDatabase(File(root, first.id))

            screen.returnFromTimeline()
            newChatFromHeader()
            send("sample-output-hold")
            until { paused.get() == 3 }
            assertTrue(resume.trySend(Unit).isSuccess)
            val held = vm.state.value.current
            val turn = "turn:" + held.messages.first().id
            expand(turn)
            until { visible("stdout · Output truncated") }
            until { visible("stdout · Sample ready") }
            assertEquals(3, bodies.size)
            crashImage(File(root, first.id), File(image, first.id))
            crashImage(File(root, held.id), File(image, held.id))
            screen.runOnIdle { owner.viewModelStore.clear() }

            val recovered = recorder(image, PlainChatProcess(902, "replacement") { it == 901 })
            val restarted = attach(app, recovered, stream)
            screen.runOnIdle { restarted.openConversation(held.id) }
            expand(turn)
            until { visible("Local observation · Interrupted") }
            tag("preview-step:" + runBlocking { ThreadTimeline.open(File(image, held.id), held.id).use { db ->
                db.events(turn, db.watermark()).single { it.kind == FactKind.TOOL_PROPOSED }.id
            } }).performScrollTo()
            assertTrue(tag("thread-timeline").printToString(maxDepth = 25), visible("Interrupted · result unknown"))
            assertTrue(visible("No delivery recorded"))
            assertTrue(visible("Saved partial output"))
            assertTrue(visible("stderr · Output redacted") && visible("stdout · Output truncated"))
            assertFalse(visible("stdout · Sample ready"))
            checkDatabase(File(image, held.id))
            runBlocking {
                // Both snapshots use the same mock producer. Only the first reached its confirmed result.
                val completed = recovered.readPage(first.id, null, Long.MAX_VALUE, app.resources, java.time.ZoneOffset.UTC)
                val finishedTool = completed.cards.single().labels.lines.mapNotNull { it.call }.single()
                assertEquals(final.getString("output"), finishedTool.displayJson)
                assertTrue(finishedTool.delivered)
                assertFalse(finishedTool.partial)
                assertEquals(listOf(1L, 2L, 3L, 4L, 5L), finishedTool.output.map { it.number })
                assertEquals("Sample ready", finishedTool.output.last().text)
                val crashed = recovered.readPage(held.id, null, Long.MAX_VALUE, app.resources, java.time.ZoneOffset.UTC)
                val partialTool = crashed.cards.single().labels.lines.mapNotNull { it.call }.single()
                assertNull(partialTool.displayJson)
                assertFalse(partialTool.delivered)
                assertTrue(partialTool.partial)
                ThreadTimeline.open(File(image, held.id), held.id).use { db ->
                    val at = db.watermark()
                    val facts = db.events(turn, at)
                    val execution = facts.single { it.kind == FactKind.TOOL_EXECUTION }
                    val chunks = db.output(execution.id, at)!!.chunks
                    assertEquals(listOf(1L, 2L, 3L, 4L), chunks.map { it.number })
                    assertEquals(listOf(OutputChannel.STDOUT, OutputChannel.STDERR, OutputChannel.STDERR, OutputChannel.STDOUT),
                        chunks.map { it.channel })
                    assertEquals(listOf(OutputDisplay.TEXT, OutputDisplay.TEXT, OutputDisplay.REDACTED, OutputDisplay.TRUNCATED),
                        chunks.map { it.display })
                    val toolResult = facts.single { it.kind == FactKind.TOOL_RESULT }
                    val turnEnd = facts.single { it.kind == FactKind.ENTITY_END && it.parent == turn }
                    assertEquals(ToolOutcome.UNKNOWN.name, toolResult.outcome)
                    assertEquals(Outcome.INTERRUPTED.name, turnEnd.outcome)
                    for (end in listOf(toolResult, turnEnd)) {
                        assertEquals(Origin.RECOVERY, end.origin)
                        assertNull(end.endedAtMs)
                        assertNull(end.elapsedMs)
                    }
                    assertFalse(facts.any { it.kind == FactKind.TOOL_DELIVERY })
                    db.recoverCaptures(recovered.process)
                    assertEquals(at, db.watermark())
                }
            }
            assertEquals(3, paused.get())
            assertEquals(3, bodies.size)
            val work = File(app.filesDir, "export").apply { check(mkdir()) }
            val archive = runBlocking { ChatArchive.export(work, HistoryFile(app).load(), { error("No attachments") }, { _, _ -> error("No images") }) }
            ZipFile(archive).use { zip -> for (entry in zip.entries()) {
                assertFalse(entry.name.contains("timeline.db"))
                val exported = zip.getInputStream(entry).bufferedReader().use { it.readText() }
                assertPrivate(exported)
                assertFalse(exported.contains("Reading sample") || exported.contains("Sample ready"))
            } }
        } finally {
            screen.runOnIdle { owner.viewModelStore.clear() }
            resume.close()
        }
        checkRecorder()
    }
}
