package io.hydrion.hub.timeline

import android.os.Looper
import androidx.compose.ui.test.*
import io.hydrion.hub.R
import io.hydrion.hub.model.*
import io.hydrion.hub.provider.*
import io.hydrion.hub.ui.composer.QuestionPeer
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf

class ChatSessionFlowTest : PlainChatFixture() {
    private fun until(predicate: () -> Boolean) = screen.waitUntil(20_000) {
        shadowOf(Looper.getMainLooper()).idle()
        predicate()
    }

    private fun send(text: String) {
        screen.onNodeWithContentDescription("消息输入框").performClick().performTextReplacement(text)
        screen.onNodeWithContentDescription("发送消息").assertIsEnabled().performClick()
    }

    private fun bubble(id: String, control: Int) {
        screen.onNodeWithTag("message-timeline").performScrollToKey(id)
        screen.onNode(hasContentDescription(screen.activity.getString(control)) and
            hasAnyAncestor(hasTestTag("message-turn-$id"))).performScrollTo().assertIsEnabled().performClick()
    }

    private fun dialogAction(label: Int) = screen.onNode(hasText(screen.activity.getString(label)) and hasClickAction())

    private fun retry(id: String) {
        bubble(id, R.string.turn_retry)
        dialogAction(R.string.turn_retry).assertIsEnabled().performClick()
    }

    private fun input(body: JSONObject): List<JSONObject> =
        body.getJSONArray("input").let { items -> List(items.length(), items::getJSONObject) }

    private data class Written(val generation: String, val slots: List<Int>)

    private fun written(store: ThreadChatStore, thread: String): List<Written> = store.database(thread).use { db ->
        db.query("""SELECT r.gen,w.data FROM evt r LEFT JOIN evt w ON w.parent=r.eid AND w.kind='REQUEST_WRITTEN'
            WHERE r.kind='REQUEST' ORDER BY r.seq""").use { rows ->
            buildList {
                while (rows.moveToNext()) {
                    assertFalse("Every captured request must have a write receipt", rows.isNull(1))
                    val slots = JSONObject(rows.getString(1)).optJSONArray("toolResultSlots")
                    add(Written(rows.getString(0), slots?.let { List(it.length(), it::getInt) }.orEmpty()))
                }
            }
        }
    }

    private fun completedSources(store: ThreadChatStore, thread: String): List<String> = store.database(thread).use { db ->
        db.query("""SELECT e.gen,e.parent,e.turn,e.origin,e.data,g.subject,g.turn
            FROM evt e LEFT JOIN evt g ON g.eid=e.parent AND g.kind='GENERATION'
            WHERE e.kind='ENTITY_END' AND e.parent=e.gen ORDER BY e.seq""").use { rows ->
            buildList {
                while (rows.moveToNext()) {
                    assertFalse("Every end must belong to a recorded generation", rows.isNull(5))
                    val source = rows.getString(5)
                    assertEquals("source:$source", rows.getString(0))
                    assertEquals("source:$source", rows.getString(1))
                    assertEquals(rows.getString(6), rows.getString(2))
                    assertEquals(Origin.CLIENT.name, rows.getString(3))
                    assertEquals(Outcome.COMPLETED.name, JSONObject(rows.getString(4)).getString("outcome"))
                    add(source)
                }
            }
        }
    }

    @Test fun interleavedTurns() {
        val app = isolatedApp()
        val questions = QuestionPeer()
        val captured = CopyOnWriteArrayList<Pair<String, JSONObject>>()
        val waitingA = CountDownLatch(1)
        val releaseA = CountDownLatch(1)
        val waitingB = CountDownLatch(1)
        val releaseB = CountDownLatch(1)
        val bRequests = AtomicInteger()
        val transport = ResponsesTransport { url ->
            object : HttpURLConnection(url) {
                val bytes = ByteArrayOutputStream()
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy() = false
                override fun getOutputStream() = bytes
                override fun getResponseCode() = 200
                override fun getContentType() = "text/event-stream"
                override fun getInputStream() = run {
                    val body = JSONObject(bytes.toString("UTF-8"))
                    captured += url.host to body
                    when (url.host) {
                        "questions-a.invalid" -> {
                            val response = questions.response(url.host, body)
                            if (questions.sent.last().answer != null) {
                                waitingA.countDown()
                                check(releaseA.await(90, TimeUnit.SECONDS)) { "A continuation gate was not released" }
                            }
                            response.byteInputStream()
                        }
                        "questions-b.invalid" -> {
                            val version = bRequests.incrementAndGet()
                            if (version == 2) {
                                waitingB.countDown()
                                check(releaseB.await(90, TimeUnit.SECONDS)) { "B retry gate was not released" }
                            }
                            frames("B reply $version", true).byteInputStream()
                        }
                        else -> error("Unexpected synthetic route")
                    }
                }
            }
        }
        val vm = attach(app, null, transport)
        val store = requireNotNull(vm.threadStore)
        val a = ProviderModel("a-id", "A model", profile = ModelProfile(externalId = "wire-a", abilities = setOf("tools"), budget = 3))
        val b = ProviderModel("b-id", "B model", profile = ModelProfile(externalId = "wire-b"))
        val bProvider = Provider("b", Mode.Chat, "B", ChatProtocol.ResponsesHttp.label,
            "https://questions-b.invalid/v1", listOf(b))
        val aRoute = RemoteModel("a", a.id)
        val bRoute = RemoteModel("b", b.id)
        val aThread = vm.state.value.current.id
        fun read(thread: String) = store.database(thread).use { it.readChat(thread).first }
        fun visible() = vm.state.value.current.messages.last()
        fun expectB(version: Int) = until {
            val reply = vm.state.value.current.messages.lastOrNull()
            reply?.text == "B reply $version" && reply.status == Generation.Completed
        }
        try {
            screen.runOnIdle {
                vm.providers.save(Provider("a", Mode.Chat, "A", ChatProtocol.ResponsesHttp.label,
                    "https://questions-a.invalid/v1", listOf(a)), "fixture-a", a.id)
                vm.providers.save(bProvider, "fixture-b", null)
                vm.providers.configure(Mode.Chat, aRoute, emptyMap())
                vm.setManualPanelTool(vm.state.value.current.assistantId, ManualPanelTool.AskUser, true)
            }
            send("Interleaved A")
            until { vm.questions.pending.value.keys.singleOrNull()?.callId == "shared-call" }
            screen.onNode(hasText("Blue") and hasClickAction() and hasAnyAncestor(hasTestTag("ask-form"))).performScrollTo().performClick()
            screen.onNodeWithTag("ask-submit").performScrollTo().assertIsEnabled().performClick()
            until { waitingA.count == 0L && visible().toolCalls.singleOrNull()?.delivery == ToolResultDelivery.Unconfirmed }
            val aSource = visible().sourceId
            assertEquals(ToolResultDelivery.Unconfirmed, visible().toolCalls.single().delivery)
            assertEquals(listOf(Written("source:$aSource", emptyList()), Written("source:$aSource", listOf(0))), written(store, aThread))

            screen.onNode(hasContentDescription(app.getString(R.string.drawer_new)) and
                hasAnyAncestor(hasTestTag("header-actions-capsule"))).performClick()
            val bThread = vm.state.value.current.id
            assertNotEquals(aThread, bThread)
            screen.runOnIdle { vm.providers.configure(Mode.Chat, bRoute, emptyMap()) }
            send("Interleaved B")
            expectB(1)
            val first = visible()
            retry(first.id)
            until { waitingB.count == 0L }
            val secondSource = visible().sourceId
            assertNotEquals(first.sourceId, secondSource)
            screen.runOnIdle { vm.chooseMessageVersion(first.id, 0) }
            assertEquals(secondSource, visible().sourceId)
            assertEquals(1, vm.state.value.current.versions.getValue(first.id).selected)
            releaseB.countDown()
            expectB(2)
            bubble(first.id, R.string.turn_previous)
            assertEquals(first.sourceId, visible().sourceId)
            screen.runOnIdle { vm.providers.configure(Mode.Chat, aRoute, emptyMap()) }
            assertEquals(aRoute, vm.state.value.current.modelRoutes?.get(Mode.Chat))
            val previousVersions = vm.state.value.current.versions.getValue(first.id)
            val changedModel = b.copy(profile = b.profile.copy(externalId = "different-wire-id"))
            for (changed in listOf(bProvider.copy(protocol = ChatProtocol.ChatCompletionsHttp.label),
                    bProvider.copy(models = listOf(changedModel)))) {
                screen.runOnIdle { vm.providers.save(changed, "fixture-b", null) }
                bubble(first.id, R.string.turn_retry)
                screen.onNodeWithText(app.getString(R.string.turn_resend_unavailable)).assertIsDisplayed()
                dialogAction(R.string.turn_retry).assertIsNotEnabled()
                dialogAction(R.string.settings_cancel).performClick()
                assertEquals(first.sourceId, visible().sourceId)
                assertEquals(previousVersions, vm.state.value.current.versions.getValue(first.id))
                assertEquals(4, captured.size)
            }
            screen.runOnIdle { vm.providers.save(bProvider, "fixture-b", null) }
            retry(first.id)
            expectB(3)
            val third = visible()
            assertEquals(bRoute, third.remoteModel)
            assertEquals(3, setOf(first.sourceId, secondSource, third.sourceId).size)
            bubble(first.id, R.string.turn_previous)
            bubble(first.id, R.string.turn_previous)
            assertEquals(first.sourceId, visible().sourceId)

            assertTrue(completedSources(store, aThread).isEmpty())
            releaseA.countDown()
            until { vm.state.value.history.single { it.id == aThread }.messages.last().status == Generation.Completed }
            assertEquals(bThread, vm.state.value.current.id)
            assertEquals(first.sourceId, visible().sourceId)
            until { read(aThread).messages.last().status == Generation.Completed &&
                read(bThread).versions[first.id]?.let { it.selected == 0 && it.others.size == 2 } == true }
            val savedA = read(aThread).messages.last()
            assertEquals("Finished Interleaved A", savedA.text)
            assertEquals(aSource, savedA.sourceId)
            assertEquals(aRoute, savedA.remoteModel)
            val call = savedA.toolCalls.single()
            assertEquals(0, call.slot)
            assertEquals(ToolCallState.Completed, call.state)
            assertEquals(ToolResultDelivery.Acknowledged, call.delivery)
            val savedB = read(bThread)
            val versions = savedB.versions.getValue(first.id).ordered(savedB.messages.last())
            assertEquals(listOf(first.sourceId, secondSource, third.sourceId), versions.map(Message::sourceId))
            assertEquals(listOf("B reply 1", "B reply 2", "B reply 3"), versions.map(Message::text))
            assertTrue(versions.all { it.status == Generation.Completed && it.remoteModel == bRoute && it.toolCalls.isEmpty() })
            assertEquals(versions.map { Written("source:" + it.sourceId, emptyList()) }, written(store, bThread))
            assertEquals(listOf(aSource), completedSources(store, aThread))
            assertEquals(listOf(first.sourceId, secondSource, third.sourceId), completedSources(store, bThread))

            screen.runOnIdle { vm.openConversation(aThread) }
            assertEquals(aSource, visible().sourceId)
            assertEquals(call, visible().toolCalls.single())
            screen.runOnIdle { vm.openConversation(bThread) }
            assertEquals(first.sourceId, visible().sourceId)
            assertEquals(0, vm.state.value.current.versions.getValue(first.id).selected)
            assertTrue(vm.questions.pending.value.isEmpty())

            assertEquals(listOf("questions-a.invalid", "questions-a.invalid") + List(3) { "questions-b.invalid" }, captured.map { it.first })
            assertEquals(listOf("wire-a", "wire-a", "wire-b", "wire-b", "wire-b"), captured.map { it.second.getString("model") })
            for ((index, write) in captured.withIndex()) {
                val items = input(write.second)
                assertEquals(listOf(if (index < 2) "Interleaved A" else "Interleaved B"),
                    items.filter { it.optString("role") == "user" }.map { it.getString("content") })
                val outputs = items.filter { it.optString("type") == "function_call_output" }
                if (index == 1) {
                    val output = outputs.single()
                    assertEquals("shared-call", output.getString("call_id"))
                    assertEquals(JSONObject(requireNotNull(call.result)).toString(), JSONObject(output.getString("output")).toString())
                    assertEquals("Blue", JSONObject(output.getString("output")).getJSONObject("answers").getJSONObject("pick").getString("value"))
                } else assertTrue(outputs.isEmpty())
            }
        } finally {
            releaseA.countDown()
            releaseB.countDown()
            screen.runOnIdle { owner.viewModelStore.clear() }
        }
    }
}
