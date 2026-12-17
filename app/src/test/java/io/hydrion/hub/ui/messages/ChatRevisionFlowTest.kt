package io.hydrion.hub.ui.messages

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Looper
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.view.drawToBitmap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import io.hydrion.hub.ui.openConversationTimeline
import io.hydrion.hub.ui.openInteractionContext
import io.hydrion.hub.ui.closeInteractionContext
import io.hydrion.hub.ui.contextBack
import io.hydrion.hub.MainActivity
import io.hydrion.hub.R
import io.hydrion.hub.model.*
import io.hydrion.hub.provider.ChatProtocol
import io.hydrion.hub.provider.ModelProfile
import io.hydrion.hub.provider.Provider
import io.hydrion.hub.provider.ProviderModel
import io.hydrion.hub.ui.HydrionApp
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-h915dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ChatRevisionFlowTest {
    @get:Rule val screen = createAndroidComposeRule<MainActivity>()
    private val owner = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }
    private val requests = CopyOnWriteArrayList<String>()
    private lateinit var vm: HubViewModel
    private val question = "First question"
    private val older = "Earlier answer"
    private val newer = "Newer answer"
    private val laterQ = "Later original question"
    private val laterA = "Later original answer"
    private val currentModel = ProviderModel("current", "Current model", profile = ModelProfile(externalId = "current-wire"))
    private val olderModel = ProviderModel("older", "Earlier model", profile = ModelProfile(externalId = "earlier-wire"))
    private val currentRoute = RemoteModel("fixture", currentModel.id)

    private fun awaitHost(condition: () -> Boolean) = screen.waitUntil(15_000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }

    private fun open(protocol: ChatProtocol, raster: RichRaster? = null, olderRouteKnown: Boolean = true, stream: ((Message) -> Flow<Message>)? = null) {
        val host = screen.activity
        val directory = Files.createTempDirectory(host.cacheDir.toPath(), "revision-flow-").toFile()
        val app = object : Application() {
            init { attachBaseContext(host.applicationContext) }
            override fun getApplicationContext(): Context = this
            override fun getFilesDir() = directory
            override fun getSharedPreferences(name: String, mode: Int) = baseContext.getSharedPreferences(directory.name + name, mode)
        }
        val provider = Provider(currentRoute.providerId, Mode.Chat, "Fixture", protocol.label, "https://fixture.invalid/v1",
            listOf(currentModel, olderModel))
        val q = Message(id = "q", role = Role.User, text = question)
        val a = Message(id = "a", role = Role.Assistant, text = older, replyTo = q.id, model = olderModel.name,
            remoteModel = RemoteModel(provider.id, olderModel.id),
            parameters = if (olderRouteKnown) mapOf("model" to "earlier-wire", CHAT_PROTOCOL_PARAMETER to protocol.name) else emptyMap())
        val q2 = Message(id = "q2", role = Role.User, text = laterQ)
        val a2 = Message(id = "a2", role = Role.Assistant, text = laterA, replyTo = q2.id)
        val chat = Conversation(id = "source", title = "Garden (3)", messages = listOf(q, a, q2, a2),
            contextStart = q.id, modelRoutes = mapOf(Mode.Chat to currentRoute))
            .appendVersion(a, a.copy(text = newer, remoteModel = currentRoute, model = currentModel.name,
                parameters = mapOf("model" to "current-wire", CHAT_PROTOCOL_PARAMETER to protocol.name)))
        val store = ThreadChatStore(AppRestoreStore.current(app).threads(app.filesDir))
        assertTrue(store.write(HistoryChanges().full(SavedWorkspace(listOf(chat, Conversation(title = "Garden (1)", archived = true)),
            drafts = mapOf(chat.id to Draft(text = "Parked original draft"))))))
        // Exercise the shipped UI, provider validation and both JSON encoders. Only the socket boundary is replaced.
        screen.runOnIdle {
            val factory = object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = HubViewModel(app) { _, request, pending ->
                    requests.add(request.body.toString())
                    stream?.invoke(pending) ?: flowOf(pending.copy(status = Generation.Completed, text = "Fixture response " + requests.size))
                } as T
            }
            vm = ViewModelProvider(owner, factory)[HubViewModel::class.java]
        }
        awaitHost { vm.workspaceLoad.value != WorkspaceLoad.Reading }
        assertEquals(WorkspaceLoad.Ready, vm.workspaceLoad.value)
        screen.activityRule.scenario.onActivity { activity ->
            vm.providers.save(provider, "offline-fixture", currentModel.id)
            vm.openConversation(chat.id)
            activity.setContent {
                CompositionLocalProvider(LocalViewModelStoreOwner provides owner,
                    LocalRichRaster provides (raster ?: LocalRichRaster.current)) { HydrionApp() }
            }
        }
    }

    @After fun close() { screen.runOnIdle { owner.viewModelStore.clear() } }

    private fun bubble(id: String, control: Int) {
        screen.onNodeWithTag("message-timeline").performScrollToKey(id)
        screen.onNode(hasContentDescription(screen.activity.getString(control)) and hasAnyAncestor(hasTestTag("message-turn-" + id)))
            .performScrollTo().assertIsEnabled().performClick()
    }

    private fun action(id: Int) = screen.onNode(hasText(screen.activity.getString(id)) and hasClickAction())

    private fun send(text: String) {
        screen.onNodeWithContentDescription("消息输入框").performClick().performTextReplacement(text)
        screen.onNodeWithContentDescription("发送消息").assertIsEnabled().performClick()
    }

    @Test fun retryOnAnOlderReplyWithUnknownRouteShowsTheReasonAndKeepsTheVersion() {
        open(ChatProtocol.ResponsesHttp, olderRouteKnown = false)
        bubble("a", R.string.turn_previous)
        bubble("a", R.string.turn_retry)
        screen.onNodeWithText(screen.activity.getString(R.string.turn_retry_route_unknown)).assertIsDisplayed()
        action(R.string.turn_retry).assertIsNotEnabled()
        action(R.string.settings_cancel).performClick()
        screen.runOnIdle {
            val restored = vm.state.value.current
            assertEquals(older, restored.messages.single { it.id == "a" }.text)
            assertEquals(0, restored.versions.getValue("a").selected)
            assertTrue(requests.isEmpty())
        }
    }

    @Test fun contextPreviewTracksLiveSelectionAndAgreesWithTheNextSerializedRequest() {
        open(ChatProtocol.ResponsesHttp)
        val instruction = "Synthetic private instruction"
        fun limit(count: Int) = screen.runOnIdle {
            val assistant = vm.state.value.assistants.single()
            assertTrue(vm.updateAssistant(assistant.id, assistant.name, assistant.avatarText, instruction, assistant.chatModel, count))
        }
        limit(3)
        screen.runOnIdle { vm.setContextStart("q2") }
        val before = vm.state.value
        val catalog = vm.providers.catalog.value
        fun forecast() = screen.runOnIdle {
            val state = vm.state.value
            val chat = state.current
            nextContextPreview(vm.contextMessages(chat), chat.versions, chat.contextStart,
                state.assistants.single().contextLimit, vm.providers.catalog.value.selectedEntry(Mode.Chat), state.isGenerating)
        }
        assertEquals(listOf(PreviewDisposition.BeforeStart, PreviewDisposition.BeforeStart, PreviewDisposition.Included,
            PreviewDisposition.Included), forecast().rows.map { it.disposition })
        assertEquals(2, forecast().rows[1].version)
        assertEquals(before, vm.state.value)
        assertEquals(catalog, vm.providers.catalog.value)
        assertTrue(requests.isEmpty())
        limit(2)
        assertEquals(1, forecast().included)
        assertEquals(PreviewDisposition.OutsideLimit, forecast().rows[2].disposition)
        val privateRef = "synthetic-opaque-handle"
        screen.runOnIdle {
            val provider = vm.providers.catalog.value.selectedEntry(Mode.Chat)!!.second
            val hosted = olderModel.copy(profile = olderModel.profile.copy(requestBody = """{"previous_response_id":"$privateRef"}"""))
            vm.providers.save(provider.copy(models = listOf(currentModel, hosted)), "offline-fixture", currentModel.id)
            vm.providers.configure(Mode.Chat, RemoteModel(provider.id, hosted.id), emptyMap())
        }
        assertEquals(PreviewScope.Hosted, forecast().scope)
        assertTrue(forecast().rows.isEmpty())
        screen.runOnIdle {
            val provider = vm.providers.catalog.value.selectedEntry(Mode.Chat)!!.second
            val custom = olderModel.copy(profile = olderModel.profile.copy(requestBody = """{"metadata":{"sample":"$privateRef"}}"""))
            vm.providers.save(provider.copy(models = listOf(currentModel, custom)), "offline-fixture", currentModel.id)
        }
        assertTrue(forecast().candidatesOnly)
        screen.runOnIdle { vm.providers.configure(Mode.Chat, currentRoute, emptyMap()) }
        assertFalse(forecast().candidatesOnly)
        assertEquals(1, forecast().included)
        screen.runOnIdle {
            assertEquals(before.current.messages, vm.state.value.current.messages)
            assertEquals(before.current.versions, vm.state.value.current.versions)
            assertEquals(before.draft, vm.state.value.draft)
            assertTrue(requests.isEmpty())
        }
        // The shipped sender builds this JSON; only the final transport is an in-memory fixture.
        send("Next fixture question")
        assertEquals(listOf("system" to instruction, "assistant" to laterA, "user" to "Next fixture question"),
            wire(1, "input", "current-wire"))
    }

    @Test fun chipSeparatesVisibleHistoryFromThisWireInputAndNeverReusesThePreviousReceipt() {
        val first = "Count the lamps"
        val next = "查书"
        val release = mapOf(first to CompletableDeferred<Unit>(), next to CompletableDeferred<Unit>())
        open(ChatProtocol.ResponsesHttp) { pending -> flow {
            val counts = if (pending.prompt == first) """{"input_tokens":73,"output_tokens":21,"total_tokens":94,"input_tokens_details":{"cached_tokens":0},"output_tokens_details":{"reasoning_tokens":4}}"""
                else """{"total_tokens":999}"""
            val event = """{"type":"response.completed","response":{"status":"completed","usage":$counts,"output":[{"type":"message","id":"answer","content":[{"type":"output_text","text":"Ready"}]}]}}"""
            readResponsesEvents(("data: " + event + "\n\n").reader().buffered(), pending) { part ->
                emit(part)
                if (part.status.isActive) release.getValue(pending.prompt).await()
            }
        } }
        screen.runOnIdle {
            val a = vm.state.value.assistants.single()
            assertTrue(vm.updateAssistant(a.id, a.name, a.avatarText, "Compare items", a.chatModel, 1))
            vm.setContextStart("q2")
        }

        fun checkInput(value: String, source: String, estimated: Boolean) {
            val count = (if (estimated) "≈" else "") + value
            screen.onNodeWithText("$count / Limit unknown").assertIsDisplayed()
            screen.onNodeWithText(source).assertIsDisplayed()
            screen.onNodeWithTag("context-model-limit").assertTextContains(currentModel.name)
        }
        val estimated = "This request’s input · Local estimate"
        val reported = "This request’s input · Server reported"
        for ((i, prompt) in listOf(first, next).withIndex()) {
            send(prompt)
            awaitHost { requests.size == i + 1 }
            val wire = JSONObject(requests[i])
            val messages = wire.getJSONArray("input")
            assertEquals(2, messages.length())
            assertEquals("Compare items", messages.getJSONObject(0).getString("content"))
            assertEquals(prompt, messages.getJSONObject(1).getString("content"))
            val expected = requireNotNull(estimateRequestInput(wire, completions = false))
            screen.openInteractionContext()
            checkInput(expected.total.toString(), estimated, true)
            val visible = listOf(question, newer, laterQ, laterA, first) + if (i == 0) emptyList() else listOf("Ready", next)
            val history = "≈" + visible.sumOf(::estimateTextTokens)
            val historyRow = hasTestTag("context-visible-history") and hasText(history)
            awaitHost { screen.onAllNodes(historyRow).fetchSemanticsNodes().isNotEmpty() }
            screen.onNodeWithTag("context-part-System").assertTextContains(expected.system.toString())
            screen.onNodeWithTag("context-usage-summary").performScrollTo().performTouchInput { click() }
            screen.onNodeWithTag("usage-estimate").assertTextContains("≈" + expected.total)
            screen.onNodeWithTag("usage-estimate-system").assertTextContains("≈" + expected.system)
            screen.onNodeWithTag("usage-reported-input").assertTextContains("Not reported")
            screen.onNodeWithTag("usage-input-difference").assertDoesNotExist()
            release.getValue(prompt).complete(Unit)
            awaitHost { !vm.state.value.isGenerating }
            screen.onNodeWithTag("usage-estimate").assertTextContains("≈" + expected.total)
            if (i == 0) {
                screen.onNodeWithTag("usage-reported-input").assertTextContains("73")
                screen.onNodeWithTag("usage-reported-output").assertTextContains("21")
                screen.onNodeWithTag("usage-reported-cache").assertTextContains("0")
                screen.onNodeWithTag("usage-reported-reasoning").assertTextContains("4")
                val difference = 73 - expected.total
                screen.onNodeWithTag("usage-input-difference").assertTextContains(if (difference > 0) "+$difference" else difference.toString())
            } else {
                screen.onNodeWithTag("usage-reported-input").assertTextContains("Not reported")
                screen.onNodeWithTag("usage-input-difference").assertDoesNotExist()
                screen.onNodeWithTag("usage-reported-output").assertDoesNotExist()
            }
            screen.onNodeWithTag("usage-reported-total").assertTextContains(if (i == 0) "94" else "999")
            screen.contextBack()
            if (i == 0) checkInput("73", reported, false) else checkInput(expected.total.toString(), estimated, true)
            screen.closeInteractionContext()
            val (source, value) = if (i == 0) reported to "73" else estimated to expected.total.toString()
            screen.onNodeWithTag("header-assistant-avatar", useUnmergedTree = true)
                .assert(hasStateDescription("$source · $value / Limit unknown"))
        }
        assertEquals(999L, vm.state.value.current.messages.last().totalTokens)
        screen.openInteractionContext()
        screen.onNodeWithTag("context-usage-summary").performScrollTo().performClick()
        screen.runOnIdle { vm.providers.configure(Mode.Chat, currentRoute.copy(modelId = olderModel.id), emptyMap()) }
        screen.onNodeWithTag("usage-estimate").assertTextContains("No comparable estimate")
        screen.onNodeWithTag("usage-reported-input").assertTextContains("Not reported")
        screen.onNodeWithTag("usage-reported-total").assertDoesNotExist()
        screen.onNodeWithTag("usage-input-difference").assertDoesNotExist()
        assertEquals(2, requests.size)
    }

    @Test fun imageRequestShowsOnlyTheRecordedInputInUsageDetails() {
        open(ChatProtocol.ResponsesHttp) { pending ->
            flowOf(pending.copy(status = Generation.Completed, text = "One pixel", usage = TokenUsage(inputTokens = 0)))
        }
        val image = "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jY9kAAAAASUVORK5CYII="
        screen.runOnIdle {
            val provider = vm.providers.catalog.value.selectedEntry(Mode.Chat)!!.second
            val model = currentModel.copy(profile = currentModel.profile.copy(input = setOf("text", "image")))
            vm.providers.save(provider.copy(models = listOf(model, olderModel)), "offline-fixture", model.id)
            vm.addAttachment(Attachment("pixel", "pixel.png", uri = image, mimeType = "image/png"))
        }
        send("Describe one pixel")
        awaitHost { vm.state.value.current.messages.last().text == "One pixel" }
        val input = JSONObject(requests.single()).getJSONArray("input")
        val parts = input.getJSONObject(input.length() - 1).getJSONArray("content")
        assertEquals("input_image", parts.getJSONObject(1).getString("type"))
        screen.openInteractionContext()
        screen.onNodeWithTag("context-usage-summary").performScrollTo().performTouchInput { click() }
        screen.onNodeWithTag("usage-estimate").assertTextContains("No comparable estimate")
        screen.onNodeWithTag("usage-reported-input").assertTextContains("0")
        screen.onNodeWithTag("usage-reported-total").assertDoesNotExist()
        screen.onNodeWithTag("usage-input-difference").assertDoesNotExist()
    }

    @Test @Config(shadows = [HeadlessMagnifier::class])
    fun chartsPlotRealCoordinatesAndExportThroughTheChatActions() {
        val scatter = """{"style":"scatter","title":"Garden samples","series":[{"name":"Mint","color":"#ef2367","points":[{"x":1,"y":2},{"x":3,"y":6},{"x":10,"y":4}]},{"name":"Basil","color":"#167cbd","points":[{"x":2,"y":1},{"x":9,"y":3}]}]}"""
        val unknown = """{"style":"radar","series":[]}"""
        val unfinished = """{"style":"line","title":"Unfinished"}"""
        val rasterRequests = CopyOnWriteArrayList<RichRequest>()
        open(ChatProtocol.ResponsesHttp, raster = { _, request, _ -> rasterRequests += request; emptyMap() }) { pending ->
            val body = when (pending.prompt) {
                "Trace the line" -> """{"style":"line","title":"Garden line","x_axis":{"data":["A","B","C"]},"series":[{"name":"Mint","color":"#ef2367","values":[2,4,3]}]}"""
                "Compare the beds" -> """{"style":"bar","title":"Garden columns","x_axis":{"data":["A","B"]},"series":[{"name":"Mint","color":"#ef2367","values":[2,4]}]}"""
                else -> scatter
            }
            val reply = if (pending.prompt == "Keep chart source") "~~~json\n$scatter\n~~~\n~~~chart\n$unknown\n~~~\n~~~chart\n$unfinished"
                else "~~~chart\n$body\n~~~"
            flowOf(pending.copy(text = reply, status = Generation.Completed))
        }
        fun plot(title: String) = screen.onNode(hasTestTag("message-chart-plot") and hasContentDescription(title))
        // Each run of colored pixel columns is one point, column, or connected line.
        fun colorRuns(title: String): List<Pair<IntRange, IntRange>> {
            val bounds = plot(title).performScrollTo().fetchSemanticsNode().boundsInWindow
            val image = screen.runOnIdle { screen.activity.window.decorView.drawToBitmap() }
            val color = Color.rgb(239, 35, 103)
            val runs = mutableListOf<Pair<IntRange, IntRange>>()
            for (x in bounds.left.roundToInt().coerceAtLeast(0) until bounds.right.roundToInt().coerceAtMost(image.width)) {
                val ys = (bounds.top.roundToInt().coerceAtLeast(0) until bounds.bottom.roundToInt().coerceAtMost(image.height))
                    .filter { y -> image.getPixel(x, y) == color }
                if (ys.isEmpty()) continue
                val last = runs.lastOrNull()
                if (last == null || last.first.last < x - 1) runs += (x..x) to (ys.first()..ys.last())
                else runs[runs.lastIndex] = (last.first.first..x) to (minOf(last.second.first, ys.first())..maxOf(last.second.last, ys.last()))
            }
            return runs
        }
        send("Plot samples")
        awaitHost { vm.state.value.current.messages.last().text.contains("Garden samples") }
        screen.onNodeWithText("Mint").assertExists()
        screen.onNodeWithText("Basil").assertExists()
        val dots = colorRuns("Garden samples")
        assertEquals("Scatter must draw three separate markers: $dots", 3, dots.size)
        fun mid(range: IntRange) = (range.first + range.last) / 2.0
        val xs = dots.map { mid(it.first) }
        val ys = dots.map { mid(it.second) }
        assertEquals(2.0 / 9, (xs[1] - xs[0]) / (xs[2] - xs[0]), .055)
        assertTrue(ys[0] > ys[2] && ys[2] > ys[1])
        assertEquals(.5, (ys[2] - ys[1]) / (ys[0] - ys[1]), .07)

        screen.onNodeWithText("View table").performScrollTo().performClick()
        val inTable = hasAnyAncestor(hasTestTag("message-chart-table"))
        for (value in listOf("10", "9", "6")) screen.onNode(inTable and hasText(value)).assertExists()
        screen.onNodeWithContentDescription("Export CSV").performScrollTo().performClick()
        val shadow = shadowOf(screen.activity)
        val intent = requireNotNull(shadow.nextStartedActivityForResult).intent
        assertEquals(android.content.Intent.ACTION_CREATE_DOCUMENT, intent.action)
        assertEquals("text/csv", intent.type)
        val uri = android.net.Uri.parse("content://chart-fixture/observations.csv")
        val output = java.io.ByteArrayOutputStream()
        screen.runOnIdle {
            shadowOf(screen.activity.contentResolver).registerOutputStream(uri, output)
            shadow.receiveResult(intent, android.app.Activity.RESULT_OK, android.content.Intent().setData(uri))
        }
        awaitHost { output.size() > 0 && org.robolectric.shadows.ShadowToast.getTextOfLatestToast() == "CSV saved" }
        assertEquals("series,\"x\",\"y\"\r\n\"Mint\",1,2\r\n\"Mint\",3,6\r\n\"Mint\",10,4\r\n" +
            "\"Basil\",2,1\r\n\"Basil\",9,3\r\n", output.toString("UTF-8"))
        val showChart = screen.onNode(hasText("View chart") and hasClickAction()).performScrollTo()
        val viewport = screen.onNodeWithTag("message-timeline")
        val visibleTop = screen.onNodeWithTag("floating-header", true).fetchSemanticsNode().boundsInWindow.bottom
        val visibleBottom = screen.onNodeWithTag("composer-capsule", true).fetchSemanticsNode().boundsInWindow.top
        val distance = showChart.fetchSemanticsNode().boundsInWindow.center.y - (visibleTop + visibleBottom) / 2
        viewport.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, distance) }
        val target = showChart.assertIsDisplayed().fetchSemanticsNode().boundsInWindow.center.y
        assertTrue("Chart switch at $target must be clear of the overlays ($visibleTop .. $visibleBottom)",
            target > visibleTop && target < visibleBottom)
        showChart.performClick()
        screen.onNodeWithTag("message-chart-table").assertDoesNotExist()
        assertEquals("Returning from the CSV table repaints the three scatter markers", 3, colorRuns("Garden samples").size)
        assertEquals(1, requests.size)

        send("Trace the line")
        awaitHost { vm.state.value.current.messages.last().text.contains("Garden line") }
        val line = colorRuns("Garden line")
        // Antialiasing can leave a column or two without an exact, fully saturated stroke pixel.
        val span = line.last().first.last - line.first().first.first + 1
        assertTrue("Expected a connected stroke, measured $line", span > 30 &&
            line.sumOf { it.first.count() } > span * .9 && line.zipWithNext().all { (a, b) -> b.first.first - a.first.last <= 4 })
        send("Compare the beds")
        awaitHost { vm.state.value.current.messages.last().text.contains("Garden columns") }
        val bars = colorRuns("Garden columns")
        assertEquals("Expected two columns, measured $bars", 2, bars.size)
        assertTrue(bars.all { it.first.count() > 2 } && bars[1].second.count() > bars[0].second.count())
        send("Keep chart source")
        awaitHost { vm.state.value.current.messages.last().text.endsWith(unfinished) }
        val id = vm.state.value.current.messages.last().id
        val inReply = hasAnyAncestor(hasTestTag("message-turn-" + id))
        screen.onAllNodes(inReply and hasTestTag("message-chart")).assertCountEquals(0)
        for (source in listOf(scatter, unknown, unfinished)) screen.onNode(inReply and hasText(source)).assertExists()
        val copy = screen.activity.getString(R.string.turn_copy_code)
        val buttons = screen.onAllNodes(inReply and hasContentDescription(copy))
        buttons.assertCountEquals(3)
        buttons[2].performScrollTo().performClick()
        assertEquals(unfinished, screen.activity.getSystemService(android.content.ClipboardManager::class.java)
            .primaryClip?.getItemAt(0)?.text.toString())
        assertTrue(rasterRequests.isEmpty())
        assertEquals(4, requests.size)
    }

    @Test fun richReplyRendersOnceAfterStreamingAndKeepsUnrenderableSourceCopyable() {
        val continueStream = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val jobs = CopyOnWriteArrayList<RichRequest>()
        val partial = "Two gardens \\(a+b\\).\n\n~~~mermaid\nflowchart LR\nA --> B"
        val completed = partial + "\n~~~\n\n| Name | Formula |\n| --- | --- |\n| Water | \\(\\ce{H2O}\\) |" +
            "\n\n\\[y=1\\label{eq:garden}\\]\n\nSee \\(\\eqref{eq:garden}\\)." +
            "\n\n~~~mermaid\nunrecognized diagram\n~~~"
        open(ChatProtocol.ResponsesHttp, raster = { _, request, _ ->
            jobs += request
            val image = RichImage(androidx.compose.ui.graphics.ImageBitmap(24, 12), 24f, 12f)
            request.items.indices.filterNot { request.items[it].source == "unrecognized diagram" }.associateWith { image }
        }) { pending -> flow {
            emit(pending.copy(text = partial, status = Generation.Generating))
            continueStream.await()
            emit(pending.copy(text = completed, status = Generation.Generating))
            finish.await()
            emit(pending.copy(text = completed, status = Generation.Completed))
        } }
        send("Compare gardens")
        awaitHost { vm.state.value.current.messages.last().text == partial }
        screen.onNodeWithText("flowchart LR\nA --> B").assertExists()
        screen.runOnIdle { continueStream.complete(Unit) }
        awaitHost { vm.state.value.current.messages.last().text == completed }
        screen.onNodeWithTag("rich-diagram").assertDoesNotExist()
        assertTrue(jobs.isEmpty())
        screen.runOnIdle { finish.complete(Unit) }
        awaitHost { jobs.size == 1 }
        screen.onNodeWithTag("rich-math-table").assertExists()
        screen.onNodeWithTag("rich-diagram").assertExists()
        screen.onNodeWithTag("rich-display-math").assertExists()
        screen.onAllNodesWithTag("rich-inline-math", useUnmergedTree = true).assertCountEquals(3)
        val paragraphLayouts = mutableListOf<TextLayoutResult>()
        screen.onNodeWithText("Two gardens ", substring = true, useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(paragraphLayouts) }
        assertEquals("Completed prose around inline math", 380, paragraphLayouts.single().layoutInput.style.fontWeight?.weight)
        assertEquals(listOf("inline", "mermaid", "inline", "display", "inline", "mermaid"), jobs.single().items.map { it.kind })
        val copy = screen.activity.getString(R.string.turn_copy_code)
        screen.onNodeWithContentDescription(copy).performScrollTo().performClick()
        val clipboard = screen.activity.getSystemService(android.content.ClipboardManager::class.java)
        assertEquals("unrecognized diagram", clipboard.primaryClip?.getItemAt(0)?.text.toString())
        assertEquals(1, jobs.size)
    }

    @Test fun sentReplyKeepsAdjacentFunctionsTogetherAsFramesArriveAndBodySeparatesTheNextGroup() {
        val appendCalls = CompletableDeferred<Unit>()
        val secondCall = CompletableDeferred<Unit>()
        val nextThought = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        open(ChatProtocol.ResponsesHttp) { pending -> flow {
            val fixture = if (pending.prompt == "Check inventory") "continuous-functions" else "deepseek-reasoning-text"
            val wire = requireNotNull(javaClass.getResource("/responses/$fixture.sse")).readText()
            readResponsesEvents(wire.reader().buffered(), pending) { part ->
                emit(part)
                if (part.thought == "Check the lamp." && part.toolCalls.isEmpty()) appendCalls.await()
                if (part.toolCalls.size == 1) secondCall.await()
                if (part.toolCalls.size == 2 && part.thought == "Check the lamp.") nextThought.await()
                if (part.thought.endsWith("Compare both.") && part.text.isEmpty()) finish.await()
            }
        } }
        send("Check inventory")
        awaitHost { vm.state.value.current.messages.last().thought == "Check the lamp." }
        val replyId = vm.state.value.current.messages.last().id
        val turn = hasAnyAncestor(hasTestTag("message-turn-$replyId"))
        val card = hasTestTag("message-thought")
        val title = screen.activity.getString(R.string.turn_thinking)
        val thoughts = screen.onAllNodes(turn and hasText(title, substring = true) and hasClickAction())
        // Compose collections retain the IDs from their first fetch. Query each live frame afresh.
        fun cards() = screen.onAllNodes(turn and card)
        cards().assertCountEquals(1)
        screen.onNodeWithText("Show 1 more step").assertDoesNotExist()
        val single = cards()[0].getUnclippedBoundsInRoot()
        screen.onNodeWithTag("step-thought-preview:0").assertExists()
        thoughts[0].performScrollTo().performClick()
        screen.onNodeWithTag("step-thought-full:0").assertExists()
        screen.onNodeWithText("Check the lamp.").assertExists()
        screen.runOnIdle { appendCalls.complete(Unit) }
        awaitHost { vm.state.value.current.messages.last().toolCalls.size == 1 }
        screen.onNode(turn and hasText("ping_a")).assertExists()
        screen.onNodeWithText("Show 1 more step").assertDoesNotExist()
        screen.runOnIdle { secondCall.complete(Unit) }
        awaitHost { vm.state.value.current.messages.last().toolCalls.size == 2 }
        screen.onNode(turn and hasText(title, substring = true)).assertDoesNotExist()
        screen.onNode(turn and hasText("ping_a")).assertExists()
        screen.onNode(turn and hasText("ping_b")).assertExists()
        screen.onNodeWithText("Show 1 more step").performScrollTo().performClick()
        screen.runOnIdle { nextThought.complete(Unit) }
        awaitHost { vm.state.value.current.messages.last().thought.endsWith("Compare both.") }
        cards().assertCountEquals(1)
        screen.onNodeWithText("Collapse").performScrollTo().performClick()
        screen.onNode(turn and hasText("ping_a")).assertDoesNotExist()
        screen.onNode(turn and hasText("ping_b")).assertExists()
        screen.onAllNodes(turn and hasText(title, substring = true) and hasClickAction()).assertCountEquals(1)
        screen.onNodeWithText("Show 2 more steps").performScrollTo().performClick()
        val rows = screen.onAllNodes(turn and hasAnyAncestor(card) and hasClickAction() and
            (hasText(title, substring = true) or hasText("ping_a") or hasText("ping_b")))
        rows.assertCountEquals(4)
        listOf(title, "ping_a", "ping_b", title).forEachIndexed { i, label ->
            rows[i].assertTextContains(label, substring = label == title)
            if (i > 0) assertTrue(rows[i - 1].getUnclippedBoundsInRoot().top < rows[i].getUnclippedBoundsInRoot().top)
        }
        screen.onNodeWithText("Compare both.").assertExists()
        thoughts[0].performScrollTo().performClick()
        screen.onNodeWithText("Check the lamp.").assertExists()
        thoughts[1].performScrollTo().performClick()
        screen.onNodeWithTag("step-thought-full:3").assertExists()
        thoughts[1].performScrollTo().performClick()
        screen.onNodeWithTag("step-thought-preview:3").assertExists()
        screen.onNodeWithText("Compare both.").assertExists()
        screen.onNodeWithText("Check the lamp.").assertExists()
        rows[1].performScrollTo().performClick()
        val sheet = hasAnyAncestor(hasTestTag("turn-action-sheet"))
        screen.onNode(sheet and hasText(screen.activity.getString(R.string.turn_tool_running))).assertIsDisplayed()
        screen.runOnIdle { finish.complete(Unit) }
        awaitHost { !vm.state.value.isGenerating }
        val completed = vm.state.value.current.messages.last()
        assertEquals(completed.error, Generation.Completed, completed.status)
        assertEquals("Visible divider.Finished.", completed.text)
        assertEquals(listOf(0, 0, "Visible divider.".length),
            completed.replySteps.filterIsInstance<ReplyStep.Thought>().map { it.bodyOffset })
        screen.onNode(sheet and hasText("Lamp present")).assertIsDisplayed()
        screen.onNode(sheet and hasText("Book unavailable")).assertDoesNotExist()
        screen.onNodeWithContentDescription(screen.activity.getString(R.string.turn_close_details)).performClick()
        cards().assertCountEquals(2)
        val divider = screen.onNode(turn and hasText("Visible divider.")).getUnclippedBoundsInRoot()
        val first = cards()[0].getUnclippedBoundsInRoot()
        val second = cards()[1].getUnclippedBoundsInRoot()
        assertTrue(first.bottom <= divider.top && divider.bottom <= second.top)
        assertEquals(single.left, first.left)
        assertEquals(single.right, first.right)
        assertEquals(first.left, second.left)
        assertEquals(first.right, second.right)
        screen.onNode(turn and hasText("ping_b") and hasClickAction()).performScrollTo().performClick()
        screen.onNode(sheet and hasText(screen.activity.getString(R.string.turn_tool_failed))).assertIsDisplayed()
        screen.onNode(sheet and hasText("Book unavailable")).assertIsDisplayed()
        screen.onNodeWithContentDescription(screen.activity.getString(R.string.turn_close_details)).performClick()
        screen.onNode(turn and hasText("Show 1 more step")).performScrollTo().performClick()
        screen.onAllNodes(turn and hasText(title, substring = true) and hasClickAction())[2].performScrollTo().performClick()
        screen.onNodeWithText("Review the shelf.").assertExists()
        screen.onNodeWithText("Check the lamp.").assertExists()
        screen.onNodeWithText("Compare both.").assertDoesNotExist()

        send("New turn")
        awaitHost { !vm.state.value.isGenerating && vm.state.value.current.messages.last().text == "Monday." }
        val nextId = vm.state.value.current.messages.last().id
        val next = hasAnyAncestor(hasTestTag("message-turn-$nextId"))
        screen.onAllNodes(next and card).assertCountEquals(1)
        screen.onNode(next and hasText("Show 1 more step")).performScrollTo().performClick()
        screen.onNode(next and hasText(title, substring = true) and hasClickAction()).performScrollTo().performClick()
        screen.onNode(next and hasText("Checked the date.")).assertIsDisplayed()
        screen.onAllNodes(next and (hasText("ping_a") or hasText("Review the shelf."))).assertCountEquals(0)
    }

    @Test
    @Config(qualifiers = "en-rUS-w393dp-h842dp-night-xhdpi")
    fun sentStepsShareTheirRecordedScaleWhileTheSecondRuns() = withStepTestMotion(0f) {
        // A running tool without a known budget has a stationary track when motion is reduced.
        val clock = AtomicLong(1_000)
        val finishStep = CompletableDeferred<Unit>()
        val finishReply = CompletableDeferred<Unit>()
        open(ChatProtocol.ResponsesHttp) { pending -> flow {
            val turn = ResponsesEventAccumulator(pending, clockMs = clock::get)
            suspend fun tool(slot: Int, name: String, done: Boolean) {
                val type = if (done) "response.output_item.done" else "response.output_item.added"
                val item = JSONObject().put("id", "fixture-$slot").put("type", "mcp_call").put("name", name)
                    .put("status", if (done) "completed" else "in_progress")
                turn.accept(JSONObject().put("output_index", slot).put("item", item), type).deliver { emit(it) }
            }
            emit(turn.message)
            tool(0, "first_observed", false)
            clock.set(11_000)
            tool(0, "first_observed", true)
            tool(1, "completion_only", true)
            tool(2, "second_observed", false)
            finishStep.await()
            tool(2, "second_observed", true)
            finishReply.await()
            turn.accept(JSONObject().put("response", JSONObject().put("status", "completed")), "response.completed")
                .deliver { emit(it) }
        } }
        try {
            send("Measure the two observed steps")
            fun reply() = vm.state.value.current.messages.last()
            awaitHost { reply().toolCalls.size == 3 && reply().toolCalls.last().state == ToolCallState.Running }
            assertEquals(listOf(10_000L, null, null), reply().replySteps.map { it.observedMs })
            val scope = hasAnyAncestor(hasTestTag("message-turn-" + reply().id))
            fun row(name: String) = screen.onNode(scope and hasText(name) and hasClickAction())
            fun fold(label: String) = screen.onNode(scope and hasText(label) and hasClickAction()).performScrollTo().performClick()
            row("completion_only").assertTextEquals("completion_only", "Completed")
            fold("Show 1 more step")

            fun tick(ms: Long) {
                clock.set(ms)
                shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(200))
                screen.mainClock.advanceTimeBy(200)
                screen.waitForIdle()
            }
            fun sample(count: Int, preview: String? = null): List<List<Int>> {
                val bars = screen.onAllNodes(scope and hasTestTag("step-duration-bar"), useUnmergedTree = true)
                bars.assertCountEquals(count)
                bars[count - 1].performScrollTo()
                val boxes = (0 until count).map { bars[it].assertIsDisplayed().fetchSemanticsNode().boundsInWindow }
                boxes.forEach {
                    assertEquals("All steps share the same track", boxes.first().left, it.left, 0f)
                    assertEquals(boxes.first().right, it.right, 0f)
                }
                val frame = screen.runOnIdle { screen.activity.window.decorView.drawToBitmap() }
                try {
                    val directory = System.getenv("HYDRION_CHAT_STEP_PREVIEW_DIR")
                    if (preview != null && directory != null) {
                        val group = screen.onNode(scope and hasTestTag("message-tool-chain")).fetchSemanticsNode().boundsInWindow
                        val crop = Bitmap.createBitmap(frame, group.left.roundToInt(), group.top.roundToInt(),
                            group.right.roundToInt() - group.left.roundToInt(), group.bottom.roundToInt() - group.top.roundToInt())
                        try {
                            val output = File(directory)
                            check(output.isDirectory || output.mkdirs())
                            File(output, "live-steps-10-plus-$preview.png").outputStream().use {
                                check(crop.compress(Bitmap.CompressFormat.PNG, 100, it))
                            }
                        } finally { crop.recycle() }
                    }
                    return boxes.map { box ->
                        (box.left.roundToInt() until box.right.roundToInt()).map { x -> frame.getPixel(x, box.center.y.toInt()) }
                    }
                } finally { frame.recycle() }
            }
            val zero = sample(2, "0")
            val midpoint = zero.first().size / 2
            val ink = Color.luminance(zero.first()[midpoint])
            val track = Color.luminance(zero.last()[midpoint])
            assertTrue("The 10s row has a fill and the 0s row shows the empty track", ink > track)
            fun checkIntervals(rows: List<List<Int>>, secondMs: Int, completed: Boolean = false) {
                val width = rows.first().size
                val expectedEnd = width * 10_000f / (10_000 + secondMs)
                val spans = rows.map { pixels -> pixels.indices.filter { Color.luminance(pixels[it]) > (ink + track) / 2 } }
                val first = spans.first()
                assertTrue("First step is painted", first.isNotEmpty())
                assertEquals(0f, first.first().toFloat(), 1f)
                assertEquals(first.last() - first.first() + 1, first.size)
                val afterFirst = first.last() + 1f
                assertEquals("End of the first 10s interval", expectedEnd, afterFirst, 1.5f)
                val second = spans.last()
                if (!completed) assertTrue("An indeterminate tool has no determinate fill in reduced motion", second.isEmpty())
                else {
                    assertTrue("Second step is painted", second.isNotEmpty())
                    assertEquals("The second interval begins where the first ends", afterFirst, second.first().toFloat(), 1f)
                    assertEquals(width.toFloat(), second.last() + 1f, 1f)
                    assertEquals(second.last() - second.first() + 1, second.size)
                }
            }
            checkIntervals(zero, 0)
            tick(13_000)
            checkIntervals(sample(2, "2"), 2_000)
            tick(16_000)
            val five = sample(2, "5")
            checkIntervals(five, 5_000)
            fold("Collapse")
            row("completion_only").assertTextEquals("completion_only", "Completed")
            assertEquals("Hiding the first 10s must preserve the visible interval", five.last(), sample(1).single())
            fold("Show 1 more step")
            assertEquals(five, sample(2))

            finishStep.complete(Unit)
            awaitHost { reply().replySteps.lastOrNull()?.observedMs == 5_000L }
            assertTrue("The tool has ended before its reply", reply().status.isActive)
            tick(60_000)
            val ended = sample(2)
            checkIntervals(ended, 5_000, completed = true)
            assertEquals(five.first(), ended.first())
            finishReply.complete(Unit)
            awaitHost { reply().status == Generation.Completed }
            tick(120_000)
            assertEquals("The measured intervals stay frozen", ended, sample(2))
            assertEquals(listOf(10_000L, null, 5_000L), reply().replySteps.map { it.observedMs })
            assertEquals(1, requests.size)
        } finally {
            finishStep.complete(Unit)
            finishReply.complete(Unit)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w393dp-h842dp-night-xhdpi")
    fun sentShellStepsReserveTimeAndShowOnlyRecordedExitAndOutput() {
        open(ChatProtocol.ResponsesHttp) { pending -> flow { playPaletteSteps(pending) { emit(it) } } }
        send("Check the monthly swatches")
        awaitHost { !vm.state.value.isGenerating && vm.state.value.current.messages.last().text == "The six monthly swatches are ready." }
        val reply = vm.state.value.current.messages.last()
        val scope = hasAnyAncestor(hasTestTag("message-turn-" + reply.id))
        fun text(label: String) = screen.onNode(scope and hasText(label), useUnmergedTree = true)
        fun layout(node: SemanticsNodeInteraction): TextLayoutResult {
            val results = mutableListOf<TextLayoutResult>()
            node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
            return results.single()
        }
        assertEquals(listOf(250L, null, 750L, 1250L), reply.replySteps.map { it.observedMs })
        val stored = encodeWorkspace(SavedWorkspace(listOf(vm.state.value.current)))
        val reopened = decodeWorkspace(stored).history.first().messages.last()
        assertEquals(reply.replySteps, reopened.replySteps)
        text("exit 2").assertDoesNotExist()
        text("exit 0").assertDoesNotExist()
        val card = screen.onNode(scope and hasTestTag("message-thought")).getUnclippedBoundsInRoot()
        val control = screen.onNode(scope and hasText("Show 4 more steps") and hasClickAction())
        val fold = control.getUnclippedBoundsInRoot()
        val foldLabel = text("Show 4 more steps").getUnclippedBoundsInRoot()
        assertEquals(0.dp, fold.left - card.left)
        assertEquals(4.dp, fold.top - card.top)
        assertEquals(card.left, foldLabel.left)
        assertEquals(6.dp, foldLabel.top - fold.top)
        assertEquals(6.dp, fold.bottom - foldLabel.bottom)
        control.performScrollTo().performClick()
        text("exit 0").performScrollTo().assertIsDisplayed()
        val title = screen.onNode(scope and hasText("Shell: printf", substring = true), useUnmergedTree = true)
        val shellTitle = screen.onNode(scope and hasText("Shell: printf", substring = true) and hasClickAction())
        val toggle = screen.onNode(scope and hasTestTag("step-inline-toggle:tool:3"), useUnmergedTree = true)
        val label = layout(title)
        val commandTitle = JSONObject(requireNotNull(reply.toolCalls.single { it.slot == 3 }.arguments)).getString("command")
        assertEquals("Shell: " + commandTitle.replace('\n', ' ').take(40) + "…", label.layoutInput.text.text)
        assertTrue(label.lineCount in 1..2)
        val time = text("1.3s").getUnclippedBoundsInRoot()
        val titleBox = title.getUnclippedBoundsInRoot()
        assertEquals(32.dp, titleBox.left - card.left)
        val compactExit = text("exit 0").getUnclippedBoundsInRoot()
        val toggleBox = toggle.getUnclippedBoundsInRoot()
        assertEquals(8.dp, compactExit.left - titleBox.right)
        assertEquals(8.dp, toggleBox.left - compactExit.right)
        assertEquals(24.dp, card.right - toggleBox.right)
        val timeLayout = layout(text("1.3s"))
        val lastGlyph = timeLayout.getBoundingBox(timeLayout.layoutInput.text.lastIndex)
        assertEquals(1, timeLayout.lineCount)
        assertFalse(timeLayout.isLineEllipsized(0))
        assertTrue("Duration glyph $lastGlyph outside measured " + timeLayout.size,
            lastGlyph.right <= timeLayout.size.width && lastGlyph.bottom <= timeLayout.size.height)
        val stdoutField = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Standard output")
        val out = screen.onNode(scope and stdoutField, useUnmergedTree = true)
        shellTitle.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Completed, observed step duration 1.3s"))
        val stdout = "April: mint\nMay: amber\nJune: lilac\nJuly: blue\nAugust: pine\nSeptember: plum"
        val output = text(stdout)
        out.assertDoesNotExist()
        output.assertDoesNotExist()
        toggle.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Collapsed")).performScrollTo().performClick()
        toggle.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Expanded"))
        assertEquals(FontFamily.Monospace, layout(output).layoutInput.style.fontFamily)
        val header = shellTitle.getUnclippedBoundsInRoot()
        val exit = text("exit 0").getUnclippedBoundsInRoot()
        val box = out.getUnclippedBoundsInRoot()
        val lines = output.getUnclippedBoundsInRoot()
        assertEquals(titleBox.left, exit.left)
        assertEquals(exit.left, box.left)
        fun bars() = screen.onAllNodes(scope and hasTestTag("step-duration-bar"), useUnmergedTree = true)
        bars().assertCountEquals(3)
        val shellBar = bars()[2].getUnclippedBoundsInRoot()
        assertEquals(titleBox.left, shellBar.left)
        val timeColumn = screen.onNodeWithTag("step-tool-time:3", useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertEquals(header.bottom, timeColumn.top)
        assertTrue(timeColumn.right - timeColumn.left >= 40.dp)
        assertEquals(8.dp, timeColumn.left - shellBar.right)
        assertEquals(timeColumn.right, time.right)
        assertEquals((timeColumn.top + timeColumn.bottom) / 2, (shellBar.top + shellBar.bottom) / 2)
        assertEquals(10.dp, shellBar.bottom - shellBar.top)
        val divider = screen.onNode(hasTestTag("step-detail-divider") and hasAnyAncestor(hasTestTag("step-inline-detail:tool:3")),
            useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertEquals(shellBar.left, divider.left)
        assertEquals(12.dp, divider.top - timeColumn.bottom)
        val caption = text("Standard output").getUnclippedBoundsInRoot()
        assertTrue(divider.bottom < exit.top && exit.bottom < caption.top)
        assertEquals(3.dp, box.top - caption.bottom)
        assertTrue("Short stdout should leave room in the column", box.right < card.right)
        assertEquals(8.dp, box.right - lines.right)
        assertEquals(8.dp, lines.left - box.left)
        assertEquals(6.dp, lines.top - box.top)
        assertEquals(6.dp, box.bottom - lines.bottom)
        val timeline = screen.onNodeWithTag("message-timeline")
        val viewport = timeline.fetchSemanticsNode().boundsInWindow
        val scroll = out.performScrollTo().fetchSemanticsNode().boundsInWindow.center.y - viewport.center.y
        timeline.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, scroll) }
        val panel = out.assertIsDisplayed().fetchSemanticsNode().boundsInWindow
        val window = screen.runOnIdle { screen.activity.window.decorView.drawToBitmap() }
        try {
            // The side padding at mid-height is clear of glyphs, rounded corners and the chat edge fades.
            val x = (panel.left + 4 * screen.density.density).roundToInt()
            assertEquals("Standard output panel at $panel in $viewport", Color.rgb(27, 32, 35),
                window.getPixel(x, panel.center.y.roundToInt()))
        } finally { window.recycle() }
        screen.onNode(scope and hasText(stdout) and hasClickAction()).performScrollTo().performClick()
        val sheet = hasAnyAncestor(hasTestTag("turn-action-sheet"))
        fun detail(label: String) = screen.onNode(sheet and hasText(label), useUnmergedTree = true)
        val call = reply.toolCalls.single { it.name == "workspace_shell" }
        val command = JSONObject(requireNotNull(call.arguments)).getString("command")
        val recorded = requireNotNull(call.result)
        assertEquals(stdout, JSONObject(recorded).getString("stdout"))
        val titleBounds = detail(screen.activity.getString(R.string.turn_shell_detail_title)).assertIsDisplayed().getUnclippedBoundsInRoot()
        val exitBounds = detail("exit 0").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(exitBounds.left >= titleBounds.right && exitBounds.top < titleBounds.bottom)
        detail(screen.activity.getString(R.string.turn_shell_command)).assertIsDisplayed()
        detail("bash").assertDoesNotExist()
        val styled = layout(detail(command).assert(!hasSetTextAction())).layoutInput.text
        assertEquals(command, styled.text)
        assertTrue(styled.spanStyles.any { command.substring(it.start, it.end) == "printf" })
        assertTrue(styled.spanStyles.map { it.item.color }.distinct().size >= 2)
        screen.onNode(sheet and hasScrollToIndexAction()).performScrollToNode(hasText(stdout))
        detail(stdout).assertIsDisplayed()
        detail("stderr").assertExists()
        detail(recorded).assertDoesNotExist()
        screen.onNodeWithContentDescription("Close details").performClick()
        screen.onNodeWithText("Collapse").assertExists()
        bars().assertCountEquals(3)
        screen.onAllNodes(scope and hasTestTag("steps-fold-control")).assertCountEquals(1)
        text("0.3s").assertExists()
        text("0.8s").assertExists()
        text("exit 2").performScrollTo().assertIsDisplayed()
        text("No autumn swatch in this fixture.").assertDoesNotExist()
        assertNotEquals(layout(text("exit 0")).layoutInput.style.color, layout(text("exit 2")).layoutInput.style.color)
        screen.onAllNodes(scope and stdoutField, useUnmergedTree = true).assertCountEquals(1)
        screen.onNode(scope and hasText("Shell: read-palette Autumn") and hasClickAction()).performScrollTo().performClick()
        detail("exit 2").assertIsDisplayed()
        detail("stdout").assertExists()
        detail("No autumn swatch in this fixture.").assertDoesNotExist()
        screen.onNode(sheet and hasText("stderr") and hasClickAction()).performScrollTo().performClick()
        detail("No autumn swatch in this fixture.").assertExists()
        screen.onNodeWithContentDescription("Close details").performClick()
        screen.onNodeWithText("Collapse").performScrollTo().performClick()
        text("exit 2").assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w393dp-h842dp-xhdpi")
    fun sentReplyPaintsTheRecordedToolIconsAndKeepsDetailsClickable() {
        open(ChatProtocol.ResponsesHttp) { pending -> flow {
            val events = requireNotNull(javaClass.getResource("/responses/tool-card-icons.sse"))
            events.openStream().bufferedReader().use { readResponsesEvents(it, pending) { part -> emit(part) } }
        } }
        send("Show recorded tool calls")
        awaitHost { vm.state.value.current.messages.last().text == "已按顺序整理工具记录。" && !vm.state.value.isGenerating }
        val replyId = vm.state.value.current.messages.last().id
        val turn = hasAnyAncestor(hasTestTag("message-turn-" + replyId))
        fun row(name: String) = screen.onNode(turn and hasText(name) and hasClickAction())
        val expected = mapOf("Shell" to R.drawable.lucide_terminal, "search_web" to R.drawable.lucide_earth,
            "web_search_call" to R.drawable.lucide_search, "fetch_url" to R.drawable.lucide_link,
            "read_file" to R.drawable.lucide_file_text, "clipboard_tool" to R.drawable.lucide_clipboard_check,
            "get_time_info" to R.drawable.lucide_clock, "catalog_lookup" to R.drawable.lucide_wrench)
        screen.onNodeWithText("Show 9 more steps").performScrollTo().performClick()
        // Align the expanded reply below the floating header before sampling actual window pixels.
        screen.onNodeWithTag("message-timeline").performScrollToKey(replyId)
        for ((name, icon) in expected) {
            assertRowIcon(name, row(name).assertIsDisplayed(), icon)
        }
        row("Shell").performScrollTo().performClick()
        screen.onNode(hasAnyAncestor(hasTestTag("command-sheet-header")) and
            hasText(screen.activity.getString(R.string.turn_shell_detail_title)), useUnmergedTree = true).assertIsDisplayed()
    }

    // Compare the rendered leading glyph with the resource silhouette independently of its tint.
    private fun assertRowIcon(name: String, row: SemanticsNodeInteraction, expected: Int) {
        val bounds = row.fetchSemanticsNode().boundsInWindow
        val density = screen.activity.resources.displayMetrics.density
        val size = (14 * density).roundToInt()
        val left = (bounds.left + 5 * density).roundToInt()
        val top = (bounds.center.y - size / 2f).roundToInt()
        val window = screen.runOnIdle { screen.activity.window.decorView.drawToBitmap() }
        val reference = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        requireNotNull(screen.activity.getDrawable(expected)).apply {
            setBounds(0, 0, size, size)
            draw(Canvas(reference))
        }
        val background = Color.red(window.getPixel(bounds.left.roundToInt(), top))
        val glyph = IntArray(size * size)
        window.getPixels(glyph, 0, size, left, top, size, size)
        val contrast = glyph.maxOf { abs(Color.red(it) - background) }
        assertTrue("$name glyph contrast $contrast", contrast > 48)
        var intersection = 0
        var union = 0
        for (y in 0 until size) for (x in 0 until size) {
            val painted = abs(Color.red(glyph[y * size + x]) - background) * 255 > contrast * 120
            val wanted = Color.alpha(reference.getPixel(x, y)) > 120
            if (painted && wanted) intersection++
            if (painted || wanted) union++
        }
        assertTrue("$name glyph overlap $intersection/$union at $bounds, contrast $contrast", union > 0 && intersection > union * .85)
    }

    private fun wire(index: Int, array: String, model: String): List<Pair<String, String>> {
        awaitHost { requests.size >= index && !vm.state.value.isGenerating }
        assertEquals(index, requests.size)
        val body = JSONObject(requests[index - 1])
        assertEquals(model, body.getString("model"))
        val turns = body.getJSONArray(array)
        return (0 until turns.length()).map { i -> turns.getJSONObject(i).let { it.getString("role") to it.getString("content") } }
    }

    @Test fun timelineUsesTheReplyVersionSelectedInTheChat() {
        open(ChatProtocol.ResponsesHttp) { pending -> flow {
            val dispatch = checkNotNull(kotlinx.coroutines.currentCoroutineContext()[ChatDispatch])
            dispatch.written(dispatch.beforeWrite())
            val text = if (requests.size == 1) older else newer
            val thought = "Reading for $text"
            emit(pending.copy(status = Generation.Completed, text = text, thought = thought,
                replySteps = listOf(ReplyStep.Thought(0, 0, 0, thought.length, 1_000))))
        } }
        send("Compare the two recorded versions")
        awaitHost { !vm.state.value.isGenerating && vm.state.value.current.messages.last().text == older }
        val reply = vm.state.value.current.messages.last()
        bubble(reply.id, R.string.turn_retry)
        action(R.string.turn_retry).assertIsDisplayed().performClick()
        awaitHost { !vm.state.value.isGenerating && vm.state.value.current.messages.last().text == newer }
        bubble(reply.id, R.string.turn_previous)
        val turn = hasAnyAncestor(hasTestTag("message-turn-" + reply.id))
        screen.onNode(turn and hasText("Show 1 more step")).performScrollTo().performClick()
        screen.onNode(turn and hasTestTag("step-thought-header:0") and hasClickAction())
            .performScrollTo().performClick()
        screen.onNode(turn and hasText("Reading for $older"), useUnmergedTree = true).assertIsDisplayed()
        screen.onNode(turn and hasText("Reading for $newer"), useUnmergedTree = true).assertDoesNotExist()
        screen.openConversationTimeline()
        val key = "turn:" + checkNotNull(reply.replyTo)
        awaitHost { screen.onAllNodesWithTag("preview-card:$key", true).fetchSemanticsNodes().size == 1 }
        val card = hasAnyAncestor(hasTestTag("preview-card:$key"))
        screen.onNodeWithTag("preview-toggle:$key", true).performScrollTo().performClick()
        screen.onNode(card and hasText(older), true).performScrollTo().assertIsDisplayed()
        screen.onNode(card and hasText(newer), true).assertDoesNotExist()
        assertEquals("Viewing a version must not send it again", 2, requests.size)
    }

    @Test fun forkSelectedOlderReplyThenSendFromBranchAndFromOriginalUseDifferentSerializedPrefixes() {
        open(ChatProtocol.ChatCompletionsHttp)
        bubble("a", R.string.turn_previous)
        val source = vm.state.value.current
        assertEquals(older, source.messages[1].text)
        assertEquals(0, source.versions.getValue("a").selected)
        bubble("a", R.string.turn_more_reply)
        action(R.string.turn_fork).performScrollTo().assertIsDisplayed().performClick()
        val fork = vm.state.value.current
        assertNotEquals(source.id, fork.id)
        assertEquals("Garden (2)", fork.title)
        assertEquals(listOf(question, older), fork.messages.map(Message::text))
        assertTrue(fork.versions.isEmpty())
        assertTrue(fork.messages.none { it.id in source.messages.map(Message::id) })
        assertEquals(fork.messages.first().id, fork.contextStart)
        assertEquals(fork.contextStart, fork.messages.last().replyTo)
        send("Branch follow-up")
        val prefix = listOf("user" to question, "assistant" to older)
        assertEquals(prefix + ("user" to "Branch follow-up"), wire(1, "messages", "current-wire"))
        val branchAfterSending = vm.state.value.current
        assertEquals(source, vm.state.value.history.single { it.id == source.id })
        screen.runOnIdle { vm.openConversation(source.id) }
        assertEquals(source, vm.state.value.current)
        assertEquals("Parked original draft", vm.state.value.draft.text)
        send("Original follow-up")
        assertEquals(prefix + listOf("user" to laterQ, "assistant" to laterA, "user" to "Original follow-up"),
            wire(2, "messages", "current-wire"))
        assertEquals(branchAfterSending, vm.state.value.history.single { it.id == fork.id })
    }

    @Test @Config(shadows = [HeadlessMagnifier::class])
    fun editedOlderAnswerContinuesInANewSlotAndEachRetryUsesTheSelectedPrefixAndModel() {
        open(ChatProtocol.ResponsesHttp)
        bubble("a", R.string.turn_previous)
        bubble("a", R.string.turn_more_reply)
        action(R.string.turn_edit).performScrollTo().assertIsDisplayed().performClick()
        screen.onNode(hasSetTextAction() and hasText(older)).performTextReplacement("Edited answer")
        action(R.string.turn_save_continue).assertIsDisplayed().assertIsEnabled().performClick()
        assertEquals(listOf("user" to question, "assistant" to "Edited answer"), wire(1, "input", "current-wire"))
        val edited = vm.state.value.current
        assertEquals(listOf(question, "Edited answer", "Fixture response 1", laterQ, laterA), edited.messages.map(Message::text))
        assertEquals(listOf(older, newer), edited.versions.getValue("a").others.map(Message::text))
        val continuation = edited.messages[2]
        assertTrue(continuation.continuesAssistant)
        assertFalse(edited.versions.containsKey(continuation.id))
        assertEquals("Parked original draft", vm.state.value.draft.text)

        bubble("a", R.string.turn_previous)
        bubble("a", R.string.turn_previous)
        bubble(continuation.id, R.string.turn_retry)
        action(R.string.turn_retry).assertIsDisplayed().assertIsEnabled().performClick()
        assertEquals(listOf("user" to question, "assistant" to older), wire(2, "input", "current-wire"))

        bubble("a", R.string.turn_retry)
        screen.onNode(hasText("Fixture · Earlier model", substring = true)).assertIsDisplayed()
        action(R.string.turn_retry).assertIsDisplayed().assertIsEnabled().performClick()
        assertEquals(listOf("user" to question), wire(3, "input", "earlier-wire"))
        val saved = decodeWorkspace(encodeWorkspace(vm.backupSnapshot())).history.single { it.id == edited.id }
        assertEquals(listOf(question, "Fixture response 3", "Fixture response 2", laterQ, laterA), saved.messages.map(Message::text))
        assertEquals(3, saved.versions.getValue("a").selected)
        assertEquals(listOf(older, newer, "Edited answer"), saved.versions.getValue("a").others.map(Message::text))
        assertTrue(saved.messages[2].continuesAssistant)
        assertEquals(continuation, saved.versions.getValue(continuation.id).others.single())
    }
}
