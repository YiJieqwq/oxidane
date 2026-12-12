package io.hydrion.hub.timeline

import android.net.Uri
import android.os.Looper
import androidx.compose.ui.test.*
import io.hydrion.hub.model.*
import io.hydrion.hub.provider.ChatProtocol
import io.hydrion.hub.provider.ModelProfile
import io.hydrion.hub.provider.Provider
import io.hydrion.hub.provider.ProviderModel
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf

class DurableSendTest : PlainChatFixture() {
    private enum class Editor { Sender, History, NewChat }

    @Test fun doubleTapSendsOriginalDraftBeforeLaterText() = delayedSend(Editor.Sender)

    @Test fun pendingSendKeepsOtherThreadsEditor() = delayedSend(Editor.History)

    @Test fun pendingFirstSendSurvivesOpeningANewChat() = delayedSend(Editor.NewChat)

    @OptIn(ExperimentalTestApi::class)
    private fun delayedSend(editor: Editor) {
        val app = isolatedApp()
        val disk = ThreadChatStore(AppRestoreStore.current(app).threads(app.filesDir))
        val other = Conversation(title = "Other conversation", messages = listOf(Message(role = Role.User, text = "Existing turn")))
        val existingDraft = Draft("Other unsent draft")
        check(disk.write(HistoryChanges().full(SavedWorkspace(history = listOf(other), drafts = mapOf(other.id to existingDraft)))))
        val original = "Submit this once"
        val nextDraft = "A later draft in ${editor.name}"
        val answer = "Single recorded answer"
        val png = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGMQrjoAAAHxAU4a9qNiAAAAAElFTkSuQmCC"
        val uri = Uri.parse("content://fixture/pixel.png")
        val attachment = Attachment("pixel", "pixel.png", uri.toString(), mimeType = "image/png", width = 1, height = 1)
        shadowOf(app.contentResolver).registerInputStreamSupplier(uri) { Base64.getDecoder().decode(png).inputStream() }
        lateinit var sender: String
        // Capture committed rows at the actual connection boundary, before the fake response can write anything.
        val connections = AtomicInteger()
        val atConnection = CopyOnWriteArrayList<List<Message>>()
        val bodies = CopyOnWriteArrayList<ByteArrayOutputStream>()
        val transport = ResponsesTransport { url ->
            connections.incrementAndGet()
            atConnection.add(disk.database(sender).use { it.readChat(sender).first.messages })
            object : HttpURLConnection(url) {
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy() = false
                override fun getOutputStream() = ByteArrayOutputStream().also(bodies::add)
                override fun getResponseCode() = 200
                override fun getContentType() = "text/event-stream"
                override fun getInputStream() = frames(answer, true).byteInputStream()
            }
        }
        val vm = attach(app, null, transport)
        val input = screen.onNodeWithContentDescription("消息输入框")
        val model = ProviderModel("fixture-model", "Fixture", profile = ModelProfile(input = setOf("text", "image")))
        val provider = Provider("fixture", Mode.Chat, "Fixture", ChatProtocol.ResponsesHttp.label,
            "https://fixture.invalid/v1", listOf(model))
        sender = screen.runOnIdle {
            vm.providers.save(provider, "fixture-key", model.id)
            vm.newConversation()
            vm.addAttachment(attachment)
            vm.state.value.current.id
        }
        fun await(label: String, condition: () -> Boolean) = screen.waitUntil(label, 20_000) {
            shadowOf(Looper.getMainLooper()).idle()
            condition()
        }
        fun requestFacts(store: ThreadChatStore, id: String) = store.database(id).use { db ->
            db.query("SELECT kind,eid,parent,gen FROM evt WHERE kind IN ('REQUEST','REQUEST_WRITTEN','ENTITY_END') ORDER BY seq").use { rows ->
                buildList { while (rows.moveToNext()) add(rows.columnNames.indices.map(rows::getString)) }
            }
        }
        val writer = historyWriter(vm)
        var locked = false
        try {
            input.performClick().performTextReplacement(original)
            val submitted = Draft(original, listOf(attachment))
            await("The unsent draft and attachment are durably saved before either tap") {
                val saved = disk.load()
                saved.unsent?.id == sender && saved.drafts[sender] == submitted
            }
            runBlocking { writer.lock() }
            locked = true
            val send = screen.onNodeWithContentDescription("发送消息")
            send.assertIsEnabled().performTouchInput { doubleClick() }
            screen.runOnIdle {
                assertEquals(submitted, vm.state.value.draft)
                assertTrue(vm.state.value.current.messages.isEmpty())
                assertTrue(vm.state.value.history.none { it.id == sender })
            }
            input.assertTextContains(original)
            val paused = disk.load()
            assertTrue(paused.history.none { it.id == sender })
            assertEquals(submitted, paused.drafts[sender])
            assertTrue(requireNotNull(paused.unsent).messages.isEmpty())
            assertTrue(requestFacts(disk, sender).isEmpty())
            assertEquals(0, connections.get())
            assertTrue(atConnection.isEmpty())
            assertTrue(bodies.isEmpty())
            if (editor != Editor.Sender) {
                screen.onNodeWithTag("header-drawer-capsule").performTouchInput { click() }
                if (editor == Editor.NewChat) {
                    // A first pending send still has no history row or top-bar New button.
                    screen.onNodeWithTag("drawer-new-chat").performClick()
                    screen.runOnIdle {
                        assertEquals(sender, vm.state.value.current.id)
                        assertEquals(submitted, vm.state.value.draft)
                        assertTrue(vm.state.value.current.messages.isEmpty())
                    }
                } else {
                    val drawer = hasTestTag("drawer-conversation-list")
                    screen.onNode(drawer).performScrollToNode(hasText(other.title))
                    screen.onNode(hasText(other.title) and hasClickAction() and hasAnyAncestor(drawer)).performClick()
                    await("The drawer finishes closing on the other thread") { vm.state.value.current.id == other.id }
                    input.assertTextContains(existingDraft.text)
                }
            }
            if (editor != Editor.NewChat) {
                input.performClick().performTextReplacement(nextDraft)
                assertEquals(nextDraft, vm.state.value.draft.text)
            }
            assertEquals(submitted, disk.load().drafts[sender])
            assertEquals(0, connections.get())
            writer.unlock()
            locked = false
            val visible = when (editor) {
                Editor.Sender -> sender
                Editor.History -> other.id
                Editor.NewChat -> {
                    await("The deferred New action opens its editor after A is committed") {
                        vm.state.value.current.id != sender || vm.notice.value != null
                    }
                    assertNull(vm.notice.value)
                    val id = vm.state.value.current.id
                    assertNotEquals(other.id, id)
                    assertTrue(vm.state.value.current.messages.isEmpty())
                    assertEquals(Draft(), vm.state.value.draft)
                    assertEquals(listOf(original), disk.database(sender).use {
                        it.readChat(sender).first.messages.filter { row -> row.role == Role.User }.map(Message::text)
                    })
                    input.performClick().performTextReplacement(nextDraft)
                    id
                }
            }
            await("The original reply finishes and the later draft is durable") {
                vm.errors.value[sender] != null || vm.notice.value != null || (
                    disk.database(sender).use { it.readChat(sender).first.messages.lastOrNull()?.text == answer } &&
                        requestFacts(disk, sender).count { it.first() == "ENTITY_END" } == 2 && disk.load().drafts[visible]?.text == nextDraft)
            }
            assertNull(vm.errors.value[sender])
            assertNull(vm.notice.value)
            val (user, reply) = atConnection.single().also { assertEquals(2, it.size) }
            assertEquals(Role.User, user.role)
            assertEquals(original, user.text)
            assertEquals(listOf(attachment), user.attachments)
            assertEquals(Role.Assistant, reply.role)
            assertEquals(user.id, reply.replyTo)
            assertEquals(user.sourceId, reply.promptSourceId)
            val payload = JSONObject(bodies.single().toString("UTF-8")).getJSONArray("input")
            val sent = (0 until payload.length()).map(payload::getJSONObject).single { it.optString("role") == "user" }
            val parts = sent.getJSONArray("content")
            assertEquals(2, parts.length())
            assertEquals(original, parts.getJSONObject(0).getString("text"))
            assertEquals("data:image/png;base64,$png", parts.getJSONObject(1).getString("image_url"))
            assertEquals(visible, vm.state.value.current.id)
            input.assertTextContains(nextDraft)
            val facts = requestFacts(disk, sender)
            assertEquals(listOf("REQUEST", "REQUEST_WRITTEN", "ENTITY_END", "ENTITY_END"), facts.map { it.first() })
            assertEquals(facts[0][1], facts[2][2])
            assertEquals(facts[0][3], facts[3][2])
            val saved = disk.load()
            val rows = saved.history.single { it.id == sender }.messages
            assertEquals(listOf(original, answer), rows.map { it.text })
            assertEquals(listOf(user.sourceId, reply.sourceId), rows.map { it.sourceId })
            assertEquals(Generation.Completed, rows.last().status)
            assertEquals(other.messages, saved.history.single { it.id == other.id }.messages)
            assertEquals(if (editor == Editor.History) nextDraft else existingDraft.text, saved.drafts[other.id]?.text)
            if (editor != Editor.Sender) {
                assertTrue(saved.drafts[sender]?.text.isNullOrEmpty())
                assertTrue(saved.drafts[sender]?.attachments.isNullOrEmpty())
            }
            if (editor == Editor.NewChat) {
                assertEquals(visible, saved.unsent?.id)
                assertEquals(Draft(nextDraft), saved.drafts[visible])
                assertFalse(saved.history.any { it.id == visible })
            }
            screen.runOnIdle { owner.viewModelStore.clear() }
            val reopened = attach(app, null, ResponsesTransport {
                connections.incrementAndGet()
                error("Cold opening must not send a request")
            })
            val cold = requireNotNull(reopened.threadStore)
            assertEquals(saved, cold.load())
            assertEquals(facts, requestFacts(cold, sender))
            assertTrue(requestFacts(cold, other.id).isEmpty())
            if (editor == Editor.NewChat) assertEquals(visible, reopened.state.value.current.id)
            else screen.runOnIdle { reopened.openConversation(visible) }
            input.assertTextContains(nextDraft)
            assertEquals(1, connections.get())
            assertEquals(1, atConnection.size)
            assertEquals(1, bodies.size)
        } finally {
            if (locked) writer.unlock()
            screen.runOnIdle { owner.viewModelStore.clear() }
        }
    }
}
