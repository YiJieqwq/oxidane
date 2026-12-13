package io.hydrion.hub.timeline

import android.os.Looper
import androidx.compose.ui.test.*
import io.hydrion.hub.R
import io.hydrion.hub.model.*
import io.hydrion.hub.provider.*
import io.hydrion.hub.timeline.preview.RecordedPage
import io.hydrion.hub.timeline.preview.timelinePage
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
        screen.onNodeWithTag("header-more-icon", true).performTouchInput { click() }
        screen.onNodeWithText(app.getString(R.string.drawer_new)).performClick()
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
                    assertEquals(writes.map { TimelineRequest(it.id, it.generation, RequestEvidence.WRITTEN,
                        responseEnd = ProviderResponseEnd(ProviderResult.COMPLETED)) }, row.requests)
                    return headless
                }
                val first = compare(0, 0)
                val second = compare(first.nextAfter!!, 1)
                assertTrue(snapshot.next(1).turns.isEmpty())
                val receipts = store.database(thread).use { db ->
                    db.query("""SELECT r.eid,r.gen FROM evt r JOIN evt w ON w.parent=r.eid AND w.kind='REQUEST_WRITTEN'
                        WHERE r.kind='REQUEST' AND w.seq<=? ORDER BY r.seq""", snapshot.watermark).use { rows ->
                        buildList { while (rows.moveToNext()) add(TimelineRequest(rows.getString(0), rows.getString(1), RequestEvidence.WRITTEN,
                            responseEnd = ProviderResponseEnd(ProviderResult.COMPLETED))) }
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

    @Test fun anUnreadTurnKeepsItsSelectedSourceUntilTimelineRefresh() {
        val app = isolatedApp()
        val store = ThreadChatStore(AppRestoreStore.current(app).threads(app.filesDir))
        val prompts = listOf("First", "Second").map { Message(role = Role.User, text = it) }
        val replies = prompts.map { Message(role = Role.Assistant, replyTo = it.id, text = "Reply to " + it.text) }
        val original = replies.last()
        val chat = Conversation(messages = prompts.zip(replies).flatMap { listOf(it.first, it.second) })
            .appendEdit(original, "Another reply", original.sourceCreatedAt + 1)
            .withVersion(original.id, 0)
        val alternate = chat.versions.getValue(original.id).others.single()
        assertTrue(store.write(HistoryChanges().full(SavedWorkspace(history = listOf(chat)))))
        for ((prompt, reply) in prompts.zip(replies) + (prompts.last() to alternate)) {
            val dispatch = ChatDispatch(store, chat.id, reply) { true }
            dispatch.inputs = listOf(prompt)
            runBlocking { dispatch.beforeWrite(local = true); dispatch.finish(if (reply == alternate) Outcome.INTERRUPTED else Outcome.COMPLETED) }
        }
        val vm = attach(app, null, ResponsesTransport { error("Version selection opened a transport") })
        screen.runOnIdle { vm.openConversation(chat.id) }
        val client = HistoryClient(ThreadChatStore(store.root))
        suspend fun next(previous: RecordedPage?) = store.timelinePage(chat.id, previous,
            TurnWindow.After(previous?.nextAfter ?: 0L), app.resources, ZoneOffset.UTC, limit = 1)
        runBlocking {
            client.open(chat.id)!!.use { old ->
                val first = next(null)
                val coreFirst = old.next(1)
                assertEquals(prompts.first().chatTurnId(), first.cards.single().turn.id)
                assertEquals(coreFirst.turns.single().turn.id, first.cards.single().turn.id)
                assertEquals(coreFirst.nextAfter, first.nextAfter)
                screen.onNodeWithTag("message-timeline").performScrollToKey(original.id)
                screen.onNode(hasContentDescription(app.getString(R.string.turn_next)) and
                    hasAnyAncestor(hasTestTag("message-turn-${original.id}"))).performScrollTo().performClick()
                screen.waitUntil(15_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    runBlocking { store.readChat(chat.id) }?.messages?.last()?.sourceId == alternate.sourceId
                }
                client.open(chat.id)!!.use { fresh ->
                    val refreshedFirst = next(null)
                    assertEquals(old.watermark, fresh.watermark)
                    assertEquals(old.watermark, first.at)
                    assertEquals(first.at, refreshedFirst.at)
                    assertEquals(first.nextAfter, refreshedFirst.nextAfter)
                    assertEquals(coreFirst, fresh.next(1))
                    suspend fun assertSecond(firstPage: RecordedPage, jvm: HistoryClient.Timeline, reply: Message, version: Int): Long {
                        val page = next(firstPage)
                        val core = jvm.next(1)
                        val card = page.cards.single()
                        val mark = requireNotNull(page.reader).landmarks(listOf(2L)).single()
                        assertEquals(card.turn.id, mark.point.id)
                        assertEquals(version == 0, mark.complete)
                        assertEquals(mark.complete, card.outcome == Outcome.COMPLETED)
                        val row = core.turns.single()
                        assertEquals(prompts.last().chatTurnId(), card.turn.id)
                        assertEquals(card.turn.id, row.turn.id)
                        assertEquals(SelectedChatRevision(reply.id, reply.sourceId, version), row.selected.last())
                        assertEquals("source:" + reply.sourceId, row.selectedGeneration)
                        assertEquals(row.selectedGeneration, card.recordedGeneration)
                        assertEquals(reply.text, card.labels.lines.single {
                            it.generation == card.recordedGeneration && it.id.endsWith(":text:0")
                        }.body)
                        val cursor = requireNotNull(core.nextAfter)
                        assertEquals(cursor, page.nextAfter)
                        assertTrue(cursor > requireNotNull(firstPage.nextAfter))
                        val end = next(page)
                        assertTrue(end.cards.isEmpty())
                        assertNull(end.nextAfter)
                        assertNull(jvm.next(1).nextAfter)
                        return cursor
                    }
                    // Open the refreshed pair first to catch shared caches keyed only by event sequence.
                    assertEquals(assertSecond(refreshedFirst, fresh, alternate, 1), assertSecond(first, old, original, 0))
                }
            }
        }
    }

    @Test fun savedEditUsesTheSameFallbackTerminalBeforeAndAfterLoadingItsCard() {
        val app = isolatedApp()
        val store = ThreadChatStore(AppRestoreStore.current(app).threads(app.filesDir))
        val prompt = Message(role = Role.User, text = "Question")
        val answer = Message(role = Role.Assistant, replyTo = prompt.id, text = "First answer")
        val chat = Conversation(messages = listOf(prompt, answer)).appendEdit(answer, "Completed answer", answer.sourceCreatedAt + 1)
        val completed = chat.messages.last()
        check(store.write(HistoryChanges().full(SavedWorkspace(history = listOf(chat)))))
        for (revision in listOf(answer, completed)) {
            val dispatch = ChatDispatch(store, chat.id, revision) { true }
            dispatch.inputs = listOf(prompt)
            runBlocking {
                dispatch.beforeWrite(local = true)
                dispatch.finish(if (revision == answer) Outcome.INTERRUPTED else Outcome.COMPLETED)
            }
        }
        val vm = attach(app, null, ResponsesTransport { error("Save opened a transport") })
        screen.runOnIdle { vm.openConversation(chat.id) }
        screen.onNodeWithContentDescription("Reply actions").performClick()
        screen.onNode(hasText("Edit message") and hasClickAction()).performScrollTo()
            .performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        screen.onNode(hasSetTextAction() and hasText(completed.text)).performTextReplacement("Local edit")
        screen.onNode(hasText(app.getString(R.string.settings_save)) and hasClickAction())
            .performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        screen.waitUntil(15_000) {
            shadowOf(Looper.getMainLooper()).idle()
            runBlocking { store.readChat(chat.id) }?.messages?.last()?.text == "Local edit"
        }
        screen.openConversationTimeline()
        runBlocking {
            val view = requireNotNull(store.openCardView(chat.id))
            val before = view.landmarks(listOf(1)).single()
            assertTrue(before.complete)
            val card = view.cards(TurnWindow.Around(before.point.id), 1).cards.single()
            assertNull(card.recorded.selectedGeneration)
            assertEquals("source:" + completed.sourceId, card.display.id)
            assertEquals(Outcome.COMPLETED.name, card.display.terminal?.outcome)
            assertEquals(before, view.landmarks(listOf(1)).single())
        }
        val cardTag = hasTestTag("preview-card:" + prompt.chatTurnId())
        screen.onNode(hasText(app.getString(R.string.recorded_completed)) and hasAnyAncestor(cardTag),
            useUnmergedTree = true).assertIsDisplayed()
    }

    private fun ThreadChatStore.pageNow(thread: String) = runBlocking {
        page(thread, null, Long.MAX_VALUE, screen.activity.resources, ZoneOffset.UTC, limit = 1)
    }
}
