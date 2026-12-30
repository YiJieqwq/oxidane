package io.hydrion.hub.ui.messages

import android.graphics.Bitmap
import android.graphics.Color
import android.view.WindowManager
import android.view.inspector.WindowInspector
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import io.hydrion.hub.R
import io.hydrion.hub.model.*
import io.hydrion.hub.provider.CONTEXT_WINDOW_PARAMETER
import io.hydrion.hub.timeline.PlainChatFixture
import io.hydrion.hub.ui.theme.HydrionTheme
import java.io.File
import java.text.NumberFormat
import kotlin.math.roundToInt
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ChatStepRenderTest : PlainChatFixture() {
    @After fun releaseChat() = screen.runOnUiThread { owner.viewModelStore.clear() }

    @Test @Config(qualifiers = "en-rUS-w393dp-h851dp-night-xhdpi")
    fun englishChatStepsAndAnchoredUsage() = inspectChat(chinese = false)

    @Test @Config(qualifiers = "en-rUS-w320dp-h851dp-night-xhdpi")
    fun englishNarrowChatStepsAndAnchoredUsage() = inspectChat(chinese = false)

    @Test @Config(qualifiers = "zh-rCN-w393dp-h851dp-night-xhdpi")
    fun chineseChatStepsAndAnchoredUsage() = inspectChat(chinese = true)

    @Test @Config(qualifiers = "zh-rCN-w320dp-h851dp-night-xhdpi")
    fun chineseNarrowChatStepsAndAnchoredUsage() = inspectChat(chinese = true)

    @Test @Config(qualifiers = "en-rUS-w393dp-h1100dp-night-xhdpi")
    fun proseAndFoldsKeepTheSelectedReplysMeasuredScale() {
        val question = Message(role = Role.User, text = "Compare two observations.")
        fun answer(body: String, thoughtMs: Long, toolMs: Long, foldable: Boolean): Message {
            val names = if (foldable) listOf("read_observation", "read_note", "list_notes") else listOf("read_observation")
            val calls = names.mapIndexed { index, name -> ReplyToolCall(name, ToolCallState.Completed, body.length, slot = index + 1) }
            val thought = "Considering the observations."
            return Message(id = "measured-answer", role = Role.Assistant, replyTo = question.id,
                text = body, thought = thought, toolCalls = calls,
                replySteps = listOf(ReplyStep.Thought(0, 0, 0, thought.length, thoughtMs)) +
                    names.indices.map { ReplyStep.Tool(it + 1, if (it == 0) toolMs else null) })
        }
        val previous = answer("The older observation follows.", 2_000, 6_000, foldable = false)
        val current = answer("The current observation follows.", 10_000, 5_000, foldable = true)
        openChat(Conversation(title = "Step measurements", messages = listOf(question, previous)).appendVersion(previous, current))

        val summary = hasTestTag("steps-fold-control")
        fun revealThought() = screen.onNode(summary and hasAnyAncestor(hasTestTag("message-thought")))
            .assert(hasText("Show 1 more step")).performClick()
        val fold = screen.onNode(summary and hasAnyAncestor(hasTestTag("message-tool-chain")))
        fun measure(name: String, ends: List<Int>, total: Int) {
            val chat = frame("steps-turn-scale-$name")
            try { measuredSegments(chat, ends, total) } finally { chat.recycle() }
        }
        screen.onNodeWithText(current.text).assertIsDisplayed()
        screen.onNodeWithText("read_observation").assertDoesNotExist()
        screen.onAllNodes(summary and hasText("Show 1 more step")).assertCountEquals(2)
        revealThought()
        measure("folded", listOf(0, 10_000), 15_000)
        fold.performClick()
        screen.onNodeWithText("read_observation").assertIsDisplayed()
        measure("expanded", listOf(0, 10_000, 15_000), 15_000)
        fold.performClick()
        measure("refolded", listOf(0, 10_000), 15_000)

        screen.onNodeWithContentDescription(screen.activity.getString(R.string.turn_previous)).performClick()
        screen.onNodeWithText(previous.text).assertIsDisplayed()
        revealThought()
        measure("previous-version", listOf(0, 2_000, 8_000), 8_000)
        screen.onNodeWithContentDescription(screen.activity.getString(R.string.turn_next)).performClick()
        screen.onNodeWithText(current.text).assertIsDisplayed()
        revealThought()
        measure("current-version", listOf(0, 10_000), 15_000)
    }

    @Test @Config(qualifiers = "zh-rCN-w393dp-h851dp-night-xhdpi")
    fun singleRequestKeepsOnlyContextAndTiming() {
        val question = Message(role = Role.User, text = "两块苗床的温差是多少？")
        val answer = Message(role = Role.Assistant, replyTo = question.id, text = "番茄苗床比罗勒苗床高 2 °C。",
            parameters = mapOf(CONTEXT_WINDOW_PARAMETER to "1000000"),
            usage = TokenUsage(inputTokens = 8_580, outputTokens = 69, cachedInputTokens = 3_712),
            requestTimeline = listOf(RequestTimeline(1, startedMs = 400, firstBodyMs = 1_600, endedMs = 2_400)))
        openChat(Conversation(title = "温室观察记录", messages = listOf(question, answer)))
        screen.onNodeWithTag("turn-usage-button").performClick()
        screen.onNodeWithTag("turn-usage-panel").assertIsDisplayed()
        screen.onNodeWithTag("usage-context-row").assert(hasText("8.6K / 1M · 1%"))
        screen.onNodeWithText(screen.activity.getString(R.string.turn_usage_request_steps)).assertDoesNotExist()
        frame("zh-393-single-request").recycle()
    }

    private fun openChat(chat: Conversation, draft: String? = null) {
        val app = isolatedApp()
        val store = ThreadChatStore(AppRestoreStore.current(app).threads(app.filesDir))
        assertTrue(store.write(HistoryChanges().full(SavedWorkspace(history = listOf(chat),
            drafts = draft?.let { mapOf(chat.id to Draft(text = it)) }.orEmpty(),
            lastThreads = mapOf(chat.assistantId to chat.id)))))
        val vm = attach(app, null, ResponsesTransport { error("Rendering saved records must stay offline") })
        screen.runOnIdle { vm.openConversation(chat.id) }
    }

    private fun openShells(calls: List<ReplyToolCall>, draft: String? = null) {
        val question = Message(role = Role.User, text = "Read the recorded greenhouse samples.")
        val reply = Message(role = Role.Assistant, replyTo = question.id, text = "The sample record is ready.",
            toolCalls = calls, replySteps = calls.map { ReplyStep.Tool(requireNotNull(it.slot), 800) })
        openChat(Conversation(title = "Sample journal", messages = listOf(question, reply)), draft)
        val label = screen.activity.resources.getQuantityString(R.plurals.turn_show_steps, calls.size, calls.size)
        screen.onNodeWithTag("steps-fold-control").assert(hasText(label)).performScrollTo().performClick()
    }

    private fun shell(slot: Int, title: String, command: String, output: String) =
        ReplyToolCall("workspace_shell", ToolCallState.Completed, 0, slot = slot,
            arguments = JSONObject().put("description", title).put("command", command).toString(), result = output)

    private fun sample(slot: Int) = shell(slot, "Sample $slot", "echo $slot",
        JSONObject().put("exitCode", 0).put("stdout", "Item $slot").toString())

    @Test @Config(qualifiers = "en-rUS-w407dp-h915dp-night-xhdpi")
    fun openedFirstToolRoundTripThroughFind() {
        openShells(List(3, ::sample))
        fun detail(slot: Int) = screen.onNodeWithTag("step-inline-detail:tool:$slot", useUnmergedTree = true)
        screen.onNodeWithTag("step-inline-toggle:tool:0").performScrollTo().performClick()
        detail(0).assertIsDisplayed()
        screen.onNodeWithTag("header-more").performTouchInput { click() }
        screen.onNode(hasText(screen.activity.getString(R.string.header_find)) and hasAnyAncestor(isPopup()))
            .performTouchInput { click() }
        detail(0).assertIsDisplayed()
        screen.onNodeWithTag("chat-find-editor").performTextReplacement("workspace_shell")
        screen.onNodeWithText("1/1").assertIsDisplayed()
        detail(0).assertIsDisplayed()
        detail(1).assertDoesNotExist()
        screen.onNodeWithContentDescription(screen.activity.getString(R.string.chat_find_close)).performTouchInput { click() }
        detail(0).assertIsDisplayed()
        detail(1).assertDoesNotExist()
        detail(2).assertDoesNotExist()
    }

    @Test @Config(qualifiers = "en-rUS-w407dp-h915dp-night-xhdpi")
    fun toolDetailDoesNotTransferToTheSameSlotOfAnotherReplyVersion() {
        val question = Message(role = Role.User, text = "Compare two observations.")
        val previous = Message(role = Role.Assistant, replyTo = question.id, text = "Previous observation.",
            toolCalls = List(3, ::sample), replySteps = List(3) { ReplyStep.Tool(it, 800) })
        val current = previous.copy(text = "Current observation.")
        openChat(Conversation(title = "Sample journal", messages = listOf(question, previous))
            .appendVersion(previous, current))
        val fold = screen.onNodeWithTag("steps-fold-control")
        val detail = screen.onNodeWithTag("step-inline-detail:tool:0", useUnmergedTree = true)
        fold.performClick()
        screen.onNodeWithTag("step-inline-toggle:tool:0").performClick()
        detail.assertIsDisplayed()
        screen.onNodeWithContentDescription(screen.activity.getString(R.string.turn_previous)).performClick()
        screen.onNodeWithText(previous.text).assertIsDisplayed()
        fold.performClick()
        screen.onNodeWithTag("step-inline-toggle:tool:0").assertIsDisplayed()
        detail.assertDoesNotExist()
    }

    @Test @Config(qualifiers = "en-rUS-w407dp-h915dp-night-xhdpi")
    fun findUsesTheLastManualChoiceForEachToolEvenWhenTheMatchMoves() = withStepTestMotion(0f) {
        val calls = listOf(sample(0), sample(1).copy(name = "read_file"), sample(2))
        val reply = Message(role = Role.Assistant, text = "Done.", toolCalls = calls,
            replySteps = List(3) { ReplyStep.Tool(it, 800) })
        val query = mutableStateOf("")
        screen.runOnIdle {
            screen.activity.setContent { HydrionTheme { Column { ReplyTimeline(reply, query.value) } } }
        }
        fun toggle(slot: Int) = screen.onNodeWithTag("step-inline-toggle:tool:$slot").performClick()
        fun detail(slot: Int) = screen.onNodeWithTag("step-inline-detail:tool:$slot", useUnmergedTree = true)
        screen.onNodeWithTag("steps-fold-control").performClick()
        toggle(0)
        screen.runOnIdle { query.value = "read_file" }
        detail(0).assertIsDisplayed()
        toggle(1)
        screen.runOnIdle { query.value = "workspace_shell" }
        detail(0).assertIsDisplayed()
        detail(1).assertIsDisplayed()
        toggle(0)
        screen.runOnIdle { query.value = "" }
        detail(0).assertDoesNotExist()
        detail(1).assertIsDisplayed()
        detail(2).assertDoesNotExist()
    }

    @Test @Config(qualifiers = "en-rUS-w407dp-h915dp-night-xhdpi")
    fun liveToolToggleExpiresWhenTheCurrentStepChanges() {
        val running = sample(0).copy(state = ToolCallState.Running, result = null)
        val original = Message(role = Role.Assistant, text = "", status = Generation.Generating,
            toolCalls = listOf(running), replySteps = listOf(ReplyStep.Tool(0)))
        val reply = mutableStateOf(original)
        screen.runOnIdle {
            screen.activity.setContent { HydrionTheme { Column { ReplyTimeline(reply.value, "") } } }
        }
        fun detail(slot: Int) = screen.onNodeWithTag("step-inline-detail:tool:$slot", useUnmergedTree = true)
        val toggle = screen.onNodeWithTag("step-inline-toggle:tool:0")
        detail(0).assertIsDisplayed()
        toggle.performClick()
        screen.runOnIdle { reply.value = original.copy(toolCalls = listOf(sample(0))) }
        detail(0).assertDoesNotExist()
        toggle.performClick()
        detail(0).assertIsDisplayed()
        screen.runOnIdle {
            reply.value = original.copy(toolCalls = listOf(sample(0), running.copy(slot = 1)),
                replySteps = listOf(ReplyStep.Tool(0), ReplyStep.Tool(1)))
        }
        detail(0).assertDoesNotExist()
        detail(1).assertIsDisplayed()
    }

    @Test @Config(qualifiers = "en-rUS-w407dp-h915dp-night-xhdpi")
    fun appendingAStepKeepsTheOpenDetailWhenTheFoldBoundaryMoves() {
        val original = Message(role = Role.Assistant, text = "", status = Generation.Generating,
            toolCalls = List(3, ::sample), replySteps = List(3) { ReplyStep.Tool(it, 800) })
        val reply = mutableStateOf(original)
        screen.runOnIdle {
            screen.activity.setContent { HydrionTheme { Column { ReplyTimeline(reply.value, "") } } }
        }
        val fold = screen.onNodeWithTag("steps-fold-control")
        fold.performClick()
        val detail = screen.onNodeWithTag("step-inline-detail:tool:1", useUnmergedTree = true)
        screen.onNodeWithTag("step-inline-toggle:tool:1").performClick()
        detail.assertIsDisplayed()
        screen.runOnIdle {
            reply.value = original.copy(toolCalls = original.toolCalls + sample(3),
                replySteps = original.replySteps + ReplyStep.Tool(3, 800))
        }
        detail.assertIsDisplayed()
        fold.performClick()
        detail.assertDoesNotExist()
        screen.onNodeWithTag("step-inline-toggle:tool:2").assertIsDisplayed()
    }

    private fun openShellRecord(title: String) {
        screen.onNode(hasText(title) and hasClickAction()).performScrollTo().performClick()
        screen.onNodeWithTag("turn-action-sheet").assertIsDisplayed()
    }

    private fun sheetText(tag: String, value: String) = screen.onNode(
        hasAnyAncestor(hasTestTag(tag)) and hasText(value), useUnmergedTree = true)

    private fun scrollSheetTo(tag: String) {
        val list = screen.onNode(hasAnyAncestor(hasTestTag("turn-action-sheet")) and SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex),
            useUnmergedTree = true)
        list.performScrollToNode(hasTestTag(tag))
    }

    @Test @Config(qualifiers = "en-rUS-w393dp-h851dp-night-xhdpi")
    fun longToolSheetExpandsBeforeScrollingItsOutputAndReturnsToTheDraft() {
        val title = "Collect sample readings"
        val draft = "Check the next bed tomorrow."
        val out = (1..90).joinToString("\n") { "North bed sample $it" }
        val err = "One probe needs calibration."
        val result = JSONObject().put("exitCode", 0).put("stdout", out).put("stderr", err).toString()
        openShells(listOf(shell(0, title, "fixture-read --local", result)), draft = draft)
        val editor = screen.onNodeWithTag("chat-draft-editor")
        editor.assert(hasText(draft))
        frame("command-sheet-chat").recycle()
        openShellRecord(title)

        val surface = screen.onNodeWithTag("turn-action-sheet", useUnmergedTree = true)
        val root = screen.onNode(isRoot() and hasAnyDescendant(hasTestTag("turn-action-sheet")), useUnmergedTree = true)
        val window = root.fetchSemanticsNode().boundsInWindow
        val handle = screen.onNodeWithTag("command-sheet-handle", useUnmergedTree = true)
        // The Material caller modifier is outside draggableAnchors. The placed handle is at the visible top.
        fun sheet() = window.copy(top = handle.fetchSemanticsNode().boundsInWindow.top)
        val half = sheet()
        frame("command-sheet-half").recycle()
        val dp = screen.density.density
        assertTrue("Long content starts in the lower half: $half in $window",
            half.height in window.height * .45f..(window.height / 2 + dp))
        val body = screen.onNodeWithTag("command-sheet-list", useUnmergedTree = true)
        fun bodyOffset() = body.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()
        fun fixedHeaderTop() = screen.onNodeWithTag("command-sheet-header", useUnmergedTree = true)
            .fetchSemanticsNode().boundsInWindow.top
        val initialOffset = bodyOffset()
        val headerInset = fixedHeaderTop() - half.top
        val visibleText = sheetText("shell-output", out).assertIsDisplayed().fetchSemanticsNode().boundsInWindow.intersect(half)
        val at = Offset(visibleText.center.x, visibleText.bottom - 8 * dp) - window.topLeft
        assertTrue("Physical gesture starts in visible stdout", visibleText.contains(at + window.topLeft))
        fun moveUp(px: Float) {
            root.performTouchInput { moveTo(at - Offset(0f, px), delayMillis = 120) }
            screen.waitForIdle()
        }

        root.performTouchInput { down(at) }
        try {
            moveUp(half.height * .23f)
            val middle = sheet()
            assertTrue("The same held pointer first raises the sheet: $middle from $half",
                middle.top < half.top - 12 * dp && middle.height < window.height * .81f)
            assertEquals("No list motion while the surface is rising", initialOffset, bodyOffset(), .0001f)
            assertEquals("The fixed heading follows the surface", headerInset, fixedHeaderTop() - middle.top, 2 * dp)

            val expansionDrag = window.height * .43f
            moveUp(expansionDrag)
            val upper = sheet()
            assertTrue("Upper stop uses about 90%: $upper in $window",
                upper.height in window.height * .85f..window.height * .92f)
            frame("command-sheet-expanded").recycle()
            val upperOffset = bodyOffset()
            val textNode = sheetText("shell-output", out)
            val beforeText = textNode.getUnclippedBoundsInRoot().top
            moveUp(expansionDrag + window.height * .26f)
            assertEquals("Further upward movement leaves the sheet at the upper stop", upper.top, sheet().top, 2 * dp)
            assertTrue("The inner list takes the rest of the same drag", bodyOffset() > upperOffset)
            assertTrue("The recorded stdout itself scrolls", textNode.getUnclippedBoundsInRoot().top < beforeText - 24.dp)
            assertEquals("Reading output keeps the header fixed", headerInset, fixedHeaderTop() - upper.top, 2 * dp)
            frame("command-sheet-scrolled").recycle()
        } finally {
            root.performTouchInput { advanceEventTime(180); up() }
            screen.waitForIdle()
        }
        screen.onNodeWithContentDescription(screen.activity.getString(R.string.turn_close_details))
            .assertIsDisplayed().performTouchInput { click(center) }
        surface.assertDoesNotExist()
        editor.assert(hasText(draft))
    }

    @Test @Config(qualifiers = "en-rUS-w393dp-h1024dp-night-xhdpi")
    fun shortToolSheetUsesItsNaturalHeightAndTheHandleClosesIt() {
        val title = "Read one sample"
        val draft = "Keep this draft."
        openShells(listOf(shell(0, title, "fixture-one", "Recorded one sample.")), draft = draft)
        openShellRecord(title)
        val surface = screen.onNodeWithTag("turn-action-sheet", useUnmergedTree = true)
        val root = screen.onNode(isRoot() and hasAnyDescendant(hasTestTag("turn-action-sheet")), useUnmergedTree = true)
        val window = root.fetchSemanticsNode().boundsInWindow
        val grip = screen.onNodeWithTag("command-sheet-handle", useUnmergedTree = true)
        fun visibleHeight() = window.bottom - grip.fetchSemanticsNode().boundsInWindow.top
        val short = window.copy(top = grip.fetchSemanticsNode().boundsInWindow.top)
        frame("command-sheet-short").recycle()
        val dp = screen.density.density
        assertTrue("Short content should leave room below the half-height limit: $short in $window",
            short.height > 0 && short.height < window.height / 2 - 8 * dp)
        sheetText("shell-output", "Recorded one sample.").assertIsDisplayed()
        fun handleCenter() = grip.assertIsDisplayed().fetchSemanticsNode().boundsInWindow.center - window.topLeft
        val start = handleCenter()
        root.performTouchInput {
            down(start)
            moveTo(start - Offset(0f, short.height * .25f), 250)
        }
        try {
            assertEquals("A short record cannot be stretched by pulling the handle",
                short.height, visibleHeight(), 2 * dp)
        } finally {
            root.performTouchInput { advanceEventTime(180); up() }
        }
        screen.waitForIdle()
        val closing = handleCenter()
        root.performTouchInput { swipe(closing, closing + Offset(0f, short.height * .75f), durationMillis = 160) }
        surface.assertDoesNotExist()
        screen.onNodeWithTag("chat-draft-editor").assert(hasText(draft))
    }

    @Test @Config(qualifiers = "en-rUS-w320dp-h851dp-night-xhdpi")
    fun savedShellSeparatesFullInputFromTheSelectedOutputChannel() {
        val title = "Read greenhouse samples"
        val command = (1..6).joinToString("\n") { "fixture-command --sample $it" }
        val out = (1..15).joinToString("\n") { "North reading $it" }
        val err = "One probe was absent.\nRecorded warning ends here."
        val result = JSONObject().put("exitCode", 2).put("stdout", out).put("stderr", err).toString()
        openShells(listOf(shell(0, title, command, result)))
        val toggle = screen.onNodeWithTag("step-inline-toggle:tool:0")
        toggle.performScrollTo().performClick()
        val inline = hasAnyAncestor(hasTestTag("step-inline-detail:tool:0"))
        fun checkPreview(firstLine: String, maxLines: Int) {
            val layout = mutableListOf<TextLayoutResult>()
            screen.onNode(inline and hasText(firstLine, substring = true), useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layout) }
            assertTrue("Recorded preview has at most $maxLines lines", layout.single().lineCount in 1..maxLines)
        }
        checkPreview("fixture-command --sample 1", 3)
        checkPreview("North reading 1", 8)
        frame("shell-320-inline").recycle()

        openShellRecord(title)
        sheetText("shell-input", command).assertExists()
        val clipboard = screen.activity.getSystemService(android.content.ClipboardManager::class.java)
        fun copyAndRead(label: Int, expected: String) {
            screen.onNodeWithContentDescription(screen.activity.getString(label))
                .performScrollTo().assertIsDisplayed().performTouchInput { click(center) }
            screen.runOnIdle { assertEquals(expected, clipboard.primaryClip?.getItemAt(0)?.text?.toString()) }
        }
        copyAndRead(R.string.turn_shell_copy_command, command)
        scrollSheetTo("shell-channel:stdout")
        val stdout = screen.onNodeWithTag("shell-channel:stdout")
        val stderr = screen.onNodeWithTag("shell-channel:stderr")
        stdout.assertIsSelected()
        stderr.assertIsNotSelected()
        sheetText("shell-output", out).assertExists()
        sheetText("shell-output", err).assertDoesNotExist()
        frame("shell-320-stdout").recycle()
        copyAndRead(R.string.turn_shell_copy_output, out)
        stderr.performScrollTo().performClick().assertIsSelected()
        stdout.assertIsNotSelected()
        sheetText("shell-output", err).assertIsDisplayed()
        sheetText("shell-output", out).assertDoesNotExist()
        frame("shell-320-stderr").recycle()
        copyAndRead(R.string.turn_shell_copy_output, err)
        stdout.performScrollTo().performClick()
        sheetText("shell-output", out).assertExists()
    }

    @Test @Config(qualifiers = "en-rUS-w393dp-h851dp-night-xhdpi")
    fun aPlainShellResultAndMissingOrExplicitlyEmptyStdoutKeepTheirRecordedMeaning() {
        val warning = "Sample unavailable at this location."
        val textOnly = "Recorded combined output."
        val absent = JSONObject().put("stderr", warning).toString()
        val empty = JSONObject().put("stdout", "").put("stderr", warning).toString()
        openShells(listOf(shell(0, "Combined record", "fixture-combined", textOnly),
            shell(1, "Missing stream", "fixture-missing", absent), shell(2, "Empty stream", "fixture-empty", empty)))
        openShellRecord("Combined record")
        val inSheet = hasAnyAncestor(hasTestTag("turn-action-sheet"))
        screen.onNode(inSheet and hasText(textOnly), useUnmergedTree = true).assertIsDisplayed()
        screen.onNodeWithTag("shell-channel:stdout").assertDoesNotExist()
        screen.onNodeWithTag("shell-channel:stderr").assertDoesNotExist()
        fun closeSheet() = screen.onNodeWithContentDescription(screen.activity.getString(R.string.turn_close_details)).performClick()
        closeSheet()
        for ((name, expected) in listOf("Missing stream" to "Not recorded", "Empty stream" to "No output")) {
            openShellRecord(name)
            scrollSheetTo("shell-channel:stdout")
            screen.onNodeWithTag("shell-channel:stdout").assertIsSelected()
            sheetText("shell-output", expected).assertIsDisplayed()
            screen.onNodeWithTag("shell-channel:stderr").performClick().assertIsSelected()
            sheetText("shell-output", warning).assertIsDisplayed()
            closeSheet()
        }
    }

    private fun inspectChat(chinese: Boolean) {
        fun local(en: String, zh: String) = if (chinese) zh else en
        val question = Message(id = "greenhouse-question", role = Role.User, createdAt = 1_795_500_000_000L,
            text = local("How warm was the greenhouse today?", "今天温室里有多暖？"))
        val query = local(
            "spring greenhouse temperature ranges for basil seedlings and young tomato plants growing side by side during their first weeks",
            "查询早春温室里罗勒幼苗与刚移栽的番茄在同一张苗床生长时，适宜的白天气温和夜间温度范围，以及不同生长阶段的差异")
        val thought = local("I’ll compare the readings from both beds.", "我会把两块苗床的读数放在一起比较。")
        val output = local("Basil 22 °C · Tomatoes 24 °C", "罗勒 22 °C · 番茄 24 °C")
        val search = ReplyToolCall("search_web", ToolCallState.Completed, 0, slot = 1,
            arguments = JSONObject().put("query", query).toString(),
            result = local("Both crops prefer a warm daytime temperature.", "两种作物都适合温暖的白天气温。"))
        val shell = ReplyToolCall("workspace_shell", ToolCallState.Completed, 0, slot = 2,
            arguments = JSONObject().put("command", "printf '%s' '22 °C / 24 °C'").toString(),
            result = JSONObject().put("stdout", output).put("exitCode", 0).toString())
        val reply = Message(id = "greenhouse-answer", role = Role.Assistant, replyTo = question.id,
            createdAt = question.createdAt + 3_340, thought = thought,
            parameters = mapOf(CONTEXT_WINDOW_PARAMETER to "1000000"),
            text = local("The basil bed reached 22 °C and the tomatoes reached 24 °C.", "罗勒苗床升到了 22 °C，番茄苗床升到了 24 °C。"),
            toolCalls = listOf(search, shell), replySteps = listOf(ReplyStep.Thought(0, 0, 0, thought.length, 820),
                ReplyStep.Tool(1, 1_320), ReplyStep.Tool(2, 460)),
            usage = TokenUsage(inputTokens = 8_580, outputTokens = 69, totalTokens = 8_649,
                cachedInputTokens = 3_712), timing = ReplyTiming(120, 2_700, 3_340),
            requestTimeline = listOf(
                RequestTimeline(1, startedMs = 20_000, toolMs = listOf(20_840, 20_880), endedMs = 20_900),
                RequestTimeline(2, startedMs = 22_590, firstBodyMs = 22_700, endedMs = 23_340)))
        val chat = Conversation(title = local("Greenhouse journal", "温室观察记录"), messages = listOf(question, reply),
            updatedAt = reply.createdAt)
        openChat(chat)
        val resources = screen.activity.resources
        val locale = local("en-", "zh-") + resources.configuration.screenWidthDp
        fun text(value: String) = screen.onNodeWithText(value, useUnmergedTree = true)
        val hint = resources.getString(R.string.chat_message_hint, LocalAssistant.Default.name)
        val thoughtHeader = screen.onNodeWithTag("step-thought-header:0")
        val fold = screen.onNodeWithTag("steps-fold-control")
        fun durations() = screen.onAllNodesWithTag("step-duration-bar", useUnmergedTree = true)
        text(reply.text).assertIsDisplayed()
        text(hint).assertIsDisplayed()
        thoughtHeader.assertDoesNotExist()
        text(search.stepTitle(resources)).assertDoesNotExist()
        durations().assertCountEquals(0)
        fold.assert(hasText(local("Show 3 more steps", "显示 3 个步骤"))).assertIsDisplayed()
        frame("$locale-collapsed").recycle()
        fold.performClick()
        val title = text(search.stepTitle(resources)).assertIsDisplayed()
        val layouts = mutableListOf<TextLayoutResult>()
        title.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        assertEquals(2, layouts.single().lineCount)
        assertTrue("Long titles must ellipsize at two lines", layouts.single().isLineEllipsized(1))
        val summaryFrame = frame("$locale-steps")
        val summarySegments = try {
            measuredSegments(summaryFrame, listOf(0, 820, 2_140, 2_600))
        } finally { summaryFrame.recycle() }

        text(output).assertDoesNotExist()
        thoughtHeader.assertHasClickAction().performClick()
        screen.onNodeWithTag("step-inline-toggle:tool:2").performClick()
        text(thought).assertIsDisplayed()
        text(output).assertIsDisplayed()
        text(reply.text).assertIsDisplayed()
        text(hint).assertIsDisplayed()
        durations().assertCountEquals(3)
        assertTrue("The Shell duration precedes its output",
            durations()[2].getUnclippedBoundsInRoot().bottom <= text(output).getUnclippedBoundsInRoot().top)
        val chatFrame = frame("$locale-expanded")
        try {
            val expandedSegments = measuredSegments(chatFrame, listOf(0, 820, 2_140, 2_600))
            assertEquals("Opening step details must not move any segment horizontally",
                summarySegments, expandedSegments)
            val list = screen.onNodeWithTag("message-timeline")
            list.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 240f) }
            screen.waitForIdle()
            screen.onNodeWithTag("turn-usage-button").assertIsDisplayed().performClick()
            screen.onNodeWithTag("turn-usage-panel").assertIsDisplayed()
            val insideUsage = hasAnyAncestor(hasTestTag("turn-usage-panel"))
            val composition = screen.onNodeWithTag("usage-context-bar", useUnmergedTree = true).assertIsDisplayed()
            for (old in listOf("usage-total-bar", "usage-window-bar", "usage-input-bar", "usage-output-bar"))
                screen.onNodeWithTag(old, useUnmergedTree = true).assertDoesNotExist()
            screen.onAllNodes(insideUsage and SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo),
                useUnmergedTree = true).assertCountEquals(0)

            val grouped = NumberFormat.getIntegerInstance(resources.configuration.locales[0])
            for ((tag, count) in listOf("cached" to 3_712, "input" to 4_868, "output" to 69)) {
                screen.onNodeWithTag("usage-legend-$tag").assertIsDisplayed()
                    .assert(hasText(grouped.format(count), substring = true))
            }
            if (resources.configuration.screenWidthDp >= 393) {
                val rows = listOf("cached", "input", "output").map {
                    screen.onNodeWithTag("usage-legend-$it").fetchSemanticsNode().boundsInRoot.top
                }
                assertEquals("A regular phone fits the sample legend on one line", 1, rows.distinct().size)
            }
            screen.onNodeWithTag("usage-legend-free").assertDoesNotExist()
            fun usageRow(label: Int, value: String) {
                screen.onNode(insideUsage and hasText(resources.getString(label)))
                    .assertIsDisplayed().assert(hasText(value))
            }
            usageRow(R.string.thread_context, "8.6K / 1M · 1%")
            usageRow(R.string.turn_usage_request_steps, "2")
            usageRow(R.string.turn_elapsed, "0.8s")
            usageRow(R.string.turn_tps, resources.getString(R.string.turn_tps_value, 92.0))
            usageRow(R.string.turn_usage_ttft_short, resources.getString(R.string.thread_not_recorded))
            val popupFrame = frame("$locale-usage")
            try {
                // Sample the actual composited screen, including the distinct Popup window.
                val bounds = screen.runOnIdle {
                    val popup = WindowInspector.getGlobalWindowViews().last()
                    check(popup !== screen.activity.window.decorView)
                    val params = popup.layoutParams as WindowManager.LayoutParams
                    android.graphics.Rect(params.x, params.y, params.x + popup.width, params.y + popup.height)
                }
                assertTrue("Usage popup is on screen", bounds.intersect(0, 0, popupFrame.width, popupFrame.height))
                checkContextBarPixels(composition, popupFrame, bounds)
                var changed = 0
                for (y in bounds.top until bounds.bottom step 4) {
                    for (x in bounds.left until bounds.right step 4) {
                        if (chatFrame.getPixel(x, y) != popupFrame.getPixel(x, y)) changed++
                    }
                }
                assertTrue("Usage popup must be painted over the chat", changed > bounds.width() * bounds.height() / 400)
            } finally { popupFrame.recycle() }
        } finally { chatFrame.recycle() }
    }

    private fun measuredSegments(frame: Bitmap, boundariesMs: List<Int>, totalMs: Int = boundariesMs.last()): List<IntRange> {
        val bars = screen.onAllNodesWithTag("step-duration-bar", useUnmergedTree = true)
        bars.assertCountEquals(boundariesMs.size - 1)
        val track = bars[0].fetchSemanticsNode().boundsInWindow
        return boundariesMs.zipWithNext().mapIndexed { index, (startMs, endMs) ->
            val box = bars[index].assertIsDisplayed().fetchSemanticsNode().boundsInWindow
            assertEquals("Track start", track.left, box.left, 0f)
            assertEquals("Track end", track.right, box.right, 0f)
            val width = box.width.roundToInt()
            val height = box.height.roundToInt()
            assertEquals("Step slot height", with(screen.density) { 10.dp.roundToPx() }, height)
            val left = box.left.roundToInt()
            val top = box.top.roundToInt()
            val start = width * (startMs.toFloat() / totalMs)
            val end = width * (endMs.toFloat() / totalMs)
            val fillX = ((start + end) / 2).toInt()
            val fill = frame.getPixel(left + fillX, top + height / 2)
            val trackX = if (startMs == 0) width - height else height
            val trackColor = frame.getPixel(left + trackX, top + height / 2)
            val background = frame.getPixel(left - 2, top + height / 2)
            assertNotEquals("The full comparison track remains visible", background, trackColor)
            val thickness = with(screen.density) { 4.dp.roundToPx() }
            val firstInkRow = (height - thickness) / 2
            val expectedRows = firstInkRow until firstInkRow + thickness
            for (x in listOf(fillX, trackX)) {
                val paintedRows = (0 until height).filter { frame.getPixel(left + x, top + it) != background }
                assertEquals("Completed fill and quiet track share a centered 4dp stroke", expectedRows.toList(), paintedRows)
            }
            fun solidPixels(y: Int) = (0 until width).filter { frame.getPixel(left + it, top + y) == fill }
            val middle = solidPixels(height / 2)
            assertEquals("Measured interval start", start, middle.first().toFloat(), 1.5f)
            assertEquals("Measured interval end", end, middle.last() + 1f, 1.5f)
            assertEquals("A step has one contiguous interval", middle.last() - middle.first() + 1, middle.size)
            assertTrue("Measured interval is brighter than its remaining track", Color.luminance(fill) > Color.luminance(trackColor))
            for (edge in listOf(expectedRows.first, expectedRows.last)) {
                val cap = solidPixels(edge)
                assertTrue("The two ends curve back at the edge",
                    cap.first() > middle.first() + 1 && cap.last() < middle.last() - 1)
                assertEquals("Rounded track start", background, frame.getPixel(left, top + edge))
                assertEquals("Rounded track end", background, frame.getPixel(left + width - 1, top + edge))
            }
            (left + middle.first())..(left + middle.last())
        }
    }

    private fun checkContextBarPixels(bar: SemanticsNodeInteraction, frame: Bitmap, popup: android.graphics.Rect) {
        val box = bar.fetchSemanticsNode().boundsInRoot
        val width = box.width.roundToInt()
        val height = box.height.roundToInt()
        val left = popup.left + box.left.roundToInt()
        val top = popup.top + box.top.roundToInt()
        fun pixel(x: Int, y: Int) = frame.getPixel(left + x, top + y)
        assertEquals(with(screen.density) { 8.dp.roundToPx() }, height)
        val gap = with(screen.density) { 2.dp.roundToPx() }
        val panel = pixel(-gap, height / 2)

        // Read painted pixels from the middle of the composed Popup. Anti-aliased boundaries
        // may contribute a single transitional pixel; each opaque dot must occupy its own run.
        val runs = mutableListOf<Pair<IntRange, Int>>()
        var start = 0
        var color = pixel(0, height / 2)
        for (x in 1..width) {
            val next = if (x < width) pixel(x, height / 2) else panel
            if (next != color || x == width) {
                if (color != panel && x - start >= 3) runs += (start until x) to color
                start = x
                color = next
            }
        }
        assertEquals("Three recorded categories followed by unused capacity", 4, runs.size)
        val dots = runs.take(3)
        assertEquals("Each legend category has its own color", 3, dots.map { it.second }.distinct().size)
        assertTrue("Cached tokens use the blue accent", Color.blue(dots.first().second) > Color.red(dots.first().second))
        for ((i, tag) in listOf("cached", "input", "output").withIndex()) {
            val (span, ink) = dots[i]
            assertEquals("A small positive $tag value stays visible as an 8 dp dot", height.toFloat(),
                (span.last - span.first + 1).toFloat(), 2f)
            assertEquals("$tag cap rounds inward", panel, pixel(span.first, 0))
            assertEquals("$tag reaches the full track height", ink, pixel((span.first + span.last) / 2, 1))
            val legend = screen.onNodeWithTag("usage-legend-$tag").fetchSemanticsNode().boundsInRoot
            val centerY = popup.top + legend.center.y.roundToInt()
            val iconStart = popup.left + legend.left.roundToInt()
            val iconEnd = minOf(popup.left + legend.right.roundToInt(),
                iconStart + with(screen.density) { 14.dp.roundToPx() })
            assertTrue("The $tag legend carries the same dot color as the track",
                (iconStart until iconEnd).any { frame.getPixel(it, centerY) == ink })
        }
        for ((previous, next) in runs.zipWithNext()) {
            val between = (previous.first.last + 1 until next.first.first)
            val uncovered = between.count { pixel(it, height / 2) == panel }
            assertTrue("Expected a ${gap}px panel-colored gap, found $uncovered", uncovered in (gap - 1)..gap)
        }
        val (free, neutral) = runs.last()
        assertTrue("Most of the 1M window remains available", free.last - free.first > width * .8)
        assertEquals("Remaining capacity uses the dark M3 surfaceContainerHighest", 0xFF333840.toInt(), neutral)
    }

    private fun frame(name: String): Bitmap {
        screen.waitForIdle()
        val frame = checkNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
        System.getenv("HYDRION_CHAT_STEP_PREVIEW_DIR")?.let { directory ->
            val output = File(directory)
            check(output.isDirectory || output.mkdirs())
            File(output, "$name.png").outputStream().use { check(frame.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        }
        return frame
    }
}
