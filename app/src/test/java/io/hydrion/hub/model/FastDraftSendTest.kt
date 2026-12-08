package io.hydrion.hub.model

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.app.Application
import android.database.DatabaseUtils
import android.graphics.Bitmap
import android.os.Looper
import androidx.compose.ui.test.*
import androidx.core.content.FileProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewModelScope
import io.hydrion.hub.R
import io.hydrion.hub.provider.ChatProtocol
import io.hydrion.hub.provider.ModelProfile
import io.hydrion.hub.provider.Provider
import io.hydrion.hub.provider.ProviderModel
import io.hydrion.hub.timeline.PlainChatFixture
import io.hydrion.hub.ui.openConversationTimeline
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.emitAll
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.SQLiteMode

@Config(sdk = [35], qualifiers = "en-rUS-w393dp-h851dp-night-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class FastDraftSendTest : PlainChatFixture() {
    private val peer = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }
    private var imageFile: File? = null
    private val editor get() = screen.onNode(hasContentDescription("消息输入框") and hasSetTextAction())

    @After fun close() {
        screen.runOnIdle { peer.viewModelStore.clear(); owner.viewModelStore.clear() }
        imageFile?.delete()
    }

    @OptIn(ExperimentalTestApi::class)
    private fun until(label: String, condition: () -> Boolean) = screen.waitUntil(label, 15_000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }

    private fun <T> command(vm: HubViewModel, label: String, action: suspend () -> T): T {
        val task = screen.runOnIdle { vm.viewModelScope.async { action() } }
        until(label) { task.isCompleted }
        return runBlocking { task.await() }
    }

    private fun photo(app: Application): Attachment {
        val authority = "${app.packageName}.images"
        requireNotNull(app.contentResolver.acquireContentProviderClient(authority)).close()
        val dir = File(app.cacheDir, "copies").apply { mkdirs() }
        val file = File.createTempFile("draft-conflict-", ".png", dir)
        imageFile = file
        val bitmap = Bitmap.createBitmap(12, 8, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(android.graphics.Color.BLUE)
            file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { bitmap.recycle() }
        val uri = FileProvider.getUriForFile(app, authority, file)
        return Attachment("photo-a", "Draft photo.png", uri.toString(), mimeType = "image/png")
    }

    @Test fun conflictingUnconfirmedDraftRemainsInTheComposerAndDoesNotBlockAnotherThread() = conflict(false)
    @Test fun leavingRejectedFirstDraftThroughNewChatStillAllowsExportAndAutosave() = conflict(true)

    private fun conflict(abandon: Boolean) {
        val app = isolatedApp()
        val disk = ThreadChatStore(AppRestoreStore.current(app).threads(app.filesDir))
        val route = RemoteModel("fixture-provider", "fixture-model")
        val t = Conversation(title = "T", modelRoutes = mapOf(Mode.Chat to route),
            messages = if (abandon) emptyList() else listOf(Message(role = Role.User, text = "Thread T's original message")))
        val s = Conversation(title = "S", messages = listOf(Message(role = Role.User, text = "An independent conversation")))
        val base = Draft("Original draft")
        val local = Draft("  A's first line\nKeep this second line  ", listOf(photo(app)))
        val peerDraft = Draft("B's committed edit")
        val independent = Draft("S's independent draft")
        check(disk.write(HistoryChanges().full(SavedWorkspace(history = if (abandon) listOf(s) else listOf(t, s), unsent = t.takeIf { abandon }, drafts = mapOf(t.id to base)))))
        fun stored(id: String) = disk.database(id).use { it.readChat(id) }
        fun events() = disk.database(t.id).use { DatabaseUtils.queryNumEntries(it, "evt") }

        val opens = AtomicInteger()
        val transport = ResponsesTransport { opens.incrementAndGet(); error("Rejected send reached the HTTP transport") }
        val stream: ChatStream = { protocol, request, reply ->
            check(protocol == ChatProtocol.ResponsesHttp)
            transport.stream(request, reply)
        }
        val a = attach(app, null, owner, stream)
        val model = ProviderModel(route.modelId, "Fixture vision", profile = ModelProfile(input = setOf("text", "image")))
        screen.runOnIdle {
            a.providers.save(Provider(route.providerId, Mode.Chat, "Fixture", ChatProtocol.ResponsesHttp.label,
                "https://fixture.invalid/v1", listOf(model)), "synthetic-test-only", model.id)
            a.openConversation(t.id)
        }
        val files = Files.createTempDirectory(app.cacheDir.toPath(), "fast-draft-").toFile()
        command(a, "Flush A's opening state") { a.exportThread(s.id, File(files, "original.zip")) }
        val b = attach(app, null, peer, stream)
        screen.runOnIdle { b.openConversation(t.id) }
        assertEquals(base, b.state.value.draft)
        val decodedPhoto = hasContentDescription("图片附件") and
            hasAnyAncestor(hasTestTag("draftImage:${local.attachments.single().id}"))
        fun assertLocalDraft() {
            editor.assertTextEquals(local.text)
            screen.onNode(decodedPhoto, useUnmergedTree = true).assertIsDisplayed()
            assertEquals(local, a.state.value.draft)
            assertEquals(t.messages, a.state.value.current.messages)
        }

        // Hold A's writer before B commits. A still has the old base when the user taps Send.
        val writer = historyWriter(a)
        runBlocking { writer.lock() }
        val warning = try {
            editor.performClick().performTextReplacement(peerDraft.text)
            until("B's edit reached SQLite") { stored(t.id).second == peerDraft }
            assertSame(a, attach(app, null, owner, stream))
            assertEquals(base, a.state.value.draft)
            val conflict = screen.runOnIdle {
                a.viewModelScope.async(start = CoroutineStart.UNDISPATCHED) {
                    a.notice.first { it == app.getString(R.string.chat_draft_conflict) }
                }
            }
            editor.performClick().performTextReplacement(local.text)
            screen.runOnIdle { a.addAttachment(local.attachments.single()) }
            until("The composer decoded A's attached PNG") {
                screen.onAllNodes(decodedPhoto, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
            assertLocalDraft()
            assertFalse("No conflict was acknowledged before the tap", conflict.isCompleted)
            screen.onNodeWithContentDescription("发送消息").assertIsEnabled().performClick()
            assertLocalDraft()
            conflict
        } finally { writer.unlock() }

        until("A receives the conflict for this draft") { warning.isCompleted }
        assertLocalDraft()
        assertEquals(0, opens.get())
        assertEquals(t.messages, stored(t.id).first.messages)
        assertEquals(peerDraft, stored(t.id).second)
        assertEquals(0L, events())

        if (abandon) {
            screen.onNodeWithTag("header-drawer-capsule").performClick()
            screen.onNodeWithTag("drawer-new-chat").performClick()
            until("New creates a fresh editor") { a.state.value.current.id != t.id }
        }
        screen.runOnIdle { a.openConversation(s.id) }
        editor.performClick().performTextReplacement(independent.text)
        until("S autosaves before export can flush it") { stored(s.id).second == independent }
        val archive = File(files, "S.zip")
        if (abandon) {
            screen.openConversationTimeline()
            screen.onNodeWithContentDescription("Thread data management").performClick()
            screen.onNodeWithText("Export current thread").performClick()
            val host = shadowOf(screen.activity)
            var picker: Intent? = null
            until("S reaches the document picker") {
                picker = host.nextStartedActivityForResult?.intent
                picker != null
            }
            assertEquals(Intent.ACTION_CREATE_DOCUMENT, picker!!.action)
            val uri = Uri.parse("content://fixture/exported-s")
            val output = ByteArrayOutputStream()
            screen.runOnIdle {
                shadowOf(screen.activity.contentResolver).registerOutputStream(uri, output)
                host.receiveResult(picker, Activity.RESULT_OK, Intent().setData(uri))
            }
            until("S was written to the chosen document") {
                screen.onAllNodesWithText(app.getString(R.string.thread_export_done)).fetchSemanticsNodes().isNotEmpty()
            }
            archive.writeBytes(output.toByteArray())
        } else command(a, "Export S while A's edit of T is unresolved") { a.exportThread(s.id, archive) }
        val destination = ThreadChatStore(File(files, "imported"))
        val (restored, restoredDraft) = runBlocking { ThreadTransfer(app, destination).importThread(archive) }
        assertEquals(listOf(s.id), destination.load().history.map { it.id })
        assertEquals(s.messages, restored.messages)
        assertEquals(independent, restoredDraft)

        if (!abandon) {
            screen.runOnIdle { a.openConversation(t.id) }
            assertLocalDraft()
        }
        assertEquals(peerDraft, b.state.value.draft)
        screen.runOnIdle { peer.viewModelStore.clear(); owner.viewModelStore.clear() }
        val reopened = attach(app, null, owner, stream)
        screen.runOnIdle { if (abandon && reopened.state.value.current.id != t.id) reopened.newConversation() else reopened.openConversation(t.id) }
        assertEquals(t.messages, reopened.state.value.current.messages)
        assertEquals(peerDraft, reopened.state.value.draft)
        screen.runOnIdle { reopened.openConversation(s.id) }
        assertEquals(independent, reopened.state.value.draft)
        assertEquals(0L, events())
        assertEquals(0, opens.get())
    }

    @Test fun committedContextChangeRejectsStaleSend() = rejectStale(editAfterClick = false)
    @Test fun contextChangeWhileSendIsQueuedRejectsStaleSend() = rejectStale(editAfterClick = true)
    @Test fun peerDraftChangedAwayAndBackCannotBeConsumedByQueuedSend() = rejectStale(editAfterClick = true, aba = true)

    private fun rejectStale(editAfterClick: Boolean, aba: Boolean = false) {
        val app = isolatedApp()
        val disk = ThreadChatStore(AppRestoreStore.current(app).threads(app.filesDir))
        val route = RemoteModel("p", "m")
        val excluded = Message(role = Role.User, text = "excluded synthetic history")
        val keep = Message(role = Role.User, text = "retained synthetic history")
        val chat = Conversation(title = "Scope", modelRoutes = mapOf(Mode.Chat to route), messages = listOf(excluded, keep))
        val draft = Draft("line one\nline two", listOf(photo(app)))
        check(disk.write(HistoryChanges().full(SavedWorkspace(history = listOf(chat), drafts = mapOf(chat.id to draft)))))
        val opens = AtomicInteger()
        val transport = ResponsesTransport { opens.incrementAndGet(); error("unexpected connection") }
        val stream: ChatStream = { _, request, reply -> transport.stream(request, reply) }
        val b = attach(app, null, peer, stream)
        val a = attach(app, null, owner, stream)
        val model = ProviderModel("m", "vision", profile = ModelProfile(input = setOf("text", "image")))
        screen.runOnIdle {
            b.openConversation(chat.id)
            a.providers.save(Provider("p", Mode.Chat, "p", ChatProtocol.ResponsesHttp.label, "https://fixture.invalid/v1", listOf(model)), "fixture", "m")
            a.openConversation(chat.id)
        }
        fun stored() = disk.database(chat.id).use { it.readChat(chat.id) }
        fun peerEdit() {
            if (aba) {
                screen.runOnIdle { b.setDraft("different") }
                until("peer's intermediate draft committed") { stored().second?.text == "different" }
                screen.runOnIdle { b.setDraft(draft.text) }
                until("peer's return to original text committed") { stored().second == draft }
            } else {
                screen.runOnIdle { b.setContextStart(keep.id) }
                until("peer's narrower context committed") { stored().first.contextStart == keep.id }
            }
        }
        val warning = screen.runOnIdle {
            a.viewModelScope.async(start = CoroutineStart.UNDISPATCHED) { a.notice.first { it != null } }
        }
        val gate = historyWriter(a)
        runBlocking { gate.lock() }
        try {
            if (!editAfterClick) peerEdit()
            screen.onNodeWithContentDescription("发送消息").assertIsEnabled().performClick()
            if (editAfterClick) peerEdit()
        } finally { gate.unlock() }
        until("the local send decision is visible") { warning.isCompleted || opens.get() > 0 }
        assertEquals("stale input never opens a transport", 0, opens.get())
        val notice = runBlocking { warning.await() }.orEmpty()
        assertTrue(notice, notice.contains(if (aba) "draft" else "context", ignoreCase = true))
        editor.assertTextEquals(draft.text)
        assertEquals(draft, a.state.value.draft)
        assertEquals(chat.messages, stored().first.messages)
        assertEquals(draft, stored().second)
        assertEquals(0L, disk.database(chat.id).use { DatabaseUtils.queryNumEntries(it, "evt") })
    }

    private enum class Boundary { BeforeOpen, BeforeBody, OpeningStream, AfterWrite, Reloaded }

    @Test fun narrowerScopeAfterAcceptancePreventsOpeningAndRestoresInput() = dispatchBoundary(Boundary.BeforeOpen)
    @Test fun narrowerScopeAfterOpenPreventsBodyAndRequestFact() = dispatchBoundary(Boundary.BeforeBody)
    @Test fun narrowerScopeDuringHttpHandshakePreventsBodyAndRetainsArmedFact() = dispatchBoundary(Boundary.OpeningStream)
    @Test fun narrowerScopeAfterWriteLeavesTheStartedExchangeIntact() = dispatchBoundary(Boundary.AfterWrite)
    @Test fun reloadedChatSendsOnlyTheRetainedHistory() = dispatchBoundary(Boundary.Reloaded)

    private fun dispatchBoundary(boundary: Boundary) {
        val app = isolatedApp()
        val disk = ThreadChatStore(AppRestoreStore.current(app).threads(app.filesDir))
        val excluded = Message(role = Role.User, text = "synthetic-excluded")
        val keep = Message(role = Role.User, text = "synthetic-retained")
        val route = RemoteModel("fixture", "vision")
        val t = Conversation(title = "Boundary", messages = listOf(excluded, keep), modelRoutes = mapOf(Mode.Chat to route))
        val draft = Draft("line one\nline two", listOf(photo(app)))
        check(disk.write(HistoryChanges().full(SavedWorkspace(history = listOf(t), drafts = mapOf(t.id to draft)))))
        val reached = CompletableDeferred<Unit>()
        val proceed = CountDownLatch(1)
        val opens = AtomicInteger()
        val bytes = ByteArrayOutputStream()
        fun pause() {
            reached.complete(Unit)
            check(proceed.await(15, TimeUnit.SECONDS))
        }
        val transport = ResponsesTransport { url ->
            opens.incrementAndGet()
            if (boundary == Boundary.BeforeBody) pause()
            object : HttpURLConnection(url) {
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy() = false
                override fun getOutputStream(): ByteArrayOutputStream {
                    if (boundary == Boundary.OpeningStream) pause()
                    return bytes
                }
                override fun getResponseCode(): Int {
                    if (boundary == Boundary.AfterWrite) pause()
                    return 200
                }
                override fun getContentType() = "text/event-stream"
                override fun getInputStream() = frames("response", true).byteInputStream()
            }
        }
        val waiting = CompletableDeferred<Unit>()
        val stream: ChatStream = { _, request, reply ->
            flow {
                if (boundary == Boundary.BeforeOpen) {
                    reached.complete(Unit)
                    waiting.await()
                }
                emitAll(transport.stream(request, reply))
            }
        }
        val b = attach(app, null, peer, stream)
        fun current() = disk.database(t.id).use { it.readChat(t.id) }
        fun narrow() {
            screen.runOnIdle { b.openConversation(t.id); b.setContextStart(keep.id) }
            until("narrower anchor is committed") { current().first.contextStart == keep.id }
        }
        if (boundary == Boundary.Reloaded) narrow()
        val a = attach(app, null, owner, stream)
        val model = ProviderModel(route.modelId, "Vision", profile = ModelProfile(input = setOf("text", "image")))
        screen.runOnIdle {
            a.providers.save(Provider(route.providerId, Mode.Chat, "fixture", ChatProtocol.ResponsesHttp.label,
                "https://fixture.invalid/v1", listOf(model)), "fixture", model.id)
            a.openConversation(t.id)
        }
        try {
            screen.onNodeWithContentDescription("发送消息").performClick()
            if (boundary != Boundary.Reloaded) {
                until("turn accepted and request at controlled boundary") { reached.isCompleted }
                assertEquals(4, current().first.messages.size)
                narrow()
            }
        } finally {
            proceed.countDown()
            waiting.complete(Unit)
        }
        fun facts(kind: String) = disk.database(t.id).use { DatabaseUtils.queryNumEntries(it, "evt", "kind=?", arrayOf(kind)) }
        if (boundary != Boundary.Reloaded && boundary != Boundary.AfterWrite) {
            until("original input restored with a reload notice") {
                a.errors.value[t.id] == app.getString(R.string.chat_context_changed) && current().second == draft
            }
            editor.assertTextEquals(draft.text)
            assertEquals(draft.attachments, a.state.value.draft.attachments)
            assertEquals(if (boundary == Boundary.BeforeOpen) 0 else 1, opens.get())
            assertEquals(0, bytes.size())
            assertEquals(if (boundary == Boundary.OpeningStream) 1L else 0L, facts("REQUEST"))
            assertEquals(0, facts("REQUEST_WRITTEN"))
        } else {
            until("accepted request completes once") { facts("ENTITY_END") == 1L }
            assertEquals(1, opens.get())
            assertEquals(1, facts("REQUEST"))
            assertEquals(1, facts("REQUEST_WRITTEN"))
            assertEquals(Generation.Completed, current().first.messages.last().status)
            val wire = bytes.toString("UTF-8")
            assertTrue(wire.contains(keep.text))
            assertEquals(boundary == Boundary.AfterWrite, wire.contains(excluded.text))
        }
        assertEquals(keep.id, current().first.contextStart)
    }

}
