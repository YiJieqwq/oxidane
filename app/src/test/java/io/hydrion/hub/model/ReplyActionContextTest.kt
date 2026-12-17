package io.hydrion.hub.model

import android.database.DatabaseUtils
import android.os.Looper
import androidx.compose.ui.test.*
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import io.hydrion.hub.R
import io.hydrion.hub.provider.ChatProtocol
import io.hydrion.hub.provider.Provider
import io.hydrion.hub.provider.ProviderModel
import io.hydrion.hub.ui.messages.HeadlessMagnifier
import io.hydrion.hub.timeline.PlainChatFixture
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import kotlin.concurrent.thread
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.onStart
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.SQLiteMode

@Config(sdk = [35], qualifiers = "en-rUS-w393dp-h851dp-night-mdpi", shadows = [HeadlessMagnifier::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class ReplyActionContextTest : PlainChatFixture() {
    private val peer = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }
    private enum class Action { Retry, Edit }
    private enum class At { BeforeClick, PeerEdit, Handshake, AwaitEnqueue, Enqueuing, Armed, Written, Reopened }

    @After fun close() = screen.runOnIdle { peer.viewModelStore.clear(); owner.viewModelStore.clear() }

    @OptIn(ExperimentalTestApi::class)
    private fun until(label: String, condition: () -> Boolean) = screen.waitUntil(label, 15_000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }

    @Test fun retryRejectsAnAlreadyNarrowedThread() = exercise(Action.Retry, At.BeforeClick)
    @Test fun retryRejectsNarrowingAfterRegistrationBeforeBytes() = exercise(Action.Retry, At.Armed)
    @Test fun saveAndSendKeepsEditsWhenTheThreadWasAlreadyNarrowed() = exercise(Action.Edit, At.BeforeClick)
    @Test fun saveAndSendRejectsNarrowingAfterRegistrationBeforeBytes() = exercise(Action.Edit, At.Armed)
    @Test fun anAlreadyWrittenRetryFinishesOnItsRecordedRoute() = exercise(Action.Retry, At.Written)
    @Test fun reopenedRetrySendsOnlyRetainedHistory() = exercise(Action.Retry, At.Reopened)
    @Test fun reopenedEditSendsOnlyRetainedHistoryAndEditedAnswer() = exercise(Action.Edit, At.Reopened)

    @Test fun chatCompletionsRetryRechecksAtTheBodyStream() =
        exercise(Action.Retry, At.Armed, ChatProtocol.ChatCompletionsHttp)

    @Test fun websocketContinuationRechecksAfterTheHandshakeBeforeEnqueuing() =
        exercise(Action.Edit, At.Handshake, ChatProtocol.ResponsesWebSocket)

    @Test fun recoverySaveRefusesAConcurrentEditAndKeepsTheLocalText() =
        exercise(Action.Edit, At.PeerEdit)

    @Test fun committedContextChangeWinsBeforeLocalWebSocketEnqueue() =
        exercise(Action.Retry, At.AwaitEnqueue, ChatProtocol.ResponsesWebSocket)

    @Test fun localWebSocketEnqueueFinishesBeforeAConcurrentContextCommit() =
        exercise(Action.Retry, At.Enqueuing, ChatProtocol.ResponsesWebSocket)

    private fun exercise(action: Action, at: At, protocol: ChatProtocol = ChatProtocol.ResponsesHttp) {
        val app = isolatedApp()
        val disk = ThreadChatStore(AppRestoreStore.current(app).threads(app.filesDir))
        val route = RemoteModel("fixture-provider", "fixture-model")
        val model = ProviderModel(route.modelId, "Synthetic route")
        val params = mapOf("model" to model.name, CHAT_PROTOCOL_PARAMETER to protocol.name)
        val excluded = Message(role = Role.User, text = "outside-synthetic-context")
        val keep = Message(role = Role.User, text = "inside-synthetic-context", model = model.name, parameters = params, remoteModel = route)
        val answer = Message(role = Role.Assistant, text = "original answer", replyTo = keep.id, prompt = keep.text,
            promptSourceId = keep.sourceId, model = model.name, parameters = params, remoteModel = route)
        val chat = Conversation(title = "Scoped reply", modelRoutes = mapOf(Mode.Chat to route), messages = listOf(excluded, keep, answer))
        val draft = Draft("independent draft")
        check(disk.write(HistoryChanges().full(SavedWorkspace(history = listOf(chat), drafts = mapOf(chat.id to draft)))))
        val reached = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val opens = AtomicInteger()
        val body = ByteArrayOutputStream()
        fun pause() { reached.countDown(); check(resume.await(15, TimeUnit.SECONDS)) }
        val transport = ResponsesTransport { url ->
            opens.incrementAndGet()
            object : HttpURLConnection(url) {
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy() = false
                override fun getOutputStream(): ByteArrayOutputStream {
                    if (at == At.Armed) pause()
                    return body
                }
                override fun getResponseCode(): Int {
                    if (at == At.Written) pause()
                    return 200
                }
                override fun getContentType() = "text/event-stream"
                override fun getInputStream() = frames("synthetic response", true).byteInputStream()
            }
        }
        val meter = AtomicReference<RequestInputMeter>()
        val socket = AtomicReference<ResponsesWebSocketTransportTest.Socket>()
        val ws = ResponsesWebSocketTransport(open = { handshake, listener ->
            opens.incrementAndGet()
            ResponsesWebSocketTransportTest.Socket(handshake, listener) {
                body.write(sent.last().toByteArray())
            }.also {
                if (at == At.Enqueuing) it.beforeEnqueue = ::pause
                socket.set(it)
            }
        })
        val stream: ChatStream = { selected, request, row ->
            check(selected == protocol)
            when (selected) {
                ChatProtocol.ResponsesHttp -> transport.stream(request, row)
                ChatProtocol.ChatCompletionsHttp -> transport.streamChatCompletions(request, row)
                ChatProtocol.ResponsesWebSocket -> ws.stream(request, row).onStart { meter.set(currentCoroutineContext()[RequestInputMeter]) }
            }
        }
        val b = attach(app, null, peer, stream)
        var a = attach(app, null, owner, stream)
        fun openEditor() = screen.runOnIdle {
            // The fixture credential, like a real session key, belongs only to this window.
            val url = if (protocol == ChatProtocol.ResponsesWebSocket) "https://api.openai.com/v1" else "https://fixture.invalid/v1"
            a.providers.save(Provider(route.providerId, Mode.Chat, "fixture", protocol.label, url, listOf(model)), "fixture", model.id)
            a.openConversation(chat.id)
        }
        openEditor()
        screen.runOnIdle { b.openConversation(chat.id) }
        fun saved() = disk.database(chat.id).use { it.readChat(chat.id) }
        fun count(kind: String) = disk.database(chat.id).use { DatabaseUtils.queryNumEntries(it, "evt", "kind=?", arrayOf(kind)) }
        fun narrow() {
            screen.runOnIdle { b.setContextStart(keep.id) }
            until("peer context committed") { saved().first.contextStart == keep.id }
        }
        val rejectedInEditor = at == At.BeforeClick || at == At.PeerEdit
        if (rejectedInEditor || at == At.Reopened) narrow()
        if (at == At.Reopened) {
            screen.runOnIdle { owner.viewModelStore.clear() }
            a = attach(app, null, owner, stream)
            openEditor()
        }
        val edit = "edited first line\nedited second line"
        val warning = app.getString(if (rejectedInEditor && action == Action.Edit)
            R.string.reply_edit_save_before_reopen else R.string.chat_context_changed)
        try {
            if (action == Action.Retry) {
                screen.onNodeWithContentDescription("Regenerate reply").performClick()
                screen.onNodeWithText("Regenerate reply").assertIsEnabled().performClick()
            } else {
                screen.onNodeWithContentDescription("Reply actions").performClick()
                screen.onNode(hasText("Edit message") and hasClickAction()).performScrollTo().assertIsDisplayed().performClick()
                screen.onNode(hasSetTextAction() and hasText(answer.text)).performTextReplacement(edit)
                screen.onNodeWithText("Save and send").assertIsEnabled().performClick()
            }
            if (at == At.AwaitEnqueue) {
                until("fake WebSocket awaiting upgrade") { socket.get() != null }
                // The wire meter serializes accepted frames and timing samples. Hold it
                // until the request is registered and the other window has committed.
                val ownsMeter = CountDownLatch(1)
                val holder = thread {
                    synchronized(meter.get()) {
                        ownsMeter.countDown()
                        check(resume.await(15, TimeUnit.SECONDS))
                    }
                }
                try {
                    check(ownsMeter.await(15, TimeUnit.SECONDS))
                    socket.get().open()
                    until("request registered") { count("REQUEST") == 1L }
                    narrow()
                } finally {
                    resume.countDown()
                    holder.join(15_000)
                }
            } else if (at == At.Enqueuing) {
                // A pre-opened read handle can inspect the committed row while the writer
                // is waiting. Opening one through the store would take its publication lock.
                disk.database(chat.id).use { reader ->
                    until("fake WebSocket awaiting upgrade") { socket.get() != null }
                    socket.get().open()
                    until("entered synchronous frame enqueue") { reached.count == 0L }
                    screen.runOnIdle { b.setContextStart(keep.id) }
                    val writer = historyWriter(b)
                    until("peer started saving the narrower context") { writer.isLocked || reader.readChat(chat.id).first.contextStart == keep.id }
                    assertNull(reader.readChat(chat.id).first.contextStart)
                    resume.countDown()
                    until("context commits while the socket still awaits a response") { reader.readChat(chat.id).first.contextStart == keep.id }
                    assertTrue(body.toString("UTF-8").contains(excluded.text))
                    socket.get().text("""{"type":"response.completed","response":{"status":"completed"}}""")
                }
            } else if (at == At.Handshake) {
                until("fake WebSocket awaiting upgrade") { socket.get() != null }
                assertEquals(0L, count("REQUEST"))
                narrow()
                socket.get().open()
            } else if (at == At.Armed || at == At.Written) {
                until("HTTP reached the requested boundary") { reached.count == 0L }
                assertEquals(1L, count("REQUEST"))
                assertEquals(if (at == At.Armed) 0L else 1L, count("REQUEST_WRITTEN"))
                narrow()
            }
        } finally { resume.countDown() }
        if (at != At.Written && at != At.Enqueuing && at != At.Reopened) {
            until("submission settled or reload requested") {
                body.size() > 0 || a.errors.value[chat.id] == warning ||
                    screen.onAllNodesWithText(warning).fetchSemanticsNodes().isNotEmpty()
            }
            assertFalse(body.toString("UTF-8").contains(excluded.text))
            assertEquals("bytes handed to HTTP", 0, body.size())
            assertEquals(if (rejectedInEditor) 0 else 1, opens.get())
            assertEquals(if (at == At.Armed || at == At.AwaitEnqueue) 1L else 0L, count("REQUEST"))
            assertEquals(0L, count("REQUEST_WRITTEN"))
            assertEquals(0L, count("REQUEST_ENQUEUED"))
            if (rejectedInEditor) {
                assertEquals(chat.messages, saved().first.messages)
                assertEquals(chat.versions, saved().first.versions)
                if (action == Action.Edit) {
                    screen.onNodeWithText(warning).assertIsDisplayed()
                    screen.onNode(hasSetTextAction() and hasText(edit)).assertExists()
                    if (at == At.PeerEdit) {
                        screen.runOnIdle { check(b.editMessage(answer.id, "peer saved edit")) }
                        until("peer edit committed") { saved().first.messages.last().text == "peer saved edit" }
                    }
                    screen.onNode(hasText(app.getString(R.string.settings_save)) and hasClickAction()).performClick()
                    if (at == At.PeerEdit) {
                        val failure = app.getString(R.string.reply_edit_save_failed)
                        until("editor reports the save conflict") { screen.onAllNodesWithText(failure).fetchSemanticsNodes().isNotEmpty() }
                        screen.onNode(hasSetTextAction() and hasText(edit)).assertExists()
                    } else {
                        until("successful save closes editor") {
                            screen.onAllNodes(hasSetTextAction() and hasText(edit)).fetchSemanticsNodes().isEmpty()
                        }
                    }
                    screen.runOnIdle { owner.viewModelStore.clear() }
                    a = attach(app, null, owner, stream)
                    screen.runOnIdle { a.openConversation(chat.id) }
                    val restored = a.state.value.current
                    assertEquals(if (at == At.PeerEdit) "peer saved edit" else edit, restored.messages.last().text)
                    assertEquals(listOf(answer.sourceId), restored.versions.getValue(answer.id).others.map { it.sourceId })
                    assertEquals(chat.messages.size, restored.messages.size)
                    assertEquals(keep.id, restored.contextStart)
                    assertEquals(draft, a.state.value.draft)
                    assertEquals(0, opens.get())
                    assertEquals(0L, count("REQUEST"))
                }
            } else if (action == Action.Edit) {
                until("accepted edit stays saved") { saved().first.messages.any { it.text == edit } }
                assertEquals(edit, saved().first.messages.first { it.id == answer.id }.text)
            }
        } else {
            until("one provider end and one generation end") { count("ENTITY_END") == 2L }
            val wire = body.toString("UTF-8")
            assertEquals(at == At.Written || at == At.Enqueuing, wire.contains(excluded.text))
            assertTrue(wire.contains(keep.text))
            assertTrue(wire.contains(model.name))
            if (action == Action.Edit) {
                assertTrue(wire.contains("edited second line"))
                assertFalse(wire.contains(answer.text))
            }
            assertEquals(1, opens.get())
            assertEquals(if (protocol == ChatProtocol.ResponsesWebSocket) 0L else 1L, count("REQUEST_WRITTEN"))
            assertEquals(if (protocol == ChatProtocol.ResponsesWebSocket) 1L else 0L, count("REQUEST_ENQUEUED"))
            assertEquals(Generation.Completed, saved().first.messages.last().status)
            assertEquals(route, saved().first.messages.last().remoteModel)
        }
        assertEquals(keep.id, saved().first.contextStart)
        assertEquals(draft, saved().second)
    }
}
