package io.hydrion.hub.model

import android.os.Looper
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewModelScope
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
import org.robolectric.annotation.SQLiteMode

@Config(sdk = [35], qualifiers = "en-rUS-w393dp-h851dp-night-mdpi")
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class ThreadDraftConflictTest : PlainChatFixture() {
    private val peer = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }
    private val requests = AtomicInteger()
    private val offline: ChatStream = { _, _, _ -> requests.incrementAndGet(); error("Unexpected transport") }

    @After fun close() = screen.runOnIdle { peer.viewModelStore.clear(); owner.viewModelStore.clear() }

    @OptIn(ExperimentalTestApi::class)
    private fun until(label: String, condition: () -> Boolean) = screen.waitUntil(label, 15_000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }

    private fun <T> command(vm: HubViewModel, label: String, operation: suspend () -> T): T {
        val task = screen.runOnIdle { vm.viewModelScope.async { operation() } }
        until(label) { task.isCompleted }
        return runBlocking { task.await() }
    }

    private fun enterDraft(text: String) {
        screen.onNodeWithContentDescription("消息输入框").performClick().performTextReplacement(text)
    }

    @Test fun conflictingDraftDoesNotBlockAnotherThread() {
        val app = isolatedApp()
        val disk = ThreadChatStore(AppRestoreStore.current(app).threads(app.filesDir))
        val s = Conversation(title = "S", messages = listOf(Message(role = Role.User, text = "Independent conversation")))
        val t = Conversation(title = "T", messages = listOf(Message(role = Role.User, text = "Reimported conversation")))
        val baseDraft = Draft("Original T draft")
        val peerDraft = Draft("B committed draft on T")
        val localDraft = Draft("A unsaved draft on T")
        val independent = Draft("A committed draft on S")
        assertTrue(disk.write(HistoryChanges().full(SavedWorkspace(history = listOf(s, t), drafts = mapOf(t.id to baseDraft)))))
        val files = Files.createTempDirectory(app.cacheDir.toPath(), "drafts-").toFile()
        val savedT = File(files, "T.zip")
        val a = attach(app, null, owner, offline)
        screen.runOnIdle { a.openConversation(s.id) }
        command(a, "Export T") { a.exportThread(t.id, savedT) }
        val previous = attach(app, null, peer, offline)
        screen.runOnIdle { previous.openConversation(s.id); previous.deleteConversation(t.id) }
        until("Deletion committed") { disk.snapshot(t.id)?.use { false } ?: true }
        screen.runOnIdle { peer.viewModelStore.clear() }
        assertEquals(t.id, command(a, "Reimport T") { a.importThread(savedT) })
        screen.runOnIdle { a.openConversation(t.id) }
        assertEquals(baseDraft, a.state.value.draft)

        val b = attach(app, null, peer, offline)
        screen.runOnIdle { b.openConversation(t.id) }
        assertEquals(baseDraft, b.state.value.draft)
        enterDraft(peerDraft.text)
        fun saved(id: String) = disk.database(id).use { it.readChat(id).second }
        until("B's draft committed") { saved(t.id) == peerDraft }

        assertSame(a, attach(app, null, owner, offline))
        assertEquals(baseDraft, a.state.value.draft)
        val conflict = screen.runOnIdle {
            a.viewModelScope.async(start = CoroutineStart.UNDISPATCHED) { a.notice.first { it != null } }
        }
        enterDraft(localDraft.text)
        until("A reports its conflicting save") { conflict.isCompleted }
        assertEquals(localDraft, a.state.value.draft)
        assertEquals(peerDraft, saved(t.id))

        screen.runOnIdle { a.openConversation(s.id) }
        enterDraft(independent.text)
        // Observe autosave before an explicit export can flush the editor.
        until("S autosaved while T still had an unresolved edit") { saved(s.id) == independent }
        assertEquals(peerDraft, saved(t.id))
        val savedS = File(files, "S.zip")
        command(a, "Export S with T unresolved") { a.exportThread(s.id, savedS) }
        val clean = ThreadChatStore(File(files, "restored"))
        val (restored, draft) = runBlocking { ThreadTransfer(app, clean).importThread(savedS) }
        assertEquals(listOf(s.id), clean.load().history.map { it.id })
        assertEquals(s.messages, restored.messages)
        assertEquals(independent, draft)
        screen.runOnIdle { a.openConversation(t.id) }
        assertEquals(localDraft, a.state.value.draft)
        assertEquals(peerDraft, b.state.value.draft)
        assertEquals(peerDraft, saved(t.id))
        // A can export S, but must not present T's peer-owned draft as its own saved edit.
        val unresolved = File(files, "unresolved.zip")
        val rejected = command(a, "Export own conflicting draft") { runCatching { a.exportThread(t.id, unresolved) } }
        assertTrue(rejected.exceptionOrNull() is IllegalStateException)
        assertFalse(unresolved.exists())
        screen.runOnIdle { a.send("synthetic") }
        assertEquals(localDraft, a.state.value.draft)
        assertEquals(t.messages, a.state.value.current.messages)

        screen.runOnIdle { peer.viewModelStore.clear(); owner.viewModelStore.clear() }
        val cold = attach(app, null, owner, offline)
        screen.runOnIdle { cold.openConversation(t.id) }
        assertEquals(t.messages, cold.state.value.current.messages)
        assertEquals(peerDraft, cold.state.value.draft)
        screen.runOnIdle { cold.openConversation(s.id) }
        assertEquals(s.messages, cold.state.value.current.messages)
        assertEquals(independent, cold.state.value.draft)
        assertEquals(0, requests.get())
    }
}
