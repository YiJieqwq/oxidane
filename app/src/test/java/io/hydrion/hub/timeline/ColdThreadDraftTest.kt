package io.hydrion.hub.timeline

import android.database.sqlite.SQLiteDatabase
import android.os.Looper
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import io.hydrion.hub.model.*
import io.hydrion.hub.provider.ChatProtocol
import io.hydrion.hub.provider.Provider
import io.hydrion.hub.provider.ProviderModel
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf

class ColdThreadDraftTest : PlainChatFixture() {
    @Test fun coldDraftAfterNewerImport() = draftAcrossWindows(importedAt = 3)

    @Test fun coldDraftAfterOlderImport() = draftAcrossWindows(importedAt = 0)

    @OptIn(ExperimentalTestApi::class)
    private fun draftAcrossWindows(importedAt: Long) {
        val app = isolatedApp()
        val model = ProviderModel("fixture-model", "Fixture")
        val provider = Provider("fixture", Mode.Chat, "Local fixture", ChatProtocol.ResponsesHttp.label,
            "https://fixture.invalid/v1", listOf(model))
        fun seed(name: String, at: Long) = Conversation(title = name, updatedAt = at,
            modelRoutes = mapOf(Mode.Chat to RemoteModel(provider.id, model.id)),
            messages = listOf(Message(role = Role.User, text = "Seed $name")))
        val a = seed("A", 2)
        val b = seed("B", 1)
        val c = seed("C", importedAt)
        val appended = listOf(a, b, c).map { it.id }
        val displayed = if (importedAt > a.updatedAt) listOf(c.id, a.id, b.id) else appended
        val prepared = ThreadChatStore(File(app.filesDir, "seed"))
        val donor = ThreadChatStore(File(app.filesDir, "donor"))
        check(prepared.write(HistoryChanges().full(SavedWorkspace(history = listOf(a, b)))))
        check(donor.write(HistoryChanges().full(SavedWorkspace(history = listOf(c)))))
        val archive = File(app.filesDir, "c.zip")
        runBlocking {
            ThreadTransfer(app, donor).export(c.id, archive)
            assertEquals(c.id, ThreadTransfer(app, prepared).importThread(archive).first.id)
        }
        // Capture the committed import before any editor can publish a sorted projection.
        val live = File(prepared.root, sharedStoreFolder)
        val root = AppRestoreStore.current(app).threads(app.filesDir)
        val cold = File(root, sharedStoreFolder).apply { check(mkdirs()) }
        check(File(live, "files").copyRecursively(File(cold, "files")))
        SQLiteDatabase.openDatabase(File(live, "threads.sqlite").path, null, SQLiteDatabase.OPEN_READWRITE).use {
            it.execSQL("VACUUM INTO ?", arrayOf(File(cold, "threads.sqlite").path))
        }
        val disk = ThreadChatStore(root)
        fun order() = disk.load().history.map { it.id }
        assertEquals(appended, order())

        val requests = CopyOnWriteArrayList<ByteArrayOutputStream>()
        val transport = ResponsesTransport { url ->
            object : HttpURLConnection(url) {
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy() = false
                override fun getResponseCode() = 200
                override fun getContentType() = "text/event-stream"
                override fun getOutputStream() = ByteArrayOutputStream().also(requests::add)
                override fun getInputStream() = frames("Reply to B", true).byteInputStream()
            }
        }
        val stream: ChatStream = { protocol, request, reply ->
            check(protocol == ChatProtocol.ResponsesHttp)
            transport.stream(request, reply)
        }
        val peer = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }
        fun waitFor(label: String, condition: () -> Boolean) = screen.waitUntil(label, 20_000) {
            shadowOf(Looper.getMainLooper()).idle()
            condition()
        }
        fun facts(target: ThreadChatStore, id: String) = target.database(id).use { db ->
            db.query("SELECT kind,eid,parent,gen,data FROM evt WHERE kind IN ('REQUEST','REQUEST_WRITTEN','ENTITY_END') ORDER BY seq").use { rows ->
                buildList { while (rows.moveToNext()) add(rows.columnNames.indices.map(rows::getString)) }
            }
        }
        try {
            val first = attach(app, null, owner, stream)
            val second = attach(app, null, peer, stream)
            assertEquals(displayed, first.state.value.history.map { it.id })
            assertEquals(displayed, second.state.value.history.map { it.id })
            screen.runOnIdle {
                first.openConversation(a.id)
                second.openConversation(b.id)
                second.providers.save(provider, "fixture-key", model.id)
            }
            assertEquals(appended, order())
            val input = screen.onNodeWithTag("chat-draft-editor")
            input.performClick().performTextReplacement("Peer sends once")
            screen.onNodeWithContentDescription("发送消息").assertIsEnabled().performClick()
            waitFor("B's response, terminal event and recency are durable") {
                second.notice.value != null || second.errors.value[b.id] != null ||
                    (facts(disk, b.id).count { it.first() == "ENTITY_END" } == 2 &&
                        disk.database(b.id).use { it.readChat(b.id).first.messages.last().status == Generation.Completed } &&
                        order().first() == b.id)
            }
            assertNull(second.notice.value)
            assertNull(second.errors.value[b.id])
            val committed = disk.load()
            val publishedOrder = committed.history.map { it.id }
            assertEquals(b.id, publishedOrder.first())
            val reply = committed.history.first().messages.last()
            assertEquals("Reply to B", reply.text)
            assertEquals(Generation.Completed, reply.status)
            val recorded = facts(disk, b.id)
            assertEquals(listOf("REQUEST", "REQUEST_WRITTEN", "ENTITY_END", "ENTITY_END"), recorded.map { it.first() })
            assertEquals(recorded[0][1], recorded[2][2])
            assertEquals(recorded[0][3], recorded[3][2])
            assertTrue(requests.single().toString("UTF-8").contains("Peer sends once"))

            assertSame(first, attach(app, null, owner, stream))
            val draft = "A's unsent draft"
            assertEquals(a.id, first.state.value.current.id)
            assertEquals(displayed, first.state.value.history.map { it.id })
            input.performClick().performTextReplacement(draft)
            waitFor("A's first save after cold restore published its draft or surfaced an error") {
                first.notice.value != null || disk.database(a.id).use { it.readChat(a.id).second?.text == draft }
            }
            assertEquals("A's durable draft (save notice: ${first.notice.value})",
                draft, disk.database(a.id).use { it.readChat(a.id).second?.text })
            assertNull(first.notice.value)
            fun verify(target: ThreadChatStore) {
                val saved = target.load()
                assertEquals(publishedOrder, saved.history.map { it.id })
                assertEquals(committed.history, saved.history)
                assertEquals(draft, saved.drafts[a.id]?.text)
                assertTrue(saved.drafts[b.id]?.text.isNullOrEmpty())
                assertEquals(recorded, facts(target, b.id))
                assertTrue(facts(target, a.id).isEmpty())
                assertTrue(facts(target, c.id).isEmpty())
                assertEquals(1, requests.size)
            }
            verify(disk)
            screen.runOnIdle { owner.viewModelStore.clear(); peer.viewModelStore.clear() }
            val reopened = attach(app, null, owner, stream)
            verify(requireNotNull(reopened.threadStore))
            screen.runOnIdle { reopened.openConversation(a.id) }
            assertEquals(draft, reopened.state.value.draft.text)
            assertEquals(WorkspaceLoad.Ready, reopened.workspaceLoad.value)
        } finally {
            screen.runOnIdle { owner.viewModelStore.clear(); peer.viewModelStore.clear() }
        }
    }
}
