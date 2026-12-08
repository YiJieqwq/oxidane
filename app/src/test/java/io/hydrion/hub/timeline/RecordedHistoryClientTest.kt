package io.hydrion.hub.timeline

import android.os.Looper
import androidx.compose.ui.test.*
import io.hydrion.hub.R
import io.hydrion.hub.model.*
import io.hydrion.hub.provider.*
import io.hydrion.hub.timeline.preview.page
import io.hydrion.hub.ui.openConversationTimeline
import io.oxidane.reader.HistoryClient
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf

class RecordedHistoryClientTest : PlainChatFixture() {
    @Test fun readingAnUnpublishedWorkspaceDoesNotCreateIt() = runBlocking {
        val root = File(isolatedApp().filesDir, "never-opened")
        val reader: ChatHistoryReader = ThreadChatStore(root)
        assertEquals(emptyList<String>(), reader.threadIds())
        assertNull(reader.readChat("absent"))
        assertNull(reader.openRecordedThread("absent"))
        assertFalse(root.exists())
    }

    @Test fun androidAndHeadlessReadTheSameHistoryAcrossAnAppend() {
        val app = isolatedApp()
        val sends = AtomicInteger()
        val peer = ResponsesTransport { url ->
            val number = sends.incrementAndGet()
            object : HttpURLConnection(url) {
                override fun connect() = Unit
                override fun usingProxy() = false
                override fun disconnect() = Unit
                override fun getOutputStream() = ByteArrayOutputStream()
                override fun getResponseCode() = 200
                override fun getContentType() = "text/event-stream"
                override fun getInputStream() = frames("Reply $number", true).byteInputStream()
            }
        }
        val vm = attach(app, null, peer)
        val store = requireNotNull(vm.threadStore)
        // A separate reader of the published store, with no editor initialization or synthetic transport.
        val client = HistoryClient(ThreadChatStore(store.root))
        val model = ProviderModel("fixture-model", "Fixture")
        screen.runOnIdle {
            vm.providers.save(Provider("fixture", Mode.Chat, "Fixture", ChatProtocol.ResponsesHttp.label,
                "https://fixture.invalid/v1", listOf(model)), "synthetic", model.id)
            vm.providers.configure(Mode.Chat, RemoteModel("fixture", model.id), emptyMap())
        }
        fun until(check: () -> Boolean) = screen.waitUntil(20_000) {
            shadowOf(Looper.getMainLooper()).idle()
            check()
        }
        fun completed(number: Int) = until {
            val reply = vm.state.value.current.messages.lastOrNull()
            reply?.text == "Reply $number" && reply.status == Generation.Completed &&
                store.pageNow(vm.state.value.current.id).cards.lastOrNull()?.outcome == Outcome.COMPLETED
        }
        fun send(text: String, number: Int) {
            screen.onNodeWithContentDescription("消息输入框").performClick().performTextReplacement(text)
            screen.onNodeWithContentDescription("发送消息").assertIsEnabled().performClick()
            completed(number)
        }
        fun action(id: String, label: Int) {
            screen.onNodeWithTag("message-timeline").performScrollToKey(id)
            screen.onNode(hasContentDescription(app.getString(label)) and
                hasAnyAncestor(hasTestTag("message-turn-$id"))).performScrollTo().assertIsEnabled().performClick()
        }

        send("Other conversation", 1)
        val other = vm.state.value.current.id
        screen.onNode(hasContentDescription(app.getString(R.string.drawer_new)) and
            hasAnyAncestor(hasTestTag("header-actions-capsule"))).performClick()
        val thread = vm.state.value.current.id
        send("First turn", 2)
        val firstReply = vm.state.value.current.messages.last()
        action(firstReply.id, R.string.turn_retry)
        screen.onNode(hasText(app.getString(R.string.turn_retry)) and hasClickAction()).performClick()
        completed(3)
        val alternative = vm.state.value.current.messages.last()
        assertNotEquals(firstReply.sourceId, alternative.sourceId)
        action(firstReply.id, R.string.turn_previous)
        send("Second turn", 4)

        val chat = vm.state.value.current
        assertEquals(firstReply.sourceId, chat.messages[1].sourceId)
        val turns = chat.messages.filter { it.role == Role.User }.map { it.chatTurnId() }
        val selected = chat.messages.map { it.sourceId to it.text }
        fun androidPage(at: Long, after: Long) = runBlocking {
            store.page(thread, at, Long.MAX_VALUE, app.resources, ZoneOffset.UTC, limit = 1, move = TurnWindow.After(after))
        }
        runBlocking {
            assertEquals(listOf(thread, other), client.threads())
            assertEquals(selected, client.selectedMessages(thread))
            assertEquals(listOf(firstReply.sourceId, alternative.sourceId),
                store.readChat(thread)!!.let { it.versions.getValue(firstReply.id).ordered(it.messages[1]).map(Message::sourceId) })
            client.open(thread)!!.use { snapshot ->
                assertEquals(listOf(thread, other), snapshot.threadOrder)
                assertEquals(vm.state.value.history.map { it.id }, snapshot.threadOrder)
                suspend fun compare(after: Long, position: Int): RecordedTurnPage {
                    val headless = snapshot.next(1)
                    val android = androidPage(snapshot.watermark, after)
                    val row = headless.turns.single()
                    val card = android.cards.single()
                    assertEquals(turns[position], card.turn.id)
                    assertEquals(card.turn.id, row.turn.id)
                    assertEquals(android.nextAfter, headless.nextAfter)
                    val messages = chat.messages.drop(position * 2).take(2)
                    assertEquals(messages.map { SelectedChatRevision(it.id, it.sourceId, 0) }, row.selected)
                    assertEquals("source:" + messages.last().sourceId, card.recordedGeneration)
                    assertEquals(card.recordedGeneration, row.selectedGeneration)
                    val writes = card.labels.lines.filter { it.label == app.getString(R.string.chat_request_written) }
                    assertEquals(if (position == 0) 2 else 1, writes.size)
                    assertEquals(writes.map { TimelineRequest(it.id, it.generation, RequestEvidence.WRITTEN) }, row.requests)
                    return headless
                }
                val first = compare(0, 0)
                val second = compare(first.nextAfter!!, 1)
                assertTrue(snapshot.next(1).turns.isEmpty())
                val receipts = store.database(thread).use { db ->
                    db.query("""SELECT r.eid,r.gen FROM evt r JOIN evt w ON w.parent=r.eid AND w.kind='REQUEST_WRITTEN'
                        WHERE r.kind='REQUEST' AND w.seq<=? ORDER BY r.seq""", snapshot.watermark).use { rows ->
                        buildList { while (rows.moveToNext()) add(TimelineRequest(rows.getString(0), rows.getString(1), RequestEvidence.WRITTEN)) }
                    }
                }
                assertEquals(receipts, (first.turns + second.turns).flatMap { it.requests })
                assertEquals(4, sends.get())

                send("Appended through chat", 5)
                snapshot.rewind()
                assertEquals(first, compare(0, 0))
                assertEquals(second, compare(first.nextAfter!!, 1))
                assertNull(snapshot.next(1).nextAfter)
                assertTrue(androidPage(snapshot.watermark, second.nextAfter!!).cards.isEmpty())
                client.open(thread)!!.use { latest ->
                    assertTrue(latest.watermark > snapshot.watermark)
                    assertEquals(first, latest.next(1))
                    assertEquals(second, latest.next(1))
                    val added = latest.next(1).turns.single()
                    val prompt = vm.state.value.current.messages.takeLast(2).first()
                    assertEquals(prompt.chatTurnId(), added.turn.id)
                    assertEquals(added.turn.id, androidPage(latest.watermark, second.nextAfter!!).cards.single().turn.id)
                }
                // Selection can change without an event. The already open reader keeps the
                // selected source it observed, while a fresh reader sees the same-ordinal turn's edit.
                action(firstReply.id, R.string.turn_next)
                until { runBlocking { store.readChat(thread) }?.messages?.get(1)?.sourceId == alternative.sourceId }
                snapshot.rewind()
                assertEquals(first, snapshot.next(1))
                client.open(thread)!!.use { afterSelection ->
                    val edited = afterSelection.next(1).turns.single()
                    assertEquals(SelectedChatRevision(firstReply.id, alternative.sourceId, 1), edited.selected.last())
                    assertEquals("source:" + alternative.sourceId, edited.selectedGeneration)
                }
                screen.runOnIdle { vm.openConversation(other) }
                send("Independent append", 6)
                assertEquals(listOf(other, thread), client.threads())
                assertEquals(listOf(thread, other), snapshot.threadOrder)
            }
            client.open(other)!!.use { snapshot ->
                val independent = snapshot.next(4).turns
                assertEquals(2, independent.size)
                assertTrue(independent.all { it.turn.id !in turns && it.requests.size == 1 })
            }
        }
        screen.runOnIdle { vm.openConversation(thread) }
        screen.openConversationTimeline()
        val timelineHeading = hasText("Appended through chat") and hasAnyAncestor(hasTestTag("thread-timeline-list"))
        until { screen.onAllNodes(timelineHeading).fetchSemanticsNodes().isNotEmpty() }
        screen.onNode(timelineHeading).assertIsDisplayed()
        assertEquals(6, sends.get())
    }

    private fun ThreadChatStore.pageNow(thread: String) = runBlocking {
        page(thread, null, Long.MAX_VALUE, screen.activity.resources, ZoneOffset.UTC, limit = 1)
    }
}
