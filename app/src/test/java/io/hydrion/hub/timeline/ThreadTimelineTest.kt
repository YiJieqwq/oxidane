package io.hydrion.hub.timeline

import android.database.sqlite.SQLiteDatabase
import io.hydrion.hub.timeline.TimelineFact as F
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class ThreadTimelineTest {
    @get:Rule val temp = TemporaryFolder()
    private val initial = TimelineSettings("assistant", "fixture-provider", "model-a")
    private fun obj(id: String, f: F) = Observation(id, f, 1_000L)
    private fun frame(id: String, f: F, remote: String? = null) = Observation(id, f, 1_250L, Origin.PROVIDER, remote)

    private suspend fun create() = ThreadTimeline.create(temp.root, "one", initial)
    private suspend fun seed(s: ThreadTimeline) {
        s.append(listOf(obj("turn", F.Turn), obj("gen", F.Generation("turn")), obj("user", F.Input("gen", "Hello")),
            obj("req", F.Request("gen")), obj("attempt", F.Attempt("gen")),
            obj("send", F.Dispatch("req", "attempt", s.initialSettings, listOf(InputSlice("user", "Hello")), "prefix-a")),
            frame("r", F.Response("send", "p1"))))
    }
    private suspend fun rejected(block: suspend () -> Unit) {
        try {
            block()
            fail("Expected an invalid fact to be rejected")
        } catch (_: IllegalArgumentException) {
            // Contract rejection; any other failure must escape.
        }
    }

    @Test fun fakeStreamReconnectsDeduplicatesAndPreservesTheObservedTerminal() = runBlocking<Unit> {
        create().use { s ->
            seed(s)
            val recovering = Observation("noticed", F.ItemEnd("r", "answer", Outcome.INTERRUPTED),
                2_000, Origin.RECOVERY, clockRun = "new-process", elapsedMs = 10)
            val beforeRestart = s.append(listOf(
                frame("start", F.ItemBegin("r", "answer", "user", ItemType.TEXT), "1"), recovering)).last()
            val incomplete = s.chat("gen", beforeRestart).last()
            assertEquals(Outcome.INTERRUPTED, incomplete.outcome)
            assertNull(incomplete.endedAtMs)
            assertEquals(Origin.RECOVERY, incomplete.terminalOrigin)
            val ends = s.append(listOf(
                obj("attempt2", F.Attempt("gen")),
                obj("resend", F.Dispatch("req", "attempt2", s.initialSettings, listOf(InputSlice("user", "Hello")))),
                frame("reconnected", F.Response("resend", "p1")),
                frame("done", F.ItemEnd("reconnected", "answer", Outcome.COMPLETED, 1_150L, "First"), "2"),
                frame("duplicate-done", F.ItemEnd("r", "answer", Outcome.COMPLETED, 1_150L, "First"), "2"),
            ))
            assertEquals(ends[3], ends[4])
            // The second response on this attempt reuses item and source IDs. End arrives before begin.
            s.append(listOf(frame("r2", F.Response("resend", "p2")),
                frame("done2", F.ItemEnd("r2", "answer", Outcome.COMPLETED, 1_200, "Second"), "2"),
                frame("begin2", F.ItemBegin("r2", "answer", "user", ItemType.TEXT), "1")))
            val h = s.watermark()
            val parts = s.chat("gen", h)
            assertEquals(listOf("Hello", "First", "Second"), parts.map { it.text })
            assertEquals(listOf("user", "user", "user"), parts.map { it.boundary })
            assertEquals(Origin.PROVIDER, parts[1].terminalOrigin)
            assertEquals(1_150L, parts[1].endedAtMs)
            assertNull(s.chat("gen", beforeRestart).last().text)
            assertEquals(listOf(1L, 2L), s.events("turn", h).filter { it.kind == FactKind.ATTEMPT }.map { it.number })
            val recovery = s.events("turn", h).single { it.id == "noticed" }
            assertNull(recovery.firstObservedResponse)
            assertEquals(2_000L, recovery.observedAtMs)
            assertEquals("new-process", recovery.clockRun)
            assertEquals(10L, recovery.elapsedMs)
            rejected {
                s.append(listOf(obj("rolled-back", F.Turn),
                    frame("conflict", F.ItemEnd("r", "answer", Outcome.COMPLETED, 1_150, "Changed"), "2")))
            }
            assertEquals(h, s.watermark())
            assertEquals(1L, s.turns(h).single().number)
        }
        ThreadTimeline.open(File(temp.root, "one")).use { reopened ->
            assertEquals("Second", reopened.chat("gen", reopened.watermark()).last().text)
            assertEquals(3, reopened.chat("gen", reopened.watermark()).size)
        }
    }

    @Test fun nextCaptureReconcilesOnlyUnfinishedItemsAndPreservesConfirmedFacts() = runBlocking<Unit> {
        val writer = PlainChatProcess(101, "first") { false }
        val replacement = PlainChatProcess(101, "replacement") { error("Reused own PID needs no probe") }
        val largeText = "种子".repeat(12_000)
        create().use { store ->
            seed(store)
            store.beginCapture("turn", writer, listOf(
                frame("first-start", F.ItemBegin("r", "first", "user", ItemType.TEXT)),
                frame("first-end", F.ItemEnd("r", "first", Outcome.COMPLETED, 1_275, "Confirmed")),
                frame("second-start", F.ItemBegin("r", "second", "user", ItemType.TEXT)),
                frame("pending-question", F.ToolProposed("r", "first-call", "ask_user_input_v0")),
                obj("pending-execution", F.ToolExecution("pending-question")),
                frame("answered-question", F.ToolProposed("r", "second-call", "ask_user_input_v0")),
                obj("answered-execution", F.ToolExecution("answered-question")),
                obj("answer", F.ToolResult("answered-execution", ToolOutcome.SUCCEEDED, displayJson = "{}"))))
            store.checkpoint("turn", emptyMap(), mapOf("second" to "old prefix"))
            store.checkpoint("turn", mapOf("second" to "old prefix"), mapOf("second" to largeText))
            store.checkpoint("turn", mapOf("second" to largeText), mapOf("second" to largeText + " ✓"))
            store.recoverCaptures(writer)
            assertNull(store.chat("gen", store.watermark()).last().outcome)
        }
        ThreadTimeline.open(File(temp.root, "one"), "one").use { store ->
            val before = store.watermark()
            // A new send can be the first return to this thread, ahead of a Timeline visit.
            store.beginCapture("next-turn", replacement, listOf(obj("next-turn", F.Turn)))
            val after = store.watermark()
            val parts = store.chat("gen", after)
            assertEquals(listOf("Hello", "Confirmed", largeText + " ✓"), parts.map { it.text })
            assertEquals(Origin.PROVIDER, parts[1].terminalOrigin)
            assertEquals(1_275L, parts[1].endedAtMs)
            assertEquals(Origin.RECOVERY, parts.last().terminalOrigin)
            assertEquals(Outcome.INTERRUPTED, parts.last().outcome)
            assertNull(parts.last().endedAtMs)
            assertNull(store.chat("gen", before).last().text)
            assertNull(store.tool("pending-question", before)!!.outcome)
            assertEquals(ToolOutcome.UNKNOWN, store.tool("pending-question", after)!!.outcome)
            val interrupted = store.events("turn", after).single { it.kind == FactKind.TOOL_RESULT && it.parent == "pending-execution" }
            assertEquals(Origin.RECOVERY, interrupted.origin)
            assertNull(interrupted.elapsedMs)
            assertNull(interrupted.endedAtMs)
            val answered = store.tool("answered-question", after)!!
            assertEquals(ToolOutcome.SUCCEEDED, answered.outcome)
            assertEquals(store.tool("answered-question", before), answered)
            assertTrue(answered.deliveries.isEmpty())
            store.recoverCaptures(replacement)
            assertEquals(after, store.watermark())
            assertEquals(1, store.events("turn", after).count { it.kind == FactKind.ITEM_END && it.origin == Origin.RECOVERY })
        }
    }

    @Test fun toolResultAndExactDeliveredSliceStaySeparateAndReplayHasNoSideEffects() = runBlocking<Unit> {
        var fixtureEffects = 0
        val long = "output-".repeat(30_000)
        create().use { s ->
            seed(s)
            s.append(listOf(frame("a", F.ToolProposed("r", "call-a", "ping")),
                frame("b", F.ToolProposed("r", "call-b", "ping")), obj("xa", F.ToolExecution("a")),
                obj("xb", F.ToolExecution("b")), frame("c", F.ToolProposed("r", "call-c", "count")),
                obj("xc", F.ToolExecution("c"))))
            fixtureEffects++ // Synthetic tool completed externally, then the recorder lost the confirmation.
            s.append(listOf(obj("rb", F.ToolResult("xb", ToolOutcome.SUCCEEDED, "B")),
                obj("ra", F.ToolResult("xa", ToolOutcome.SUCCEEDED, long)),
                obj("uncertain", F.ToolResult("xc", ToolOutcome.UNKNOWN)),
                obj("next", F.Request("gen")), obj("out", F.Dispatch("next", "attempt", s.initialSettings,
                    listOf(InputSlice("rb", "B"), InputSlice("ra", "preview")))),
                obj("delivery", F.ToolDelivery("ra", "out"))))
            assertEquals(long, s.tool("a", s.watermark())!!.fullOutput)
            assertEquals(listOf("out"), s.tool("a", s.watermark())!!.deliveries)
            assertEquals("B", s.tool("b", s.watermark())!!.fullOutput)
            assertEquals(listOf("B", "preview"), s.inputs("out", s.watermark()).map { it.text })
            assertEquals("preview", s.inputs("out", s.watermark(), afterPosition = 0).single().text)
            rejected { s.append(listOf(obj("unrelated", F.ToolDelivery("uncertain", "out")))) }
        }
        repeat(2) {
            ThreadTimeline.open(File(temp.root, "one")).use { s ->
                assertEquals(ToolOutcome.UNKNOWN, s.tool("c", s.watermark())!!.outcome)
                assertNull(s.tool("c", s.watermark())!!.fullOutput)
                assertEquals(1, fixtureEffects)
            }
        }
    }

    @Test fun reconnectKeepsPerDispatchReceiptsAndFirstObservationsAcrossReopen() = runBlocking<Unit> {
        val early = F.ItemBegin("response-a", "early", "user", ItemType.TEXT)
        val oldTool = F.ToolProposed("response-a", "old-call", "old-tool")
        val firstDelivery = F.ToolDelivery("result", "send-a")
        val secondDelivery = F.ToolDelivery("result", "send-b")
        val atA = create().use { s ->
            seed(s)
            s.append(listOf(
                frame("proposal", F.ToolProposed("r", "ping-call", "ping")), obj("execution", F.ToolExecution("proposal")),
                obj("result", F.ToolResult("execution", ToolOutcome.SUCCEEDED, "pong")), obj("follow", F.Request("gen")),
                obj("send-a", F.Dispatch("follow", "attempt", s.initialSettings, listOf(InputSlice("result", "pong")))),
                obj("receipt-a", firstDelivery), frame("response-a", F.Response("send-a", "shared")),
                frame("early", early, "begin-1"), frame("old-tool", oldTool)))
            val cut = s.watermark()
            val inserted = s.append(listOf(
                obj("attempt-b", F.Attempt("gen")),
                obj("send-b", F.Dispatch("follow", "attempt-b", s.initialSettings, listOf(InputSlice("result", "pong")))),
                obj("receipt-b", secondDelivery), obj("receipt-b-again", secondDelivery),
                frame("response-b", F.Response("send-b", "shared")),
                frame("binding-alias", F.Response("send-b", "shared")),
                frame("early-replay", early.copy(response = "binding-alias"), "begin-1"),
                frame("old-tool-replay", oldTool.copy(response = "response-b")),
                frame("late-end", F.ItemEnd("response-b", "early", Outcome.COMPLETED, visibleText = "First")),
                frame("late", F.ItemBegin("binding-alias", "late", "user", ItemType.TEXT)),
                frame("late-text", F.ItemEnd("response-b", "late", Outcome.COMPLETED, visibleText = "Second")),
                frame("new-tool", F.ToolProposed("response-b", "new-call", "new-tool"))))
            assertEquals(inserted[2], inserted[3])
            val original = s.events("turn", cut).associateBy { it.id }
            assertEquals(original.getValue("early").seq, inserted[6])
            assertEquals(original.getValue("old-tool").seq, inserted[7])
            // An empty dispatch and one in another generation cannot claim delivery of this result.
            s.append(listOf(obj("empty", F.Dispatch("follow", "attempt-b", s.initialSettings, emptyList())),
                obj("other-gen", F.Generation("turn")), obj("other-req", F.Request("other-gen")),
                obj("other-attempt", F.Attempt("other-gen")), obj("other-send", F.Dispatch("other-req", "other-attempt",
                    s.initialSettings, listOf(InputSlice("result", "pong"))))))
            rejected {
                s.append(listOf(obj("foreign-observation", F.Dispatch("other-req", "other-attempt", s.initialSettings,
                    emptyList(), observedResults = listOf("result")))))
            }
            for (invalid in listOf("empty", "other-send")) rejected {
                s.append(listOf(obj("invalid-delivery", F.ToolDelivery("result", invalid))))
            }
            cut
        }
        ThreadTimeline.open(File(temp.root, "one")).use { s ->
            val now = s.watermark()
            val rows = s.events("turn", now)
            assertEquals(1, rows.count { it.kind == FactKind.TOOL_EXECUTION })
            assertEquals(listOf("send-a"), s.tool("proposal", atA)!!.deliveries)
            assertEquals(listOf("send-a", "send-b"), s.tool("proposal", now)!!.deliveries)
            val receipts = rows.filter { it.kind == FactKind.TOOL_DELIVERY }
            assertEquals(listOf("receipt-a", "receipt-b"), receipts.map { it.id })
            assertEquals(receipts.last().seq, s.append(listOf(obj("receipt-b", secondDelivery))).single())
            assertEquals(now, s.watermark())
            val facts = rows.filter { it.parent == "response-a" }
            assertEquals(mapOf("early" to "response-a", "old-tool" to "response-a", "late-end" to "response-b",
                "late" to "response-b", "late-text" to "response-b", "new-tool" to "response-b"),
                facts.associate { it.id to it.firstObservedResponse })
            assertEquals(listOf("early", "old-tool"), s.events("turn", atA).filter { it.parent == "response-a" }.map { it.id })
            assertEquals(listOf("Hello", null), s.chat("gen", atA).map { it.text })
            assertEquals(listOf("Hello", "First", "Second"), s.chat("gen", now).map { it.text })
        }
    }

    @Test fun legacyDeliveryReplaysAndUnknownFirstObservationStaysUnknown() = runBlocking<Unit> {
        val root = File(temp.root, "one")
        create().use { s ->
            seed(s)
            s.append(listOf(frame("call", F.ToolProposed("r", "c", "ping")), obj("x", F.ToolExecution("call")),
                obj("result", F.ToolResult("x", ToolOutcome.SUCCEEDED, "pong")),
                obj("send-a", F.Dispatch("req", "attempt", s.initialSettings, listOf(InputSlice("result", "pong")))),
                frame("response-a", F.Response("send-a", "shared"))))
        }
        // Literal rows in the old on-disk representation, independent of the current writer.
        SQLiteDatabase.openDatabase(File(root, "timeline.db").path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            val insert = """INSERT INTO evt(eid,kind,turn,gen,parent,subject,ordinal,observed,origin,data)
                VALUES(?,?,'turn','gen',?,?,?,1250,?,?)"""
            db.execSQL(insert, arrayOf("old-delivery", "TOOL_DELIVERY", "result", null, null, "CLIENT",
                """{"dispatch":"send-a"}"""))
            db.execSQL(insert, arrayOf<Any>("old-begin", "ITEM_BEGIN", "response-a", "old", 1L, "PROVIDER",
                """{"boundary":"user","type":"TEXT"}"""))
        }
        ThreadTimeline.open(root).use { s ->
            val before = s.watermark()
            val old = s.events("turn", before).associateBy { it.id }
            assertNull(old.getValue("old-begin").firstObservedResponse)
            val result = s.append(listOf(obj("attempt-b", F.Attempt("gen")),
                obj("send-b", F.Dispatch("req", "attempt-b", s.initialSettings, listOf(InputSlice("result", "pong")))),
                frame("response-b", F.Response("send-b", "shared")),
                obj("old-receipt-replay", F.ToolDelivery("result", "send-a")),
                frame("old-begin-replay", F.ItemBegin("response-b", "old", "user", ItemType.TEXT)),
                obj("receipt-b", F.ToolDelivery("result", "send-b")),
                frame("new-end", F.ItemEnd("response-b", "old", Outcome.COMPLETED, visibleText = "text"))))
            assertEquals(old.getValue("old-delivery").seq, result[3])
            assertEquals(old.getValue("old-begin").seq, result[4])
            val rows = s.events("turn", s.watermark()).associateBy { it.id }
            assertNull(rows.getValue("old-begin").firstObservedResponse)
            assertEquals("response-b", rows.getValue("new-end").firstObservedResponse)
            assertEquals(listOf("send-a"), s.tool("call", before)!!.deliveries)
            assertEquals(listOf("send-a", "send-b"), s.tool("call", s.watermark())!!.deliveries)
        }
    }

    @Test fun fakeBashDisplaysCommittedChannelsDuringExecutionAndSendsOnlyTheFinalResult() = runBlocking<Unit> {
        create().use { s ->
            seed(s)
            s.append(listOf(frame("cmd", F.ToolProposed("r", "c", "bash")), obj("x", F.ToolExecution("cmd")),
                frame("other-cmd", F.ToolProposed("r", "other", "bash")), obj("y", F.ToolExecution("other-cmd"))))
            val one = F.ToolOutput("x", 1, OutputChannel.STDOUT, "first batch")
            val two = F.ToolOutput("x", 2, OutputChannel.STDERR, "diagnostic")
            ThreadTimeline.open(File(temp.root, "one")).use { screen ->
                val first = s.append(listOf(obj("piece1", one))).single()
                assertEquals(listOf("first batch"), screen.output("x", first)!!.chunks.map { it.text })
                val third = s.append(listOf(obj("piece3", F.ToolOutput("x", 3, OutputChannel.STDOUT, "third batch")))).single()
                assertEquals(listOf(3L), screen.outputChanges("x", first, third).map { it.chunk.number })
                s.append(listOf(obj("piece2", two), obj("piece2-replay", two),
                    obj("other-piece", F.ToolOutput("y", 1, OutputChannel.STDERR, "other execution"))))
                assertEquals(listOf(2L), screen.outputChanges("x", third, screen.watermark()).map { it.chunk.number })
                val observed = screen.output("x", screen.watermark(), afterNumber = 1)!!
                assertEquals(listOf(OutputChunk(2, OutputChannel.STDERR, "diagnostic"),
                    OutputChunk(3, OutputChannel.STDOUT, "third batch")), observed.chunks)
                assertEquals(ToolOutcome.UNKNOWN, observed.outcome)
                assertFalse(observed.hasFinalOutput)
                assertEquals(1, screen.output("x", first)!!.chunks.size)
                assertTrue(screen.tool("cmd", screen.watermark())!!.deliveries.isEmpty())
                rejected { s.append(listOf(obj("leak", F.Dispatch("req", "attempt", s.initialSettings,
                    listOf(InputSlice("piece1", "first batch")))))) }
            }
            // The fake producer's unpublished tail is lost here. No final event is synthesized on open.
        }
        ThreadTimeline.open(File(temp.root, "one")).use { s ->
            val partial = s.output("x", s.watermark())!!
            assertEquals(listOf(1L, 2L, 3L), partial.chunks.map { it.number })
            assertEquals(ToolOutcome.UNKNOWN, partial.outcome)
            assertNull(s.tool("cmd", s.watermark())!!.fullOutput)
            rejected { s.append(listOf(obj("changed-chunk", F.ToolOutput("x", 2, OutputChannel.STDOUT, "changed")))) }
            // Only an independently confirmed completion can deliver the synthetic result.
            s.append(listOf(obj("final", F.ToolResult("x", ToolOutcome.SUCCEEDED, "final view")),
                obj("follow", F.Request("gen")), obj("sent-final", F.Dispatch("follow", "attempt", s.initialSettings,
                    listOf(InputSlice("final", "final view")))), obj("delivered", F.ToolDelivery("final", "sent-final")),
                obj("delivery-replay", F.ToolDelivery("final", "sent-final"))))
            assertEquals(listOf("sent-final"), s.tool("cmd", s.watermark())!!.deliveries)
            assertEquals(listOf("final view"), s.inputs("sent-final", s.watermark()).map { it.text })
            assertTrue(s.output("x", s.watermark())!!.hasFinalOutput)
            assertEquals("other execution", s.output("y", s.watermark())!!.chunks.single().text)
        }
    }

    @Test fun steersKeepTheirOwnBoundaryAcrossStopsVersionsAndTheNextTurn() = runBlocking<Unit> {
        create().use { s ->
            seed(s)
            val submitted = s.append(listOf(
                obj("A", F.Input("gen", "same", true)), obj("B", F.Input("gen", "same", true)),
                obj("C", F.Input("gen", "same", true)))).last()
            s.append(listOf(obj("accepted-a", F.SteerAccepted("A")),
                obj("next", F.Request("gen")), obj("update", F.Dispatch("next", "attempt", s.initialSettings,
                    listOf(InputSlice("A", "same")))), obj("used-a", F.SteerApplied("A", "update")),
                frame("ack-response", F.Response("update", "update-id")),
                frame("ack-a", F.SteerAppliedToResponse("A", "ack-response")),
                frame("used-c", F.SteerAppliedToResponse("C", "r")),
                obj("stop", F.EntityEnd("gen", Outcome.CANCELLED)), obj("gen2", F.Generation("turn")),
                obj("t2", F.Turn), obj("g3", F.Generation("t2")), obj("q3", F.Request("g3")),
                obj("a3", F.Attempt("g3")), obj("s3", F.Dispatch("q3", "a3", s.initialSettings, emptyList())),
                frame("r3", F.Response("s3", "p1")), obj("late", F.SteerAccepted("B"))))
            val h = s.watermark()
            assertEquals(SteerState(true, false, null, null), s.steer("B", submitted))
            assertEquals(SteerState(true, true, null, null), s.steer("B", h))
            assertEquals(SteerState(true, true, "update", "ack-response"), s.steer("A", h))
            assertEquals("r", s.steer("C", h)!!.appliedResponse)
            rejected { s.append(listOf(frame("cross", F.SteerAppliedToResponse("B", "r3")))) }
            rejected { s.append(listOf(obj("carry", F.Dispatch("q3", "a3", s.initialSettings, listOf(InputSlice("B", "same")))))) }
            rejected { s.append(listOf(obj("not-sent", F.SteerApplied("B", "send")))) }
            assertTrue(s.chat("g3", h).isEmpty())
            assertEquals(listOf("user", "A", "B", "C"), s.chat("gen", h).map { it.boundary })
            assertEquals(listOf(2L, 1L), s.turns(h).map { it.number })
            assertEquals("gen2", s.selectedGeneration("turn", h))
            s.append(listOf(obj("pick", F.GenerationSelected("gen"))))
            assertEquals("gen", s.selectedGeneration("turn", s.watermark()))
        }
    }

    @Test fun immutableSettingsCompactionAndOpaqueDataSurviveAClosedThreadCopy() = runBlocking<Unit> {
        val other = initial.copy(model = "model-b")
        val bytes = "private synthetic artifact".toByteArray()
        lateinit var revision: String
        lateinit var asset: AppAsset
        var cut = 0L
        create().use { s ->
            seed(s)
            revision = s.registerSettings(other)
            asset = s.registerAsset("synthetic attachment".byteInputStream())
            assertEquals(asset, s.registerAsset("synthetic attachment".byteInputStream()))
            s.append(listOf(obj("asset", F.Asset("user", asset)),
                obj("system", F.RequestContext("req", ContextPart.SYSTEM, "fixture instruction"))))
            val produced = s.append(listOf(
                frame("opaque", F.Opaque("r", "compaction", bytes, "prefix-a")),
                obj("product", F.CompactionProduced("gen", "user", "r", "opaque")))).last()
            assertNull(s.context("gen", produced).appliedProduct)
            s.append(listOf(obj("used", F.CompactionApplied("product")), obj("cursor", F.CursorMoved("gen", "used")),
                obj("frozen", F.Dispatch("req", "attempt", s.initialSettings, listOf(InputSlice("used", null), InputSlice("asset", null), InputSlice("system", "fixture instruction")), "prefix-a")),
                obj("changed", F.SettingsChanged("turn", revision))))
            cut = s.watermark()
            assertEquals(other, s.settingsAt(cut))
            assertEquals(initial, s.settingsAt(produced))
            for ((config, prefix) in listOf(revision to "prefix-a", s.initialSettings to "different", s.initialSettings to null)) {
                rejected { s.append(listOf(obj("bad", F.Dispatch("req", "attempt", config, listOf(InputSlice("used", null)), prefix)))) }
            }
            assertEquals(ContextSelection("used", "product"), s.context("gen", cut))
            assertFalse(s.events("turn", cut).toString().contains(bytes.toString(Charsets.UTF_8)))
            assertEquals(listOf("Hello"), s.chat("gen", cut).map { it.text })
        }
        val original = File(temp.root, "one")
        val moved = File(temp.root, "portable")
        assertTrue(original.copyRecursively(moved))
        assertEquals("synthetic attachment", File(File(moved, "assets"), asset.hash).readText())
        ThreadTimeline.open(moved).use { s ->
            assertEquals("one", s.threadId)
            assertEquals(cut, s.watermark())
            assertEquals(s.initialSettings, s.dispatch("frozen", cut)!!.settingsRevision)
            val slices = s.inputs("frozen", cut)
            assertEquals(digest(bytes), slices[0].opaqueDigest)
            assertNull(slices[0].text)
            assertEquals(asset.hash, slices[1].assetDigest)
            assertEquals("fixture instruction", slices[2].text)
            assertEquals(other, s.settingsAt(cut))
        }
        SQLiteDatabase.openDatabase(File(moved, "timeline.db").path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.query("SELECT body FROM provider_body WHERE hash=?", digest(bytes)).use { rows ->
                assertTrue(rows.moveToFirst())
                assertArrayEquals(bytes, rows.getBlob(0))
            }
        }
        val config = File(moved, "settings/$revision.json")
        config.writeText("{}")
        ThreadTimeline.open(moved).use { s ->
            assertTrue(runCatching { s.settingsAt(cut) }.exceptionOrNull() is IllegalStateException)
        }
        assertEquals(other, ThreadTimeline.open(original).use { it.settingsAt(cut) })
    }

    @Test fun backgroundReaderSeesCommittedBatchesAndRetainsItsPageAnchor() = runBlocking<Unit> {
        create().use { s ->
            seed(s)
            ThreadTimeline.open(File(temp.root, "one")).use { reader ->
                val cut = reader.watermark()
                val wrote = CountDownLatch(1)
                val proceed = CountDownLatch(1)
                val batch = sequence {
                    yield(obj("t2", F.Turn))
                    wrote.countDown()
                    check(proceed.await(20, TimeUnit.SECONDS))
                    yield(obj("t3", F.Turn))
                }
                val writer = async(Dispatchers.IO) { s.append(batch.asIterable()) }
                try {
                    assertTrue(wrote.await(20, TimeUnit.SECONDS))
                    withTimeout(5_000) {
                        assertEquals(cut, reader.watermark())
                        assertEquals(listOf("turn"), reader.turns(cut).map { it.id })
                    }
                } finally {
                    proceed.countDown()
                }
                writer.await()
                val end = reader.watermark()
                val first = reader.turns(end, limit = 1).single()
                assertEquals("t3", first.id)
                assertEquals(listOf("t2", "turn"), reader.turns(end, first.seq).map { it.id })
                assertEquals(listOf("turn"), reader.turns(cut).map { it.id })
            }
        }
    }
}
