package io.hydrion.hub.timeline

import android.app.Application
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.os.Looper
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.test.ext.junit.rules.ActivityScenarioRule
import io.hydrion.hub.MainActivity
import io.hydrion.hub.R
import io.hydrion.hub.model.ChatStream
import io.hydrion.hub.model.Generation
import io.hydrion.hub.model.HistoryFile
import io.hydrion.hub.model.HubViewModel
import io.hydrion.hub.model.Mode
import io.hydrion.hub.model.ResponsesTransport
import io.hydrion.hub.model.WorkspaceLoad
import io.hydrion.hub.provider.ChatProtocol
import io.hydrion.hub.provider.Provider
import io.hydrion.hub.provider.ProviderModel
import io.hydrion.hub.ui.HydrionApp
import io.hydrion.hub.ui.tapInChat
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.SequenceInputStream
import java.net.HttpURLConnection
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS")
abstract class PlainChatFixture(
    @get:Rule val screen: AndroidComposeTestRule<ActivityScenarioRule<MainActivity>, MainActivity> =
        createAndroidComposeRule<MainActivity>(),
) {
    protected val owner = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }

    protected fun historyWriter(vm: HubViewModel): Mutex =
        HubViewModel::class.java.getDeclaredField("historyLock").apply { isAccessible = true }.get(vm) as Mutex

    // Project lookup can hold historyLock across IO and resume on the paused main looper.
    // Queue on the real mutex before pumping Main, even after the editor scope was cleared.
    protected fun lockHistoryWriter(writer: Mutex) {
        val scope = MainScope()
        var acquired = false
        try {
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                writer.lock()
                acquired = true
            }
            if (!acquired) screen.waitUntil(15_000) {
                shadowOf(Looper.getMainLooper()).idle()
                acquired
            }
        } catch (failure: Throwable) {
            if (acquired) writer.unlock()
            throw failure
        } finally {
            scope.cancel()
        }
    }

    @Composable protected open fun AppContent() = HydrionApp()

    protected fun newChatFromHeader() {
        screen.onNodeWithTag("header-more-icon", true).performTouchInput { click() }
        screen.onNodeWithText(screen.activity.getString(R.string.drawer_new)).performClick()
    }

    protected fun answerQuestion(choice: String) {
        screen.tapInChat(screen.onNode(hasText(choice) and hasClickAction() and hasAnyAncestor(hasTestTag("ask-form"))))
        screen.tapInChat(screen.onNodeWithTag("ask-submit"))
    }

    protected fun isolatedApp(): Application {
        val base = screen.activity.applicationContext
        val directory = Files.createTempDirectory(base.cacheDir.toPath(), "plain-chat-").toFile()
        return object : Application() {
            init { attachBaseContext(base) }
            override fun getApplicationContext(): Context = this
            override fun getFilesDir() = directory
            override fun getSharedPreferences(name: String, mode: Int) = base.getSharedPreferences(directory.name + name, mode)
        }
    }

    internal fun attach(app: Application, pilot: PlainChatTimeline?, transport: ResponsesTransport): HubViewModel =
        attach(app, pilot) { protocol, prepared, reply ->
            check(protocol == ChatProtocol.ResponsesHttp)
            transport.stream(prepared, reply)
        }

    internal fun attach(app: Application, pilot: PlainChatTimeline?, stream: ChatStream): HubViewModel =
        attach(app, pilot, owner, stream)

    internal fun attach(app: Application, pilot: PlainChatTimeline?, holder: ViewModelStoreOwner, stream: ChatStream): HubViewModel {
        val vm = screen.runOnIdle {
            val factory = object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = HubViewModel(app, pilot, stream) as T
            }
            ViewModelProvider(holder, factory)[HubViewModel::class.java]
        }
        screen.waitUntil(15_000) { shadowOf(Looper.getMainLooper()).idle(); vm.workspaceLoad.value == WorkspaceLoad.Ready }
        screen.activityRule.scenario.onActivity { activity ->
            activity.setContent {
                key(vm) { CompositionLocalProvider(LocalViewModelStoreOwner provides holder) { AppContent() } }
            }
        }
        return vm
    }

    // SQLite makes a consistent image while the fake stream is gated. Graceful ViewModel teardown
    // may then finalize the old database, but cannot add those facts to the image under test.
    protected fun crashImage(source: File, destination: File) {
        check(destination.mkdir())
        File(source, "manifest.json").copyTo(File(destination, "manifest.json"))
        for (name in listOf("settings", "assets")) check(File(source, name).copyRecursively(File(destination, name)))
        SQLiteDatabase.openDatabase(File(source, "timeline.db").path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            db.execSQL("VACUUM INTO ?", arrayOf(File(destination, "timeline.db").path))
        }
    }

    protected fun frames(text: String, complete: Boolean): String {
        fun event(type: String, key: String, data: Any) = JSONObject().put("type", type).put(key, data)
        val response = JSONObject().put("id", "resp-fixture")
        val item = JSONObject().put("type", "message").put("role", "assistant").put("id", "item-fixture")
        val start = event("response.output_item.added", "item", item).put("output_index", 0)
        val rows = mutableListOf(event("response.created", "response", response), start, start,
            event("response.output_text.delta", "delta", text).put("item_id", "item-fixture").put("output_index", 0))
        if (complete) {
            val full = JSONObject(item.toString()).put("status", "completed").put("content",
                JSONArray().put(JSONObject().put("type", "output_text").put("text", text)))
            val end = event("response.output_item.done", "item", full).put("output_index", 0)
            rows += listOf(end, end, event("response.completed", "response", JSONObject(response.toString())
                .put("status", "completed").put("completed_at", 42).put("output", JSONArray().put(full))))
        }
        return rows.joinToString("") { "data: $it\n\n" }
    }
}

class PlainChatTimelineFlowTest : PlainChatFixture() {
    @Test fun composerSendsPersistInIsolatedThreadDatabasesAndReopenWithoutEffects() {
        val app = isolatedApp()
        val directory = app.filesDir
        val root = File(directory, "isolated").apply { check(mkdir()) }
        val failures = AtomicInteger()
        val pilot = PlainChatTimeline(root) { failures.incrementAndGet() }
        val sent = CopyOnWriteArrayList<ByteArrayOutputStream>()
        val attempts = AtomicInteger()
        val release = CountDownLatch(1)
        val transport = ResponsesTransport { url ->
            val n = attempts.incrementAndGet()
            object : HttpURLConnection(url) {
                override fun connect() = Unit
                override fun disconnect() { if (n == 6) release.countDown() }
                override fun usingProxy() = false
                override fun getOutputStream(): ByteArrayOutputStream {
                    if (n == 4) throw IOException("synthetic pre-dispatch failure")
                    return ByteArrayOutputStream().also(sent::add)
                }
                override fun getResponseCode() = 200
                override fun getContentType() = "text/event-stream"
                override fun getInputStream(): InputStream {
                    val content = if (n == 7) frames("Answer 7", false) +
                        "data: " + JSONObject().put("type", "response.completed").put("response",
                            JSONObject().put("id", "resp-fixture").put("status", "completed")).toString() + "\n\n"
                    else frames("Answer $n", n != 3 && n != 6)
                    val recorded = content.byteInputStream()
                    if (n != 6) return recorded
                    return SequenceInputStream(recorded, object : InputStream() {
                        override fun read(): Int { release.await(20, TimeUnit.SECONDS); return -1 }
                    })
                }
            }
        }
        val vm = attach(app, pilot, transport)
        val model = ProviderModel("fixture-model", "Fixture text")
        screen.runOnIdle {
            vm.providers.save(Provider("fixture-provider", Mode.Chat, "Local fixture", ChatProtocol.ResponsesHttp.label,
                "https://fixture.invalid/v1", listOf(model)), "unit-test-only", model.id)
        }
        fun send(text: String, outcome: Generation) {
            screen.onNodeWithContentDescription("消息输入框").performClick().performTextReplacement(text)
            screen.onNodeWithContentDescription("发送消息").assertIsEnabled().performClick()
            screen.waitUntil(15_000) {
                shadowOf(Looper.getMainLooper()).idle()
                vm.state.value.current.messages.lastOrNull()?.let { it.prompt == text && it.status == outcome } == true
            }
        }
        fun fresh(): String {
            screen.runOnIdle { vm.newConversation() }
            return vm.state.value.current.id
        }
        fun awaitTerminal(id: String, expectedTurns: Int) {
            screen.waitUntil(15_000) {
                shadowOf(Looper.getMainLooper()).idle()
                runBlocking {
                    ThreadTimeline.open(File(root, id)).use { db ->
                        val at = db.watermark()
                        val turns = db.turns(at)
                        turns.size == expectedTurns && turns.all { turn ->
                            db.events(turn.id, at).any { it.kind == FactKind.ENTITY_END && it.parent == turn.id }
                        }
                    }
                }
            }
        }
        try {
            val first = vm.state.value.current.id
            send("Alpha", Generation.Completed)
            awaitTerminal(first, 1)
            send("Beta", Generation.Completed)
            awaitTerminal(first, 2)
            val other = fresh()
            send("Independent", Generation.Error)
            awaitTerminal(other, 1)
            val unsent = fresh()
            send("Never dispatched", Generation.Error)
            awaitTerminal(unsent, 1)
            val broken = fresh()
            check(File(root, broken).createNewFile())
            send("History still works", Generation.Completed)
            assertEquals(1, failures.get())
            assertEquals(5, attempts.get())
            assertEquals(4, sent.size)
            screen.waitUntil(15_000) {
                shadowOf(Looper.getMainLooper()).idle()
                HistoryFile(app).load().history.find { it.id == broken }?.messages?.lastOrNull()?.text == "Answer 5"
            }
            val stopped = fresh()
            screen.onNodeWithContentDescription("消息输入框").performClick().performTextReplacement("Hold open")
            screen.onNodeWithContentDescription("发送消息").performClick()
            screen.waitUntil(15_000) {
                shadowOf(Looper.getMainLooper()).idle()
                vm.state.value.current.messages.last().text == "Answer 6"
            }
            runBlocking {
                ThreadTimeline.open(File(root, stopped)).use { db ->
                    val at = db.watermark()
                    val events = db.events(db.turns(at).single().id, at)
                    assertEquals(1, events.count { it.kind == FactKind.ITEM_BEGIN })
                    assertFalse(events.any { it.kind == FactKind.ITEM_END || it.kind == FactKind.ENTITY_END })
                }
            }
            screen.onNodeWithContentDescription("停止生成").performClick()
            awaitTerminal(stopped, 1)
            runBlocking {
                ThreadTimeline.open(File(root, stopped)).use { db ->
                    val at = db.watermark()
                    val gen = db.events(db.turns(at).single().id, at).single { it.kind == FactKind.GENERATION }
                    val part = db.chat(gen.id, at).last()
                    assertEquals("Answer 6", part.text)
                    assertEquals(Outcome.CANCELLED, part.outcome)
                    assertEquals(Origin.CLIENT, part.terminalOrigin)
                }
            }
            val unknownItemEnd = fresh()
            send("Missing item terminal", Generation.Completed)
            awaitTerminal(unknownItemEnd, 1)
            runBlocking {
                ThreadTimeline.open(File(root, unknownItemEnd)).use { db ->
                    val events = db.events(db.turns(db.watermark()).single().id, db.watermark())
                    assertTrue(events.any { it.kind == FactKind.ENTITY_END && it.origin == Origin.PROVIDER })
                    assertFalse(events.any { it.kind == FactKind.ITEM_END })
                }
            }
            screen.runOnIdle { owner.viewModelStore.clear() }
            val reopened = attach(app, pilot, transport)
            screen.runOnIdle { reopened.openConversation(other) }
            assertEquals("Answer 3", reopened.state.value.current.messages.last().text)
            assertEquals(Generation.Error, reopened.state.value.current.messages.last().status)
            runBlocking {
                ThreadTimeline.open(File(root, first)).use { db ->
                    val at = db.watermark()
                    val turns = db.turns(at).reversed()
                    assertEquals(listOf(1L, 2L), turns.map { it.number })
                    for ((i, turn) in turns.withIndex()) {
                        val events = db.events(turn.id, at)
                        val gen = events.single { it.kind == FactKind.GENERATION }
                        val item = events.single { it.kind == FactKind.ITEM_BEGIN }
                        assertEquals("item-fixture", item.subject)
                        assertEquals(Origin.PROVIDER, item.origin)
                        val end = events.single { it.kind == FactKind.ITEM_END }
                        val resp = events.single { it.kind == FactKind.RESPONSE }
                        assertEquals(resp.id, end.firstObservedResponse)
                        val terminal = events.single { it.parent == resp.id && it.kind == FactKind.ENTITY_END }
                        assertEquals(42_000L, terminal.endedAtMs)
                        assertEquals(Origin.PROVIDER, terminal.origin)
                        assertEquals(Outcome.COMPLETED.name, terminal.outcome)
                        assertTrue(events.none { it.kind.name.startsWith("TOOL") })
                        val body = db.chat(gen.id, at)
                        assertEquals(listOf(if (i == 0) "Alpha" else "Beta", "Answer ${i+1}"), body.map { it.text })
                        val inputs = db.inputs(events.single { it.kind == FactKind.DISPATCH }.id, at)
                        val wire = JSONObject(sent[i].toString("UTF-8")).getJSONArray("input")
                        assertEquals((0 until wire.length()).map { wire.getJSONObject(it).getString("content") }, inputs.map { it.text })
                        assertEquals(if (i == 0) 1 else 3, inputs.size)
                    }
                }
                ThreadTimeline.open(File(root, other)).use { db ->
                    val at = db.watermark()
                    val events = db.events(db.turns(at).single().id, at)
                    val body = db.chat(events.single { it.kind == FactKind.GENERATION }.id, at)
                    assertEquals(listOf("Independent", "Answer 3"), body.map { it.text })
                    assertEquals(Origin.CLIENT, body.last().terminalOrigin)
                    assertEquals(Outcome.INTERRUPTED, body.last().outcome)
                    assertNull(body.last().endedAtMs)
                    assertTrue(events.none { it.kind == FactKind.ENTITY_END && it.origin == Origin.PROVIDER })
                }
                ThreadTimeline.open(File(root, unsent)).use { db ->
                    val events = db.events(db.turns(db.watermark()).single().id, db.watermark())
                    assertTrue(events.none { it.kind in setOf(FactKind.DISPATCH, FactKind.RESPONSE, FactKind.ITEM_BEGIN) })
                }
            }
            assertEquals(7, attempts.get())
            assertEquals(6, sent.size)
        } finally {
            release.countDown()
            screen.runOnIdle { owner.viewModelStore.clear() }
        }
    }
}
