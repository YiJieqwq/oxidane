package io.hydrion.hub.model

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

    @Test fun conflictingUnconfirmedDraftRemainsInTheComposerAndDoesNotBlockAnotherThread() {
        val app = isolatedApp()
        val disk = ThreadChatStore(AppRestoreStore.current(app).threads(app.filesDir))
        val route = RemoteModel("fixture-provider", "fixture-model")
        val t = Conversation(title = "T", modelRoutes = mapOf(Mode.Chat to route),
            messages = listOf(Message(role = Role.User, text = "Thread T's original message")))
        val s = Conversation(title = "S", messages = listOf(Message(role = Role.User, text = "An independent conversation")))
        val base = Draft("Original draft")
        val local = Draft("  A's first line\nKeep this second line  ", listOf(photo(app)))
        val peerDraft = Draft("B's committed edit")
        val independent = Draft("S's independent draft")
        check(disk.write(HistoryChanges().full(SavedWorkspace(history = listOf(t, s), drafts = mapOf(t.id to base)))))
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
        command(a, "Flush A's opening state") { a.exportThread(t.id, File(files, "original.zip")) }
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

        screen.runOnIdle { a.openConversation(s.id) }
        editor.performClick().performTextReplacement(independent.text)
        until("S autosaves before export can flush it") { stored(s.id).second == independent }
        val archive = File(files, "S.zip")
        command(a, "Export S while A's edit of T is unresolved") { a.exportThread(s.id, archive) }
        val destination = ThreadChatStore(File(files, "imported"))
        val (restored, restoredDraft) = runBlocking { ThreadTransfer(app, destination).importThread(archive) }
        assertEquals(listOf(s.id), destination.load().history.map { it.id })
        assertEquals(s.messages, restored.messages)
        assertEquals(independent, restoredDraft)

        screen.runOnIdle { a.openConversation(t.id) }
        assertLocalDraft()
        assertEquals(peerDraft, b.state.value.draft)
        screen.runOnIdle { peer.viewModelStore.clear(); owner.viewModelStore.clear() }
        val reopened = attach(app, null, owner, stream)
        screen.runOnIdle { reopened.openConversation(t.id) }
        assertEquals(t.messages, reopened.state.value.current.messages)
        assertEquals(peerDraft, reopened.state.value.draft)
        screen.runOnIdle { reopened.openConversation(s.id) }
        assertEquals(independent, reopened.state.value.draft)
        assertEquals(0L, events())
        assertEquals(0, opens.get())
    }
}
