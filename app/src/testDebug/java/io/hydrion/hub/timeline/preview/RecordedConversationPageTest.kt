package io.hydrion.hub.timeline.preview

import android.content.res.Resources
import android.os.Looper
import androidx.compose.ui.test.*
import io.hydrion.hub.R
import io.hydrion.hub.model.*
import io.hydrion.hub.provider.ChatProtocol
import io.hydrion.hub.provider.Provider
import io.hydrion.hub.provider.ProviderModel
import io.hydrion.hub.timeline.*
import io.hydrion.hub.ui.openConversationTimeline
import io.hydrion.hub.ui.returnFromTimeline
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf

class RecordedConversationPageTest : PlainChatFixture() {
    private fun tag(id: String) = screen.onNodeWithTag(id, useUnmergedTree = true)
    private fun timeline() {
        screen.onNodeWithContentDescription(screen.activity.getString(R.string.conversation_timeline)).performClick()
        tag("thread-timeline").assertIsDisplayed()
    }

    private fun within(text: String) = hasText(text) and hasAnyAncestor(hasTestTag("thread-timeline"))
    private fun awaitText(text: String) {
        screen.waitUntil(15_000) { screen.onAllNodes(within(text), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun recordedAndDefaultTimelinesUseTheirOwnSourcesAfterChatRestart() {
        val app = isolatedApp()
        val root = File(app.filesDir, "isolated").apply { check(mkdir()) }
        val source = PlainChatTimeline(root) { fail("unexpected write failure") }
        val attempts = AtomicInteger()
        val transport = ResponsesTransport { url ->
            val index = attempts.incrementAndGet()
            check(index <= 2) { "Reading the timeline dispatched a request" }
            object : HttpURLConnection(url) {
                override fun connect() = Unit
                override fun usingProxy() = false
                override fun disconnect() = Unit
                override fun getOutputStream() = ByteArrayOutputStream()
                override fun getResponseCode() = 200
                override fun getContentType() = "text/event-stream"
                override fun getInputStream() = frames("Recorded answer $index", index == 1).byteInputStream()
            }
        }
        val vm = attach(app, source, transport)
        val model = ProviderModel("fixture-model", "Fixture text")
        screen.runOnIdle {
            vm.providers.save(Provider("fixture-provider", Mode.Chat, "Local fixture", ChatProtocol.ResponsesHttp.label,
                "https://fixture.invalid/v1", listOf(model)), "unit-test-only", model.id)
        }
        fun send(prompt: String, status: Generation): String {
            screen.onNodeWithContentDescription("消息输入框").performClick().performTextReplacement(prompt)
            screen.onNodeWithContentDescription("发送消息").performClick()
            screen.waitUntil(15_000) {
                shadowOf(Looper.getMainLooper()).idle()
                vm.state.value.current.messages.lastOrNull()?.let { it.prompt == prompt && it.status == status } == true
            }
            val id = vm.state.value.current.id
            screen.waitUntil(15_000) {
                HistoryFile(app).load().history.find { it.id == id }?.messages?.lastOrNull()?.status == status
            }
            return id
        }
        fun fromDrawer(title: String) {
            tag("header-drawer-capsule").performTouchInput { click() }
            val row = hasText(title) and hasClickAction() and hasAnyAncestor(hasTestTag("drawer-conversation-list"))
            tag("drawer-conversation-list").performScrollToNode(hasText(title))
            screen.onNode(row).performClick()
            screen.waitForIdle()
        }
        fun horizon(id: String) = runBlocking { ThreadTimeline.open(File(root, id)).use { it.watermark() } }
        try {
            val first = send("First orchard", Generation.Completed)
            newChatFromHeader()
            val second = send("Second meadow", Generation.Error)
            val before = listOf(horizon(first), horizon(second))
            screen.runOnIdle { owner.viewModelStore.clear() }
            val reopened = attach(app, source, transport)
            fromDrawer("First orchard")
            timeline()
            awaitText("Completed")
            screen.onNode(within("Second meadow"), true).assertDoesNotExist()
            tag("page-search-editor").performClick().performTextReplacement("answer 1")
            awaitText("Provider · Completed")
            screen.onNode(within("Recorded answer 1"), true).assertIsDisplayed()
            tag("page-search-count").assertTextEquals("1/1")
            screen.returnFromTimeline()
            fromDrawer("Second meadow")
            timeline()
            awaitText("Interrupted")
            screen.onNode(within("First orchard"), true).assertDoesNotExist()
            screen.onNode(within("Completed"), true).assertDoesNotExist()
            tag("page-search-editor").performClick().performTextReplacement("answer 2")
            awaitText("Local observation · Interrupted")
            screen.onNode(within("Recorded answer 2"), true).assertIsDisplayed()
            assertEquals(before, listOf(horizon(first), horizon(second)))
            assertTrue(reopened.questions.pending.value.isEmpty())
            for (id in listOf(first, second)) runBlocking {
                ThreadTimeline.open(File(root, id)).use { db ->
                    val at = db.watermark()
                    assertFalse(db.events(db.turns(at).single().id, at).any { it.kind.name.startsWith("TOOL_") })
                }
            }

            // Existing chat history is nonempty in both modes. An empty isolation root must stay empty.
            val unused = File(app.filesDir, "empty-root").apply { check(mkdir()) }
            screen.runOnIdle { owner.viewModelStore.clear() }
            attach(app, PlainChatTimeline(unused) { fail() }, transport)
            fromDrawer("Second meadow")
            timeline()
            awaitText("No recorded turns")
            tag("page-search-count").assertTextEquals("0")
            assertTrue(unused.listFiles()!!.isEmpty())
            runBlocking {
                ThreadTimeline.create(unused, second, TimelineSettings("assistant", "provider", "text")).use {
                    assertEquals(0L, it.watermark())
                }
            }
            screen.returnFromTimeline()
            timeline()
            awaitText("No recorded turns")
            tag("page-search-count").assertTextEquals("0")

            screen.runOnIdle { owner.viewModelStore.clear() }
            val normal = attach(app, null, transport)
            assertTrue(normal.state.value.history.none { it.id == first || it.id == second })
            screen.openConversationTimeline()
            awaitText("No recorded turns")
            tag("page-search-count").assertTextEquals("0")
            for (label in listOf("First orchard", "Second meadow", "Recorded answer 1", "Recorded answer 2")) {
                screen.onNode(within(label), true).assertDoesNotExist()
            }
            assertEquals(2, attempts.get())
        } finally {
            screen.runOnIdle { owner.viewModelStore.clear() }
        }
    }

    @Test fun earlierTurnsExtendTheVisibleSnapshotAndItsSearch() {
        val app = isolatedApp()
        val root = File(app.filesDir, "isolated").apply { check(mkdir()) }
        val source = PlainChatTimeline(root) { fail() }
        val vm = attach(app, source, ResponsesTransport { error("Timeline read dispatched a request") })
        val thread = vm.state.value.current.id
        fun turns(range: IntRange) = range.flatMap { n ->
            listOf(Observation("t$n", TimelineFact.Turn, n.toLong()),
                Observation("g$n", TimelineFact.Generation("t$n"), n.toLong()),
                Observation("u$n", TimelineFact.Input("g$n", "Prompt number $n."), n.toLong()))
        }
        try {
            runBlocking { ThreadTimeline.create(root, thread, TimelineSettings("assistant", "provider", "text")).use {
                it.append(turns(1..17))
            } }
            // An unsent chat shows the mode picker. Use its ordinary swipe into thread info.
            screen.openConversationTimeline()
            awaitText("Earlier turns")
            // Only 16 cards are loaded, but the frozen snapshot contains all 17 turns.
            tag("page-search-count").assertTextEquals("17")
            tag("page-search-total").assertTextEquals("17")
            val field = tag("page-search-editor")
            field.performClick().performTextReplacement("Prompt number 1.")
            tag("page-search-count").assertTextEquals("0/0")
            tag("page-search-total").assertTextEquals("17")
            runBlocking { ThreadTimeline.open(File(root, thread)).use { it.append(turns(18..18)) } }
            screen.onNode(within("Earlier turns") and hasClickAction()).performClick()
            awaitText("Turn 1")
            tag("page-search-count").assertTextEquals("1/1")
            tag("page-search-total").assertTextEquals("17")
            tag("page-match:t1").assertIsDisplayed()
            awaitText("Outcome not recorded")
            field.performTextReplacement("Prompt number 18.")
            tag("page-search-count").assertTextEquals("0/0")
            field.performTextClearance()
            tag("page-search-count").assertTextEquals("17")
            screen.onNode(within("Earlier turns"), true).assertDoesNotExist()
        } finally {
            screen.runOnIdle { owner.viewModelStore.clear() }
        }
    }

    @Test fun frozenPagesReadOffMainAndValidateThreadIdentity() {
        val app = isolatedApp()
        val source = PlainChatTimeline(app.filesDir) { fail() }
        val settings = TimelineSettings("assistant", "provider", "text")
        val projections = AtomicInteger()
        val base = app.resources
        @Suppress("DEPRECATION")
        val resources = object : Resources(base.assets, base.displayMetrics, base.configuration) {
            override fun getString(id: Int, vararg formatArgs: Any?): String {
                check(Looper.myLooper() != Looper.getMainLooper()) { "Projected on the UI thread" }
                projections.incrementAndGet()
                return super.getString(id, *formatArgs)
            }
        }
        fun read(at: Long? = null, before: Long = Long.MAX_VALUE, thread: String = "alpha"): RecordedPage =
            screen.runOnIdle { runBlocking { source.readPage(thread, at, before, resources, ZoneOffset.UTC, limit = 2) } }
        runBlocking {
            ThreadTimeline.create(app.filesDir, "alpha", settings).use { db ->
                fun turn(n: Int) = listOf(
                    Observation("turn$n", TimelineFact.Turn, n.toLong()),
                    Observation("gen$n", TimelineFact.Generation("turn$n"), n.toLong()),
                    Observation("input$n", TimelineFact.Input("gen$n", "Prompt $n"), n.toLong()),
                )
                for (n in 1..3) db.append(turn(n))
                val latest = read()
                assertEquals(listOf(2L, 3L), latest.cards.map { it.turn.number })
                assertNull(latest.cards.last().outcome)
                db.append(turn(4))
                val oldest = read(latest.at, latest.cards.first().turn.seq)
                assertEquals(listOf(1L), oldest.cards.map { it.turn.number })
                assertEquals(latest.last, oldest.last)
                assertTrue(read(latest.at, oldest.cards.single().turn.seq).cards.isEmpty())
                assertEquals(listOf(3L, 4L), read().cards.map { it.turn.number })
            }
        }
        assertTrue(projections.get() > 0)
        assertTrue(File(app.filesDir, "alpha").renameTo(File(app.filesDir, "wrong")))
        assertThrows(IllegalArgumentException::class.java) { read(thread = "wrong") }
        assertThrows(IllegalArgumentException::class.java) { read(thread = "../wrong") }
        assertTrue(read(thread = "absent").cards.isEmpty())
        assertFalse(File(app.filesDir, "absent").exists())
    }
}
