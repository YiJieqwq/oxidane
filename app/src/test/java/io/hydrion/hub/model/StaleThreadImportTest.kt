package io.hydrion.hub.model

import android.app.Activity
import android.app.Application
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.os.Looper
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import io.hydrion.hub.R
import io.hydrion.hub.provider.ChatProtocol
import io.hydrion.hub.provider.Provider
import io.hydrion.hub.provider.ProviderModel
import io.hydrion.hub.timeline.PlainChatFixture
import io.hydrion.hub.timeline.digest
import io.hydrion.hub.timeline.query
import io.hydrion.hub.ui.settings.BackupSettings
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipFile
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@Config(sdk = [35], qualifiers = "en-rUS-w393dp-h851dp-night-mdpi")
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class StaleThreadImportTest : PlainChatFixture() {
    private val peer = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }
    private val calls = AtomicInteger()
    private val offline: ChatStream = { _, _, _ -> calls.incrementAndGet(); error("Transfer must stay offline") }
    private var settings by mutableStateOf(false)

    @Composable override fun AppContent() {
        if (settings) BackupSettings(viewModel(), {}) else super.AppContent()
    }

    @After fun close() = screen.runOnIdle { peer.viewModelStore.clear(); owner.viewModelStore.clear() }

    private val oldBytes = "Original thread attachment".encodeToByteArray()
    private val newBytes = "Imported thread attachment".encodeToByteArray()
    private val s = Conversation(id = "untouched-S", title = "S", messages = listOf(Message(role = Role.User, text = "Independent thread")))
    private val t = "stale-T"

    private fun seed(app: Application, withAttachment: Boolean = true): File {
        val root = Files.createTempDirectory(app.cacheDir.toPath(), "fixture-").toFile()
        val source = object : ContextWrapper(app) { override fun getFilesDir() = root }
        val attachment = Attachment("fixed-file", "Photo.jpg",
            "content://" + app.packageName + ".images/camera/Photo-fixture.jpg", mimeType = "image/jpeg")
        val thread = Conversation(id = t, title = "T", messages = listOf(Message(id = "same-user-slot",
            role = Role.User, text = "Identical text", attachments = if (withAttachment) listOf(attachment) else emptyList())))
        fun cameraBytes(dir: File, bytes: ByteArray) {
            val camera = File(dir, "camera-attachments")
            check(camera.isDirectory || camera.mkdirs())
            File(camera, "Photo-fixture.jpg").writeBytes(bytes)
        }
        if (withAttachment) {
            cameraBytes(app.filesDir, oldBytes)
            cameraBytes(root, newBytes)
        }
        val installed = ThreadChatStore(AppRestoreStore.current(app).threads(app.filesDir))
        check(installed.write(HistoryChanges().full(SavedWorkspace(history = listOf(thread, s),
            drafts = mapOf(t to Draft("Old draft"))))))
        val separate = ThreadChatStore(File(root, "source-store"))
        check(separate.write(HistoryChanges().full(SavedWorkspace(history = listOf(thread),
            drafts = mapOf(t to Draft("Imported draft"))))))
        val file = File(root, "new-thread.zip")
        runBlocking { ThreadTransfer(source, separate).export(t, file) }
        return file
    }

    private fun openedBytes(app: Application, chat: Conversation) = app.contentResolver
        .openInputStream(Uri.parse(requireNotNull(chat.messages.single().attachments.single().uri)))!!.use { it.readBytes() }

    @OptIn(ExperimentalTestApi::class)
    private fun until(label: String, condition: () -> Boolean) = screen.waitUntil(label, 20_000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }

    // Pump the UI looper while the normal ViewModel method suspends on its storage transaction.
    private fun <T> perform(vm: HubViewModel, label: String, operation: suspend () -> T): T {
        val task = screen.runOnIdle { vm.viewModelScope.async { operation() } }
        until(label) { task.isCompleted }
        return runBlocking { task.await() }
    }

    private fun importFromSettings(file: File) {
        val host = shadowOf(screen.activity)
        screen.runOnIdle { settings = true }
        screen.onNodeWithText("Import thread").performScrollTo().performClick()
        val pick = requireNotNull(host.nextStartedActivityForResult).intent
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, pick.action)
        val uri = Uri.parse("content://synthetic-document/replacement.zip")
        screen.runOnIdle {
            shadowOf(screen.activity.contentResolver).registerInputStream(uri, file.readBytes().inputStream())
            host.receiveResult(pick, Activity.RESULT_OK, Intent().setData(uri))
        }
        val done = screen.activity.getString(R.string.thread_import_done)
        val conflict = screen.activity.getString(R.string.thread_import_conflict)
        val failed = screen.activity.getString(R.string.thread_import_failed)
        until("Completion of Settings thread import") {
            listOf(done, conflict, failed).any { screen.onAllNodesWithText(it).fetchSemanticsNodes().isNotEmpty() }
        }
        screen.onNodeWithText(done).assertExists()
        screen.onNodeWithText("OK").performClick()
        screen.runOnIdle { settings = false }
    }

    private fun verifyExport(file: File, id: String, bytes: ByteArray?) = ZipFile(file).use { zip ->
        val manifest = JSONObject(zip.getInputStream(zip.getEntry("manifest.json")).bufferedReader().use { it.readText() })
        assertEquals(id, manifest.getString("thread"))
        val assets = zip.entries().asSequence().map { it.name }.filter { it.startsWith("assets/") }.toList()
        if (bytes == null) assertTrue(assets.isEmpty()) else {
            assertEquals(listOf("assets/" + digest(bytes)), assets)
            assertArrayEquals(bytes, zip.getInputStream(zip.getEntry(assets.single())).use { it.readBytes() })
        }
    }

    @Test fun reimportKeepsNewFilesAndDraft() {
        val app = screen.activity.application
        val file = seed(app)
        val a = attach(app, null, owner, offline)
        screen.runOnIdle { a.openConversation(t) }
        assertArrayEquals(oldBytes, openedBytes(app, a.state.value.current))
        val b = attach(app, null, peer, offline)
        screen.runOnIdle { b.openConversation(s.id); b.deleteConversation(t) }
        until("Peer deletion committed") { b.threadStore!!.snapshot(t)?.use { false } ?: true }
        assertSame(a, attach(app, null, owner, offline))

        // The current editor remains reserved even after its row disappears from shared storage.
        assertThrows(ThreadIdConflict::class.java) { perform(a, "Reject current editor") { a.importThread(file) } }
        screen.runOnIdle { a.openConversation(s.id); a.setDraft("Independent S draft") }
        assertEquals(1, a.state.value.history.count { it.id == t })
        importFromSettings(file)
        val now = a.state.value
        assertEquals(s.id, now.current.id)
        assertEquals("Independent S draft", now.draft.text)
        assertEquals(listOf(t, s.id).sorted(), now.history.map { it.id }.sorted())
        screen.runOnIdle { a.openConversation(t) }
        assertEquals("Imported draft", a.state.value.draft.text)
        assertEquals("Identical text", a.state.value.current.messages.single().text)
        assertArrayEquals(newBytes, openedBytes(app, a.state.value.current))
        screen.runOnIdle { a.setDraft("Edited replacement draft") }

        for ((id, bytes) in listOf(s.id to null, t to newBytes)) {
            val output = File(file.parentFile, "$id-export.zip")
            perform(a, "Export $id") { a.exportThread(id, output) }
            verifyExport(output, id, bytes)
        }
        screen.runOnIdle { owner.viewModelStore.clear(); peer.viewModelStore.clear() }
        val reopened = attach(app, null, owner, offline)
        assertEquals(listOf(t, s.id).sorted(), reopened.state.value.history.map { it.id }.sorted())
        screen.runOnIdle { reopened.openConversation(s.id) }
        assertEquals("Independent S draft", reopened.state.value.draft.text)
        screen.runOnIdle { reopened.openConversation(t) }
        assertEquals("Edited replacement draft", reopened.state.value.draft.text)
        assertArrayEquals(newBytes, openedBytes(app, reopened.state.value.current))
        assertEquals(0, calls.get())
    }

    @Test fun reimportRetiresPendingDispatch() {
        val app = isolatedApp()
        val file = seed(app, withAttachment = false)
        val entered = CompletableDeferred<ChatDispatch>()
        val release = CompletableDeferred<Unit>()
        val ended = CompletableDeferred<Unit>()
        val writes = AtomicInteger()
        val waiting: ChatStream = { protocol, _, reply ->
            check(protocol == ChatProtocol.ResponsesHttp)
            flow {
                val dispatch = checkNotNull(currentCoroutineContext()[ChatDispatch])
                try {
                    check(entered.complete(dispatch))
                    release.await()
                    val request = dispatch.beforeWrite()
                    writes.incrementAndGet()
                    dispatch.written(request)
                    emit(reply.copy(status = Generation.Completed, text = "Old response"))
                } finally {
                    ended.complete(Unit)
                }
            }
        }
        val a = attach(app, null, owner, waiting)
        val model = ProviderModel("fixture-model", "Fixture")
        val provider = Provider("fixture", Mode.Chat, "Local fixture", ChatProtocol.ResponsesHttp.label,
            "https://fixture.invalid/v1", listOf(model))
        try {
            screen.runOnIdle {
                a.providers.save(provider, "fixture-key", model.id)
                a.openConversation(t)
                a.setDraft("Old pending request")
                a.send("Fixture", remoteModel = RemoteModel(provider.id, model.id))
            }
            until("Original generation reached the pre-write gate") { entered.isCompleted }
            val oldReply = a.state.value.current.messages.last().sourceId
            screen.runOnIdle { a.openConversation(s.id) }
            val b = attach(app, null, peer, offline)
            screen.runOnIdle { b.openConversation(s.id); b.deleteConversation(t) }
            until("Peer deletion committed") { b.threadStore!!.snapshot(t)?.use { false } ?: true }
            assertEquals(t, perform(a, "Import replacement") { a.importThread(file) })
            release.complete(Unit)
            until("Old generation stopped") { ended.isCompleted }

            // A delayed callback still holds its original dispatch even after A adopted the new editor.
            val dispatch = runBlocking { entered.await() }
            assertThrows(IllegalStateException::class.java) {
                perform(a, "Reject late write") { dispatch.beforeWrite() }
            }
            assertEquals(0, writes.get())
            assertEquals(0, calls.get())
            screen.runOnIdle { a.openConversation(t) }
            assertEquals(listOf("Identical text"), a.state.value.current.messages.map { it.text })
            assertEquals("Imported draft", a.state.value.draft.text)
            a.threadStore!!.database(t).use { db ->
                val (chat, draft) = db.readChat(t)
                assertEquals(a.state.value.current.messages, chat.messages)
                assertEquals("Imported draft", draft?.text)
                db.query("SELECT 1 FROM evt WHERE gen=?", "source:$oldReply").use { assertFalse(it.moveToFirst()) }
            }
        } finally {
            release.complete(Unit)
        }
    }

    @Test fun peerFinishesBeforeImportingWindowSaves() {
        val app = isolatedApp()
        val file = seed(app, withAttachment = false)
        val a = attach(app, null, owner, offline)
        screen.runOnIdle { a.openConversation(s.id) }
        val previous = attach(app, null, peer, offline)
        screen.runOnIdle { previous.openConversation(s.id); previous.deleteConversation(t) }
        until("Previous copy removed") { previous.threadStore!!.snapshot(t)?.use { false } ?: true }
        screen.runOnIdle { peer.viewModelStore.clear() }

        val exportS = File(file.parentFile, "S.zip")
        perform(a, "Flush S before the import") { a.exportThread(s.id, exportS) }
        val mutex = HubViewModel::class.java.getDeclaredField("historyLock").run {
            isAccessible = true
            get(a) as Mutex
        }
        val held = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        // Enter the same suspending command as the Settings picker. Before the UI looper can
        // resume it from IO and enqueue its first save, queue a waiter on this window's mutex.
        val imported = screen.runOnIdle {
            val command = a.viewModelScope.async(start = CoroutineStart.UNDISPATCHED) { a.importThread(file) }
            check(!command.isCompleted && mutex.isLocked)
            a.viewModelScope.async(start = CoroutineStart.UNDISPATCHED) {
                mutex.withLock { held.complete(Unit); release.await() }
            }
            command
        }
        val body = ByteArrayOutputStream()
        val connections = AtomicInteger()
        val wire = ResponsesTransport { url ->
            connections.incrementAndGet()
            object : HttpURLConnection(url) {
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy() = false
                override fun getOutputStream() = body
                override fun getResponseCode() = 200
                override fun getContentType() = "text/event-stream"
                override fun getInputStream() = frames("Peer answer", complete = true).byteInputStream()
            }
        }
        try {
            until("Import committed with A's writer held") { imported.isCompleted && held.isCompleted }
            assertEquals(t, runBlocking { imported.await() })
            assertEquals(s.id, a.state.value.current.id)
            val b = attach(app, null, peer) { protocol, prepared, reply ->
                check(protocol == ChatProtocol.ResponsesHttp)
                wire.stream(prepared, reply)
            }
            val model = ProviderModel("test-model", "Fixture")
            screen.runOnIdle {
                b.openConversation(t)
                b.providers.save(Provider("fixture", Mode.Chat, "Fixture", ChatProtocol.ResponsesHttp.label,
                    "https://fixture.invalid/v1", listOf(model)), "fixture-key", model.id)
            }
            assertEquals("Imported draft", b.state.value.draft.text)
            screen.onNodeWithContentDescription("消息输入框").performClick().performTextReplacement("Peer question")
            screen.onNodeWithContentDescription("发送消息").assertIsEnabled().performClick()
            until("B received the complete response") {
                b.state.value.current.messages.lastOrNull()?.let { it.status == Generation.Completed && it.text == "Peer answer" } == true
            }
            assertTrue(body.toString(Charsets.UTF_8.name()).contains("Peer question"))
            screen.runOnIdle { b.setDraft("Peer draft") }
            val exportT = File(file.parentFile, "T.zip")
            perform(b, "B exports its completed turn and draft") { b.exportThread(t, exportT) }
            verifyExport(exportT, t, null)
            val store = requireNotNull(b.threadStore)
            val original = peerRound(store)
            release.complete(Unit)
            perform(a, "A exports its unrelated thread after the queued save") { a.exportThread(s.id, exportS) }
            verifyExport(exportS, s.id, null)
            assertEquals(original, peerRound(store))
            screen.runOnIdle { owner.viewModelStore.clear(); peer.viewModelStore.clear() }
            val cold = attach(app, null, owner, offline)
            screen.runOnIdle { cold.openConversation(t) }
            assertEquals(original.first, cold.state.value.current.messages.map { it.sourceId })
            assertEquals("Peer draft", cold.state.value.draft.text)
            assertEquals(original, peerRound(requireNotNull(cold.threadStore)))
            assertEquals(1, connections.get())
            assertEquals(0, calls.get())
        } finally {
            release.complete(Unit)
        }
    }

    private fun peerRound(store: ThreadChatStore): Pair<List<String>, List<String>> = store.database(t).use { db ->
        val (chat, draft) = db.readChat(t)
        assertEquals(listOf("Identical text", "Peer question", "Peer answer"), chat.messages.map { it.text })
        assertEquals(Generation.Completed, chat.messages.last().status)
        assertEquals("Peer draft", draft?.text)
        db.query("SELECT 1 FROM chat_source WHERE deleted=1").use { assertFalse(it.moveToFirst()) }
        db.query("SELECT 1 FROM evt WHERE kind='VERSION_DELETED'").use { assertFalse(it.moveToFirst()) }
        val generation = "source:" + chat.messages.last().sourceId
        val ids = db.query("""SELECT eid,kind,gen,parent,data FROM evt
            WHERE kind IN ('REQUEST','REQUEST_WRITTEN','ENTITY_END') ORDER BY seq""").use { rows ->
            buildList<String> {
                for ((index, kind) in listOf("REQUEST", "REQUEST_WRITTEN", "ENTITY_END", "ENTITY_END").withIndex()) {
                    assertTrue(rows.moveToNext())
                    assertEquals(kind, rows.getString(1))
                    assertEquals(generation, rows.getString(2))
                    assertEquals(if (index in 1..2) first() else generation, rows.getString(3))
                    if (kind == "ENTITY_END") assertEquals("COMPLETED", JSONObject(rows.getString(4)).getString("outcome"))
                    add(rows.getString(0))
                }
                assertFalse(rows.moveToNext())
            }
        }
        chat.messages.map { it.sourceId } to ids
    }
}
