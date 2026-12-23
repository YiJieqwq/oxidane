package io.hydrion.hub.timeline

import android.os.Looper
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import io.hydrion.hub.R
import io.hydrion.hub.model.*
import io.oxidane.reader.HistoryClient
import io.hydrion.hub.provider.ChatProtocol
import io.hydrion.hub.provider.Provider
import io.hydrion.hub.provider.ProviderModel
import io.hydrion.hub.timeline.preview.PhaseInk
import io.hydrion.hub.timeline.preview.page
import io.hydrion.hub.timeline.preview.timelinePage
import io.hydrion.hub.ui.openConversationTimeline
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.SequenceInputStream
import java.net.HttpURLConnection
import java.time.ZoneOffset
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import java.util.zip.ZipFile

// Only the provider terminal fails. Receipts, chat checkpoints and the generation end still commit.
internal fun ThreadChatStore.rejectRequestEnd(thread: String) = database(thread).use { db ->
    db.execSQL("""CREATE TRIGGER hub.reject_request_end BEFORE INSERT ON s_evt
        WHEN NEW.kind='ENTITY_END' AND NEW.origin='PROVIDER' AND NEW.parent<>NEW.gen
        BEGIN SELECT RAISE(ABORT,'synthetic-end-write-error'); END""")
}

class NormalThreadChatTest : PlainChatFixture() {
    @Test fun stoppedWhileReaderIsBlockedSurvivesColdOpensAndThreadTransfer() {
        val app = isolatedApp()
        val calls = AtomicInteger()
        val writes = AtomicInteger()
        val reading = CountDownLatch(1)
        val release = CountDownLatch(1)
        val lateBytes = CountDownLatch(1)
        val generationFinished = CountDownLatch(1)
        val kept = "partial fixture reply"
        val late = "late fixture reply"
        val transport = ResponsesTransport { url ->
            check(calls.incrementAndGet() == 1) { "A stopped request was sent again" }
            object : HttpURLConnection(url) {
                override fun connect() = Unit
                override fun disconnect() = Unit // The old socket read returns only when the test releases it.
                override fun usingProxy() = false
                override fun getOutputStream() = ByteArrayOutputStream().also { writes.incrementAndGet() }
                override fun getResponseCode() = 200
                override fun getContentType() = "text/event-stream"
                override fun getInputStream(): InputStream {
                    val call = """data: {"type":"response.output_item.done","output_index":1,"item":{"type":"function_call","name":"fixture_lookup","status":"completed","arguments":"{}"}}"""
                    val body = (call + "\n\n" + frames(late, true)).byteInputStream()
                    val blocked = object : InputStream() {
                        override fun read(): Int {
                            val one = ByteArray(1)
                            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 255
                        }
                        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                            reading.countDown()
                            check(release.await(60, TimeUnit.SECONDS)) { "Test did not release the fixture reader" }
                            return body.read(buffer, offset, length).also {
                                if (it > 0 && body.available() == 0) lateBytes.countDown()
                            }
                        }
                    }
                    return SequenceInputStream(frames(kept, false).byteInputStream(), blocked)
                }
            }
        }
        val vm = attach(app, null) { protocol, prepared, reply ->
            check(protocol == ChatProtocol.ResponsesHttp)
            flow {
                currentCoroutineContext().job.invokeOnCompletion { generationFinished.countDown() }
                emitAll(transport.stream(prepared, reply))
            }
        }
        val store = requireNotNull(vm.threadStore)
        val thread = vm.state.value.current.id
        fun await(condition: () -> Boolean) = screen.waitUntil(20_000) {
            shadowOf(Looper.getMainLooper()).idle()
            condition()
        }
        fun recorded(target: ThreadChatStore) = target.database(thread).use { it.readChat(thread).first.messages.last() }
        fun freezeDisk(label: String): File {
            val image = File(app.cacheDir, label + "-" + newId()).apply { check(mkdir()) }
            val original = File(store.root, sharedStoreFolder)
            val copy = File(image, sharedStoreFolder).apply { check(mkdir()) }
            check(File(original, "files").copyRecursively(File(copy, "files")))
            android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(File(original, "threads.sqlite"), null).use { disk ->
                disk.execSQL("VACUUM INTO ?", arrayOf(File(copy, "threads.sqlite").absolutePath))
            }
            return image
        }
        fun verify(target: ThreadChatStore, source: String, origin: Origin = Origin.CLIENT,
            outcome: Outcome = Outcome.CANCELLED): Map<String, String?> {
            val reply = recorded(target)
            assertEquals(source, reply.sourceId)
            assertEquals(Generation.Stopped, reply.status)
            assertEquals(kept, reply.text)
            assertTrue(reply.toolCalls.isEmpty())
            return target.database(thread).use { db ->
                db.query("""SELECT r.gen,r.data,w.data FROM evt r LEFT JOIN evt w ON w.parent=r.eid AND w.kind='REQUEST_WRITTEN'
                    WHERE r.kind='REQUEST'""").use { rows ->
                    assertTrue(rows.moveToFirst())
                    assertEquals("source:$source", rows.getString(0))
                    assertEquals("unconfirmed", JSONObject(rows.getString(1)).getString("delivery"))
                    assertEquals(0, JSONObject(rows.getString(2)).length())
                    assertFalse(rows.moveToNext())
                }
                assertFalse(db.query("SELECT 1 FROM evt WHERE kind LIKE 'TOOL_%'").use { it.moveToFirst() })
                db.query("SELECT * FROM evt WHERE kind='ENTITY_END'").use { rows ->
                    assertTrue("The stopped reply must have a durable terminal fact", rows.moveToFirst())
                    val event = rows.columnNames.mapIndexed { column, name ->
                        name to if (rows.isNull(column)) null else rows.getString(column)
                    }.toMap()
                    assertEquals("source:$source", event["parent"])
                    assertEquals("source:$source", event["gen"])
                    assertEquals(origin.name, event["origin"])
                    assertEquals(outcome.name, JSONObject(requireNotNull(event["data"])).getString("outcome"))
                    assertFalse(rows.moveToNext())
                    event
                }
            }
        }
        try {
            val model = ProviderModel("fixture-model", "Fixture text")
            screen.runOnIdle {
                vm.providers.save(Provider("fixture-provider", Mode.Chat, "Fixture", ChatProtocol.ResponsesHttp.label,
                    "https://fixture.invalid/v1", listOf(model)), "fixture-key", model.id)
            }
            screen.onNodeWithContentDescription("消息输入框").performClick().performTextReplacement("synthetic stop request")
            screen.onNodeWithContentDescription("发送消息").performClick()
            await { reading.count == 0L && vm.state.value.current.messages.lastOrNull()?.text == kept }
            val source = vm.state.value.current.messages.last().sourceId
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(1))
            await { recorded(store).let { it.status.isActive && it.text == kept } }

            // Freeze the committed partial before any Stop or provider completion reaches this image.
            val activeDisk = freezeDisk("active")
            val interrupted = ThreadChatStore(activeDisk, "lost-process-cold-1")
            assertTrue(recorded(interrupted).status.isActive)
            interrupted.database(thread).use { db ->
                assertFalse(db.query("SELECT 1 FROM evt WHERE kind='ENTITY_END'").use { it.moveToFirst() })
            }
            interrupted.load()
            val recovery = verify(interrupted, source, Origin.RECOVERY, Outcome.INTERRUPTED)
            val coldAgain = ThreadChatStore(activeDisk, "lost-process-cold-2")
            coldAgain.load()
            assertEquals(recovery, verify(coldAgain, source, Origin.RECOVERY, Outcome.INTERRUPTED))
            val card = runBlocking { coldAgain.page(thread, null, Long.MAX_VALUE, app.resources, ZoneOffset.UTC) }.cards.single()
            assertEquals(Origin.RECOVERY, card.terminalOrigin)
            assertEquals(Outcome.INTERRUPTED, card.outcome)
            assertNull("A cold open cannot observe the time of process death", card.end)
            assertEquals(kept, card.labels.lines.single { it.stepInk == PhaseInk.TEXT }.body)

            screen.onNodeWithContentDescription("停止生成").performClick()
            // A normal load could reconcile records. Inspect the recorded message directly before freezing.
            await { recorded(store).status == Generation.Stopped }
            val killed = freezeDisk("stopped")
            assertEquals(1L, generationFinished.count)
            val first = ThreadChatStore(killed, "stopped-cold-1")
            // Inspect every terminal column before load can run cold-start reconciliation.
            val terminal = verify(first, source)
            first.load()
            assertEquals(terminal, verify(first, source))
            val second = ThreadChatStore(killed, "stopped-cold-2")
            second.load()
            assertEquals(terminal, verify(second, source))
            val archive = File(app.cacheDir, "stopped-" + newId() + ".hydrion")
            val restored = ThreadChatStore(File(app.cacheDir, "restored-" + newId()), "stopped-import")
            runBlocking {
                ThreadTransfer(app, second).export(thread, archive)
                val (chat, _) = ThreadTransfer(app, restored).importThread(archive)
                assertEquals(Generation.Stopped, chat.messages.last().status)
            }
            assertEquals(terminal, verify(restored, source)) // Inspect the package result before any recovery load.
            assertEquals(1L, lateBytes.count)
            release.countDown()
            await { generationFinished.count == 0L && lateBytes.count == 0L }
            val visible = vm.state.value.current.messages.last()
            assertEquals(Generation.Stopped, visible.status)
            assertEquals(kept, visible.text)
            assertTrue(visible.toolCalls.isEmpty())
            assertTrue(vm.questions.pending.value.isEmpty())
            assertEquals(terminal, verify(store, source))
            assertEquals(terminal, verify(second, source))
            // Both opens read the live sender's disk after the late response has actually returned.
            repeat(2) { index ->
                val reopened = ThreadChatStore(store.root, "after-late-response-$index")
                reopened.load()
                assertEquals(terminal, verify(reopened, source))
                val stopped = runBlocking { reopened.page(thread, null, Long.MAX_VALUE, app.resources, ZoneOffset.UTC) }.cards.single()
                assertEquals(Origin.CLIENT, stopped.terminalOrigin)
                assertEquals(Outcome.CANCELLED, stopped.outcome)
            }
            assertEquals(1, calls.get())
            assertEquals(1, writes.get())
        } finally {
            release.countDown()
            screen.runOnIdle { owner.viewModelStore.clear() }
        }
    }

    @Test fun failedResponseAfterWriteKeepsItsLocalOutcomeOnReopen() {
        val app = isolatedApp()
        val calls = AtomicInteger()
        val vm = attach(app, null, ResponsesTransport { url ->
            calls.incrementAndGet()
            object : HttpURLConnection(url) {
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy() = false
                override fun getOutputStream() = ByteArrayOutputStream()
                override fun getResponseCode() = 503
            }
        })
        try {
            val model = ProviderModel("fixture-model", "Fixture")
            screen.runOnIdle {
                vm.providers.save(Provider("fixture-provider", Mode.Chat, "Fixture", ChatProtocol.ResponsesHttp.label,
                    "https://fixture.invalid/v1", listOf(model)), "fixture-key", model.id)
            }
            val store = requireNotNull(vm.threadStore)
            val thread = vm.state.value.current.id
            screen.onNodeWithContentDescription("消息输入框").performClick().performTextReplacement("unavailable fixture")
            screen.onNodeWithContentDescription("发送消息").performClick()
            screen.waitUntil(20_000) {
                shadowOf(Looper.getMainLooper()).idle()
                vm.state.value.current.messages.lastOrNull()?.status == Generation.Error &&
                    store.database(thread).use { it.readChat(thread).first.messages.last().status == Generation.Error }
            }
            val source = vm.state.value.current.messages.last().sourceId
            fun checkEvidence(target: ThreadChatStore) = target.database(thread).use { db ->
                db.query("""SELECT r.data, e.eid, e.origin, e.observed, e.data, w.data FROM evt r
                    LEFT JOIN evt w ON w.parent=r.eid AND w.kind='REQUEST_WRITTEN'
                    JOIN evt e ON e.parent=r.gen AND e.kind='ENTITY_END'
                    WHERE r.kind='REQUEST' AND r.gen=?""", "source:$source").use { rows ->
                    assertTrue(rows.moveToFirst())
                    assertEquals("unconfirmed", JSONObject(rows.getString(0)).getString("delivery"))
                    assertEquals(0, JSONObject(rows.getString(5)).length())
                    assertEquals(Origin.CLIENT.name, rows.getString(2))
                    // The HTTP error interrupted local observation; there was no provider completion.
                    assertEquals(Outcome.INTERRUPTED.name, JSONObject(rows.getString(4)).getString("outcome"))
                    val evidence = rows.getString(1) to rows.getLong(3)
                    assertFalse(rows.moveToNext())
                    evidence
                }
            }
            val persisted = checkEvidence(store)
            val reopened = ThreadChatStore(store.root, "after-failed-response")
            assertEquals(Generation.Error, reopened.load().history.single().messages.last().status)
            assertEquals(persisted, checkEvidence(reopened))
            assertEquals(1, calls.get())
        } finally {
            screen.runOnIdle { owner.viewModelStore.clear() }
        }
    }

    @Test fun explicitResponsesFailureKeepsPartialReplyAndFailedTerminalAcrossTransfer() {
        checkPartialResponsesFailure(ProviderResult.FAILED)
    }

    @Test fun responsesEofKeepsTheSamePartialReplyAndInterruptedTerminalAcrossTransfer() {
        checkPartialResponsesFailure(null)
    }

    @Test fun responsesIncompleteKeepsProviderReasonAcrossTransfer() {
        checkPartialResponsesFailure(ProviderResult.INCOMPLETE)
    }

    @Test fun webSocketFailureKeepsItsProviderOutcomeAcrossTransfer() {
        checkPartialResponsesFailure(ProviderResult.FAILED, webSocket = true)
    }

    @Test fun webSocketIncompleteKeepsProviderReasonAcrossTransfer() {
        checkPartialResponsesFailure(ProviderResult.INCOMPLETE, webSocket = true)
    }

    @Test fun webSocketDisconnectDoesNotInventAProviderResult() {
        checkPartialResponsesFailure(null, webSocket = true)
    }

    @Test fun httpTerminalTextAndReasonWithNormalStorage() {
        checkPartialResponsesFailure(ProviderResult.INCOMPLETE, terminalTail = true)
    }

    @Test fun httpTerminalInsertFailureKeepsLastFrameTextAndReason() {
        checkPartialResponsesFailure(ProviderResult.INCOMPLETE, rejectEnd = true)
    }

    @Test fun webSocketTerminalInsertFailureKeepsLastFrameTextAndReason() {
        checkPartialResponsesFailure(ProviderResult.INCOMPLETE, webSocket = true, rejectEnd = true)
    }

    private fun checkPartialResponsesFailure(result: ProviderResult?, webSocket: Boolean = false,
        rejectEnd: Boolean = false, terminalTail: Boolean = rejectEnd) {
        val providerFailed = result == ProviderResult.FAILED
        val reason = if (terminalTail) "content_filter" else "max_output_tokens"
        val expected = if (rejectEnd) null else result?.let { ProviderResponseEnd(it, reason.takeIf { result == ProviderResult.INCOMPLETE }) }
        val app = isolatedApp()
        val calls = AtomicInteger()
        val writes = AtomicInteger()
        val releaseEnd = CountDownLatch(1)
        val partial = if (terminalTail) "seed" else "A partial response before the stream ended."
        val body = if (terminalTail) "seed-tail" else partial
        val credential = "fixture-session-token-should-stay-private"
        val detail = "Synthetic provider refusal"
        val outcome = if (providerFailed) Outcome.FAILED else Outcome.INTERRUPTED
        val terminalFrame = if (providerFailed) {
            val failure = JSONObject().put("message", "$detail: $credential")
            val response = JSONObject().put("id", "resp-fixture").put("status", "failed").put("error", failure)
            "data: " + JSONObject().put("type", "response.failed").put("response", response) + "\n\n"
        } else if (result == ProviderResult.INCOMPLETE) {
            val output = org.json.JSONArray()
            if (terminalTail) output.put(JSONObject().put("id", "item-fixture").put("type", "message")
                .put("content", org.json.JSONArray().put(JSONObject().put("type", "output_text").put("text", body))))
            val response = JSONObject().put("id", "resp-fixture").put("status", "incomplete")
                .put("incomplete_details", JSONObject().put("reason", reason)).put("output", output)
            "data: " + JSONObject().put("type", "response.incomplete").put("response", response) + "\n\n"
        } else ""
        val transport = ResponsesTransport { url ->
            check(calls.incrementAndGet() == 1) { "Read or restore reopened the transport" }
            object : HttpURLConnection(url) {
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy() = false
                override fun getOutputStream() = ByteArrayOutputStream().also { writes.incrementAndGet() }
                override fun getResponseCode() = 200
                override fun getContentType() = "text/event-stream"
                override fun getInputStream(): InputStream {
                    val ending = object : ByteArrayInputStream(terminalFrame.encodeToByteArray()) {
                        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                            check(releaseEnd.await(60, TimeUnit.SECONDS)) { "Fixture did not release the stream ending" }
                            return super.read(buffer, offset, length)
                        }
                    }
                    return SequenceInputStream(frames(partial, false).byteInputStream(), ending)
                }
            }
        }
        val socket = java.util.concurrent.atomic.AtomicReference<ResponsesWebSocketTransportTest.Socket>()
        val ws = ResponsesWebSocketTransport(open = { request, listener ->
            check(calls.incrementAndGet() == 1)
            ResponsesWebSocketTransportTest.Socket(request, listener) {
                writes.incrementAndGet()
                frames(partial, false).lineSequence().filter { it.startsWith("data: ") }.forEach { text(it.removePrefix("data: ")) }
            }.also { socket.set(it); it.open() }
        })
        val protocol = if (webSocket) ChatProtocol.ResponsesWebSocket else ChatProtocol.ResponsesHttp
        val stream: ChatStream = { actual, prepared, reply ->
            check(protocol == actual)
            if (webSocket) ws.stream(prepared, reply) else transport.stream(prepared, reply)
        }
        var vm = attach(app, null, stream)
        val store = requireNotNull(vm.threadStore)
        val thread = vm.state.value.current.id
        fun await(predicate: () -> Boolean) = screen.waitUntil(20_000) {
            shadowOf(Looper.getMainLooper()).idle()
            predicate()
        }
        fun verifyReply(message: Message, source: String) {
            assertEquals(source, message.sourceId)
            assertEquals(Generation.Error, message.status)
            assertEquals(body, message.text)
            val error = requireNotNull(message.error)
            if (rejectEnd) {
                assertTrue(error.contains(app.getString(R.string.chat_timeline_save_failed)))
                assertTrue(error.contains(reason))
                assertFalse(error.contains("synthetic-end-write-error"))
            }
            assertTrue(error.isNotBlank())
            assertFalse(error.contains(credential))
            if (providerFailed) {
                assertTrue(error.contains(detail))
                assertTrue(error.contains("[redacted]"))
            }
        }
        fun verifyDisk(target: ThreadChatStore, source: String): List<EventHead> = target.database(thread).use { db ->
            verifyReply(db.readChat(thread).first.messages.last(), source)
            val facts = db.query("SELECT * FROM evt WHERE kind IN ('REQUEST','REQUEST_WRITTEN','REQUEST_ENQUEUED','ENTITY_END') ORDER BY seq").use { rows ->
                buildList { while (rows.moveToNext()) add(rows.head()) }
            }
            val request = facts.single { it.kind == FactKind.REQUEST }
            val receipt = facts.single { it.kind == FactKind.REQUEST_WRITTEN || it.kind == FactKind.REQUEST_ENQUEUED }
            assertEquals(if (webSocket) FactKind.REQUEST_ENQUEUED else FactKind.REQUEST_WRITTEN, receipt.kind)
            assertEquals(request.id, receipt.parent)
            val ends = facts.filter { it.kind == FactKind.ENTITY_END }
            assertEquals(if (expected == null) 1 else 2, ends.size)
            if (expected != null) {
                val provider = ends.first()
                assertEquals(request.id, provider.parent)
                assertEquals(request.generation, provider.generation)
                assertTrue(provider.seq > receipt.seq)
                assertEquals(expected, ProviderResponseEnd.recorded(provider))
                assertNull(provider.endedAtMs)
            }
            val end = ends.last()
            assertEquals("source:" + source, end.parent)
            assertEquals(end.parent, end.generation)
            assertEquals(Origin.CLIENT, end.origin)
            assertEquals(outcome.name, end.outcome)
            assertNull(end.endedAtMs)
            facts
        }
        try {
            val model = ProviderModel("fixture-model", "Fixture")
            screen.runOnIdle {
                vm.providers.save(Provider("fixture-provider", Mode.Chat, "Fixture", protocol.label,
                    if (webSocket) "https://api.openai.com/v1" else "https://fixture.invalid/v1", listOf(model)), credential, model.id)
            }
            screen.onNodeWithContentDescription("消息输入框").performClick().performTextReplacement("Read synthetic partial reply")
            screen.onNodeWithContentDescription("发送消息").performClick()
            await { vm.state.value.current.messages.lastOrNull()?.let { it.status.isActive && it.text == partial } == true }
            val source = vm.state.value.current.messages.last().sourceId
            if (rejectEnd) store.rejectRequestEnd(thread)
            if (webSocket) {
                if (terminalFrame.isEmpty()) socket.get().disconnect()
                else socket.get().text(terminalFrame.removePrefix("data: ").trim())
            } else releaseEnd.countDown()
            await {
                vm.state.value.current.messages.last().status == Generation.Error &&
                    store.database(thread).use { it.readChat(thread).first.messages.last().status == Generation.Error }
            }
            verifyReply(vm.state.value.current.messages.last(), source)
            val original = verifyDisk(store, source)
            if (result == ProviderResult.INCOMPLETE || result == null) {
                screen.openConversationTimeline()
                val toggle = "preview-toggle:turn:" + vm.state.value.current.messages.first().id
                await { screen.onAllNodesWithTag(toggle, true).fetchSemanticsNodes().size == 1 }
                screen.onNodeWithTag(toggle, true).performClick()
                val label = if (expected == null) app.getString(R.string.chat_request_unknown_result)
                    else app.getString(R.string.recorded_by_provider, app.getString(R.string.recorded_incomplete) + " · " + reason)
                screen.onNodeWithText(label).assertIsDisplayed()
            }
            repeat(2) { n ->
                screen.runOnIdle { owner.viewModelStore.clear() }
                val cold = ThreadChatStore(store.root, "cold-failure-$n")
                verifyReply(cold.load().history.single().messages.last(), source)
                assertEquals(original, verifyDisk(cold, source))
                vm = attach(app, null, stream)
                screen.runOnIdle { vm.openConversation(thread) }
                verifyReply(vm.state.value.current.messages.last(), source)
            }
            val archive = File(app.filesDir, "out.hydrion")
            val restored = ThreadChatStore(File(app.filesDir, "r"), "after-import")
            val reopened = requireNotNull(vm.threadStore)
            runBlocking {
                ThreadTransfer(app, reopened).export(thread, archive)
                val (chat, _) = ThreadTransfer(app, restored).importThread(archive)
                verifyReply(chat.messages.last(), source)
                val card = restored.page(thread, null, Long.MAX_VALUE, app.resources, ZoneOffset.UTC).cards.single()
                assertEquals(outcome, card.outcome)
                assertEquals(Origin.CLIENT, card.terminalOrigin)
                val request = requireNotNull(restored.openRecordedThread(thread)).use {
                    it.page(TurnWindow.After(0), 1).turns.single().requests.single()
                }
                assertEquals(expected, request.responseEnd)
                val status = card.labels.lines.single { it.id == request.id }.requestResult
                when (expected?.result) {
                    ProviderResult.INCOMPLETE -> assertTrue(requireNotNull(status).contains(reason))
                    ProviderResult.FAILED -> assertTrue(requireNotNull(status).contains(app.getString(R.string.recorded_failed)))
                    null -> assertEquals(app.getString(R.string.chat_request_unknown_result), status)
                    else -> error("Unexpected terminal")
                }
                assertEquals(body, card.labels.lines.single { it.stepInk == PhaseInk.TEXT }.body)
            }
            assertEquals(original, verifyDisk(restored, source))
            ZipFile(archive).use { zip ->
                for (entry in zip.entries()) zip.getInputStream(entry).use {
                    assertFalse("Credential leaked into thread package", it.readBytes().decodeToString().contains(credential))
                }
            }
            assertEquals(1, calls.get())
            assertEquals(1, writes.get())
        } finally {
            releaseEnd.countDown()
            screen.runOnIdle { owner.viewModelStore.clear() }
        }
    }

    @Test fun deletingOnePublishedSourceKeepsIndependentlyTypedIdenticalInput() {
        val app = isolatedApp()
        val vm = attach(app, null, ResponsesTransport { error("Local generation opened a transport") })
        val thread = vm.state.value.current.id
        val store = requireNotNull(vm.threadStore)
        val text = "same words"
        repeat(2) { n ->
            screen.runOnIdle { vm.setDraft(text); vm.send("Local fixture", mapOf("speed" to "Fast")) }
            screen.waitUntil(15_000) {
                shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(200))
                vm.state.value.current.messages.size == (n + 1) * 2 && !vm.state.value.isGenerating
            }
        }
        val first = vm.state.value.current.messages[0]
        val firstReply = vm.state.value.current.messages[1]
        val second = vm.state.value.current.messages[2]
        assertNotEquals(first.sourceId, second.sourceId)
        screen.runOnIdle { check(vm.forkMessage(vm.state.value.current.messages.last().id)) }
        val branch = vm.state.value.current
        screen.waitUntil(15_000) {
            shadowOf(Looper.getMainLooper()).idle()
            store.load().history.any { it.id == branch.id }
        }
        screen.runOnIdle { vm.openConversation(thread) }
        val window = TurnWindow.Before(Long.MAX_VALUE)
        val before = runBlocking { store.timelinePage(thread, null, window, app.resources, ZoneOffset.UTC) }
        val client = HistoryClient(ThreadChatStore(store.root))
        runBlocking {
            client.open(thread)!!.use { frozen ->
                assertEquals(first.chatTurnId(), frozen.next(1).turns.single().turn.id)
                screen.runOnIdle { vm.deleteChatMessage(first.id) }
                screen.waitUntil(15_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    store.load().history.single { it.id == thread }.messages.size == 2
                }
                val after = store.timelinePage(thread, before, window, app.resources, ZoneOffset.UTC)
                assertEquals(before.cards.map { it.turn }, after.cards.map { it.turn })
                assertEquals("Deleted", after.cards[0].labels.heading)
                assertEquals(text, after.cards[1].labels.heading)

                frozen.rewind()
                val retired = frozen.next(1).turns.single()
                assertEquals(setOf(first.sourceId, firstReply.sourceId), retired.deletedSources.map { it.sourceId }.toSet())
                val marker = retired.deletedSources.single { it.sourceId == first.sourceId }
                assertEquals("source:" + first.sourceId, marker.creation.id)
                assertEquals(first.sourceCreatedAt, marker.creation.observedAtMs)
                assertNull(marker.deletion)
                assertTrue(after.cards.first().labels.lines.any { it.id == marker.creation.id })
                val live = frozen.next(1).turns.single()
                assertEquals(second.chatTurnId(), live.turn.id)
                assertTrue(live.deletedSources.isEmpty())
                assertTrue(live.selected.any { it.sourceId == second.sourceId })
                val saved = client.selectedMessages(thread)!!
                assertTrue(second.sourceId to text in saved)
                assertFalse(saved.any { it.first == first.sourceId })

                // Both same-text turns were copied. Even the counterpart of the deleted turn
                // remains readable under its own IDs, in its original ordinal position.
                val copies = store.timelinePage(branch.id, null, window, app.resources, ZoneOffset.UTC)
                client.open(branch.id)!!.use { local ->
                    for ((index, pair) in branch.messages.chunked(2).withIndex()) {
                        val page = local.next(1)
                        val turn = page.turns.single()
                        assertEquals((index + 1).toLong(), page.nextAfter)
                        assertEquals(copies.cards[index].turn.id, turn.turn.id)
                        assertEquals(text, copies.cards[index].labels.heading)
                        assertEquals(pair.map { it.sourceId }, turn.copiedSourceIds)
                        assertTrue(turn.copiedSourceIds.none { it == first.sourceId || it == second.sourceId })
                        assertTrue(turn.deletedSources.isEmpty())
                    }
                    assertNull(local.next(1).nextAfter)
                }
                assertEquals(branch.messages.map { it.sourceId to it.text }, client.selectedMessages(branch.id))
            }
        }
        store.database(thread).use { db ->
            val facts = db.query("SELECT eid,observed,data FROM evt WHERE eid IN (?,?) ORDER BY seq",
                "source:" + first.sourceId,"delete:" + first.sourceId).use { rows ->
                buildList { while (rows.moveToNext()) add(Triple(rows.getString(0),rows.getLong(1),rows.getString(2))) }
            }
            assertEquals(2,facts.size)
            assertEquals(first.sourceCreatedAt,facts[0].second)
            assertTrue(org.json.JSONObject(facts[0].third).getBoolean("deleted"))
            assertEquals("delete:" + first.sourceId,facts[1].first)
        }
        screen.runOnIdle { owner.viewModelStore.clear() }
    }

    private fun simulatedReplies(reply: () -> String) = ResponsesTransport { url ->
        val text = reply()
        object : HttpURLConnection(url) {
            override fun connect() = Unit
            override fun disconnect() = Unit
            override fun usingProxy() = false
            override fun getOutputStream() = ByteArrayOutputStream()
            override fun getResponseCode() = 200
            override fun getContentType() = "text/event-stream"
            override fun getInputStream() = frames(text, true).byteInputStream()
        }
    }

    @Test fun chatForkOwnsItsCopyAfterTheSourceVersionAndThreadAreDeleted() {
        val app = isolatedApp()
        val requests = AtomicInteger()
        val transport = simulatedReplies {
            check(requests.incrementAndGet() == 1) { "Reading a fork issued another request" }
            "recorded response"
        }
        var vm = attach(app, null, transport)
        val original = vm.state.value.current.id
        val text = "copied fixture passage"
        val replacement = "replacement in original only"
        fun await(condition: () -> Boolean) = screen.waitUntil(20_000) {
            shadowOf(Looper.getMainLooper()).idle()
            condition()
        }
        fun bubble(id: String, label: Int) {
            screen.onNodeWithTag("message-timeline").performScrollToKey(id)
            screen.onNode(hasContentDescription(app.getString(label)) and hasAnyAncestor(hasTestTag("message-turn-" + id)))
                .performScrollTo().assertIsEnabled().performClick()
        }
        fun activate(label: Int) {
            screen.onNode(hasText(app.getString(label)) and hasClickAction())
                .performScrollTo().assertIsDisplayed().assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
        }
        fun reopen() {
            screen.runOnIdle { owner.viewModelStore.clear() }
            vm = attach(app, null, transport)
        }

        var oldSource: HistoryClient.Timeline? = null
        try {
            val route = ProviderModel("fixture-model", "Fixture text")
            screen.runOnIdle {
                vm.providers.save(Provider("fixture-provider", Mode.Chat, "Fixture", ChatProtocol.ResponsesHttp.label,
                    "https://fixture.invalid/v1", listOf(route)), "fixture-key", route.id)
            }
            screen.onNodeWithContentDescription("消息输入框").performClick().performTextReplacement(text)
            screen.onNodeWithContentDescription("发送消息").performClick()
            await { vm.state.value.current.messages.lastOrNull()?.text == "recorded response" && !vm.state.value.isGenerating }
            val (source, reply) = vm.state.value.current.messages
            val store = requireNotNull(vm.threadStore)
            val window = TurnWindow.Before(Long.MAX_VALUE)
            val frozen = runBlocking { store.timelinePage(original, null, window, app.resources, ZoneOffset.UTC) }
            val sourceClient = HistoryClient(ThreadChatStore(store.root))
            val old = runBlocking { requireNotNull(sourceClient.open(original)) }
            oldSource = old
            val published = runBlocking { old.next(1).turns.single() }
            assertEquals(frozen.cards.single().turn, published.turn.event)
            assertTrue(published.deletedSources.isEmpty())
            assertTrue(published.copiedSourceIds.isEmpty())
            assertEquals(listOf(source.sourceId, reply.sourceId), published.selected.map { it.sourceId })
            assertEquals(text, frozen.cards.single().labels.heading)
            bubble(reply.id, R.string.turn_more_reply)
            activate(R.string.turn_fork)
            val fork = screen.runOnIdle { vm.state.value.current }
            assertNotEquals(original, fork.id)
            val (copy, copiedReply) = fork.messages
            assertEquals(text, copy.text)
            assertNotEquals(source.sourceId, copy.sourceId)
            assertNotEquals(reply.sourceId, copiedReply.sourceId)
            assertEquals(copy.sourceId, copiedReply.promptSourceId)
            assertEquals(text, copiedReply.prompt)
            await { store.load().history.any { it.id == fork.id && it.messages.size == 2 } }
            fun inspectForkTimeline(stage: String) {
                screen.openConversationTimeline()
                val tag = "preview-card:turn:" + copy.id
                await { screen.onAllNodesWithTag(tag, true).fetchSemanticsNodes().size == 1 }
                val card = hasAnyAncestor(hasTestTag(tag))
                screen.onNode(card and hasText(text), true).assertIsDisplayed()
                screen.onNode(card and hasText(app.getString(R.string.chat_fork_local_copy)), true).assertIsDisplayed()
                screen.onNodeWithTag("preview-toggle:turn:" + copy.id, true).performClick()
                screen.onNode(card and hasText("recorded response"), true).assertIsDisplayed()
                val branchStore = requireNotNull(vm.threadStore)
                val projected = runBlocking { branchStore.timelinePage(fork.id, null, window, app.resources, ZoneOffset.UTC) }
                assertEquals(stage, 0L, projected.at)
                val only = projected.cards.single()
                val client = HistoryClient(ThreadChatStore(branchStore.root))
                runBlocking {
                    client.open(fork.id)!!.use { snapshot ->
                        val page = snapshot.next(1)
                        val local = page.turns.single()
                        assertEquals(stage, only.turn.id, local.turn.id)
                        assertEquals(stage, projected.nextAfter, page.nextAfter)
                        assertNull(stage, snapshot.next(1).nextAfter)
                        assertNull(stage, local.turn.event)
                        assertNull(stage, local.selectedGeneration)
                        assertTrue(stage, local.requests.isEmpty() && local.deletedSources.isEmpty())
                        val ids = listOf(copy.sourceId, copiedReply.sourceId)
                        assertEquals(stage, ids, local.copiedSourceIds)
                        assertEquals(stage, ids, local.selected.map { it.sourceId })
                        assertEquals(stage, "source:" + local.selected.last().sourceId, only.recordedGeneration)
                        val saved = requireNotNull(client.chat(fork.id))
                        assertEquals(stage, fork.id, saved.id)
                        assertEquals(stage, listOf(copy, copiedReply), saved.messages)
                        assertEquals(stage, saved.messages.first().sourceId, saved.messages.last().promptSourceId)
                    }
                }
                assertNull(stage, only.start)
                assertNull(stage, only.end)
                assertNull(stage, only.outcome)
                assertEquals(stage, 1, only.labels.lines.size)
                branchStore.database(fork.id).use { db ->
                    assertEquals(stage, 0, db.query("SELECT COUNT(*) FROM evt").use { it.moveToFirst(); it.getInt(0) })
                }
                screen.runOnUiThread { screen.activity.onBackPressedDispatcher.onBackPressed() }
                screen.onNodeWithTag("message-timeline").assertIsDisplayed()
            }
            inspectForkTimeline("just forked")

            screen.runOnIdle {
                vm.openConversation(original)
                check(vm.editMessage(source.id, replacement))
            }
            bubble(source.id, R.string.turn_previous)
            assertEquals(source.sourceId, screen.runOnIdle { vm.state.value.current.messages.first().sourceId })
            screen.onNode(hasTestTag("message-user-bubble") and hasAnyAncestor(hasTestTag("message-turn-" + source.id)))
                .performScrollTo().performTouchInput { longClick() }
            activate(R.string.turn_delete_version)
            screen.onNode(hasText(app.getString(R.string.drawer_delete)) and hasClickAction()).assertIsDisplayed().performClick()
            await { store.load().history.single { it.id == original }.messages.first().text == replacement &&
                vm.state.value.current.versions[source.id] == null }
            reopen()
            val disk = requireNotNull(vm.threadStore)
            val after = runBlocking { disk.timelinePage(original, frozen, window, app.resources, ZoneOffset.UTC) }
            runBlocking {
                old.rewind()
                val retired = old.next(1).turns.single()
                assertEquals(published.selected, retired.selected)
                val marker = retired.deletedSources.single()
                assertEquals(source.sourceId, marker.sourceId)
                assertEquals("source:" + source.sourceId, marker.creation.id)
                assertEquals(source.sourceCreatedAt, marker.creation.observedAtMs)
                assertNull(marker.deletion)
                assertTrue(after.cards.single().labels.lines.any { it.id == marker.creation.id })
                assertFalse(after.cards.single().labels.lines.any { it.id == "delete:" + source.sourceId })
                val freshAndroid = disk.timelinePage(original, null, window, app.resources, ZoneOffset.UTC)
                sourceClient.open(original)!!.use { fresh ->
                    val current = fresh.next(1).turns.single()
                    val tombstone = current.deletedSources.single()
                    assertEquals(marker.creation, tombstone.creation)
                    val deleted = requireNotNull(tombstone.deletion)
                    assertEquals(FactKind.VERSION_DELETED, deleted.kind)
                    assertEquals(tombstone.creation.id, deleted.parent)
                    assertEquals(source.sourceId, deleted.subject)
                    assertTrue(deleted.seq > old.watermark && deleted.seq <= fresh.watermark)
                    assertTrue(freshAndroid.cards.single().labels.lines.any { it.id == deleted.id })
                }
                val live = requireNotNull(sourceClient.chat(original))
                assertEquals(replacement, live.messages.first().text)
                assertFalse(live.allStoredMessages().any { it.sourceId == source.sourceId || it.text == text || it.prompt == text })
            }
            assertFalse(after.toString().contains(text))
            assertTrue(after.cards.single().labels.lines.any { "source:" + source.sourceId + " (deleted)" in it.body })
            assertFalse(writeConversation(disk.load().history.single { it.id == original }).toString().contains(text))

            val directory = File(app.cacheDir, "fork-backup-" + newId()).apply { check(mkdir()) }
            val snapshot = screen.runOnIdle { vm.backupSnapshot() }
            val archive = runBlocking { vm.backups.export(directory, snapshot) }
            ZipFile(archive).use { zip ->
                val payload = zip.getInputStream(zip.getEntry("workspace.json")).bufferedReader().use { it.readText() }
                val history = JSONObject(payload).getJSONArray("history")
                val byThread = (0 until history.length()).map(history::getJSONObject).associateBy { it.getString("id") }
                assertFalse(byThread.getValue(original).toString().contains(text))
                assertTrue(byThread.getValue(fork.id).toString().contains(text))
            }

            fun assertForkDisplayed() {
                screen.runOnIdle { vm.openConversation(fork.id) }
                val (savedCopy, savedReply) = vm.state.value.current.messages
                assertEquals(copy.sourceId, savedCopy.sourceId)
                assertEquals(copiedReply.sourceId, savedReply.sourceId)
                assertEquals(copy.sourceId, savedReply.promptSourceId)
                assertEquals(text, savedReply.prompt)
                screen.onNodeWithTag("message-timeline").performScrollToKey(savedCopy.id)
                screen.onNode(hasText(text) and hasAnyAncestor(hasTestTag("message-turn-" + savedCopy.id)),
                    useUnmergedTree = true).assertIsDisplayed()
            }
            assertForkDisplayed()
            inspectForkTimeline("reopened after source redaction")
            screen.runOnIdle { vm.deleteConversation(original) }
            await { disk.load().history.map { it.id } == listOf(fork.id) }
            reopen()
            assertForkDisplayed()
            inspectForkTimeline("reopened after source thread deletion")
            runBlocking {
                assertNull(sourceClient.chat(original))
                old.rewind()
                assertTrue(old.next(1).turns.isEmpty())
            }
            assertEquals(1, requests.get())
        } finally {
            oldSource?.close()
            screen.runOnIdle { owner.viewModelStore.clear() }
        }
    }

    @Test fun sendingFromAForkKeepsItsCopiedTurnsAndFrozenPageCursor() {
        val app = isolatedApp()
        val requests = AtomicInteger()
        val vm = attach(app, null, simulatedReplies { "fixture reply " + requests.incrementAndGet() })
        val store = requireNotNull(vm.threadStore)
        fun send(text: String, expected: Int) {
            screen.onNodeWithContentDescription("消息输入框").performClick().performTextReplacement(text)
            screen.onNodeWithContentDescription("发送消息").performClick()
            screen.waitUntil(20_000) {
                shadowOf(Looper.getMainLooper()).idle()
                vm.state.value.current.messages.lastOrNull()?.text == "fixture reply " + expected && !vm.state.value.isGenerating
            }
        }
        try {
            val route = ProviderModel("fixture-model", "Fixture text")
            screen.runOnIdle {
                vm.providers.save(Provider("fixture-provider", Mode.Chat, "Fixture", ChatProtocol.ResponsesHttp.label,
                    "https://fixture.invalid/v1", listOf(route)), "fixture-key", route.id)
            }
            send("first copied question", 1)
            send("second copied question", 2)
            screen.runOnIdle { check(vm.forkMessage(vm.state.value.current.messages.last().id)) }
            val fork = vm.state.value.current
            screen.waitUntil(20_000) {
                shadowOf(Looper.getMainLooper()).idle()
                store.load().history.any { it.id == fork.id }
            }
            fun page(at: Long?, before: Long = Long.MAX_VALUE, limit: Int = 1) = runBlocking {
                store.page(fork.id, at, before, app.resources, ZoneOffset.UTC, limit)
            }
            val frozen = page(null)
            val second = frozen.cards.single()
            assertEquals(2L, second.turn.number)
            assertEquals("second copied question", second.labels.heading)
            assertEquals(0L, frozen.at)
            send("branch input", 3)
            val first = page(frozen.at, requireNotNull(frozen.nextBefore)).cards.single()
            assertEquals("first copied question", first.labels.heading)
            assertEquals(first.turn.id, frozen.first)
            assertEquals(second.turn.id, page(frozen.at).cards.single().turn.id)
            val live = page(null, limit = 3)
            assertEquals(listOf(1L, 2L, 3L), live.cards.map { it.turn.number })
            assertEquals(listOf(first.turn.id, second.turn.id), live.cards.take(2).map { it.turn.id })
            assertEquals("branch input", live.cards.last().labels.heading)
            assertEquals(Outcome.COMPLETED, live.cards.last().outcome)
            val client = HistoryClient(ThreadChatStore(store.root))
            runBlocking {
                client.open(fork.id)!!.use { snapshot ->
                    for ((index, card) in live.cards.withIndex()) {
                        val page = snapshot.next(1)
                        val row = page.turns.single()
                        assertEquals(card.turn.id, row.turn.id)
                        assertEquals(card.turn.takeIf { it.seq > 0 }, row.turn.event)
                        assertEquals(card.turn.number, page.nextAfter)
                        val copies = fork.messages.drop(2 * index).take(2).map { it.sourceId }
                        assertEquals(copies, row.copiedSourceIds)
                        assertEquals(if (index == 2) 1 else 0, row.requests.size)
                    }
                    assertNull(snapshot.next(1).nextAfter)
                }
            }
            for ((i, card) in live.cards.take(2).withIndex()) {
                assertEquals(listOf("fixture reply " + (i + 1)), card.labels.lines.map { it.body })
                assertNull(card.start)
                assertNull(card.end)
                assertNull(card.outcome)
            }
            store.database(fork.id).use { db ->
                val refs = db.query("SELECT source FROM chat_input_ref").use { rows ->
                    buildSet { while (rows.moveToNext()) add(rows.getString(0)) }
                }
                assertTrue(refs.containsAll(fork.messages.map { it.sourceId }))
                val recorded = db.query("SELECT count(*) FROM evt WHERE kind='REQUEST'").use { it.moveToFirst(); it.getInt(0) }
                assertEquals(1, recorded)
            }
            assertEquals(3, requests.get())
        } finally {
            screen.runOnIdle { owner.viewModelStore.clear() }
        }
    }

    @Test fun normalComposerAndTimelineReadTheSameDurableRevisions() {
        val app = isolatedApp()
        val requests = AtomicInteger()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val transport = ResponsesTransport { url ->
            val run = requests.incrementAndGet()
            object : HttpURLConnection(url) {
                override fun connect() = Unit
                override fun disconnect() { if (run == 3) release.countDown() }
                override fun usingProxy() = false
                override fun getOutputStream() = ByteArrayOutputStream()
                override fun getResponseCode(): Int {
                    if (run == 3) { started.countDown(); check(release.await(20, TimeUnit.SECONDS)) }
                    return 200
                }
                override fun getContentType() = "text/event-stream"
                override fun getInputStream(): InputStream = frames("answer-" + run, true).byteInputStream()
            }
        }
        var vm = attach(app, null, transport)
        val route = ProviderModel("fixture-model", "Fixture text")
        screen.runOnIdle {
            vm.providers.save(Provider("fixture-provider", Mode.Chat, "Fixture", ChatProtocol.ResponsesHttp.label,
                "https://fixture.invalid/v1", listOf(route)), "fixture-key", route.id)
        }
        fun idleUntil(condition: () -> Boolean) = screen.waitUntil(20_000) {
            shadowOf(Looper.getMainLooper()).idle()
            condition()
        }
        fun send(text: String) {
            screen.onNodeWithContentDescription("消息输入框").performClick().performTextReplacement(text)
            screen.onNodeWithContentDescription("发送消息").performClick()
        }
        val store = requireNotNull(vm.threadStore)
        val thread = vm.state.value.current.id
        val secret = "removed-revision-only"
        try {
            send("kept input")
            idleUntil { vm.state.value.current.messages.lastOrNull()?.text == "answer-1" && !vm.state.value.isGenerating }
            val input = vm.state.value.current.messages.first()
            val answer = vm.state.value.current.messages.last()
            screen.runOnIdle { vm.regenerate(answer.id) }
            idleUntil { vm.state.value.current.messages.lastOrNull()?.text == "answer-2" && !vm.state.value.isGenerating }
            screen.runOnIdle {
                vm.chooseMessageVersion(answer.id, 0)
                check(vm.editMessage(input.id, "unpublished edit"))
                vm.deleteChatVersion(input.id)
                check(vm.editMessage(input.id, secret))
                vm.regenerate(answer.id)
            }
            idleUntil { started.count == 0L }
            val sentSource = vm.state.value.current.messages.first().sourceId
            val killed = File(app.cacheDir, "cold-" + newId()).apply { check(mkdir()) }
            val original = File(store.root, sharedStoreFolder)
            val copy = File(killed, sharedStoreFolder).apply { check(mkdir()) }
            check(File(original, "files").copyRecursively(File(copy, "files")))
            android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(File(original, "threads.sqlite"), null).use {
                it.execSQL("VACUUM INTO ?", arrayOf(File(copy, "threads.sqlite").absolutePath))
            }
            val restart = ThreadChatStore(killed, "different-fixture-process")
            repeat(2) {
                val disk = restart.load().history.single()
                assertEquals(secret, disk.messages.first().text)
                val card = runBlocking { restart.page(thread, null, Long.MAX_VALUE, app.resources, ZoneOffset.UTC) }.cards.single()
                assertEquals(Outcome.INTERRUPTED,card.outcome)
                assertEquals(Origin.RECOVERY,card.terminalOrigin)
                assertNull(card.end)
            }
            assertEquals(3, requests.get())
            val frozen = runBlocking { store.page(thread, null, Long.MAX_VALUE, app.resources, ZoneOffset.UTC) }
            assertEquals(1, frozen.cards.size)
            screen.runOnIdle {
                vm.stop()
                vm.deleteChatVersion(input.id)
                vm.chooseMessageVersion(answer.id, 0)
                vm.setDraft("saved draft")
                vm.addAttachment(Attachment("file", "test.txt", uri="content://fixture/test"))
            }
            idleUntil {
                val disk = store.load()
                disk.drafts[thread]?.attachments?.size == 1 && disk.history.single().messages.first().sourceId == input.sourceId
            }
            val oldPage = runBlocking { store.page(thread, frozen.at, Long.MAX_VALUE, app.resources, ZoneOffset.UTC) }
            val current = runBlocking { store.page(thread, null, Long.MAX_VALUE, app.resources, ZoneOffset.UTC) }
            assertFalse(oldPage.toString().contains(secret))
            assertFalse(current.toString().contains(secret))
            assertTrue(oldPage.cards.single().labels.lines.any { it.body.contains("source:" + sentSource + " (deleted)") })
            store.database(thread).use { db ->
                fun count(sql: String, vararg args: Any) = db.query(sql,*args).use { check(it.moveToFirst()); it.getInt(0) }
                assertEquals(1,count("SELECT count(*) FROM chat_source WHERE source=? AND deleted=1",sentSource))
                assertEquals(1,count("SELECT count(*) FROM evt WHERE eid=?", "delete:" + sentSource))
                assertTrue(count("SELECT count(*) FROM chat_input_ref WHERE source=?",sentSource)>0)
                assertEquals(0,count("SELECT count(*) FROM saved_part WHERE owner=?", "body:" + sentSource))
                assertEquals(3,count("SELECT count(*) FROM evt WHERE kind='REQUEST'"))
                assertEquals(1,count("SELECT count(*) FROM evt WHERE kind='ENTITY_END' AND data LIKE '%CANCELLED%'"))
            }
            screen.runOnIdle { vm.newConversation() }
            val other = vm.state.value.current.id
            send("kept input")
            idleUntil { vm.state.value.current.messages.lastOrNull()?.text == "answer-4" && !vm.state.value.isGenerating }
            idleUntil { store.load().history.size == 2 && store.load().history.first { it.id == other }.messages.last().text == "answer-4" }
            val saved = store.load()
            assertFalse(encodeWorkspace(saved).toString().contains(secret))
            val archiveDir = File(app.cacheDir,"archive-" + newId()).apply { mkdirs() }
            val archive = runBlocking { ChatArchive.export(archiveDir,saved,{ "sample".byteInputStream() },{ _,_ -> error("unexpected image") }) }
            ZipFile(archive).use { zip -> zip.entries().asSequence().forEach { e ->
                assertFalse(zip.getInputStream(e).bufferedReader().use { it.readText() }.contains(secret))
            } }
            screen.runOnIdle { owner.viewModelStore.clear() }
            vm = attach(app, null, transport)
            screen.runOnIdle { vm.openConversation(thread) }
            assertEquals("answer-1",vm.state.value.current.messages.last().text)
            assertEquals("saved draft",vm.state.value.draft.text)
            assertEquals("content://fixture/test",vm.state.value.draft.attachments.single().uri)
            screen.openConversationTimeline()
            val id = current.cards.single().turn.id
            idleUntil { screen.onAllNodesWithTag("preview-card:" + id, true).fetchSemanticsNodes().size == 1 }
            screen.onNodeWithTag("preview-toggle:" + id,true).performClick()
            screen.onNode(hasText("answer-1") and hasAnyAncestor(hasTestTag("preview-card:" + id)), useUnmergedTree = true).assertIsDisplayed()
            assertEquals(4,requests.get())
            assertFalse(File(app.filesDir,"conversation-history-v1.json").exists())
        } finally {
            release.countDown()
            screen.runOnIdle { owner.viewModelStore.clear() }
        }
    }
}
