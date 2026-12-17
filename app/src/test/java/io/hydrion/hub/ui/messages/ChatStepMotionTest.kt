package io.hydrion.hub.ui.messages

import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.Looper
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.roundToIntRect
import androidx.test.platform.app.InstrumentationRegistry
import io.hydrion.hub.R
import io.hydrion.hub.model.*
import io.hydrion.hub.provider.ChatProtocol
import io.hydrion.hub.provider.Provider
import io.hydrion.hub.provider.ProviderModel
import io.hydrion.hub.timeline.PlainChatFixture
import java.io.File
import java.time.Duration
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.flow
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.util.ReflectionHelpers

internal fun withStepTestMotion(scale: Float, block: () -> Unit) {
    fun setScale(value: Float) = ReflectionHelpers.callStaticMethod<Any?>(ValueAnimator::class.java, "setDurationScale",
        ReflectionHelpers.ClassParameter.from(Float::class.javaPrimitiveType, value))
    val original = ValueAnimator.getDurationScale()
    try { setScale(scale); block() } finally { setScale(original) }
}

@Config(sdk = [35], qualifiers = "en-rUS-w393dp-h851dp-night-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ChatStepMotionTest : PlainChatFixture() {
    // The dark reference swatch matches the Ocean secondary role in both sRGB and the UI.
    private val stepColor = Color.rgb(180, 202, 214)
    // A 15% rail composited on the normal chat's opaque black surface.
    private val trackColor = Color.rgb(27, 30, 32)
    private val measuredTime = AtomicLong(1_000)
    private val events = Channel<Pair<String, JSONObject>>(Channel.UNLIMITED)
    private lateinit var vm: HubViewModel
    private val reply get() = vm.state.value.current.messages.last()
    private val turn get() = hasAnyAncestor(hasTestTag("message-turn-" + reply.id))
    private fun tagged(tag: String) = screen.onNode(turn and hasTestTag(tag), useUnmergedTree = true)
    private fun text(label: String) = screen.onNode(turn and hasText(label, substring = label == thoughtLabel), useUnmergedTree = true)
    private fun bars() = screen.onAllNodes(turn and hasTestTag("step-duration-bar"), useUnmergedTree = true)
    private val thoughtLabel get() = screen.activity.getString(R.string.turn_thinking)
    private val thought = "Comparing greenhouse readings."
    private val tool = "local_records"

    private fun start() {
        vm = attach(isolatedApp(), null) { _, _, pending -> flow {
            val reducer = ResponsesEventAccumulator(pending, clockMs = measuredTime::get)
            emit(reducer.message)
            for ((type, data) in events) if (reducer.accept(data, type).deliver { emit(it) }) break
        } }
        val model = ProviderModel("sample", "Local fixture")
        screen.runOnIdle { vm.providers.save(Provider("example", Mode.Chat, "Fixture", ChatProtocol.ResponsesHttp.label,
            "https://fixture.invalid/v1", listOf(model)), "offline-example", model.id) }
        screen.onNodeWithContentDescription("消息输入框").performTextReplacement("Compare the readings")
        screen.onNodeWithContentDescription("发送消息").assertIsEnabled().performClick()
        awaitReply { it.status == Generation.Generating }
        screen.mainClock.autoAdvance = false
    }

    @After fun close() {
        screen.mainClock.autoAdvance = true
        events.cancel()
        screen.runOnUiThread { owner.viewModelStore.clear() }
    }

    private fun awaitReply(condition: (Message) -> Boolean) = screen.waitUntil(12_000) {
        shadowOf(Looper.getMainLooper()).idle()
        vm.state.value.current.messages.lastOrNull()?.let { it.role == Role.Assistant && condition(it) } == true
    }
    private fun item(slot: Int, type: String, state: String, done: Boolean) {
        val item = JSONObject().put("id", "example-$slot").put("type", type).put("status", state)
        if (type == "reasoning") item.put("summary", JSONArray().put(JSONObject().put("type", "summary_text").put("text", thought)))
        else item.put("name", tool)
        check(events.trySend((if (done) "response.output_item.done" else "response.output_item.added") to
            JSONObject().put("output_index", slot).put("item", item)).isSuccess)
    }
    private fun respond(outcome: String) {
        check(events.trySend("response.$outcome" to JSONObject().put("response", JSONObject().put("status", outcome))).isSuccess)
    }
    private fun settle() {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(180))
        screen.mainClock.advanceTimeBy(540)
        screen.waitForIdle()
    }
    private fun measuredAt(time: Long) { measuredTime.set(time); settle() }
    private fun bounds(node: SemanticsNodeInteraction): Rect {
        val r = node.assertIsDisplayed().fetchSemanticsNode().boundsInWindow.roundToIntRect()
        return Rect(r.left, r.top, r.right, r.bottom)
    }
    private fun frame(name: String? = null): Bitmap {
        screen.waitForIdle()
        val pixels = checkNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
        if (name != null) writeFrame(name, pixels)
        return pixels
    }

    private fun writeFrame(name: String, pixels: Bitmap) {
        val directory = System.getenv("HYDRION_CHAT_STEP_PREVIEW_DIR")?.let(::File) ?: return
        check(directory.isDirectory || directory.mkdirs())
        File(directory, "$name.png").outputStream().use { check(pixels.compress(Bitmap.CompressFormat.PNG, 100, it)) }
    }
    private fun changes(a: Bitmap, b: Bitmap, box: Rect): Int {
        var changed = 0
        for (y in box.top until box.bottom) for (x in box.left until box.right) {
            if (a.getPixel(x, y) != b.getPixel(x, y)) changed++
        }
        return changed
    }

    private fun assertStatic(box: Rect) {
        val before = frame()
        try {
            screen.mainClock.advanceTimeBy(370)
            val after = frame()
            try { assertEquals("Static area $box", 0, changes(before, after, box)) } finally { after.recycle() }
        } finally { before.recycle() }
    }

    private fun assertStraightSpan(pixels: Bitmap, bar: Rect, from: Float, to: Float) {
        assertEquals("Reserved slot height", with(screen.density) { 10.dp.roundToPx() }, bar.height())
        val y = bar.centerY()
        val interiorX = bar.left + (bar.width() * (from + to) / 2).toInt()
        val fill = pixels.getPixel(interiorX, y)
        assertEquals("Recorded step interval uses #B4CAD6", stepColor, fill)
        if (from > 0f || to < 1f) {
            val unfilled = if (from > 0f) from / 2f else (1f + to) / 2f
            val quiet = pixels.getPixel(bar.left + (bar.width() * unfilled).toInt(), y)
            assertEquals("Unfilled interval uses the 15% track", trackColor, quiet)
        }
        val thickness = with(screen.density) { 4.dp.roundToPx() }
        val top = bar.top + (bar.height() - thickness) / 2
        val background = pixels.getPixel(bar.left - 2, y)
        val straightRows = (bar.top until bar.bottom).filter { pixels.getPixel(interiorX, it) != background }
        assertEquals("Straight ink is 4dp and centered in the slot", (top until top + thickness).toList(), straightRows)
        val occupied = (bar.left until bar.right).filter { pixels.getPixel(it, y) == fill }
        assertEquals("Left edge of the recorded interval", bar.left + bar.width() * from, occupied.first().toFloat(), 1.5f)
        assertEquals("Right edge of the recorded interval", bar.left + bar.width() * to, occupied.last() + 1f, 1.5f)
        assertEquals("One contiguous measured interval", occupied.last() - occupied.first() + 1, occupied.size)
        assertNotEquals("Painted interval differs from the space above the track", pixels.getPixel(bar.centerX(), bar.top - 1), fill)
    }

    private fun centerBelowHeader(index: Int, label: String): Int {
        val header = screen.onNode(turn and hasText(label, substring = label == thoughtLabel) and hasClickAction())
        return bounds(bars()[index]).centerY() - bounds(header).bottom
    }

    private fun checkIndeterminateRow(index: Int, kind: String, slot: Int, label: String, duration: String) {
        bars()[index].performScrollTo()
        settle()
        val track = bounds(bars()[index])
        val semanticsBounds = bounds(tagged("step-$kind-indeterminate"))
        // Material adds extra vertical accessibility bounds; the parent specifies the painted 10dp slot.
        val wave = track
        val timeColumn = bounds(tagged("step-$kind-time:$slot"))
        val timer = bounds(text(duration))
        val title = bounds(text(label))
        val activity = if (kind == "tool") bounds(tagged("step-tool-activity:$slot")).also { dot ->
            val diameter = with(screen.density) { 10.dp.roundToPx() }
            assertEquals("Running tool dot width", diameter, dot.width())
            assertEquals("Running tool dot height", diameter, dot.height())
        } else null
        val activityColors = mutableSetOf<Int>()
        assertTrue("The time column is right of the track", timeColumn.left >= track.right)
        assertTrue("At least 40dp is reserved for elapsed time", timeColumn.width() >= with(screen.density) { 40.dp.roundToPx() })
        assertTrue("The time is drawn alongside the bar", timeColumn.contains(timer) && timer.top <= track.centerY() && track.centerY() <= timer.bottom)
        assertEquals("Accessible span starts at the track", track.left, semanticsBounds.left)
        assertEquals("Accessible span ends at the track", track.right, semanticsBounds.right)
        assertTrue("The enlarged accessible region covers the drawing", semanticsBounds.contains(track))
        val durationSemantics = tagged("step-$kind-indeterminate").fetchSemanticsNode().config
        assertEquals(androidx.compose.ui.semantics.ProgressBarRangeInfo.Indeterminate,
            durationSemantics[androidx.compose.ui.semantics.SemanticsProperties.ProgressBarRangeInfo])

        val first = frame()
        var earlierBright: Set<Int>? = null
        var distinctPhases = false
        var titleChanged = false
        var timerChanged = false
        try {
            // Sample a full cycle: the two native strokes grow, translate and shrink independently.
            repeat(18) {
                screen.mainClock.advanceTimeBy(128)
                val image = frame()
                try {
                    activity?.let { activityColors += image.getPixel(it.centerX(), it.centerY()) }
                    if (changes(first, image, title) > 3) titleChanged = true
                    if (changes(first, image, timer) > 2) timerChanged = true
                    val columns = (wave.left + 2 until wave.right - 2).associateWith { x ->
                        (wave.top until wave.bottom).maxOf { y -> Color.green(image.getPixel(x, y)) }
                    }
                    val bg = Color.green(image.getPixel(wave.left - 2, wave.centerY()))
                    val peak = columns.values.max()
                    val threshold = bg + (peak - bg) * .70f
                    val bright = columns.filterValues { it > threshold }.keys
                    val neutralTrack = columns.count { (x, maximum) ->
                        maximum <= threshold && Color.green(image.getPixel(x, wave.centerY())) > bg + 4
                    }
                    if (peak - bg < 20 || bright.size !in columns.size / 10..columns.size * 4 / 5 ||
                        neutralTrack < columns.size / 10) return@repeat
                    // Check interiors away from antialiasing in each accepted travelling phase.
                    val solidColumns = bright.count { x ->
                        (wave.top until wave.bottom).any { y -> image.getPixel(x, y) == stepColor }
                    }
                    val quietColumns = columns.keys.count { x -> image.getPixel(x, wave.centerY()) == trackColor }
                    assertTrue("$kind native wave contains the reference #B4CAD6 ink", solidColumns > 4)
                    assertTrue("$kind rail contains the 15% reference tint", quietColumns > 4)
                    val centers = bright.map { x ->
                        (wave.top until wave.bottom).filter { y -> Color.green(image.getPixel(x, y)) > threshold }.average()
                    }
                    if (centers.max() - centers.min() < 2.0) return@repeat
                    val previous = earlierBright
                    if (previous == null) {
                        earlierBright = bright.toSet()
                        writeFrame("$kind-indeterminate-phase-a", image)
                    } else if (!distinctPhases && bright.count { it !in previous } + previous.count { it !in bright } > columns.size / 5) {
                        distinctPhases = true
                        writeFrame("$kind-indeterminate-phase-b", image)
                    }
                } finally { image.recycle() }
            }
        } finally { first.recycle() }
        assertTrue("Two distinct short, curved, travelling strokes against a visible neutral track", distinctPhases)
        if (activity != null) {
            assertTrue("Tool dot changes brightness across its breathing cycle", activityColors.size > 2)
            // Its opacity varies, but the Ocean primary hue remains on the black surface.
            for (argb in activityColors) {
                val blue = Color.blue(argb).toFloat()
                assertEquals("Activity dot primary red/blue", blue * 139f / 239f, Color.red(argb).toFloat(), 1.5f)
                assertEquals("Activity dot primary green/blue", blue * 208f / 239f, Color.green(argb).toFloat(), 1.5f)
            }
        }
        assertTrue("Active title keeps its highlight", titleChanged)
        assertTrue("The known duration keeps its highlight", timerChanged)
    }

    @Test fun onlyTheActiveThoughtOrToolMovesOnTheRecordedScale() = withStepTestMotion(1f) {
        start()
        item(0, "reasoning", "in_progress", false)
        awaitReply { it.thought == thought && it.replySteps.singleOrNull()?.liveTime != null }
        measuredAt(990)
        tagged("step-thought-indeterminate").assertIsDisplayed()
        text("0.0s").assertDoesNotExist()
        measuredAt(1_000)
        text("0.0s").assertIsDisplayed()
        tagged("step-thought-indeterminate").assertIsDisplayed()
        measuredAt(11_000)
        bars().assertCountEquals(1)
        checkIndeterminateRow(0, "thought", 0, thoughtLabel, "10.0s")
        val thoughtCenter = centerBelowHeader(0, thoughtLabel)

        item(0, "reasoning", "completed", true)
        awaitReply { it.replySteps.singleOrNull()?.observedMs == 10_000L }
        settle()
        tagged("step-running-wave").assertDoesNotExist()
        tagged("step-running-title").assertDoesNotExist()
        assertEquals("Thought baseline is stable when finished", thoughtCenter, centerBelowHeader(0, thoughtLabel))
        tagged("step-thought-indeterminate").assertDoesNotExist()
        val finished = frame("thought-completed-straight")
        try { assertStraightSpan(finished, bounds(bars()[0]), 0f, 1f) } finally { finished.recycle() }
        assertStatic(bounds(bars()[0]))

        item(1, "mcp_call", "in_progress", false)
        awaitReply { it.replySteps.size == 2 && it.toolCalls.single().state == ToolCallState.Running }
        measuredAt(11_000)
        bars().assertCountEquals(2)
        text("0.0s").assertIsDisplayed()
        tagged("step-running-wave").assertDoesNotExist()
        val first = bounds(bars()[0])
        val second = bounds(bars()[1])
        assertEquals(first.left, second.left)
        assertEquals(first.right, second.right)
        assertTrue("Each interval has its own row", first.bottom < second.top)
        measuredTime.set(16_000)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(180))
        screen.mainClock.advanceTimeBy(320)
        tagged("step-running-duration").assertTextEquals("5.0s")
        checkIndeterminateRow(1, "tool", 1, tool, "5.0s")
        val toolCenter = centerBelowHeader(1, tool)

        item(1, "mcp_call", "completed", true)
        awaitReply { it.replySteps.last().observedMs == 5_000L }
        settle()
        tagged("step-running-wave").assertDoesNotExist()
        tagged("step-running-duration").assertDoesNotExist()
        tagged("step-tool-activity:1").assertDoesNotExist()
        assertEquals("Tool baseline is stable when finished", toolCenter, centerBelowHeader(1, tool))
        respond("completed")
        awaitReply { it.status == Generation.Completed }
        measuredAt(65_000)
        val saved = frame("steps-10-plus-5-finished")
        try {
            assertStraightSpan(saved, bounds(bars()[0]), 0f, 2f / 3)
            assertStraightSpan(saved, bounds(bars()[1]), 2f / 3, 1f)
        } finally { saved.recycle() }
        assertStatic(bounds(bars()[1]))
        assertEquals(listOf(10_000L, 5_000L), reply.replySteps.map { it.observedMs })
    }

    @Test fun liveToolAfterProseSharesTheCompletedThoughtScale() = withStepTestMotion(1f) {
        start()
        item(0, "reasoning", "in_progress", false)
        awaitReply { it.replySteps.singleOrNull()?.liveTime != null }
        measuredTime.set(11_000)
        item(0, "reasoning", "completed", true)
        awaitReply { it.replySteps.singleOrNull()?.observedMs == 10_000L }
        val prose = "Here is the first reading."
        check(events.trySend("response.output_text.delta" to JSONObject().put("output_index", 1)
            .put("content_index", 0).put("delta", prose)).isSuccess)
        awaitReply { it.text == prose }
        item(2, "mcp_call", "in_progress", false)
        awaitReply { message ->
            val call = message.toolCalls.singleOrNull()
            call?.state == ToolCallState.Running && call.bodyOffset == prose.length
        }
        measuredAt(11_000)
        bars().assertCountEquals(1)
        screen.onNodeWithText("Show 1 more step").performClick()
        settle()
        bars().assertCountEquals(2)
        val body = bounds(text(prose))
        assertTrue("Prose separates the two step groups", bounds(bars()[0]).bottom <= body.top && body.bottom <= bounds(bars()[1]).top)
        text("0.0s").assertIsDisplayed()
        tagged("step-running-wave").assertDoesNotExist()
        val initial = frame()
        try { assertStraightSpan(initial, bounds(bars()[0]), 0f, 1f) } finally { initial.recycle() }

        for (seconds in listOf(2, 5)) {
            measuredAt(11_000L + seconds * 1_000L)
            screen.mainClock.advanceTimeBy(2_000)
            tagged("step-running-duration").assertTextEquals("${seconds}.0s")
            tagged("step-tool-indeterminate").assertIsDisplayed()
            tagged("step-thought-indeterminate").assertDoesNotExist()
        }
        item(2, "mcp_call", "completed", true)
        respond("completed")
        awaitReply { it.status == Generation.Completed }
        settle()
        assertEquals(listOf(10_000L, 5_000L), reply.replySteps.map { it.observedMs })
        tagged("step-tool-indeterminate").assertDoesNotExist()
        val finished = frame("steps-prose-10-plus-5-finished")
        try {
            assertStraightSpan(finished, bounds(bars()[0]), 0f, 2f / 3)
            assertStraightSpan(finished, bounds(bars()[1]), 2f / 3, 1f)
        } finally { finished.recycle() }
    }

    @Test fun reducedMotionKeepsTheRunningMeasurementStatic() = withStepTestMotion(0f) {
        start()
        item(0, "mcp_call", "in_progress", false)
        awaitReply { it.toolCalls.singleOrNull()?.state == ToolCallState.Running }
        measuredAt(3_000)
        val bar = bounds(bars()[0])
        val title = bounds(text(tool))
        val time = bounds(text("2.0s"))
        tagged("step-tool-indeterminate").assertDoesNotExist()
        assertStatic(bounds(tagged("step-tool-activity:0")))
        assertNeutralTrack(bar, "steps-reduced-motion")
        assertStatic(Rect(minOf(title.left, bar.left), minOf(title.top, time.top), maxOf(time.right, bar.right), bar.bottom))
        measuredAt(6_000)
        text("5.0s").assertIsDisplayed()
        assertTrue(reply.status.isActive)

        item(0, "mcp_call", "failed", true)
        awaitReply { it.toolCalls.single().state == ToolCallState.Failed }
        settle()
        val failed = bounds(bars()[0])
        val timer = bounds(text("5.0s"))
        val pixels = frame("tool-recorded-failure")
        try {
            val track = pixels.getPixel(failed.centerX(), failed.centerY())
            assertEquals("15% error red", 255 * .15f, Color.red(track).toFloat(), 1f)
            assertEquals("15% error green", 180 * .15f, Color.green(track).toFloat(), 1f)
            assertEquals("15% error blue", 171 * .15f, Color.blue(track).toFloat(), 1f)
            assertTrue("Confirmed failure time uses Ocean error", (timer.top until timer.bottom).any { y ->
                (timer.left until timer.right).any { x -> pixels.getPixel(x, y) == Color.rgb(255, 180, 171) }
            })
        } finally { pixels.recycle() }
    }

    @Test fun aRunningThoughtWithoutARecordedStartNeverInventsAnElapsedTime() = withStepTestMotion(1f) {
        start()
        check(events.trySend("response.reasoning_summary_text.delta" to
            JSONObject().put("output_index", 0).put("delta", thought)).isSuccess)
        awaitReply { it.thought == thought }
        measuredAt(9_500)
        tagged("step-thought-indeterminate").assertIsDisplayed()
        tagged("step-thought-time:0").assertDoesNotExist()
        tagged("step-running-duration").assertDoesNotExist()
        assertTrue(reply.replySteps.all { it.liveTime == null && it.observedMs == null })
        tagged("step-thought-preview:0").assertIsDisplayed()
        item(0, "reasoning", "completed", true)
        awaitReply { message ->
            message.status == Generation.Generating && (message.replySteps.singleOrNull() as? ReplyStep.Thought)?.endObserved == true
        }

        // The transport clock remains at 9500. Let Compose finish its own collapse and the user's tap animation.
        screen.mainClock.autoAdvance = true
        try {
            screen.waitForIdle()
            assertTrue("Only the thinking item ended", reply.status.isActive)
            tagged("step-thought-preview:0").assertDoesNotExist()
            tagged("step-thought-indeterminate").assertDoesNotExist()
            tagged("step-thought-time:0").assertDoesNotExist()
            bars().assertCountEquals(0)

            val header = tagged("step-thought-header:0").performScrollTo().assertIsDisplayed().assertHasClickAction()
            fun state(label: Int) = SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.StateDescription,
                screen.activity.getString(label))
            header.assert(state(R.string.turn_collapsed))
            val tapY = bounds(header).centerY()
            val top = bounds(screen.onNodeWithTag("floating-header", useUnmergedTree = true)).bottom
            val bottom = bounds(screen.onNodeWithTag("composer-capsule", useUnmergedTree = true)).top
            assertTrue("The title tap at $tapY must be between the floating header ($top) and composer ($bottom)", tapY in top until bottom)
            header.performTouchInput { click(center) }

            header.assert(state(R.string.turn_expanded))
            val full = bounds(tagged("step-thought-full:0"))
            val content = screen.onNode(turn and hasAnyAncestor(hasTestTag("step-thought-full:0")) and hasText(thought),
                useUnmergedTree = true)
            val body = bounds(content.assertTextEquals(thought))
            assertTrue("The full recorded text must be visible inside $full and between $top and $bottom: $body",
                body.height() > 0 && full.contains(body) && body.top >= top && body.bottom <= bottom)
        } finally {
            screen.mainClock.autoAdvance = false
        }
        assertTrue("The end event cannot recover a missing start", reply.replySteps.all { it.observedMs == null })
        respond("failed")
        awaitReply { it.status == Generation.Error }
        settle()
        tagged("step-thought-indeterminate").assertDoesNotExist()
        bars().assertCountEquals(0)
    }

    @Test fun reducedMotionShowsAStillThoughtTrackAndKeepsItsRealClock() = withStepTestMotion(0f) {
        start()
        item(0, "reasoning", "in_progress", false)
        awaitReply { it.replySteps.singleOrNull()?.liveTime != null }
        measuredAt(5_000)
        tagged("step-thought-indeterminate").assertDoesNotExist()
        text("4.0s").assertIsDisplayed()
        val track = bounds(bars()[0])
        assertNeutralTrack(track, "thought-static-reduced-motion")
        assertStatic(track)
        measuredAt(7_000)
        text("6.0s").assertIsDisplayed()
    }

    private fun assertNeutralTrack(track: Rect, name: String) {
        val image = frame(name)
        try {
            val middle = image.getPixel(track.centerX(), track.centerY())
            val outside = image.getPixel(track.centerX(), track.top - 1)
            assertNotEquals("Neutral track is visible", middle, outside)
            assertEquals("An incomplete or motion-reduced interval has only the 15% track", trackColor, middle)
            for (x in track.left + track.height() until track.right - track.height())
                assertEquals("No implied completed fraction", middle, image.getPixel(x, track.centerY()))
        } finally { image.recycle() }
    }

    @Test fun anActiveReplyAloneCannotAnimateUnmeasuredSteps() = withStepTestMotion(1f) {
        start()
        // A public thought delta has no observed start. A function call request is not execution.
        check(events.trySend("response.reasoning_summary_text.delta" to
            JSONObject().put("output_index", 0).put("delta", thought)).isSuccess)
        awaitReply { it.thought == thought }
        item(1, "function_call", "in_progress", false)
        awaitReply { it.toolCalls.singleOrNull()?.state == ToolCallState.Requested }
        measuredAt(11_000)
        assertTrue(reply.status.isActive)
        assertTrue(reply.replySteps.all { it.liveTime == null && it.observedMs == null })
        bars().assertCountEquals(0)
        tagged("step-running-title").assertDoesNotExist()
        tagged("step-running-duration").assertDoesNotExist()
        tagged("step-running-wave").assertDoesNotExist()
        assertStatic(bounds(text(thoughtLabel)))
        assertStatic(bounds(text(tool)))
        tagged("step-tool-activity:1").assertDoesNotExist()
    }

    @Test fun cancellationKeepsOnlyFinishedEvidence() = checkInterrupted(cancel = true)
    @Test fun transportErrorKeepsOnlyFinishedEvidence() = checkInterrupted(cancel = false)

    private fun checkInterrupted(cancel: Boolean) = withStepTestMotion(1f) {
        start()
        item(0, "reasoning", "in_progress", false)
        awaitReply { it.replySteps.singleOrNull()?.liveTime != null }
        measuredTime.set(11_000)
        item(0, "reasoning", "completed", true)
        awaitReply { it.replySteps.singleOrNull()?.observedMs == 10_000L }
        item(1, "mcp_call", "in_progress", false)
        awaitReply { it.toolCalls.singleOrNull()?.state == ToolCallState.Running }
        measuredAt(16_000)
        tagged("step-running-duration").assertTextEquals("5.0s")
        if (cancel) screen.onNodeWithContentDescription("停止生成").performClick() else respond("failed")
        awaitReply { it.status == if (cancel) Generation.Stopped else Generation.Error }
        measuredAt(76_000)
        assertEquals(listOf(10_000L, null), reply.replySteps.map { it.observedMs })
        assertEquals(ToolCallState.Incomplete, reply.toolCalls.single().state)
        tagged("step-running-wave").assertDoesNotExist()
        tagged("step-running-title").assertDoesNotExist()
        text("5.0s").assertDoesNotExist()
        text("10.0s").assertIsDisplayed()
        bars().assertCountEquals(2)
        tagged("step-tool-indeterminate").assertDoesNotExist()
        tagged("step-tool-time:1").assertDoesNotExist()
        tagged("step-tool-activity:1").assertDoesNotExist()
        assertNeutralTrack(bounds(bars()[1]), if (cancel) "tool-interrupted" else "tool-unconfirmed-after-error")
        assertStatic(bounds(bars()[0]))
        assertStatic(bounds(bars()[1]))
    }
}
