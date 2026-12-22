package io.hydrion.hub.model

import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Looper
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import io.hydrion.hub.MainActivity
import io.hydrion.hub.R
import io.hydrion.hub.timeline.PlainChatFixture
import io.hydrion.hub.timeline.query
import io.hydrion.hub.ui.settings.BackupSettings
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf

// Queue recomposition on the test scheduler when a backup resumes from Dispatchers.IO.
class PeerBackupDraftTest : PlainChatFixture(createAndroidComposeRule<MainActivity>()) {
    private var backupWindow by mutableStateOf<HubViewModel?>(null)

    @Composable override fun AppContent() {
        backupWindow?.let { BackupSettings(it, {}) } ?: super.AppContent()
    }

    @OptIn(ExperimentalTestApi::class)
    private fun until(label: String, condition: () -> Boolean) = screen.waitUntil(label, 20_000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }

    @Test fun mergedChatZipMakesOtherEditorReadOnly() = mergeWhileEditing(pending = false)

    @Test fun mergedChatZipLetsOtherEditorCopyUncommittedDraft() = mergeWhileEditing(pending = true)

    private fun mergeWhileEditing(pending: Boolean) {
        val app = isolatedApp()
        val db = ThreadChatStore(AppRestoreStore.current(app).threads(app.filesDir))
        fun thread(title: String, at: Long) = Conversation(title = title, updatedAt = at,
            messages = listOf(Message(role = Role.User, text = "$title message")))
        val original = thread("Original", 3)
        val sibling = thread("Sibling", 2)
        val unchanged = thread("Unchanged", 1)
        val incoming = Conversation(title = "Imported thread", messages = listOf(Message(role = Role.User, text = "Imported message")))
        val siblingOld = "Saved sibling draft"
        val siblingNew = "  Unsaved sibling\nsecond line  "
        val unaffected = "Other saved draft"
        check(db.write(HistoryChanges().full(SavedWorkspace(history = listOf(original, sibling, unchanged),
            drafts = mapOf(sibling.id to Draft(siblingOld), unchanged.id to Draft(unaffected)),
            lastThreads = mapOf(original.assistantId to original.id)))))
        val oldDraft = "Draft already saved before the import"
        val newDraft = "$oldDraft; edited in the first window"
        val input = screen.onNodeWithContentDescription("消息输入框")
        val peer = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }
        val calls = AtomicInteger()
        val stream: ChatStream = { _, _, _ -> calls.incrementAndGet(); error("Editing and importing are offline") }
        fun draft() = db.database(original.id).use { it.readChat(original.id).second?.text }
        fun label(id: Int) = app.getString(id)
        fun present(text: String) = screen.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
        var lockedWriter: Mutex? = null
        try {
            val a = attach(app, null, owner, stream)
            assertEquals(original.id, a.state.value.current.id)
            input.performClick().performTextReplacement(oldDraft)
            until("First editor's original draft is on disk") { draft() == oldDraft }

            val b = attach(app, null, peer, stream)
            assertEquals(oldDraft, b.state.value.draft.text)
            val archive = runBlocking { b.backups.export(b.backups.workDirectory(), SavedWorkspace(history = listOf(incoming))) }
            val zip = archive.readBytes()
            assertSame(a, attach(app, null, owner, stream))
            if (pending) {
                val writer = HubViewModel::class.java.getDeclaredField("historyLock").let {
                    it.isAccessible = true
                    it.get(a) as Mutex
                }
                // Block only window A's writer. B may commit the verified backup normally.
                runBlocking { writer.lock() }
                lockedWriter = writer
                screen.runOnIdle { a.openConversation(sibling.id) }
                input.performClick().performTextReplacement(siblingNew)
                assertEquals(siblingNew, a.state.value.draft.text)
                assertEquals(siblingOld, db.database(sibling.id).use { it.readChat(sibling.id).second?.text })
                screen.runOnIdle { a.openConversation(original.id) }
                input.performClick().performTextReplacement(newDraft)
                assertEquals(newDraft, a.state.value.draft.text)
                assertEquals(oldDraft, draft())
            }
            val host = shadowOf(screen.activity)
            screen.runOnIdle { backupWindow = b }
            screen.onNodeWithText(label(R.string.backup_chat_label)).performScrollTo().performClick()
            screen.onNodeWithText(label(R.string.backup_preview)).performScrollTo().performClick()
            val pick = requireNotNull(host.nextStartedActivityForResult).intent
            assertEquals(Intent.ACTION_OPEN_DOCUMENT, pick.action)
            val uri = Uri.parse("content://fixture/peer-chat.zip")
            screen.runOnIdle {
                shadowOf(app.contentResolver).registerInputStream(uri, zip.inputStream())
                host.receiveResult(pick, Activity.RESULT_OK, Intent().setData(uri))
            }
            until("Chat ZIP preview is ready") { present(label(R.string.backup_apply)) || present(label(R.string.backup_failed)) }
            screen.onNodeWithText(label(R.string.backup_apply)).performScrollTo().assertIsEnabled().performClick()
            until("Settings reports completion of the chat archive merge") {
                present(label(R.string.backup_restored)) || present(label(R.string.backup_failed))
            }
            screen.onNodeWithText(label(R.string.backup_restored)).assertExists()
            val committed = db.load()
            assertEquals(setOf(original.id, sibling.id, unchanged.id, incoming.id), committed.history.map { it.id }.toSet())
            assertEquals(oldDraft, committed.drafts[original.id]?.text)
            screen.runOnIdle { backupWindow = null }
            val recovery = hasTestTag("replaced-workspace")
            until("The original window exposes a read-only recovery screen") {
                screen.onAllNodes(recovery).fetchSemanticsNodes().isNotEmpty()
            }
            screen.onNode(recovery).assertExists()
            screen.onNode(hasText("Reopen the app", substring = true) and
                hasText("Copy", substring = true) and hasAnyAncestor(recovery)).assertExists()
            input.assertDoesNotExist()
            screen.onAllNodes(hasSetTextAction()).assertCountEquals(0)
            val expectedText = if (pending) newDraft else oldDraft
            val clipboard = screen.activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            fun copyDraft(thread: Conversation, expected: String) {
                val recoveryText = hasTestTag("recovery-draft-text:${thread.id}")
                screen.onNode(recovery).performScrollToNode(recoveryText)
                screen.onNode(recoveryText).assertTextEquals(expected)
                val copy = hasTestTag("recovery-copy-draft:${thread.id}")
                screen.onNode(recovery).performScrollToNode(copy)
                screen.onNode(copy).assertIsEnabled().performClick()
                val clip = requireNotNull(clipboard.primaryClip)
                assertEquals(1, clip.itemCount)
                assertEquals(expected, clip.getItemAt(0).text.toString())
            }
            copyDraft(original, expectedText)
            if (pending) copyDraft(sibling, siblingNew)
            else screen.onNodeWithTag("recovery-copy-draft:${sibling.id}").assertDoesNotExist()
            // Search the full lazy list using the same operation that located both positive cases.
            assertThrows(AssertionError::class.java) {
                screen.onNode(recovery).performScrollToNode(hasTestTag("recovery-draft-text:${unchanged.id}"))
            }
            screen.onNodeWithText(unaffected).assertDoesNotExist()
            lockedWriter?.unlock()
            lockedWriter = null
            screen.runOnIdle { owner.viewModelStore.clear(); peer.viewModelStore.clear() }
            val reopened = attach(app, null, owner, stream)
            val reopenedStore = requireNotNull(reopened.threadStore)
            val saved = reopenedStore.load()
            assertEquals(committed, saved)
            assertEquals(oldDraft, saved.drafts[original.id]?.text)
            assertEquals(siblingOld, saved.drafts[sibling.id]?.text)
            assertEquals(unaffected, saved.drafts[unchanged.id]?.text)
            assertEquals("Imported message", saved.history.single { it.id == incoming.id }.messages.single().text)
            screen.runOnIdle { reopened.openConversation(original.id) }
            input.assertTextContains(oldDraft)
            screen.onNode(recovery).assertDoesNotExist()
            for (id in listOf(original.id, sibling.id, unchanged.id, incoming.id)) reopenedStore.database(id).use {
                assertFalse(it.query("SELECT 1 FROM evt WHERE kind = 'REQUEST'").use { rows -> rows.moveToFirst() })
            }
            assertEquals(0, calls.get())
        } finally {
            lockedWriter?.unlock()
            screen.runOnIdle { owner.viewModelStore.clear(); peer.viewModelStore.clear() }
        }
    }
}
