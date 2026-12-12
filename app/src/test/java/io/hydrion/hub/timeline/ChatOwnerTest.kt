package io.hydrion.hub.timeline

import android.os.Looper
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import io.hydrion.hub.R
import io.hydrion.hub.model.*
import io.hydrion.hub.ui.openConversationTimeline
import io.hydrion.hub.ui.composer.QuestionPeer
import io.hydrion.hub.provider.ModelProfile
import io.hydrion.hub.provider.ChatProtocol
import io.hydrion.hub.provider.Provider
import io.hydrion.hub.provider.ProviderModel
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.SequenceInputStream
import java.net.HttpURLConnection
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf

class ChatOwnerTest : PlainChatFixture() {
    private inner class Exchange(val partial: String, val tail: String = "") {
        val waiting = CountDownLatch(1)
        val release = CountDownLatch(1)
        val tailRead = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val disconnected = CountDownLatch(1)
        val requestBodies = CopyOnWriteArrayList<String>()

        private fun part(bytes: String, entered: CountDownLatch, gate: CountDownLatch): InputStream =
            object : ByteArrayInputStream(bytes.encodeToByteArray()) {
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    entered.countDown()
                    check(gate.await(60, TimeUnit.SECONDS)) { "Synthetic response was never released" }
                    if (disconnected.count == 0L) throw IOException("Synthetic connection closed")
                    return super.read(buffer, offset, length)
                }
            }

        fun body(): InputStream {
            val prefix = frames(partial, false).byteInputStream()
            val ending = frames(partial + tail, true).removePrefix(frames(partial + tail, false))
            if (tail.isEmpty()) return SequenceInputStream(prefix, part(ending, waiting, release))
            val delta = JSONObject().put("type", "response.output_text.delta").put("item_id", "item-fixture")
                .put("output_index", 0).put("delta", tail)
            return SequenceInputStream(prefix, SequenceInputStream(part("data: $delta\n\n", waiting, release),
                part(ending, tailRead, finish)))
        }
    }

    private fun transport(exchanges: List<Exchange>, calls: AtomicInteger) = ResponsesTransport { url ->
        val exchange = exchanges[calls.getAndIncrement()]
        object : HttpURLConnection(url) {
            override fun connect() = Unit
            override fun usingProxy() = false
            override fun disconnect() {
                exchange.disconnected.countDown()
                exchange.release.countDown()
                exchange.finish.countDown()
            }
            override fun getOutputStream() = object : ByteArrayOutputStream() {
                override fun close() {
                    super.close()
                    exchange.requestBodies += toByteArray().decodeToString()
                }
            }
            override fun getResponseCode() = 200
            override fun getContentType() = "text/event-stream"
            override fun getInputStream() = exchange.body()
        }
    }

    private data class Terminal(val id: String, val seq: Long, val origin: Origin, val outcome: Outcome)

    private fun ends(store: ThreadChatStore, thread: String, source: String): List<Terminal> =
        store.database(thread).use { db ->
            db.query("SELECT eid,seq,origin,data,parent FROM evt WHERE kind='ENTITY_END' AND parent=gen AND gen=?", "source:$source").use { rows ->
                buildList {
                    while (rows.moveToNext()) {
                        assertEquals("source:$source", rows.getString(4))
                        add(Terminal(rows.getString(0), rows.getLong(1), Origin.valueOf(rows.getString(2)),
                            Outcome.valueOf(JSONObject(rows.getString(3)).getString("outcome"))))
                    }
                }
            }
        }

    private fun read(store: ThreadChatStore, thread: String, source: String): Message =
        store.database(thread).use { it.readChat(thread).first.messages.single { row -> row.sourceId == source } }

    @OptIn(ExperimentalTestApi::class)
    private fun until(label: String, condition: () -> Boolean) = screen.waitUntil(label, 20_000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }

    private fun send(vm: HubViewModel, prompt: String, exchange: Exchange): Message {
        screen.onNodeWithContentDescription("消息输入框").performClick().performTextReplacement(prompt)
        screen.onNodeWithContentDescription("发送消息").assertIsEnabled().performClick()
        until("Partial HTTP response for $prompt") {
            exchange.waiting.count == 0L && vm.state.value.current.messages.lastOrNull()?.text == exchange.partial
        }
        val reply = vm.state.value.current.messages.last()
        val thread = vm.state.value.current.id
        val store = requireNotNull(vm.threadStore)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        until("Partial body checkpoint for $prompt") { read(store, thread, reply.sourceId).let { it.status.isActive && it.text == exchange.partial } }
        store.database(thread).use { db ->
            db.query("""SELECT w.gen FROM evt r LEFT JOIN evt w ON w.parent=r.eid AND w.kind='REQUEST_WRITTEN'
                WHERE r.kind='REQUEST' AND r.gen=?""", "source:" + reply.sourceId).use {
                assertTrue(it.moveToFirst())
                assertEquals("source:" + reply.sourceId, it.getString(0))
                assertFalse(it.moveToNext())
            }
        }
        assertTrue(ends(store, thread, reply.sourceId).isEmpty())
        return reply
    }

    @Test fun prewritePeer() {
        val app = isolatedApp()
        val peerOwner = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }
        val arrived = List(2) { CompletableDeferred<Unit>() }
        val allowHttp = List(2) { CompletableDeferred<Unit>() }
        val attempts = AtomicInteger()
        val connections = AtomicInteger()
        val exchange = Exchange("Recorded prefix")
        val wire = transport(listOf(exchange), connections)
        val stream: ChatStream = { protocol, prepared, reply ->
            check(protocol == ChatProtocol.ResponsesHttp)
            flow {
                val n = attempts.getAndIncrement()
                arrived[n].complete(Unit)
                allowHttp[n].await()
                emitAll(wire.stream(prepared, reply))
            }
        }
        val a = attach(app, null, stream)
        val store = requireNotNull(a.threadStore)
        val thread = a.state.value.current.id
        fun sendPrompt(text: String) {
            screen.onNodeWithContentDescription("消息输入框").performClick().performTextReplacement(text)
            screen.onNodeWithContentDescription("发送消息").assertIsEnabled().performClick()
        }
        fun assertUndispatched(id: String, source: String) {
            store.database(id).use { db ->
                db.query("SELECT kind FROM evt WHERE gen=? AND kind IN ('GENERATION','REQUEST','REQUEST_WRITTEN','ENTITY_END')",
                    "source:$source").use { assertFalse("No request or ending for an unstarted transport", it.moveToNext()) }
            }
        }
        try {
            val model = ProviderModel("owner", "Fixture")
            val provider = Provider("fixture", Mode.Chat, "Local fixture", ChatProtocol.ResponsesHttp.label,
                "https://fixture.invalid/v1", listOf(model))
            screen.runOnIdle { a.providers.save(provider, "fixture-key", model.id) }
            sendPrompt("First owner waits before HTTP")
            until("First generation entered the pre-write gate") { arrived[0].isCompleted }
            val source = a.state.value.current.messages.last().sourceId
            until("First owner has a durable Sending row") {
                hasThread(store, thread) && store.database(thread).use { db ->
                    db.readChat(thread).first.messages.any { it.sourceId == source && it.status == Generation.Sending }
                }
            }
            assertUndispatched(thread, source)

            val b = attach(app, null, peerOwner, stream)
            screen.runOnIdle {
                b.newConversation()
                b.providers.save(provider, "fixture-key", model.id)
                b.setDraft("Independent unsent draft")
            }
            val other = b.state.value.current.id
            assertNotEquals(thread, other)
            until("Second owner's restore and later independent draft reached SQLite") {
                hasThread(store, other) && store.database(other).use { it.readChat(other).second?.text == "Independent unsent draft" }
            }
            assertEquals(Generation.Sending, read(store, thread, source).status)
            assertUndispatched(thread, source)
            assertEquals(0, connections.get())
            allowHttp[0].complete(Unit)
            until("Original HTTP stream published the partial body") {
                exchange.waiting.count == 0L && a.state.value.current.messages.last().text == exchange.partial
            }
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
            until("Original HTTP stream reached the body checkpoint") {
                read(store, thread, source).let { it.status.isActive && it.text == exchange.partial }
            }
            exchange.release.countDown()
            until("Original HTTP completion and terminal event were committed") {
                read(store, thread, source).status == Generation.Completed && ends(store, thread, source).isNotEmpty()
            }
            assertEquals(Outcome.COMPLETED, ends(store, thread, source).single().outcome)

            sendPrompt("Stop before HTTP")
            until("Second generation entered the pre-write gate or reported a send failure") {
                arrived[1].isCompleted || b.errors.value[other] != null ||
                    b.state.value.current.messages.lastOrNull()?.status == Generation.Error
            }
            assertNull("B's normal composer must accept the configured fixture route", b.errors.value[other])
            assertTrue("B must enter the pre-write gate before Stop", arrived[1].isCompleted)
            val pending = b.state.value.current.messages.last()
            assertEquals(Generation.Sending, pending.status)
            val cancelled = pending.sourceId
            screen.onNodeWithContentDescription("停止生成").assertIsEnabled().performClick()
            until("User stop before HTTP is saved") {
                store.database(other).use { db ->
                    db.readChat(other).first.messages.any { it.sourceId == cancelled && it.status == Generation.Stopped }
                }
            }
            allowHttp[1].complete(Unit)
            assertUndispatched(other, cancelled)
            assertEquals(1, connections.get())
        } finally {
            screen.runOnIdle { owner.viewModelStore.clear(); peerOwner.viewModelStore.clear() }
            allowHttp.forEach { it.complete(Unit) }
            exchange.release.countDown()
        }
    }

    @Test fun orderEnd() = orderRace(delayedEnd = true)

    @Test fun orderSend() = orderRace(delayedEnd = false)

    private fun orderRace(delayedEnd: Boolean) {
        val app = isolatedApp()
        val storage = ThreadChatStore(AppRestoreStore.current(app).threads(app.filesDir))
        fun seed(name: String, at: Long) = Conversation(title = name, updatedAt = at,
            messages = listOf(Message(role = Role.User, text = "$name seed")))
        val c = seed("Thread C", 3)
        val b = seed("Thread B", 2)
        val a = seed("Thread A", 1)
        val initial = SavedWorkspace(history = listOf(c, b, a))
        check(storage.write(HistoryChanges().full(initial)))
        val windows = listOf(owner, object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() })
        val aReply = Exchange("Reply from A")
        val bReply = Exchange("B partial", if (delayedEnd) " and B final text" else "")
        val cReply = Exchange("Reply from C")
        val calls = AtomicInteger()
        val exchanges = if (delayedEnd) listOf(bReply, cReply, aReply) else listOf(aReply, bReply)
        val wire = transport(exchanges, calls)
        val stream: ChatStream = { protocol, request, reply ->
            check(protocol == ChatProtocol.ResponsesHttp)
            wire.stream(request, reply)
        }
        val model = ProviderModel("owner", "Fixture")
        val provider = Provider("fixture", Mode.Chat, "Fixture", ChatProtocol.ResponsesHttp.label,
            "https://fixture.invalid/v1", listOf(model))
        fun window(which: Int): HubViewModel = attach(app, null, windows[which], stream)
        fun configure(vm: HubViewModel) = screen.runOnIdle { vm.providers.save(provider, "fixture-key", model.id) }
        fun open(vm: HubViewModel, target: Conversation) {
            screen.runOnIdle { vm.openConversation(target.id) }
            assertEquals(target.id, vm.state.value.current.id)
        }
        fun prompt(target: Conversation) = "Send from ${target.title}"
        fun draft(vm: HubViewModel, target: Conversation) {
            screen.onNodeWithContentDescription("消息输入框").performClick().performTextReplacement(prompt(target))
            until("Persisted unsent draft for ${target.title}") {
                vm.state.value.draft.text == prompt(target) &&
                    storage.database(target.id).use { it.readChat(target.id).second?.text == prompt(target) }
            }
        }
        val saveError = app.getString(R.string.chat_timeline_save_failed)
        fun sendDraft(vm: HubViewModel, target: Conversation, exchange: Exchange): String {
            assertEquals(prompt(target), vm.state.value.draft.text)
            screen.onNodeWithContentDescription("发送消息").assertIsEnabled().performClick()
            until("HTTP body or a send failure for ${target.title}") {
                exchange.waiting.count == 0L && vm.state.value.current.messages.last().text == exchange.partial ||
                    vm.errors.value[target.id] != null || vm.notice.value == saveError ||
                    vm.state.value.current.messages.last().status == Generation.Error
            }
            assertEquals("One actual HTTP body for ${target.title}", 1, exchange.requestBodies.size)
            assertTrue(exchange.requestBodies.single().contains(prompt(target)))
            assertEquals(exchange.partial, vm.state.value.current.messages.last().text)
            val source = vm.state.value.current.messages.last().sourceId
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
            until("Durable partial reply for ${target.title}") {
                read(storage, target.id, source).let { it.text == exchange.partial && it.status.isActive }
            }
            assertTrue(ends(storage, target.id, source).isEmpty())
            return source
        }
        fun complete(vm: HubViewModel, target: Conversation, exchange: Exchange, source: String) {
            exchange.release.countDown()
            exchange.finish.countDown()
            until("Window observed ${target.title} completion") {
                vm.state.value.history.single { it.id == target.id }.messages.last().status == Generation.Completed
            }
            until("Saved completion or save failure for ${target.title}") {
                ends(storage, target.id, source).isNotEmpty() || vm.notice.value == saveError
            }
            assertEquals("Durable completion for ${target.title}", Generation.Completed, read(storage, target.id, source).status)
            assertEquals(Outcome.COMPLETED, ends(storage, target.id, source).single().outcome)
        }
        fun order(vararg chats: Conversation) = assertEquals(chats.map { it.id }, storage.load().history.map { it.id })
        val expected = linkedMapOf<Conversation, Pair<String, Exchange>>()
        try {
            val first = window(0)
            configure(first)
            open(first, b)
            draft(first, b)
            order(c, b, a)
            if (delayedEnd) {
                expected[b] = sendDraft(first, b, bReply) to bReply
                open(first, c)
                draft(first, c)
                val cSource = sendDraft(first, c, cReply)
                complete(first, c, cReply, cSource)
                expected[c] = cSource to cReply
                order(c, b, a)
            }
            val second = window(1)
            configure(second)
            open(second, a)
            draft(second, a)
            val aSource = sendDraft(second, a, aReply)
            complete(second, a, aReply, aSource)
            expected[a] = aSource to aReply
            order(a, c, b)

            if (delayedEnd) {
                val source = expected.getValue(b).first
                bReply.release.countDown()
                until("First window observed B's late text while C is selected") {
                    bReply.tailRead.count == 0L && first.state.value.history.single { it.id == b.id }.messages.last().text ==
                        bReply.partial + bReply.tail
                }
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
                until("B's late text committed before HTTP termination") {
                    read(storage, b.id, source).let { it.status.isActive && it.text == bReply.partial + bReply.tail }
                }
                assertTrue(ends(storage, b.id, source).isEmpty())
                complete(first, b, bReply, source)
            } else {
                assertSame(first, window(0))
                assertEquals(b.id, first.state.value.current.id)
                assertEquals(prompt(b), first.state.value.draft.text)
                val source = sendDraft(first, b, bReply)
                expected[b] = source to bReply
                complete(first, b, bReply, source)
            }
            fun verify(disk: ThreadChatStore) {
                val saved = disk.load()
                assertEquals(listOf(b.id, a.id, c.id), saved.history.map { it.id })
                for (t in listOf(a, b, c)) {
                    val row = saved.history.single { it.id == t.id }
                    val generated = expected[t]
                    val expectedTexts = if (generated == null) listOf(t.messages.single().text) else {
                        val (source, exchange) = generated
                        assertEquals(source, row.messages.last().sourceId)
                        assertEquals(Generation.Completed, row.messages.last().status)
                        val ending = ends(disk, t.id, source).single()
                        assertEquals(Origin.CLIENT, ending.origin)
                        assertEquals(Outcome.COMPLETED, ending.outcome)
                        listOf(t.messages.single().text, prompt(t), exchange.partial + exchange.tail)
                    }
                    assertEquals(expectedTexts, row.messages.map { it.text })
                    assertTrue(saved.drafts[t.id]?.text.isNullOrEmpty())
                    disk.database(t.id).use { db ->
                        db.query("SELECT eid,kind,parent,gen FROM evt WHERE kind IN ('REQUEST','REQUEST_WRITTEN','ENTITY_END') ORDER BY seq").use { rows ->
                            if (generated != null) {
                                val gen = "source:" + generated.first
                                var request = ""
                                for ((index, kind) in listOf("REQUEST", "REQUEST_WRITTEN", "ENTITY_END", "ENTITY_END").withIndex()) {
                                    assertTrue(rows.moveToNext())
                                    assertEquals(kind, rows.getString(1))
                                    assertEquals(gen, rows.getString(3))
                                    assertEquals(if (index in 1..2) request else gen, rows.getString(2))
                                    if (kind == "REQUEST") request = rows.getString(0)
                                }
                            }
                            assertFalse(rows.moveToNext())
                        }
                    }
                }
            }
            verify(storage)
            screen.runOnIdle { windows.forEach { it.viewModelStore.clear() } }
            val reopened = attach(app, null, ResponsesTransport { error("Cold reading must not send") })
            verify(requireNotNull(reopened.threadStore))
            screen.runOnIdle { reopened.openConversation(b.id) }
            assertEquals(expected.getValue(b).first, reopened.state.value.current.messages.last().sourceId)
            assertEquals("", reopened.state.value.draft.text)
            assertEquals(exchanges.size, calls.get())
            assertTrue(exchanges.all { it.requestBodies.size == 1 })
        } finally {
            exchanges.forEach { it.release.countDown(); it.finish.countDown() }
            screen.runOnIdle { windows.forEach { it.viewModelStore.clear() } }
        }
    }

    @Test fun peerWrite() = overlappingOwners(deleteFirst = false)

    @Test fun peerDelete() = overlappingOwners(deleteFirst = true)

    private fun deleteInDrawer(title: String) {
        screen.onNodeWithTag("header-drawer-capsule").performTouchInput { click() }
        screen.onNodeWithTag("drawer-conversation-list").performScrollToNode(hasText(title))
        screen.onNode(hasText(title) and hasClickAction() and hasAnyAncestor(hasTestTag("drawer-conversation-list")))
            .performTouchInput { longClick() }
        val delete = hasText(screen.activity.getString(R.string.drawer_delete)) and hasClickAction()
        screen.onNode(delete).performScrollTo().assertIsDisplayed().performSemanticsAction(SemanticsActions.OnClick)
        val confirmation = hasText(screen.activity.getString(R.string.drawer_delete_one, title))
        screen.onNode(confirmation and hasAnyAncestor(isDialog())).assertIsDisplayed()
        screen.onNode(delete and hasAnyAncestor(isDialog() and hasAnyDescendant(confirmation))).assertIsEnabled()
            .performSemanticsAction(SemanticsActions.OnClick)
        screen.onNode(confirmation).assertDoesNotExist()
    }

    private fun hasThread(store: ThreadChatStore, id: String) = store.snapshot(id)?.use { true } == true

    private fun facts(store: ThreadChatStore, id: String) = store.database(id).use { db ->
        db.query("SELECT * FROM evt ORDER BY seq").use { rows ->
            buildList { while (rows.moveToNext()) add(rows.columnNames.indices.map { if (rows.isNull(it)) null else rows.getString(it) }) }
        }
    }

    private fun overlappingOwners(deleteFirst: Boolean) {
        val app = isolatedApp()
        val late = Exchange("A prefix", " then A tail")
        val calls = AtomicInteger()
        val bWaiting = CountDownLatch(1)
        val bFinish = CountDownLatch(1)
        val questions = QuestionPeer { exchange ->
            if (exchange.answer != null) {
                bWaiting.countDown()
                if (!deleteFirst) check(bFinish.await(60, TimeUnit.SECONDS)) { "B continuation was never released" }
            }
            null
        }
        val second = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }
        val vm = attach(app, null, transport(listOf(late), calls))
        val store = requireNotNull(vm.threadStore)
        val a = vm.state.value.current.id
        val model = ProviderModel("fixture", "Fixture", profile = ModelProfile(abilities = setOf("tools"), budget = 3))
        val provider = Provider("fixture", Mode.Chat, "Fixture", ChatProtocol.ResponsesHttp.label,
            "https://questions-a.invalid/v1", listOf(model))
        val aFile = Attachment("a-file", "A note.txt", uri = "content://fixture/a-note", mimeType = "text/plain")
        val bFile = Attachment("b-file", "B note.txt", uri = "content://fixture/b-note", mimeType = "text/plain")
        try {
            screen.runOnIdle { vm.providers.save(provider, "fixture-key", model.id) }
            val title = "Owner A late stream"
            val active = send(vm, title, late)
            screen.runOnIdle { vm.addAttachment(aFile) }
            until("A owns its draft attachment on disk") {
                store.database(a).use { it.readChat(a).second?.attachments == listOf(aFile) }
            }

            val peer = attach(app, null, second) { protocol, request, reply ->
                check(protocol == ChatProtocol.ResponsesHttp)
                questions.transport.stream(request, reply)
            }
            screen.runOnIdle {
                peer.newConversation()
                peer.providers.save(provider, "fixture-key", model.id)
                peer.setManualPanelTool(peer.state.value.current.assistantId, ManualPanelTool.AskUser, true)
            }
            val b = peer.state.value.current.id
            assertNotEquals(a, b)
            screen.onNodeWithContentDescription("消息输入框").performClick().performTextReplacement("Owner B question")
            screen.onNodeWithContentDescription("发送消息").assertIsEnabled().performClick()
            until("B receives its tool proposal") { peer.questions.pending.value.keys.singleOrNull()?.callId == "shared-call" }
            screen.onNode(hasText("Blue") and hasClickAction() and hasAnyAncestor(hasTestTag("ask-form")))
                .performScrollTo().performClick()
            screen.onNodeWithTag("ask-submit").performScrollTo().assertIsEnabled().performClick()
            until("B has written its tool continuation") { bWaiting.count == 0L }
            val bSource = peer.state.value.current.messages.last().sourceId
            fun awaitBEnd() {
                until("B has received and persisted the final response") {
                    peer.state.value.current.messages.last().status == Generation.Completed && ends(store, b, bSource).isNotEmpty()
                }
            }
            if (deleteFirst) awaitBEnd()
            screen.runOnIdle { peer.addAttachment(bFile) }
            until("B's draft attachment is committed before A resumes") {
                store.database(b).use { it.readChat(b).second?.attachments == listOf(bFile) }
            }
            val written = store.database(b).use { db ->
                db.query("""SELECT w.gen,w.data FROM evt r LEFT JOIN evt w ON w.parent=r.eid AND w.kind='REQUEST_WRITTEN'
                    WHERE r.kind='REQUEST' ORDER BY r.seq""").use { rows ->
                    buildList { while (rows.moveToNext()) {
                        assertEquals("source:$bSource", rows.getString(0))
                        add(rows.getString(1))
                    } }
                }
            }
            assertEquals(2, written.size)
            assertEquals(0, JSONObject(written.first()).length())
            val slots = JSONObject(written.last()).getJSONArray("toolResultSlots")
            assertEquals(1, slots.length())
            assertEquals(0, slots.getInt(0))

            val beforeTail = facts(store, b)
            fun finishedB(): Pair<Pair<Conversation, Draft?>, List<List<String?>>> {
                val bEnd = ends(store, b, bSource).single()
                assertEquals(Outcome.COMPLETED, bEnd.outcome)
                assertEquals(Origin.CLIENT, bEnd.origin)
                val originalB = store.database(b).use { it.readChat(b) }
                val bCall = originalB.first.messages.last().toolCalls.single()
                assertEquals(ToolCallState.Completed, bCall.state)
                assertEquals(ToolResultDelivery.Acknowledged, bCall.delivery)
                assertEquals("Blue", JSONObject(requireNotNull(bCall.result)).getJSONObject("answers").getJSONObject("pick").getString("value"))
                val originalFacts = facts(store, b)
                assertEquals(beforeTail, originalFacts.take(beforeTail.size))
                return originalB to originalFacts
            }
            val finishedBeforeDelete = if (deleteFirst) finishedB() else null
            if (deleteFirst) {
                assertEquals(a, peer.state.value.history.single { it.title == title }.id)
                deleteInDrawer(title)
                assertFalse("B must remove A from its live history before the database check", peer.state.value.history.any { it.id == a })
                assertEquals(b, peer.state.value.current.id)
                until("Confirmed deletion is committed before releasing the first owner's stream") { !hasThread(store, a) }
                assertEquals(beforeTail, facts(store, b))
            } else {
                assertTrue(ends(store, b, bSource).isEmpty())
                val pending = read(store, b, bSource)
                assertTrue(pending.status.isActive)
                assertEquals(ToolResultDelivery.Unconfirmed, pending.toolCalls.single().delivery)
            }
            late.release.countDown()
            until("A consumed its real late delta without a terminal frame") {
                late.tailRead.count == 0L && vm.state.value.current.messages.last().text == late.partial + late.tail
            }
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
            if (!deleteFirst) {
                until("A's late body reached SQLite before its ending") {
                    read(store, a, active.sourceId).let { it.status.isActive && it.text == late.partial + late.tail }
                }
                assertTrue("A's checkpoint must preserve B's live generation and receipts", hasThread(store, b))
                assertEquals(beforeTail, facts(store, b))
                assertEquals(ToolResultDelivery.Unconfirmed, read(store, b, bSource).toolCalls.single().delivery)
                bFinish.countDown()
                awaitBEnd()
            }
            val (originalB, originalFacts) = finishedBeforeDelete ?: finishedB()
            fun verifyB(disk: ThreadChatStore) {
                assertTrue("A's stale snapshot must preserve B's published thread", hasThread(disk, b))
                assertEquals(originalFacts, facts(disk, b))
                assertEquals(originalB, disk.database(b).use { it.readChat(b) })
            }
            late.finish.countDown()
            until("A received its terminal frame") { vm.state.value.current.messages.last().status == Generation.Completed }
            // A later independent draft is a writer barrier: its durable publication orders both A updates.
            val marker = screen.runOnIdle {
                vm.newConversation()
                vm.setDraft("A subsequent unsent draft")
                vm.state.value.current.id
            }
            until("A's writer reached the subsequent draft") {
                hasThread(store, marker) && store.database(marker).use { it.readChat(marker).second?.text == "A subsequent unsent draft" }
            }
            fun verify(disk: ThreadChatStore) {
                if (deleteFirst) {
                    assertFalse("Late A must not recreate a deleted thread", hasThread(disk, a))
                    val saved = disk.load()
                    assertFalse(saved.history.any { it.id == a })
                    assertFalse(saved.drafts.containsKey(a))
                    assertTrue(saved.drafts.values.none { aFile in it.attachments })
                } else {
                    assertEquals(late.partial + late.tail, read(disk, a, active.sourceId).text)
                    assertEquals(Outcome.COMPLETED, ends(disk, a, active.sourceId).single().outcome)
                    assertEquals(listOf(aFile), disk.database(a).use { it.readChat(a).second?.attachments })
                }
                verifyB(disk)
                assertEquals(1, calls.get())
                assertEquals(2, questions.sent.size)
            }
            verify(store)
            screen.runOnIdle { owner.viewModelStore.clear(); second.viewModelStore.clear() }
            val reopenCalls = AtomicInteger()
            val reopened = attach(app, null, ResponsesTransport {
                reopenCalls.incrementAndGet()
                error("Reading recorded conversations must not send a request")
            })
            verify(requireNotNull(reopened.threadStore))
            screen.runOnIdle { reopened.openConversation(b) }
            assertEquals(bSource, reopened.state.value.current.messages.last().sourceId)
            assertEquals(listOf(bFile), reopened.state.value.draft.attachments)
            assertEquals(0, reopenCalls.get())
        } finally {
            bFinish.countDown()
            late.release.countDown()
            late.finish.countDown()
            screen.runOnIdle { owner.viewModelStore.clear(); second.viewModelStore.clear() }
        }
    }

    @Test fun ownerClear() {
        val app = isolatedApp()
        val stopped = Exchange("User stopped here")
        val cleared = Exchange("Owner closed here")
        val live = Exchange("Other owner keeps reading")
        val exchanges = listOf(stopped, cleared, live)
        val calls = AtomicInteger()
        val stream = transport(exchanges, calls)
        val peerOwner = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }
        val model = ProviderModel("owner", "Fixture")
        val provider = Provider("fixture", Mode.Chat, "Local fixture", ChatProtocol.ResponsesHttp.label,
            "https://fixture.invalid/v1", listOf(model))
        val vm = attach(app, null, stream)
        val store = requireNotNull(vm.threadStore)
        val thread = vm.state.value.current.id
        try {
            screen.runOnIdle { vm.providers.save(provider, "fixture-key", model.id) }
            val manual = send(vm, "Explicit stop", stopped)
            screen.onNodeWithContentDescription("停止生成").performClick()
            until("Explicit Stop has one durable end") { ends(store, thread, manual.sourceId).isNotEmpty() }
            val manualEnd = ends(store, thread, manual.sourceId).single()
            assertEquals(Origin.CLIENT, manualEnd.origin)
            assertEquals(Outcome.CANCELLED, manualEnd.outcome)
            val active = send(vm, "Owner teardown", cleared)

            val peer = attach(app, null, peerOwner) { protocol, prepared, reply ->
                check(protocol == ChatProtocol.ResponsesHttp)
                stream.stream(prepared, reply)
            }
            val peerStore = requireNotNull(peer.threadStore)
            assertEquals(store.root, peerStore.root)
            assertEquals(store.processId, peerStore.processId)
            screen.runOnIdle {
                peer.newConversation()
                peer.providers.save(provider, "fixture-key", model.id)
            }
            val peerThread = peer.state.value.current.id
            assertNotEquals(thread, peerThread)
            val peerReply = send(peer, "Independent owner", live)

            screen.runOnIdle { owner.viewModelStore.clear() }
            until("Clearing this owner closes its HTTP stream") { cleared.disconnected.count == 0L }
            until("Owner teardown commits an end for its written generation") { ends(store, thread, active.sourceId).isNotEmpty() }
            val ownerEnd = ends(store, thread, active.sourceId).single()
            assertEquals(Origin.CLIENT, ownerEnd.origin)
            assertEquals(Outcome.INTERRUPTED, ownerEnd.outcome)
            assertEquals(listOf(manualEnd), ends(store, thread, manual.sourceId))
            assertTrue(ends(peerStore, peerThread, peerReply.sourceId).isEmpty())
            assertTrue(peer.state.value.current.messages.last().status.isActive)
            assertTrue(read(peerStore, peerThread, peerReply.sourceId).status.isActive)
            assertEquals(1L, live.disconnected.count)

            live.release.countDown()
            until("Unrelated owner finishes from its original response") { ends(peerStore, peerThread, peerReply.sourceId).isNotEmpty() }
            val peerEnd = ends(peerStore, peerThread, peerReply.sourceId).single()
            assertEquals(Origin.CLIENT, peerEnd.origin)
            assertEquals(Outcome.COMPLETED, peerEnd.outcome)
            assertEquals(live.partial, read(peerStore, peerThread, peerReply.sourceId).text)
            screen.runOnIdle { peerOwner.viewModelStore.clear() }

            repeat(2) {
                val reopened = attach(app, null, stream)
                val disk = requireNotNull(reopened.threadStore)
                assertEquals(store.processId, disk.processId)
                screen.runOnIdle { reopened.openConversation(thread) }
                val restored = reopened.state.value.current.messages.single { it.sourceId == active.sourceId }
                assertEquals(cleared.partial, restored.text)
                assertTrue(active.sourceId in reopened.state.value.current.recoveredInterruptedSources)
                assertFalse(manual.sourceId in reopened.state.value.current.recoveredInterruptedSources)
                assertFalse(restored.status.isActive)
                assertEquals(restored.text, read(disk, thread, active.sourceId).text)
                assertFalse(read(disk, thread, active.sourceId).status.isActive)
                assertEquals(listOf(ownerEnd), ends(disk, thread, active.sourceId))
                assertEquals(listOf(manualEnd), ends(disk, thread, manual.sourceId))
                assertEquals(listOf(peerEnd), ends(disk, peerThread, peerReply.sourceId))
                if (it == 1) {
                    screen.openConversationTimeline()
                    val card = hasTestTag("preview-card:turn:" + active.replyTo)
                    val interrupted = hasAnyAncestor(card) and hasText(app.getString(R.string.recorded_interrupted))
                    until("Reopened Timeline displays this interrupted turn") {
                        screen.onAllNodes(interrupted, useUnmergedTree = true).fetchSemanticsNodes().size == 1
                    }
                    screen.onNode(interrupted, useUnmergedTree = true).assertIsDisplayed()
                }
                assertEquals(3, calls.get())
                screen.runOnIdle { owner.viewModelStore.clear() }
            }
        } finally {
            exchanges.forEach { it.release.countDown() }
            screen.runOnIdle { owner.viewModelStore.clear(); peerOwner.viewModelStore.clear() }
        }
    }
}
