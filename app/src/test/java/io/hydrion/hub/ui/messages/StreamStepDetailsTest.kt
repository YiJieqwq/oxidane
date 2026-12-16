package io.hydrion.hub.ui.messages

import android.graphics.Bitmap
import android.os.Looper
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.sp
import androidx.core.view.drawToBitmap
import androidx.test.platform.app.InstrumentationRegistry
import io.hydrion.hub.R
import io.hydrion.hub.model.Generation
import io.hydrion.hub.model.HubViewModel
import io.hydrion.hub.model.Message
import io.hydrion.hub.model.Mode
import io.hydrion.hub.model.ResponsesEventAccumulator
import io.hydrion.hub.model.Role
import io.hydrion.hub.model.ToolCallState
import io.hydrion.hub.provider.ChatProtocol
import io.hydrion.hub.provider.Provider
import io.hydrion.hub.provider.ProviderModel
import io.hydrion.hub.timeline.PlainChatFixture
import java.io.File
import kotlin.math.roundToInt
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.flow
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@Config(sdk = [35], qualifiers = "en-rUS-w393dp-h915dp-night-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StreamStepDetailsTest : PlainChatFixture() {
    private val frames = Channel<JSONObject>(Channel.UNLIMITED)
    private lateinit var vm: HubViewModel

    @After fun closeSession() {
        screen.runOnUiThread { owner.viewModelStore.clear() }
        frames.cancel()
    }

    private fun startChat(prompt: String = "Check the plant beds") {
        vm = attach(isolatedApp(), null) { protocol, _, request ->
            check(protocol == ChatProtocol.ResponsesHttp)
            flow {
                val reducer = ResponsesEventAccumulator(request)
                emit(reducer.message)
                for (event in frames) {
                    if (reducer.accept(event, event.getString("type")).deliver { emit(it) }) break
                }
            }
        }
        val model = ProviderModel("fixture-model", "Fixture text")
        screen.runOnIdle {
            vm.providers.save(Provider("fixture-provider", Mode.Chat, "Local fixture", ChatProtocol.ResponsesHttp.label,
                "https://fixture.invalid/v1", listOf(model)), "unit-test-only", model.id)
        }
        screen.onNodeWithContentDescription("消息输入框").performClick().performTextReplacement(prompt)
        screen.onNodeWithContentDescription("发送消息").assertIsEnabled().performClick()
    }

    private fun sendFrame(type: String, slot: Int, key: String, value: Any) {
        frames.trySend(JSONObject().put("type", type).put("output_index", slot).put(key, value)).getOrThrow()
    }

    private fun tool(slot: Int, bed: String, output: String? = null, complete: Boolean = false) {
        val item = JSONObject().put("type", "mcp_call").put("id", "probe-$slot").put("name", "soil_probe")
            .put("arguments", JSONObject().put("bed", bed).toString()).put("status", if (complete) "completed" else "in_progress")
        if (output != null) item.put("output", output)
        sendFrame(if (complete) "response.output_item.done" else "response.output_item.added", slot, "item", item)
    }

    private fun awaitReply(matches: (Message) -> Boolean) {
        screen.waitUntil(15_000) {
            shadowOf(Looper.getMainLooper()).idle()
            vm.state.value.current.messages.lastOrNull()?.let { it.role == Role.Assistant && matches(it) } == true
        }
    }

    private fun detail(key: String) = screen.onNodeWithTag("step-inline-detail:$key", useUnmergedTree = true)
    private fun field(key: String, value: String) = screen.onNode(hasText(value, substring = true) and
        hasAnyAncestor(hasTestTag("step-inline-detail:$key")), useUnmergedTree = true)
    private fun toggleTool(slot: Int) = screen.onNodeWithTag("step-inline-toggle:tool:$slot").performScrollTo().performClick()

    private fun savePreview(name: String) {
        val directory = System.getenv("HYDRION_CHAT_STEP_PREVIEW_DIR")?.let(::File) ?: return
        check(directory.isDirectory || directory.mkdirs())
        screen.waitForIdle()
        val image = checkNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
        try {
            File(directory, "live-$name.png").outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally {
            image.recycle()
        }
    }

    private val firstReading = "First soil reading."
    private val moreReadings = listOf(
        "North bed: loam is damp.", "South bed: the surface is dry.", "West bed: check the second probe.",
        "East bed: repeat the sample.", "The morning readings agree.", "The afternoon readings differ.",
        "Repeat the north and south rows.", "Compare with the shaded bed.", "Latest sample: both probes agree."
    ).joinToString(separator = "\n", prefix = "\n")

    private fun beginThought() {
        sendFrame("response.output_item.added", 0, "item", JSONObject().put("type", "reasoning").put("id", "plan"))
        appendThought(firstReading)
    }

    private fun appendThought(delta: String) {
        val expected = vm.state.value.current.messages.lastOrNull { it.role == Role.Assistant }?.thought.orEmpty() + delta
        sendFrame("response.reasoning_summary_text.delta", 0, "delta", delta)
        awaitReply { it.thought == expected }
    }

    private fun renderLiveThought(width: Int) {
        startChat()
        beginThought()
        field("thought:0", firstReading).assertIsDisplayed()
        savePreview("thought-${width}-short")
        appendThought(moreReadings)
        field("thought:0", "Latest sample: both probes agree.").assertIsDisplayed()
        savePreview("thought-${width}-long")
    }

    @Test fun renderLiveThoughtAt393dp() = renderLiveThought(393)

    @Test @Config(qualifiers = "zh-rCN-w320dp-h915dp-night-xhdpi")
    fun renderLiveThoughtAt320dp() = renderLiveThought(320)

    private val header get() = screen.onNodeWithTag("step-thought-header:0", useUnmergedTree = true)
    private val preview get() = screen.onNodeWithTag("step-thought-preview:0", useUnmergedTree = true)
    private val full get() = screen.onNodeWithTag("step-thought-full:0", useUnmergedTree = true)
    private fun heightDp(node: SemanticsNodeInteraction) = node.getUnclippedBoundsInRoot().let { (it.bottom - it.top).value }
    private fun verticalRange(node: SemanticsNodeInteraction) =
        node.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]

    private fun assertReadingTail(value: String) {
        val range = verticalRange(preview)
        val tail = if (range.reverseScrolling) 0f else range.maxValue()
        assertEquals("The reading viewport is at its tail", tail, range.value(), 1f)
        val textBottom = field("thought:0", value).getUnclippedBoundsInRoot().bottom
        val previewBottom = preview.getUnclippedBoundsInRoot().bottom
        assertEquals("The final line sits at the bottom of the preview", previewBottom.value, textBottom.value, 1f)
    }

    @Test fun liveThoughtFitsShortTextTracksTheTailAndRestoresThePreviewAfterReadingFullText() =
        checkThoughtModes(393)

    @Test @Config(qualifiers = "zh-rCN-w320dp-h915dp-night-xhdpi")
    fun narrowThoughtKeepsItsThreeStatesWithMotionDisabled() = withStepTestMotion(0f) { checkThoughtModes(320) }

    private fun checkThoughtModes(width: Int) {
        startChat()
        beginThought()
        preview.assertIsDisplayed()
        full.assertDoesNotExist()
        fun readingStyle(value: String) = mutableListOf<TextLayoutResult>().let { layouts ->
            field("thought:0", value).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            layouts.single().layoutInput.style
        }
        val previewStyle = readingStyle(firstReading)
        val dark = MessageStyleStore.shared(screen.activity).style.value.tone == MessageTone.Dark
        assertEquals(if (dark) Color(0xFFDFE3E7) else Color(0xFF171C1F), previewStyle.color)
        assertEquals(12.sp, previewStyle.fontSize)
        assertEquals(16.sp, previewStyle.lineHeight)
        assertTrue("Short text uses its natural height", heightDp(preview) in 1f..99f)
        appendThought(moreReadings)
        screen.waitForIdle()
        assertEquals("Long automatic preview", 100f, heightDp(preview), .51f)
        val range = verticalRange(preview)
        assertTrue("Longer than the visible preview", range.maxValue() > 0f)
        assertReadingTail(firstReading + moreReadings)
        val previousMaximum = range.maxValue()
        val tail = "\nFinal sample: check the east bed."
        appendThought(tail)
        screen.waitForIdle()
        val latest = verticalRange(preview)
        assertTrue("Additional lines increase the scroll range", latest.maxValue() > previousMaximum)
        assertReadingTail(firstReading + moreReadings + tail)
        savePreview("thought-${width}-tail")

        header.performClick()
        full.assertIsDisplayed()
        preview.assertDoesNotExist()
        assertTrue("Full mode reveals more than the preview", heightDp(full) > 100f)
        field("thought:0", firstReading + moreReadings + tail).assertIsDisplayed()
        assertEquals(previewStyle, readingStyle(firstReading + moreReadings + tail))
        savePreview("thought-${width}-full")
        header.performClick()
        full.assertDoesNotExist()
        preview.assertIsDisplayed()
        assertReadingTail(firstReading + moreReadings + tail)
        savePreview("thought-${width}-returned-preview")

        screen.mainClock.autoAdvance = false
        try {
            if (width == 320) {
                screen.onNodeWithContentDescription("停止生成").performClick()
                awaitReply { it.status == Generation.Stopped }
            } else {
                tool(1, "north-bed")
                awaitReply { it.toolCalls.singleOrNull()?.state == ToolCallState.Running }
            }
            var hasClosed = false
            repeat(30) {
                screen.mainClock.advanceTimeByFrame()
                val shortShown = screen.onAllNodesWithTag("step-thought-preview:0", useUnmergedTree = true)
                    .fetchSemanticsNodes().any { it.boundsInRoot.height > 0f }
                full.assertDoesNotExist()
                if (!shortShown) hasClosed = true
                assertFalse("The closed thought must never flash back into view on frame $it", hasClosed && shortShown)
            }
            assertTrue("The old thinking preview closed", hasClosed)
            preview.assertDoesNotExist()
        } finally {
            screen.mainClock.autoAdvance = true
        }
        savePreview("thought-${width}-closed")
        header.performClick()
        full.assertIsDisplayed()
        field("thought:0", firstReading + moreReadings + tail).assertIsDisplayed()
        header.performClick()
        full.assertDoesNotExist()
        preview.assertDoesNotExist()
    }

    @Test fun verticalDragStartingInThePreviewScrollsChatAndNewReasoningDoesNotStealTheReadingPosition() {
        val prompt = (1..45).joinToString("\n") { "Sample bed $it: inspect the soil." }
        startChat(prompt)
        beginThought()
        appendThought(moreReadings)
        val list = screen.onNodeWithTag("message-timeline")
        preview.assertIsDisplayed()
        val beforeDrag = verticalRange(list).value()
        preview.performTouchInput {
            swipe(start = center.copy(y = height * .15f), end = center.copy(y = height * .85f), durationMillis = 550)
        }
        screen.waitForIdle()
        val afterDrag = verticalRange(list).value()
        assertTrue("Dragging the thought preview scrolls the main conversation ($beforeDrag → $afterDrag)",
            afterDrag < beforeDrag)
        appendThought("\nOne more sample arrives during reading.")
        screen.waitForIdle()
        assertEquals("A later preview update keeps the reader's chat position", afterDrag, verticalRange(list).value(), .001f)
    }

    @Test fun firstBodyCharacterFoldsOnlyItsOwnChainAndRespectsEarlierManualExpansion() {
        startChat("Check the readings, then compare the two beds.")
        tool(0, "north")
        tool(0, "north", "North sample", complete = true)
        awaitReply { it.toolCalls.singleOrNull()?.state == ToolCallState.Completed }
        val question = vm.state.value.current.messages.first { it.role == Role.User }
        fun action(label: Int) = screen.onNode(hasAnyAncestor(hasTestTag("turn-actions-" + question.id)) and
            hasContentDescription(screen.activity.getString(label))).assertIsDisplayed()
        action(R.string.turn_copy).assertIsEnabled()
        action(R.string.turn_edit).assertIsNotEnabled()
        action(R.string.turn_resend).assertIsNotEnabled()
        action(R.string.turn_more).assertIsEnabled()
        fun body(value: String, slot: Int) = sendFrame("response.output_text.delta", slot, "delta", value)
        fun single() = screen.onNodeWithText("Show 1 more step")
        fun second() = screen.onNodeWithText("Show 2 more steps")
        fun visibleTools(n: Int) = screen.onAllNodes(hasText("soil_probe") and hasClickAction()).assertCountEquals(n)
        visibleTools(1)
        single().assertDoesNotExist()
        body(" ", 1)
        awaitReply { it.text.isNotEmpty() }
        visibleTools(1)
        val first = "The northern bed is ready."
        body(first, 1)
        awaitReply { it.text.endsWith(first) && it.status == Generation.Generating }
        single().assertIsDisplayed().assertHasClickAction()
        visibleTools(0)
        single().performTouchInput { click() }
        visibleTools(1)
        screen.onNodeWithText("Collapse").assertIsDisplayed()
        tool(2, "south")
        awaitReply { it.toolCalls.last().slot == 2 }
        visibleTools(2)
        field("tool:2", "south").assertIsDisplayed()
        tool(2, "south", "South sample", complete = true)
        tool(3, "light")
        tool(3, "light", "Filtered sun", complete = true)
        awaitReply { it.toolCalls.size == 3 && it.toolCalls.all { row -> row.state == ToolCallState.Completed } }
        visibleTools(3)
        val last = "The two beds receive similar light."
        body(last, 4)
        awaitReply { it.text.endsWith(last) && it.status == Generation.Generating }
        visibleTools(1)
        second().assertIsDisplayed()
        screen.onNodeWithText("Collapse").assertIsDisplayed()
        savePreview("two-groups")
        second().performTouchInput { click() }
        visibleTools(3)
        body(" Both are ready.", 4)
        awaitReply { it.text.endsWith("Both are ready.") }
        visibleTools(3)
        sendFrame("response.completed", 4, "response", JSONObject().put("status", "completed"))
        awaitReply { it.status == Generation.Completed }
        screen.onAllNodesWithText("Collapse").assertCountEquals(2)
        visibleTools(3)
        screen.onAllNodesWithText("Collapse")[0].performTouchInput { click() }
        single().assertIsDisplayed()
        visibleTools(2)
        screen.onNodeWithText("Collapse").performTouchInput { click() }
        second().assertIsDisplayed()
        visibleTools(0)
        savePreview("both-folded")
        action(R.string.turn_edit).assertIsEnabled()
        action(R.string.turn_resend).assertIsEnabled()
        assertEquals(3, vm.state.value.current.messages.last().toolCalls.size)
    }

    @Test fun liveThoughtAndParallelToolStepsDiscloseOnlyTheCurrentRecordAndKeepManualAccess() {
        startChat()
        sendFrame("response.output_item.added", 0, "item", JSONObject().put("type", "reasoning").put("id", "plan"))
        sendFrame("response.reasoning_summary_text.delta", 0, "delta", "Check")
        awaitReply { it.thought == "Check" }
        field("thought:0", "Check").assertIsDisplayed()
        sendFrame("response.reasoning_summary_text.delta", 0, "delta", " each bed.")
        awaitReply { it.thought == "Check each bed." }
        field("thought:0", "Check each bed.").assertIsDisplayed()
        savePreview("01-thought")

        tool(1, "north-bed")
        awaitReply { it.toolCalls.singleOrNull()?.state == ToolCallState.Running }
        detail("thought:0").assertDoesNotExist()
        field("tool:1", "north-bed").assertIsDisplayed()
        tool(1, "north-bed", "North sample available")
        awaitReply { it.toolCalls.singleOrNull()?.result == "North sample available" }
        field("tool:1", "North sample available").assertIsDisplayed()
        savePreview("02-tool-result")

        tool(2, "south-bed")
        awaitReply { it.toolCalls.size == 2 && it.toolCalls.all { call -> call.state == ToolCallState.Running } }
        detail("tool:1").assertDoesNotExist()
        field("tool:2", "south-bed").assertIsDisplayed()
        field("tool:2", "North sample available").assertDoesNotExist()
        tool(1, "north-bed", "North sample confirmed", complete = true)
        awaitReply { it.toolCalls.map { call -> call.state } == listOf(ToolCallState.Completed, ToolCallState.Running) }
        detail("tool:1").assertDoesNotExist()
        field("tool:2", "south-bed").assertIsDisplayed()
        tool(2, "south-bed", "South sample confirmed", complete = true)
        awaitReply { it.toolCalls.last().result == "South sample confirmed" }
        field("tool:2", "South sample confirmed").assertIsDisplayed()
        sendFrame("response.output_text.delta", 3, "delta", "Compared both beds.")
        awaitReply { it.text == "Compared both beds." }
        detail("tool:2").assertDoesNotExist()
        sendFrame("response.completed", 3, "response", JSONObject().put("status", "completed"))
        awaitReply { it.status == Generation.Completed }
        screen.onNodeWithText("Compared both beds.").assertIsDisplayed()
        savePreview("03-completed")
        screen.onNodeWithText("Show 3 more steps").assertIsDisplayed().performTouchInput { click() }
        toggleTool(1)
        field("tool:1", "North sample confirmed").assertIsDisplayed()
        field("tool:1", "north-bed").assertIsDisplayed()
        detail("tool:2").assertDoesNotExist()
        toggleTool(1)
        detail("tool:1").assertDoesNotExist()
        screen.onAllNodes(hasText("soil_probe") and hasClickAction())[0].performScrollTo().performClick()
        screen.onNode(hasAnyAncestor(hasTestTag("turn-action-sheet")) and hasText("North sample confirmed"),
            useUnmergedTree = true).assertIsDisplayed()
        screen.onNodeWithContentDescription(screen.activity.getString(R.string.turn_close_details)).performClick()
        screen.onNodeWithText("Collapse").assertExists()
        header.performScrollTo().performClick()
        field("thought:0", "Check each bed.").assertIsDisplayed()
        screen.onNode(hasTestTag("step-detail-divider") and hasAnyAncestor(hasTestTag("step-inline-detail:thought:0")),
            useUnmergedTree = true).assertIsDisplayed()

        // This expanded step is followed by two tool rows. Its header connector must not run through its detail.
        val bounds = detail("thought:0").performScrollTo().fetchSemanticsNode().boundsInWindow
        val pixels = screen.runOnIdle { screen.activity.window.decorView.drawToBitmap() }
        val density = screen.activity.resources.displayMetrics.density
        val axisX = (bounds.left + 12 * density).roundToInt()
        val gutterX = (bounds.left + 6 * density).roundToInt()
        for (y in (bounds.top + bounds.height / 4).roundToInt() until (bounds.bottom - bounds.height / 4).roundToInt()) {
            for (x in axisX - 1..axisX + 1) assertEquals("Detail gutter ($x, $y)", pixels.getPixel(gutterX, y), pixels.getPixel(x, y))
        }
        pixels.recycle()
    }

    @Test fun stoppingAReplyClosesLiveDetailsWhileRetainingRecordedArguments() = checkInterruptedDetails(Generation.Stopped)
    @Test fun aWireErrorClosesLiveDetailsWithoutInventingToolSuccess() = checkInterruptedDetails(Generation.Error)

    private fun checkInterruptedDetails(expected: Generation) {
        startChat()
        tool(0, "west-bed")
        awaitReply { it.toolCalls.singleOrNull()?.state == ToolCallState.Running }
        field("tool:0", "west-bed").assertIsDisplayed()
        if (expected == Generation.Stopped) screen.onNodeWithContentDescription("停止生成").assertIsEnabled().performClick()
        else sendFrame("response.failed", 0, "response", JSONObject().put("error", JSONObject().put("message", "Synthetic fixture failure")))
        awaitReply { it.status == expected }
        detail("tool:0").assertDoesNotExist()
        val saved = vm.state.value.current.messages.last().toolCalls.single()
        assertNull(saved.result)
        assertFalse(saved.state == ToolCallState.Completed)
        toggleTool(0)
        field("tool:0", "west-bed").assertIsDisplayed()
    }
}
