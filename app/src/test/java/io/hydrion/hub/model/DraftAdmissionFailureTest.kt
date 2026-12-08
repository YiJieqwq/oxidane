package io.hydrion.hub.model

import android.app.Application
import android.os.Looper
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.core.content.FileProvider
import androidx.lifecycle.viewModelScope
import io.hydrion.hub.R
import io.hydrion.hub.provider.ChatProtocol
import io.hydrion.hub.provider.ModelProfile
import io.hydrion.hub.provider.Provider
import io.hydrion.hub.provider.ProviderModel
import io.hydrion.hub.timeline.PlainChatFixture
import io.hydrion.hub.timeline.query
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.SQLiteMode

@Config(sdk = [35], qualifiers = "en-rUS-w393dp-h851dp-night-mdpi")
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class DraftAdmissionFailureTest : PlainChatFixture() {
    private val route = RemoteModel("fixture", "fixture-model")
    private val target = Conversation(id = "blocked-thread", title = "Target", modelRoutes = mapOf(Mode.Chat to route))
    private val other = Conversation(id = "other-thread", title = "Independent", modelRoutes = target.modelRoutes)
    private var imageFile: File? = null
    private lateinit var photo: Attachment
    private val draft get() = Draft("Keep this complete draft", listOf(photo), search = "禁用", imageTool = "禁用")
    private val connections = AtomicInteger()
    private lateinit var app: Application
    private lateinit var store: ThreadChatStore
    private lateinit var vm: HubViewModel
    private val transport = ResponsesTransport { url ->
        val answer = "Synthetic answer ${connections.incrementAndGet()}"
        object : HttpURLConnection(url) {
            override fun connect() = Unit
            override fun usingProxy() = false
            override fun disconnect() = Unit
            override fun getOutputStream() = ByteArrayOutputStream()
            override fun getResponseCode() = 200
            override fun getContentType() = "text/event-stream"
            override fun getInputStream() = frames(answer, complete = true).byteInputStream()
        }
    }

    @After fun close() {
        screen.runOnIdle { owner.viewModelStore.clear() }
        imageFile?.delete()
    }

    @OptIn(ExperimentalTestApi::class)
    private fun until(label: String, condition: () -> Boolean) = screen.waitUntil(label, 20_000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }

    private fun open() {
        app = isolatedApp()
        val png = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGMQrjoAAAHxAU4a9qNiAAAAAElFTkSuQmCC"
        val authority = "${app.packageName}.images"
        requireNotNull(app.contentResolver.acquireContentProviderClient(authority)).close()
        val dir = File(app.cacheDir, "copies").apply { mkdirs() }
        val file = File.createTempFile("admission-", ".png", dir)
        imageFile = file
        file.writeBytes(Base64.getDecoder().decode(png))
        photo = Attachment("pixel", "pixel.png", FileProvider.getUriForFile(app, authority, file).toString(),
            mimeType = "image/png", width = 1, height = 1)
        store = ThreadChatStore(AppRestoreStore.current(app).threads(app.filesDir))
        val initial = SavedWorkspace(history = listOf(other), unsent = target, drafts = mapOf(target.id to draft))
        assertTrue(store.write(HistoryChanges().full(initial)))
        vm = attach(app, null, transport)
        val model = ProviderModel(route.modelId, "Fixture", profile = ModelProfile(input = setOf("text", "image")))
        val provider = Provider(route.providerId, Mode.Chat, "Fixture", ChatProtocol.ResponsesHttp.label,
            "https://fixture.invalid/v1", listOf(model))
        screen.runOnIdle { vm.providers.save(provider, "fixture-key", model.id) }
        assertOriginalDraft(vm)
    }

    private fun clickSend() = screen.onNodeWithContentDescription("发送消息").assertIsEnabled().performClick()

    private fun assertOriginalDraft(editor: HubViewModel) {
        assertEquals(target.id, editor.state.value.current.id)
        assertEquals(draft, editor.state.value.draft)
        assertTrue(editor.state.value.current.messages.isEmpty())
        screen.onNodeWithContentDescription("消息输入框").assertTextContains(draft.text)
    }

    private fun facts(id: String) = store.database(id).use { db ->
        db.query("SELECT kind FROM evt WHERE kind IN ('TURN','INPUT','GENERATION','REQUEST','REQUEST_WRITTEN','ENTITY_END') ORDER BY seq")
            .use { rows -> buildList { while (rows.moveToNext()) add(rows.getString(0)) } }
    }

    private fun assertNothingSent() {
        val cold = ThreadChatStore(store.root).load()
        assertEquals(target.id, cold.unsent?.id)
        assertTrue(cold.unsent!!.messages.isEmpty())
        assertTrue(cold.history.none { it.id == target.id })
        assertEquals(draft, cold.drafts[target.id])
        assertEquals(emptyList<String>(), facts(target.id))
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun refusedRevisionKeepsTheDraftAndCanRetryAfterStorageRecovers() {
        open()
        val notice = screen.runOnIdle {
            vm.viewModelScope.async(start = CoroutineStart.UNDISPATCHED) {
                vm.notice.first { it == app.getString(R.string.chat_timeline_save_failed) }
            }
        }
        store.database(target.id).use { db ->
            db.execSQL("""CREATE TRIGGER hub.reject_fixture_revision BEFORE INSERT ON s_chat_revision
                WHEN NEW.thread_id='blocked-thread' BEGIN SELECT RAISE(ABORT,'Fixture revision refused'); END""")
        }
        try {
            val writer = historyWriter(vm)
            runBlocking { writer.lock() }
            try {
                clickSend()
                screen.onNodeWithTag("header-drawer-capsule").performTouchInput { click() }
                screen.onNodeWithTag("drawer-new-chat").assertIsDisplayed().performClick()
                screen.waitForIdle()
                // The drawer closes before its New action runs. The held writer keeps T unsent.
                screen.onNodeWithTag("drawer-new-chat").assertDoesNotExist()
                assertOriginalDraft(vm)
                assertFalse(notice.isCompleted)
                assertNothingSent()
                assertEquals(0, connections.get())
            } finally { writer.unlock() }
            until("The composer reports the failed SQLite write") { notice.isCompleted }
            assertOriginalDraft(vm)
            val thumbnail = hasContentDescription("图片附件") and hasAnyAncestor(hasTestTag("draftImage:${photo.id}"))
            until("The original draft photo is visible after the rejected New action") {
                screen.onAllNodes(thumbnail, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
            screen.onNode(thumbnail, useUnmergedTree = true).assertIsDisplayed()
            assertNothingSent()
            assertEquals(0, connections.get())

            screen.runOnIdle { vm.openConversation(other.id); vm.setDraft("Send this independent turn") }
            clickSend()
            until("The independent turn ends while the original trigger remains installed") { "ENTITY_END" in facts(other.id) }
            assertEquals(1, connections.get())
            assertEquals(Generation.Completed, store.database(other.id).use { it.readChat(other.id).first.messages.last().status })
            assertNothingSent()
            screen.runOnIdle { vm.newConversation() }
            assertOriginalDraft(vm)
        } finally {
            store.database(target.id).use { it.execSQL("DROP TRIGGER hub.reject_fixture_revision") }
        }
        clickSend()
        until("Retry publishes and finishes the original turn") { "ENTITY_END" in facts(target.id) }
        assertEquals(2, connections.get())
        val (sent, remaining) = store.database(target.id).use { it.readChat(target.id) }
        assertEquals(listOf(draft.text, "Synthetic answer 2"), sent.messages.map { it.text })
        assertEquals(draft.attachments, sent.messages.first().attachments)
        assertEquals(Generation.Completed, sent.messages.last().status)
        assertEquals(1, facts(target.id).count { it == "REQUEST" })
        assertEquals(draft.copy(text = "", attachments = emptyList()), remaining)
    }

    @Test fun stopWhileWaitingForSqliteKeepsTheDraftWithoutDispatch() = cancelWaitingSend(closeOwner = false)

    @Test fun ownerClearWhileWaitingForSqliteKeepsTheDraftWithoutDispatch() = cancelWaitingSend(closeOwner = true)

    private fun cancelWaitingSend(closeOwner: Boolean) {
        open()
        val writer = historyWriter(vm)
        val lifetime = vm.viewModelScope.coroutineContext.job
        val before = lifetime.children.toSet()
        runBlocking { writer.lock() }
        val pending = try {
            clickSend()
            assertOriginalDraft(vm)
            assertNothingSent()
            assertEquals(0, connections.get())
            val children = lifetime.children.filterNot { it in before }.toList()
            assertTrue("The click must have queued a send on this owner", children.isNotEmpty())
            if (closeOwner) screen.runOnIdle { owner.viewModelStore.clear() }
            else {
                screen.onNodeWithContentDescription(app.getString(R.string.stop_pending_chat_send)).assertIsEnabled().performClick()
                screen.onNodeWithContentDescription("发送消息").assertIsEnabled()
                assertOriginalDraft(vm)
            }
            children
        } finally { writer.unlock() }
        until("The cancelled send releases its pending work") {
            pending.all { it.isCompleted } && (!closeOwner || lifetime.isCompleted)
        }
        // A barrier behind the released writer also covers a conflated autosave already in flight.
        runBlocking { writer.withLock {} }
        if (!closeOwner) {
            assertOriginalDraft(vm)
            screen.runOnIdle { owner.viewModelStore.clear() }
        }
        val reopened = attach(app, null, transport)
        assertOriginalDraft(reopened)
        assertNothingSent()
        assertEquals(0, connections.get())
    }
}
