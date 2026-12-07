package io.hydrion.hub.timeline

import android.os.Looper
import androidx.compose.ui.test.*
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import io.hydrion.hub.R
import io.hydrion.hub.model.*
import io.hydrion.hub.ui.openConversationTimeline
import io.hydrion.hub.provider.ChatProtocol
import io.hydrion.hub.provider.Provider
import io.hydrion.hub.provider.ProviderModel
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.SequenceInputStream
import java.net.HttpURLConnection
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf

class ChatOwnerTest : PlainChatFixture() {
    private inner class Exchange(val partial: String) {
        val waiting = CountDownLatch(1)
        val release = CountDownLatch(1)
        val disconnected = CountDownLatch(1)

        fun body(): InputStream {
            val prefix = frames(partial, false)
            val ending = frames(partial, true).removePrefix(prefix)
            val gated = object : ByteArrayInputStream(ending.encodeToByteArray()) {
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    waiting.countDown()
                    check(release.await(60, TimeUnit.SECONDS)) { "Synthetic response was never released" }
                    if (disconnected.count == 0L) throw IOException("Synthetic connection closed")
                    return super.read(buffer, offset, length)
                }
            }
            return SequenceInputStream(prefix.byteInputStream(), gated)
        }
    }

    private data class Terminal(val id: String, val seq: Long, val origin: Origin, val outcome: Outcome)

    private fun ends(store: ThreadChatStore, thread: String, source: String): List<Terminal> =
        store.database(thread).use { db ->
            db.query("SELECT eid,seq,origin,data,parent FROM evt WHERE kind='ENTITY_END' AND gen=?", "source:$source").use { rows ->
                buildList {
                    while (rows.moveToNext()) {
                        assertEquals("source:$source", rows.getString(4))
                        add(Terminal(rows.getString(0), rows.getLong(1), Origin.valueOf(rows.getString(2)),
                            Outcome.valueOf(JSONObject(rows.getString(3)).getString("outcome"))))
                    }
                }
            }
        }

    private fun read(store: ThreadChatStore, thread: String, source: String): Message =
        store.database(thread).use { it.readChat(thread).first.messages.single { row -> row.sourceId == source } }

    @OptIn(ExperimentalTestApi::class)
    private fun until(label: String, condition: () -> Boolean) = screen.waitUntil(label, 20_000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }

    private fun send(vm: HubViewModel, prompt: String, exchange: Exchange): Message {
        screen.onNodeWithContentDescription("消息输入框").performClick().performTextReplacement(prompt)
        screen.onNodeWithContentDescription("发送消息").assertIsEnabled().performClick()
        until("Partial HTTP response for $prompt") {
            exchange.waiting.count == 0L && vm.state.value.current.messages.lastOrNull()?.text == exchange.partial
        }
        val reply = vm.state.value.current.messages.last()
        val thread = vm.state.value.current.id
        val store = requireNotNull(vm.threadStore)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        until("Partial body checkpoint for $prompt") { read(store, thread, reply.sourceId).let { it.status.isActive && it.text == exchange.partial } }
        store.database(thread).use { db ->
            db.query("""SELECT w.gen FROM evt r LEFT JOIN evt w ON w.parent=r.eid AND w.kind='REQUEST_WRITTEN'
                WHERE r.kind='REQUEST' AND r.gen=?""", "source:" + reply.sourceId).use {
                assertTrue(it.moveToFirst())
                assertEquals("source:" + reply.sourceId, it.getString(0))
                assertFalse(it.moveToNext())
            }
        }
        assertTrue(ends(store, thread, reply.sourceId).isEmpty())
        return reply
    }

    @Test fun ownerClear() {
        val app = isolatedApp()
        val stopped = Exchange("User stopped here")
        val cleared = Exchange("Owner closed here")
        val live = Exchange("Other owner keeps reading")
        val exchanges = listOf(stopped, cleared, live)
        val calls = AtomicInteger()
        val stream = ResponsesTransport { url ->
            val exchange = exchanges[calls.getAndIncrement()]
            object : HttpURLConnection(url) {
                override fun connect() = Unit
                override fun usingProxy() = false
                override fun disconnect() { exchange.disconnected.countDown(); exchange.release.countDown() }
                override fun getOutputStream() = ByteArrayOutputStream()
                override fun getResponseCode() = 200
                override fun getContentType() = "text/event-stream"
                override fun getInputStream() = exchange.body()
            }
        }
        val peerOwner = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }
        val model = ProviderModel("owner", "Fixture")
        val provider = Provider("fixture", Mode.Chat, "Local fixture", ChatProtocol.ResponsesHttp.label,
            "https://fixture.invalid/v1", listOf(model))
        val vm = attach(app, null, stream)
        val store = requireNotNull(vm.threadStore)
        val thread = vm.state.value.current.id
        try {
            screen.runOnIdle { vm.providers.save(provider, "fixture-key", model.id) }
            val manual = send(vm, "Explicit stop", stopped)
            screen.onNodeWithContentDescription("停止生成").performClick()
            until("Explicit Stop has one durable end") { ends(store, thread, manual.sourceId).isNotEmpty() }
            val manualEnd = ends(store, thread, manual.sourceId).single()
            assertEquals(Origin.CLIENT, manualEnd.origin)
            assertEquals(Outcome.CANCELLED, manualEnd.outcome)
            val active = send(vm, "Owner teardown", cleared)

            val peer = attach(app, null, peerOwner) { protocol, prepared, reply ->
                check(protocol == ChatProtocol.ResponsesHttp)
                stream.stream(prepared, reply)
            }
            val peerStore = requireNotNull(peer.threadStore)
            assertEquals(store.root, peerStore.root)
            assertEquals(store.processId, peerStore.processId)
            screen.runOnIdle {
                peer.newConversation()
                peer.providers.save(provider, "fixture-key", model.id)
            }
            val peerThread = peer.state.value.current.id
            assertNotEquals(thread, peerThread)
            val peerReply = send(peer, "Independent owner", live)

            screen.runOnIdle { owner.viewModelStore.clear() }
            until("Clearing this owner closes its HTTP stream") { cleared.disconnected.count == 0L }
            until("Owner teardown commits an end for its written generation") { ends(store, thread, active.sourceId).isNotEmpty() }
            val ownerEnd = ends(store, thread, active.sourceId).single()
            assertEquals(Origin.CLIENT, ownerEnd.origin)
            assertEquals(Outcome.INTERRUPTED, ownerEnd.outcome)
            assertEquals(listOf(manualEnd), ends(store, thread, manual.sourceId))
            assertTrue(ends(peerStore, peerThread, peerReply.sourceId).isEmpty())
            assertTrue(peer.state.value.current.messages.last().status.isActive)
            assertTrue(read(peerStore, peerThread, peerReply.sourceId).status.isActive)
            assertEquals(1L, live.disconnected.count)

            live.release.countDown()
            until("Unrelated owner finishes from its original response") { ends(peerStore, peerThread, peerReply.sourceId).isNotEmpty() }
            val peerEnd = ends(peerStore, peerThread, peerReply.sourceId).single()
            assertEquals(Origin.CLIENT, peerEnd.origin)
            assertEquals(Outcome.COMPLETED, peerEnd.outcome)
            assertEquals(live.partial, read(peerStore, peerThread, peerReply.sourceId).text)
            screen.runOnIdle { peerOwner.viewModelStore.clear() }

            repeat(2) {
                val reopened = attach(app, null, stream)
                val disk = requireNotNull(reopened.threadStore)
                assertEquals(store.processId, disk.processId)
                screen.runOnIdle { reopened.openConversation(thread) }
                val restored = reopened.state.value.current.messages.single { it.sourceId == active.sourceId }
                assertEquals(cleared.partial, restored.text)
                assertTrue(active.sourceId in reopened.state.value.current.recoveredInterruptedSources)
                assertFalse(manual.sourceId in reopened.state.value.current.recoveredInterruptedSources)
                assertFalse(restored.status.isActive)
                assertEquals(restored.text, read(disk, thread, active.sourceId).text)
                assertFalse(read(disk, thread, active.sourceId).status.isActive)
                assertEquals(listOf(ownerEnd), ends(disk, thread, active.sourceId))
                assertEquals(listOf(manualEnd), ends(disk, thread, manual.sourceId))
                assertEquals(listOf(peerEnd), ends(disk, peerThread, peerReply.sourceId))
                if (it == 1) {
                    screen.openConversationTimeline()
                    val card = hasTestTag("preview-card:turn:" + active.replyTo)
                    val interrupted = hasAnyAncestor(card) and hasText(app.getString(R.string.recorded_interrupted))
                    until("Reopened Timeline displays this interrupted turn") {
                        screen.onAllNodes(interrupted, useUnmergedTree = true).fetchSemanticsNodes().size == 1
                    }
                    screen.onNode(interrupted, useUnmergedTree = true).assertIsDisplayed()
                }
                assertEquals(3, calls.get())
                screen.runOnIdle { owner.viewModelStore.clear() }
            }
        } finally {
            exchanges.forEach { it.release.countDown() }
            screen.runOnIdle { owner.viewModelStore.clear(); peerOwner.viewModelStore.clear() }
        }
    }
}
