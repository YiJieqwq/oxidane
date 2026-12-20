package io.hydrion.hub.ui.messages

import android.app.Application
import android.os.Looper
import android.content.Context
import android.content.ClipboardManager
import android.graphics.Bitmap
import android.graphics.Color.parseColor
import android.graphics.drawable.RippleDrawable
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import java.nio.file.Files
import java.time.LocalDateTime
import java.time.ZoneId
import android.util.Base64
import android.view.inspector.WindowInspector
import android.webkit.WebView
import android.widget.Magnifier
import androidx.core.view.allViews
import androidx.core.view.drawToBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import io.hydrion.hub.localtools.LocalMcpFixture
import io.hydrion.hub.ui.assertChatTextStyle
import io.hydrion.hub.ui.conversationColors
import io.hydrion.hub.MainActivity
import org.json.JSONObject
import io.hydrion.hub.R
import io.hydrion.hub.model.*
import io.hydrion.hub.ui.profile.LocalProfileStore
import io.hydrion.hub.ui.theme.HydrionTheme
import kotlin.math.roundToInt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-h915dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ReplyBubbleInteractionTest {
    private val question = Message(id = "q", role = Role.User, text = "Fixture question")
    private val answer = Message(id = "r", role = Role.Assistant, replyTo = question.id, text = "Middle revision")
    private val group = MessageVersions(1, listOf(answer.copy(sourceId = "first-revision", text = "First revision"), answer.copy(sourceId = "last-revision", text = "Last revision", translation = ReplyTranslation("English", "Saved translation"))))
    private val original = Conversation(title = "Versions", messages = listOf(question, answer),
        versions = mapOf(answer.id to group), modelRoutes = emptyMap())
    private lateinit var recorded: Conversation
    private lateinit var inputMode: InputModeManager
    private var previousStyle: MessageStyle? = null
    @get:Rule val screen = createAndroidComposeRule<MainActivity>()

    // The history reader and Markdown renderer post their results to Android's paused main Looper.
    private fun awaitHost(condition: () -> Boolean) = screen.waitUntil(10_000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }

    private fun open(width: Dp? = null, fontScale: Float = 1f, initial: Conversation = original): HubViewModel {
        val host = screen.activity
        val directory = Files.createTempDirectory(host.cacheDir.toPath(), "bubble-history-").toFile()
        val app = object : Application() {
            init { attachBaseContext(host.applicationContext) }
            override fun getApplicationContext(): Context = this
            override fun getFilesDir() = directory
        }
        recorded = recordedChat()
        val store = ThreadChatStore(AppRestoreStore.current(app).threads(app.filesDir))
        assertTrue(store.write(HistoryChanges().full(SavedWorkspace(listOf(initial, recorded)))))
        val vm = screen.runOnIdle {
            ViewModelProvider(host, ViewModelProvider.AndroidViewModelFactory(app))["bubble-fixture", HubViewModel::class.java]
        }
        awaitHost { vm.workspaceLoad.value != WorkspaceLoad.Reading }
        assertEquals(WorkspaceLoad.Ready, vm.workspaceLoad.value)
        screen.activityRule.scenario.onActivity { activity ->
            vm.openConversation(initial.id)
            assertEquals(initial.messages.last().text, vm.state.value.current.messages.last().text)
            activity.setContent {
                HydrionTheme {
                    inputMode = LocalInputModeManager.current
                    CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                        Box(if (width == null) Modifier.fillMaxWidth() else Modifier.width(width)) {
                            ProvideMessageStyle { MessageList(vm, vm.state.collectAsState().value, "", null, 0) }
                        }
                    }
                }
            }
        }
        val reply = initial.messages.last()
        screen.onNodeWithTag("message-timeline").performScrollToKey(reply.id)
        screen.onNodeWithTag("message-turn-${reply.id}").assertIsDisplayed()
        return vm
    }

    private fun label(id: Int) = screen.activity.getString(id)
    private fun toolDetailToggle(slot: Int) = screen.onNodeWithTag("step-inline-toggle:tool:$slot", useUnmergedTree = true)
    private fun thoughtDetailText(slot: Int, value: String) = screen.onNode(
        hasAnyAncestor(hasTestTag("step-thought-full:$slot")) and hasText(value), useUnmergedTree = true)
    private fun horizontalEdges(tag: String) = screen.onNodeWithTag(tag).getUnclippedBoundsInRoot().let { it.left to it.right }

    private fun assertReplyCardEdges(tag: String = "message-thought") {
        val body = horizontalEdges("message-assistant-body")
        val timeline = horizontalEdges("message-timeline")
        assertEquals("Reply text stays in its column", timeline.first + 20.dp, body.first)
        assertEquals("$tag follows the reply column", body.first to (timeline.second - 20.dp), horizontalEdges(tag))
    }

    private fun more() = screen.onNodeWithContentDescription(label(R.string.turn_more_reply)).performClick()
    private fun tap(id: Int) = screen.onNode(hasText(label(id)) and hasClickAction()).performScrollTo().performClick()
    private fun confirm(id: Int) = screen.onNode(hasText(label(id)) and hasClickAction()).performClick()

    private fun setStyle(style: MessageStyle) = screen.runOnIdle {
        val store = MessageStyleStore.shared(screen.activity)
        if (previousStyle == null) previousStyle = store.style.value
        store.update { style }
    }

    @After fun restoreAppearance() {
        previousStyle?.let { saved -> screen.runOnIdle { MessageStyleStore.shared(screen.activity).update { saved } } }
    }

    private fun snapshot(tag: String, sheet: Boolean = false): Bitmap {
        val bounds = screen.onNodeWithTag(tag, useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode().boundsInWindow
        return screen.runOnIdle {
            val view = if (sheet) WindowInspector.getGlobalWindowViews().last() else screen.activity.window.decorView
            val window = view.drawToBitmap()
            val width = bounds.width.roundToInt()
            val height = bounds.height.roundToInt()
            val top = if (sheet) window.height - height else bounds.top.roundToInt()
            Bitmap.createBitmap(window, bounds.left.roundToInt(), top, width, height)
        }
    }

    private fun textLayout(text: String) = layoutOf(screen.onNodeWithText(text, useUnmergedTree = true))

    private fun layoutOf(node: SemanticsNodeInteraction): TextLayoutResult {
        val layout = mutableListOf<TextLayoutResult>()
        node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layout) }
        return layout.single()
    }

    private fun textInk(text: String) = textLayout(text).layoutInput.style.color.toArgb()

    private fun assertTransparentSteps(tag: String, canvas: Int) {
        val bitmap = snapshot(tag)
        // Sample edges, corners and the whitespace above the first row.
        for ((x, y) in listOf(0 to 0, bitmap.width / 2 to 0, bitmap.width / 2 to 2,
            (bitmap.width - 1) to (bitmap.height / 2), (bitmap.width - 1) to (bitmap.height - 1))) {
            assertEquals("$tag at ($x, $y)", canvas, bitmap.getPixel(x, y))
        }
    }

    private fun checkThoughtAndToolCards(tone: MessageTone) {
        val body = "[Guide](https://example.invalid)"
        val reply = answer.copy(text = body, thought = "Review the checklist", status = Generation.Error, error = "Offline warning",
            toolCalls = listOf(ReplyToolCall("file_search", ToolCallState.Completed, body.length, result = "One public match."),
                ReplyToolCall("catalog_lookup", ToolCallState.Requested, body.length)))
        val custom = MessageCardStyle("#E9DFC4", "#E31176", "#23465A")
        val style = MessageStyle(tone = tone, light = MessagePalette(custom, defaultMessagePalette(MessageTone.Light).user),
            dark = MessagePalette(custom, defaultMessagePalette(MessageTone.Dark).user), assistantBubble = true)
        val dark = tone == MessageTone.Dark
        val fill = parseColor(if (dark) "#000000" else "#F6F7F9")
        val bodyInk = parseColor(if (dark) "#DFE3E7" else "#171C1F")
        val fieldLabelInk = parseColor(if (dark) "#C0C8CD" else "#40484C")
        val stepTitleInk = parseColor(if (dark) "#B4CAD6" else "#4D616C")
        val thought = label(R.string.turn_thinking)
        val thoughtHeader = hasTestTag("step-thought-header:0")
        val summary = screen.onNode(hasAnyAncestor(thoughtHeader) and hasText(reply.thought), useUnmergedTree = true)
        val thoughtBody = thoughtDetailText(0, reply.thought)
        val tool = "file_search"
        val position = screen.activity.getString(R.string.turn_tool_position, body.length)
        open(initial = usageChat(reply))
        setStyle(if (dark) MessageStyle(tone = MessageTone.Dark) else style)
        fun checkFoldLabel(value: String) {
            val fold = textLayout(value).layoutInput.style
            assertEquals(12.sp, fold.fontSize)
            assertEquals(parseColor(if (dark) "#C1C6CC" else "#444E5F"), fold.color.toArgb())
            screen.onNodeWithTag("steps-fold-control").assertHeightIsEqualTo(32.dp)
        }
        checkFoldLabel("Show 1 more step")
        screen.onNodeWithText("Show 1 more step").assertHasClickAction().performTouchInput {
            click(percentOffset(.95f, .5f))
        }
        checkFoldLabel(label(R.string.turn_collapse_steps))
        val warning = textInk("Offline warning")
        assertNotEquals(bodyInk, warning)
        fun checkCards() {
            assertReplyCardEdges("message-thought")
            assertReplyCardEdges("message-tool-chain")
            assertTransparentSteps("message-thought", fill)
            assertTransparentSteps("message-tool-chain", fill)
            assertEquals(stepTitleInk, textInk(thought))
            assertEquals(stepTitleInk, layoutOf(summary).layoutInput.style.color.toArgb())
            assertEquals(stepTitleInk, textInk(tool))
            val statusInk = if (dark) stepTitleInk else Color(stepTitleInk).copy(alpha = .65f).toArgb()
            assertEquals(statusInk, textInk(label(R.string.turn_tool_done)))
            val card = screen.onNodeWithTag("message-tool-chain").fetchSemanticsNode().boundsInWindow
            val second = screen.onNodeWithText("catalog_lookup", useUnmergedTree = true).onParent().fetchSemanticsNode().boundsInWindow
            val scale = screen.density.density
            val joinY = (second.top - card.top + scale).roundToInt()
            val lineX = (12 * scale).roundToInt()
            val bitmap = snapshot("message-tool-chain")
            fun railAt(y: Int) = (lineX - 1..lineX + 1).any { bitmap.getPixel(it, y) != fill }
            val center = second.center.y - card.top
            assertTrue("The next summary starts its own rail", railAt(joinY))
            val outline = parseColor(if (dark) "#40484C" else "#C0C8CD")
            assertTrue("The inter-step rail uses the Ocean outline variant",
                (lineX - 1..lineX + 1).any { bitmap.getPixel(it, joinY) == outline })
            assertTrue(railAt((center - 11 * scale).roundToInt()))
            assertFalse(railAt((center - 9 * scale).roundToInt()))
        }
        checkCards()
        // Verify that the theme role reaches the native glyphs on both light and dark chat.
        val titleBounds = listOf(thought, tool).map {
            screen.onNodeWithText(it, useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode().boundsInWindow
        }
        val page = screen.runOnIdle { screen.activity.window.decorView.drawToBitmap() }
        try {
            for (bounds in titleBounds) {
                val hasSolidInk = (bounds.top.roundToInt() until bounds.bottom.roundToInt()).any { y ->
                    (bounds.left.roundToInt() until bounds.right.roundToInt()).any { x -> page.getPixel(x, y) == stepTitleInk }
                }
                assertTrue("Step title uses the palette color on the chat surface", hasSolidInk)
            }
        } finally { page.recycle() }
        screen.onNode(thoughtHeader).assertHasClickAction().performClick()
        screen.onNodeWithText(tool).performClick()
        screen.onNodeWithText(position).assertIsDisplayed()
        screen.onNodeWithContentDescription(label(R.string.turn_close_details)).performClick()
        screen.onNodeWithText("One public match.").assertDoesNotExist()
        toolDetailToggle(-1).performClick()
        checkCards()
        for ((tag, text) in listOf("message-thought" to reply.thought, "message-tool-chain" to "One public match.")) {
            val detailNode = if (tag == "message-thought") thoughtBody else screen.onNodeWithText(text, useUnmergedTree = true)
            val style = layoutOf(detailNode).layoutInput.style
            assertEquals(bodyInk, style.color.toArgb())
            assertEquals(12.sp, style.fontSize)
            assertEquals(16.sp, style.lineHeight)
            assertEquals(.4.sp, style.letterSpacing)
            assertEquals(400, style.fontWeight?.weight)
            val card = screen.onNodeWithTag(tag).fetchSemanticsNode().boundsInWindow
            val detail = detailNode.fetchSemanticsNode().boundsInWindow
            val pixels = snapshot(tag)
            val hasBodyInk = ((detail.top - card.top).roundToInt() until (detail.bottom - card.top).roundToInt()).any { y ->
                ((detail.left - card.left).roundToInt() until (detail.right - card.left).roundToInt()).any { x -> pixels.getPixel(x, y) == bodyInk }
            }
            assertTrue("Expanded text draws its surface color in $tag", hasBodyInk)
            val detailRight = if (tag == "message-thought") screen.onNodeWithTag("step-thought-full:0", useUnmergedTree = true)
                .fetchSemanticsNode().boundsInWindow.right else detail.right
            val right = (detailRight - card.left).roundToInt() - 1
            assertEquals("Expanded content edge", fill, pixels.getPixel(right, (detail.center.y - card.top).roundToInt()))
        }
        val fieldLabel = screen.onNode(hasAnyAncestor(hasTestTag("step-inline-detail:tool:-1")) and
            hasText(label(R.string.turn_tool_result)), useUnmergedTree = true)
        assertEquals(fieldLabelInk, layoutOf(fieldLabel).layoutInput.style.color.toArgb())
        if (dark) {
            for (material in CardMaterial.entries) {
                setStyle(style.copy(material = material))
                checkCards()
                assertEquals(bodyInk, layoutOf(thoughtBody).layoutInput.style.color.toArgb())
                assertEquals(bodyInk, textInk("One public match."))
            }
        }
        screen.onNode(thoughtHeader).performClick()
        thoughtBody.assertDoesNotExist()
        summary.assertIsDisplayed()
        screen.onNodeWithText(position).assertDoesNotExist()
        checkCards()
        setStyle(style)
        val bodyCard = snapshot("message-assistant-body")
        assertEquals(parseColor(custom.border), bodyCard.getPixel(bodyCard.width / 2, 0))
        val link = textLayout("Guide").layoutInput.text
        assertTrue(link.spanStyles.any { it.item.textDecoration == TextDecoration.Underline && it.item.color.toArgb() != bodyInk })
        assertEquals(warning, textInk("Offline warning"))
    }

    @Test @Config(qualifiers = "en-rUS-w393dp-h880dp-xhdpi")
    fun darkStepsShowTheChatCanvasAroundTheRailAndKeepLegibleInk() = checkThoughtAndToolCards(MessageTone.Dark)

    @Test @Config(qualifiers = "en-rUS-w393dp-h880dp-xhdpi")
    fun lightStepsShowTheChatCanvasRegardlessOfTheAssistantBubblePalette() = checkThoughtAndToolCards(MessageTone.Light)

    @Test @Config(qualifiers = "zh-rCN-w393dp-h880dp-xhdpi")
    fun appearancePagePreviewsTheChatThoughtCardInBothStates() {
        setStyle(MessageStyle(tone = MessageTone.Dark, material = CardMaterial.Frosted))
        awaitHost { screen.onAllNodesWithTag("header-drawer-capsule").fetchSemanticsNodes().isNotEmpty() }
        screen.onNodeWithContentDescription(screen.activity.getString(R.string.header_sidebar)).performClick()
        screen.onNodeWithTag("drawer-settings").performClick()
        screen.onNodeWithText(label(R.string.settings_style)).performScrollTo().performClick()
        val tag = "message-thought"
        val thinking = label(R.string.turn_thinking)
        fun checkPreviewCard() {
            val bitmap = snapshot(tag)
            val fill = parseColor("#262B2E")
            assertEquals(fill, bitmap.getPixel(bitmap.width / 2, 0))
            assertEquals(fill, bitmap.getPixel(bitmap.width - 1, bitmap.height / 2))
            assertNotEquals(fill, bitmap.getPixel(0, 0))
        }
        screen.onNodeWithTag(tag).performScrollTo()
        checkPreviewCard()
        screen.onNodeWithText(thinking).performClick()
        screen.onNodeWithText("这里展示思考内容。").performScrollTo().assertIsDisplayed()
        checkPreviewCard()
        assertEquals(parseColor("#DCE2E5"), textInk("这里展示思考内容。"))
    }

    @Test @Config(qualifiers = "en-rUS-w393dp-h880dp-xhdpi")
    fun phoneMenusShowTheActionsForEachRoleInBothTones() {
        open(initial = usageChat(answer))
        val actions = hasAnyAncestor(hasTestTag("turn-action-sheet")) and hasClickAction() and
            SemanticsMatcher.keyIsDefined(SemanticsProperties.Text)
        for (tone in listOf(MessageTone.Dark, MessageTone.Light)) {
            setStyle(MessageStyle(tone = tone))
            for ((entry, count) in listOf(R.string.turn_more to 10, R.string.turn_more_reply to 9)) {
                if (entry == R.string.turn_more) {
                    screen.onNodeWithTag("message-user-bubble").performScrollTo().performTouchInput { longClick() }
                } else screen.onNodeWithContentDescription(label(entry)).performScrollTo().performClick()
                val rows = screen.onAllNodes(actions).assertCountEquals(count)
                repeat(count) { i ->
                    val bounds = rows[i].getUnclippedBoundsInRoot()
                    assertEquals(44.dp, bounds.bottom - bounds.top)
                }
                assertEquals(500, textLayout(label(R.string.turn_copy_markdown_source)).layoutInput.style.fontWeight?.weight)
                val sheet = snapshot("turn-action-sheet", sheet = true)
                val expected = if (tone == MessageTone.Dark) Color.Black else Color(0xFFF7F8FA)
                assertEquals(expected.toArgb(), sheet.getPixel(4, sheet.height / 2))
                screen.onNodeWithText(label(R.string.turn_edit)).assertIsDisplayed()
                if (entry == R.string.turn_more) {
                    screen.onNodeWithText(label(R.string.turn_copy)).assertIsDisplayed()
                    screen.onNodeWithText(label(R.string.turn_resend)).assertIsDisplayed()
                } else screen.onNodeWithText(label(R.string.turn_translate)).assertIsDisplayed()
                tap(R.string.turn_copy_markdown_source)
            }
        }
    }

    @Test fun attachmentOnlyTurnKeepsItsLongPressMenuWithoutLaunchingTheViewer() {
        val file = Attachment("note", "Field notes.zip", "content://test.local/notes", mimeType = "application/zip")
        val msg = question.copy(text = "", attachments = listOf(file))
        val vm = open(initial = usageChat(answer).copy(messages = listOf(msg, answer)))
        screen.onNodeWithTag("message-user-bubble").assertDoesNotExist()
        screen.onNodeWithContentDescription(label(R.string.turn_copy)).assertIsNotEnabled()
        for (res in listOf(R.string.turn_edit, R.string.turn_resend, R.string.turn_more)) {
            screen.onNodeWithContentDescription(label(res)).assertIsEnabled()
        }
        screen.onNodeWithText(file.name).performScrollTo().performTouchInput { longClick() }
        screen.onNodeWithTag("turn-action-sheet").assertIsDisplayed()
        screen.onNodeWithText(label(R.string.turn_copy)).assertDoesNotExist()
        screen.onNodeWithText(label(R.string.turn_resend)).assertIsDisplayed()
        screen.onNodeWithText(label(R.string.turn_edit)).assertIsDisplayed()
        screen.onNodeWithText(label(R.string.turn_fork)).performScrollTo().assertIsDisplayed()
        screen.runOnIdle {
            assertNull(shadowOf(screen.activity).peekNextStartedActivity())
            assertEquals(msg.attachments, vm.state.value.current.messages.first().attachments)
        }
    }

    @Test @Config(qualifiers = "en-rUS-w400dp-h869dp-night-xxhdpi")
    fun messageToolbarCopiesEditsAndConfirmsBeforeAnyResend() {
        val vm = open(initial = usageChat(answer))
        val old = vm.state.value.current.messages
        val user = hasAnyAncestor(hasTestTag("turn-actions-" + question.id))
        fun press(id: Int) = screen.onNode(user and hasContentDescription(label(id)))
            .assertIsEnabled().performTouchInput { click() }
        press(R.string.turn_copy)
        val clipboard = screen.activity.getSystemService(ClipboardManager::class.java)
        screen.runOnIdle { assertEquals(question.text, clipboard.primaryClip!!.getItemAt(0).text.toString()) }
        fun cancelEditor() {
            screen.onNode(hasSetTextAction() and hasText(question.text)).assertIsDisplayed()
            screen.onNode(hasContentDescription(label(R.string.settings_cancel)) and hasClickAction() and
                hasAnyAncestor(hasTestTag("user-edit-overlay"))).assertIsDisplayed().performTouchInput { click() }
            screen.onNodeWithTag("user-edit-overlay").assertDoesNotExist()
        }
        press(R.string.turn_edit)
        cancelEditor()
        val bubble = screen.onNodeWithTag("message-user-bubble")
        bubble.performTouchInput { click() }
        cancelEditor()
        bubble.performTouchInput { longClick() }
        tap(R.string.turn_edit)
        cancelEditor()
        press(R.string.turn_resend)
        screen.onNode(isDialog()).assertExists()
        confirm(R.string.settings_cancel)
        press(R.string.turn_more)
        screen.onNodeWithTag("turn-action-sheet").assertIsDisplayed()
        tap(R.string.turn_copy)
        assertEquals(old, screen.runOnIdle { vm.state.value.current.messages })
    }

    @Test fun aLongBylineLeavesRoomForTheClockAndVersionControlsAtLargeScale() {
        val reply = answer.copy(model = "Lighthouse Observatory · " + "long model name ".repeat(8))
        open(width = 224.dp, fontScale = 1.6f, initial = usageChat(reply, reply.copy(text = "Other")))
        val clock = screen.onNodeWithTag("turn-time-" + reply.id, true).assertIsDisplayed()
        val long = screen.onNodeWithText(reply.model, useUnmergedTree = true)
        assertTrue(layoutOf(long).isLineEllipsized(0))
        val switch = screen.onNodeWithContentDescription(label(R.string.turn_next)).getUnclippedBoundsInRoot()
        val time = clock.getUnclippedBoundsInRoot()
        assertTrue(long.getUnclippedBoundsInRoot().bottom < time.top)
        assertTrue(time.left >= switch.right || time.top >= switch.bottom)
        assertTrue(time.right <= 224.dp - 20.dp)
        val clockLayout = layoutOf(clock)
        val lastLine = clockLayout.lineCount - 1
        assertEquals(clockLayout.layoutInput.text.length, clockLayout.getLineEnd(lastLine, visibleEnd = true))
        assertTrue(clockLayout.getLineBottom(lastLine) <= clockLayout.size.height)
        for (line in 0..lastLine) {
            assertFalse(clockLayout.isLineEllipsized(line))
            assertTrue(clockLayout.getLineRight(line) <= clockLayout.size.width + 1f)
        }
        screen.onNodeWithContentDescription(label(R.string.turn_next)).performClick()
        screen.onNodeWithText("Other").assertIsDisplayed()
    }

    @Test fun userLongPressCopiesTheOriginalTextAndClosesTheMenu() {
        open(initial = usageChat(answer))
        screen.onNodeWithTag("message-user-bubble").performScrollTo().performTouchInput { longClick() }
        tap(R.string.turn_copy)
        screen.onNodeWithTag("turn-action-sheet").assertDoesNotExist()
        val clipboard = screen.activity.getSystemService(ClipboardManager::class.java)
        screen.runOnIdle { assertEquals(question.text, clipboard.primaryClip!!.getItemAt(0).text.toString()) }
    }

    @Test fun userLongPressStillEditsThePrompt() {
        open(initial = usageChat(answer))
        screen.onNodeWithTag("message-user-bubble").performScrollTo().performTouchInput { longClick() }
        tap(R.string.turn_edit)
        val userEditor = screen.onNode(hasSetTextAction() and hasText(question.text))
        assertChatTextStyle(layoutOf(userEditor).layoutInput.style)
        userEditor.performTextReplacement("Edited prompt")
        confirm(R.string.settings_save)
        screen.onNodeWithText("Edited prompt").assertIsDisplayed()
        assertChatTextStyle(textLayout("Edited prompt").layoutInput.style, weight = 380)
        more()
        tap(R.string.turn_edit)
        val assistantEditor = screen.onNode(hasSetTextAction() and hasText(answer.text)).assertIsDisplayed()
        assertChatTextStyle(layoutOf(assistantEditor).layoutInput.style)
        assistantEditor.performTextReplacement("已编辑 Edited")
        confirm(R.string.settings_save)
        assertChatTextStyle(textLayout("已编辑 Edited").layoutInput.style, weight = 380)
    }

    private fun usageChat(reply: Message, vararg revisions: Message) = Conversation(title = "Usage fixture",
        messages = listOf(question, reply), versions = if (revisions.isEmpty()) emptyMap()
        else mapOf(reply.id to MessageVersions(0, revisions.map { it.copy(sourceId = newId()) })))

    private fun assertUsageRows(vararg expected: Pair<Int, String>) {
        screen.onNodeWithTag("turn-usage-panel").assertIsDisplayed()
        val panel = hasAnyAncestor(hasTestTag("turn-usage-panel"))
        screen.onNode(panel and hasText(label(R.string.turn_usage_popup_title))).assertIsDisplayed()
        screen.onAllNodes(panel and SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)).assertCountEquals(0)
        for (id in listOf(R.string.thread_context, R.string.turn_tps, R.string.turn_elapsed, R.string.turn_usage_ttft_short)) {
            screen.onNode(panel and hasText(label(id))).assertExists()
        }
        for (id in listOf(R.string.turn_first_response, R.string.turn_first_body, R.string.turn_total, R.string.turn_reasoning)) {
            screen.onNode(panel and hasText(label(id))).assertDoesNotExist()
        }
        expected.forEach { (labelId, value) ->
            screen.onNode(panel and hasText(label(labelId))).assertTextEquals(label(labelId), value).assertIsDisplayed()
        }
    }

    private fun assertUsageLegend(vararg entries: Pair<Int, String>) {
        val legend = hasTestTag("usage-context-legend")
        if (entries.isEmpty()) {
            screen.onNode(legend).assertDoesNotExist()
            return
        }
        val items = screen.onAllNodes(hasAnyAncestor(legend) and SemanticsMatcher.keyIsDefined(SemanticsProperties.Text))
        items.assertCountEquals(entries.size)
        entries.forEachIndexed { index, (resourceId, count) ->
            items[index].assertTextEquals(label(resourceId), count).assertIsDisplayed()
        }
    }

    private fun openUsageAtItsAnchor() {
        val trigger = screen.onNodeWithTag("turn-usage-button").performScrollTo().assertIsDisplayed().assertHasClickAction()
        val anchor = trigger.fetchSemanticsNode().boundsInWindow
        trigger.performTouchInput { click(center) }
        screen.onNodeWithTag("turn-usage-panel").assertIsDisplayed()
        screen.runOnIdle {
            val decor = screen.activity.window.decorView
            val window = WindowInspector.getGlobalWindowViews().last()
            assertNotSame("Usage opens in its own popup window", decor, window)
            val params = window.layoutParams as android.view.WindowManager.LayoutParams
            val viewport = android.graphics.Rect().also(decor::getWindowVisibleDisplayFrame)
            val gap = (8 * screen.density.density).roundToInt()
            val rightLimit = (viewport.width() - window.width - gap).coerceAtLeast(gap)
            val bottomLimit = (viewport.height() - window.height - gap).coerceAtLeast(gap)
            val above = anchor.top.roundToInt() - gap - window.height
            val y = if (above >= gap) above else anchor.bottom.roundToInt() + gap
            assertEquals("Horizontal anchor", anchor.left.roundToInt().coerceIn(gap, rightLimit), params.x)
            assertEquals("Vertical anchor", y.coerceIn(gap, bottomLimit), params.y)
            assertTrue(window.width <= viewport.width() && window.height <= viewport.height())
        }
    }

    @Test @Config(qualifiers = "en-rUS-w407dp-h915dp-xxhdpi")
    fun englishMessagesOnPhone() = checkMessageGeometry(widthDp = 407, chinese = false)

    @Test @Config(qualifiers = "zh-rCN-w407dp-h915dp-xxhdpi")
    fun chineseMessagesOnPhone() = checkMessageGeometry(widthDp = 407, chinese = true)

    @Test @Config(qualifiers = "en-rUS-w393dp-h851dp-xxhdpi")
    fun englishMessagesOn393dp() = checkMessageGeometry(widthDp = 393, chinese = false)

    @Test @Config(qualifiers = "zh-rCN-w393dp-h851dp-xxhdpi")
    fun chineseMessagesOn393dp() = checkMessageGeometry(widthDp = 393, chinese = true)

    @Test fun savedSearchDetailsUseTheRecordedQuerySourcesAndLegacyFallback() {
        val nativeUrl = "https://catalog.example.invalid/palette"
        val reducer = ResponsesEventAccumulator(answer)
        reducer.accept("""{"output_index":0,"item":{"type":"web_search_call","id":"swatch","status":"completed","action":{
            "type":"search","query":"palette index","sources":[{"type":"url","url":"$nativeUrl"}]}}}""", "response.output_item.done")
        val url = "https://garden.example.invalid/colour"
        val contact = "mailto:studio@example.invalid"
        val result = """{"answer":"Two shades.","results":[{"title":"Garden notes","url":"$url","content":"Mint and sage.",
            "published_date":"2025-05-01","score":0},{"title":"Studio","url":"$contact"}]}"""
        val provider = ReplyToolCall("search_web", ToolCallState.Completed, 0,
            arguments = """{"query":"garden tones","search_depth":"basic"}""", result = result, slot = 1)
        val oldResult = """{"legacy_message":"Partial archived response"}"""
        val old = ReplyToolCall("search_web", ToolCallState.Incomplete, 0,
            arguments = """{"query":"archived swatches"}""", result = oldResult, slot = 2)
        val reply = answer.copy(toolCalls = listOf(reducer.message.toolCalls.single(), provider, old))
        open(initial = Conversation(messages = listOf(reply)))
        screen.onNodeWithText("Show 3 more steps").performScrollTo().performClick()
        val turn = hasAnyAncestor(hasTestTag("message-turn-" + reply.id))
        val sheet = hasAnyAncestor(hasTestTag("turn-action-sheet"))
        fun openRow(name: String) = screen.onNode(turn and hasText(name) and hasClickAction()).performScrollTo().performClick()
        fun field(name: String) = screen.onNode(sheet and hasText(name), useUnmergedTree = true)
        fun reveal(name: String): SemanticsNodeInteraction {
            screen.onNode(sheet and hasScrollToIndexAction()).performScrollToNode(hasText(name))
            return field(name).assertIsDisplayed()
        }
        openRow("Search web: palette index")
        field("palette index").assertIsDisplayed()
        reveal(nativeUrl)
        field("Summary").assertDoesNotExist()
        field("No sources returned").assertDoesNotExist()
        screen.onNodeWithContentDescription(label(R.string.turn_close_details)).performClick()

        openRow("Search web: garden tones")
        field("search_depth: basic").assertIsDisplayed()
        field("Two shades.").assertIsDisplayed()
        field(result).assertDoesNotExist()
        val source = layoutOf(reveal(url)).layoutInput.text
        val link = source.getLinkAnnotations(0, source.length).single().item as androidx.compose.ui.text.LinkAnnotation.Url
        assertEquals(url, link.url)
        for (value in listOf("Garden notes", "Mint and sage.", "2025-05-01", "Score: 0")) reveal(value)
        val plain = layoutOf(reveal(contact)).layoutInput.text
        assertTrue(plain.getLinkAnnotations(0, plain.length).isEmpty())
        reveal("Show original record").performClick()
        reveal(result)
        screen.onNode(sheet and hasScrollToIndexAction()).performScrollToIndex(0)
        screen.onNodeWithContentDescription(label(R.string.turn_close_details)).performClick()

        openRow("Search web: archived swatches")
        field("search_web").assertIsDisplayed()
        field(label(R.string.turn_tool_incomplete)).assertExists()
        field(oldResult).assertExists()
        field("Sources").assertDoesNotExist()
    }

    @Test @Config(qualifiers = "en-rUS-w320dp-h915dp-xxhdpi")
    fun englishMessagesOnNarrowScreen() = checkMessageGeometry(widthDp = 320, chinese = false)

    @Test @Config(qualifiers = "zh-rCN-w320dp-h915dp-xxhdpi")
    fun chineseMessagesOnNarrowScreen() = checkMessageGeometry(widthDp = 320, chinese = true)

    private fun checkMessageGeometry(widthDp: Int, chinese: Boolean) {
        assertEquals(widthDp, screen.activity.resources.configuration.screenWidthDp)
        val short = if (chinese) "给我一份灯塔巡检清单。" else "Review the plan."
        val long = if (chinese) "请逐项核对交付清单，再确认下一步安排，并把变更告知团队。"
            else "Review the plan and confirm the next milestone with the team."
        val start = LocalDateTime.of(2026, if (chinese) 12 else 11, 17, 15, 27, 30)
            .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val first = question.copy(text = short, createdAt = start)
        val second = question.copy(id = "long", sourceId = "long", text = long, createdAt = first.createdAt + 1000)
        val heading = if (chinese) "巡检结果" else "Inspection"
        val response = if (chinese) "已核对。" else "Checked."
        val last = answer.copy(model = "Beacon QA", text = "# $heading\n\n$response", createdAt = first.createdAt + 2000)
        open(initial = Conversation(messages = listOf(first, second, last)))
        val density = screen.activity.resources.displayMetrics.density
        val profile = LocalProfileStore.shared(screen.activity)
        val previous = profile.profile.value.name
        val name = if (chinese) "用户" else "User"

        fun near(expectedDp: Float, actualPx: Float) = assertEquals(expectedDp * density, actualPx, 2f)
        try {
            runBlocking { profile.save(name, null, false) }
            val timeline = screen.onNodeWithTag("message-timeline").fetchSemanticsNode().boundsInWindow
            for (msg in listOf(first, second, last)) {
                screen.onNodeWithTag("message-timeline").performScrollToKey(msg.id)
                val turn = hasAnyAncestor(hasTestTag("message-turn-${msg.id}"))
                fun node(matcher: SemanticsMatcher) = screen.onNode(turn and matcher, useUnmergedTree = true)
                val user = msg.role == Role.User
                val avatarTag = if (user) "turn-user-avatar" else "turn-assistant-avatar"
                val bylineText = if (user) name else msg.model
                val face = node(hasTestTag(avatarTag)).assertIsDisplayed().fetchSemanticsNode().boundsInWindow
                val title = node(hasText(bylineText)).assertIsDisplayed()
                val headingBounds = title.fetchSemanticsNode().boundsInWindow
                val date = if (chinese) "2026年12月17日" else "Nov 17, 2026,"
                val seconds = 30 + (msg.createdAt - start) / 1000
                val clock = node(hasTestTag("turn-time-" + msg.id)).assertIsDisplayed()
                    .assertTextEquals("$date 15:27:$seconds")
                val stamp = clock.fetchSemanticsNode().boundsInWindow
                val timeLayout = layoutOf(clock)
                assertEquals(1, timeLayout.lineCount)
                assertFalse(timeLayout.isLineEllipsized(0))
                near(24f, face.width)
                near(24f, face.height)
                near(12f, if (user) timeline.right - face.right else face.left - timeline.left)
                near(0f, face.center.y - headingBounds.center.y)
                val row = node(hasTestTag("turn-actions-" + msg.id)).assertIsDisplayed().fetchSemanticsNode().boundsInWindow
                val more = node(hasContentDescription(label(if (user) R.string.turn_more else R.string.turn_more_reply)))
                    .fetchSemanticsNode().boundsInWindow
                assertTrue(stamp.left > more.right && stamp.right <= row.right)
                near(0f, stamp.center.y - more.center.y)
                assertTrue(row.top > face.bottom && stamp.top >= row.top && stamp.bottom <= row.bottom)
                near(8f, if (user) face.left - headingBounds.right else headingBounds.left - face.right)
                if (user) {
                    val keys = listOf(R.string.turn_copy, R.string.turn_edit, R.string.turn_resend, R.string.turn_more)
                    val positions = keys.map { node(hasContentDescription(label(it))).fetchSemanticsNode().boundsInWindow }
                    positions.zipWithNext().forEach { (a, b) -> near(34f, b.left - a.left) }
                    assertTrue(row.top >= node(hasTestTag("message-user-bubble")).fetchSemanticsNode().boundsInWindow.bottom)
                    assertTrue(positions.last().right <= row.right)
                } else assertTrue(row.top >= node(hasText(response)).fetchSemanticsNode().boundsInWindow.bottom)
                val text = if (user) msg.text else response
                val layout = textLayout(text)
                assertChatTextStyle(layout.layoutInput.style, weight = 380)
                assertEquals(if (user) 21.7.sp else 26.sp, layout.layoutInput.style.lineHeight)
                if (user) {
                    val bubble = node(hasTestTag("message-user-bubble")).fetchSemanticsNode().boundsInWindow
                    val lines = when {
                        msg == first -> 1
                        widthDp == 320 -> 3
                        else -> 2
                    }
                    assertEquals(lines, layout.lineCount)
                    val inkWidth = (0 until lines).maxOf(layout::getLineRight) - (0 until lines).minOf(layout::getLineLeft)
                    assertEquals("16dp padding on both sides of the shaped text", inkWidth + 32 * density, bubble.width, 2f)
                    near(24f + 22f * lines, bubble.height)
                    near(16f, timeline.right - bubble.right)
                } else {
                    val headingLayout = layoutOf(node(hasText(heading)))
                    assertEquals(600, headingLayout.layoutInput.style.fontWeight?.weight)
                    assertEquals(1, headingLayout.lineCount)
                    assertEquals(heading.length, headingLayout.getLineEnd(0, visibleEnd = true))
                }
                if (user) node(hasTestTag("message-user-bubble")).performTouchInput { longClick() }
                else node(hasContentDescription(label(R.string.turn_more_reply))).performTouchInput { click() }
                val sheet = hasAnyAncestor(hasTestTag("turn-action-sheet"))
                val avatar = screen.onNode(sheet and hasTestTag(avatarTag), true).assertIsDisplayed().fetchSemanticsNode().boundsInWindow
                val byline = screen.onNode(sheet and hasText(bylineText), true).assertIsDisplayed()
                val bylineBox = byline.fetchSemanticsNode().boundsInWindow
                val time = screen.onNode(sheet and hasTestTag("turn-time-" + msg.id), true).assertIsDisplayed().fetchSemanticsNode().boundsInWindow
                assertEquals(500, layoutOf(byline).layoutInput.style.fontWeight?.weight)
                near(24f, avatar.width)
                near(24f, avatar.height)
                near(8f, bylineBox.left - avatar.right)
                assertTrue(time.left > bylineBox.right)
                near(0f, time.center.y - avatar.center.y)
                tap(R.string.turn_copy_markdown_source)
            }
        } finally {
            runBlocking { profile.save(previous, null, false) }
        }
    }

    @Test @Config(qualifiers = "en-rUS-w320dp-h915dp-xxhdpi")
    fun editingAWrappedRightToLeftBubbleRewrapsAndKeepsItsRightEdge() {
        val originalText = "مرحبا بكم في فريق العمل. ".repeat(3).trim()
        open(fontScale = 1.3f, initial = Conversation(messages = listOf(question.copy(text = originalText))))
        val bubble = screen.onNodeWithTag("message-user-bubble")
        val before = bubble.fetchSemanticsNode().boundsInWindow
        val node = screen.onNodeWithText(originalText, useUnmergedTree = true)
        val layout = layoutOf(node)
        assertTrue(layout.lineCount > 1)
        val textLeft = node.fetchSemanticsNode().positionInWindow.x
        for (line in 0 until layout.lineCount) {
            assertTrue(textLeft + layout.getLineLeft(line) >= before.left)
            assertTrue(textLeft + layout.getLineRight(line) <= before.right)
        }
        bubble.performClick()
        screen.onNode(hasSetTextAction() and hasText(originalText)).performTextReplacement("好")
        confirm(R.string.settings_save)
        screen.onNodeWithText("好", useUnmergedTree = true).assertIsDisplayed()
        val after = bubble.fetchSemanticsNode().boundsInWindow
        assertEquals(before.right, after.right)
        assertTrue(after.width < before.width)
        assertTrue(after.height < before.height)
        assertEquals(1, textLayout("好").lineCount)
    }

    @Test @Config(qualifiers = "zh-rCN-w407dp-h915dp-xxhdpi")
    fun onlyTheStockUserBubbleGetsThePhoneFillForEachTone() {
        val prompt = question.copy(text = "给我一份灯塔巡检清单。")
        open(initial = Conversation(messages = listOf(prompt)))
        fun fill() = snapshot("message-user-bubble").let { it.getPixel(it.width / 2, it.height / 5) }
        for (tone in MessageTone.entries) {
            val stock = MessageStyle(tone = tone)
            val palette = stock.palette
            val expected = parseColor(if (tone == MessageTone.Dark) "#232426" else "#ECF3F5")
            setStyle(stock)
            val bounds = screen.onNodeWithTag("message-user-bubble").getUnclippedBoundsInRoot()
            val paragraph = textLayout(prompt.text)
            assertEquals(1, paragraph.lineCount)
            assertChatTextStyle(paragraph.layoutInput.style, weight = 380)
            val density = screen.activity.resources.displayMetrics.density
            val textWidth = paragraph.getLineRight(0) - paragraph.getLineLeft(0)
            assertEquals("16dp on each side of the shaped Chinese text", textWidth + 32 * density,
                (bounds.right - bounds.left).value * density, 1f)
            assertEquals(46.dp, bounds.bottom - bounds.top)
            assertEquals("Stock $tone", expected, fill())
            setStyle(stock.withPalette(tone, palette.copy(assistant = palette.assistant.copy(text = "#FF5599"))))
            assertEquals(expected, fill())

            setStyle(stock.copy(material = CardMaterial.Default))
            assertEquals(parseColor(if (tone == MessageTone.Dark) "#303030" else "#E3E4E7"), fill())
            val custom = stock.withPalette(tone, palette.copy(user = palette.user.copy(background = "#D98A59", text = "#130F0A")))
            setStyle(custom)
            assertEquals(parseColor("#D98A59"), fill())
            assertEquals(parseColor("#130F0A"), textInk(prompt.text))
            setStyle(custom.copy(material = CardMaterial.Frosted))
            val frosted = fill()
            assertNotEquals(expected, frosted)
            assertNotEquals(parseColor("#D98A59"), frosted)
            setStyle(stock)
            assertEquals(expected, fill())
        }
    }

    @Test @Config(qualifiers = "zh-rCN-w407dp-h915dp-xxhdpi")
    fun purplePresetsApplyInSolidAndFrostedFromTheSettingsScreen() {
        setStyle(MessageStyle())
        awaitHost { screen.onAllNodesWithTag("header-drawer-capsule").fetchSemanticsNodes().isNotEmpty() }
        screen.onNodeWithContentDescription(screen.activity.getString(R.string.header_sidebar)).performClick()
        screen.onNodeWithTag("drawer-settings").performClick()
        screen.onNodeWithText(label(R.string.settings_style)).performScrollTo().performClick()
        // The header finish tabs and the bubble material choices both offer "Solid".
        val radio = SemanticsMatcher.expectValue(SemanticsProperties.Role, androidx.compose.ui.semantics.Role.RadioButton)
        fun chooseMaterial(text: String) = screen.onNode(hasText(text) and hasClickAction() and radio)
            .performScrollTo().performClick()
        fun choose(text: String) = screen.onNode(hasText(text) and hasClickAction()).performScrollTo().performClick()
        fun pixel(): Int {
            screen.onNodeWithTag("message-user-bubble").performScrollTo()
            val image = snapshot("message-user-bubble")
            return image.getPixel(image.width / 2, image.height / 5)
        }
        for ((tone, purple, automatic) in listOf(
            Triple("深色", "#020562", "#232426"), Triple("浅色", "#E5EBFF", "#ECF3F5")
        )) {
            choose(tone)
            chooseMaterial("纯色")
            val baseline = pixel()
            screen.onNode(hasClickAction() and hasText("背景色") and hasText(automatic)).assertExists()
            if (tone == "浅色") chooseMaterial("磨砂玻璃")
            choose("背景色")
            screen.onNodeWithContentDescription("使用 $purple").performScrollTo().performClick()
            chooseMaterial("纯色")
            val solid = pixel()
            chooseMaterial("磨砂玻璃")
            val frosted = pixel()
            chooseMaterial("纯色")
            val returned = pixel()
            assertEquals("Automatic $tone", parseColor(automatic), baseline)
            assertEquals("Solid $tone (frosted pixel ${Integer.toHexString(frosted)})", parseColor(purple), solid)
            assertTrue("Frosted retains the purple pigment: ${Integer.toHexString(frosted)}",
                android.graphics.Color.blue(frosted) - android.graphics.Color.red(frosted) > 10)
            assertEquals(solid, returned)
            screen.onNode(hasClickAction() and hasText("背景色") and hasText(purple)).assertExists()
            val selected = if (tone == "深色") MessageTone.Dark else MessageTone.Light
            assertTrue(selected in MessageStyleStore.shared(screen.activity).style.value.chosenUserPalettes)
            assertTrue("Bubble edits keep the header glass", MessageStyleStore.shared(screen.activity).style.value.blueGlassHeader)
        }
        choose("深色")
        chooseMaterial("默认")
        assertEquals(parseColor("#303030"), pixel())
        chooseMaterial("纯色")
        assertEquals(parseColor("#020562"), pixel())
        open(initial = Conversation(messages = listOf(question)))
        val saved = MessageStyleStore.shared(screen.activity).style.value
        for (tone in MessageTone.entries) {
            val chosen = saved.copy(tone = tone)
            setStyle(chosen.copy(material = CardMaterial.Solid))
            assertEquals(parseColor(chosen.palette.user.background), pixel())
            setStyle(chosen.copy(material = CardMaterial.Frosted))
            val glass = pixel()
            assertTrue(android.graphics.Color.blue(glass) - android.graphics.Color.red(glass) > 10)
        }
    }

    @Test fun olderSavedPresetAndCustomColorsWinWithoutChangingStoredPreferencesOnRead() {
        val host = screen.activity.applicationContext
        val isolated = object : android.content.ContextWrapper(host) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int) = host.getSharedPreferences("old-palette-$name", mode)
        }
        val legacy = MessageStyle().let { it.copy(light = it.light.copy(user = it.light.user.copy(background = "#934BD1"))) }
        val fields = legacy.toPreferences(includeChoices = false)
        val prefs = isolated.getSharedPreferences(AppRestoreStore.current(isolated).preference("message_style"), Context.MODE_PRIVATE)
        prefs.edit().apply { fields.forEach { (key, value) -> putString(key, value) } }.commit()
        val store = MessageStyleStore(isolated)
        val restored = store.style.value
        assertEquals(fields, prefs.all)
        open(initial = Conversation(messages = listOf(question)))
        for (tone in MessageTone.entries) {
            val picked = restored.copy(tone = tone)
            val expected = parseColor(picked.palette.user.background)
            setStyle(picked)
            val solid = snapshot("message-user-bubble")
            assertEquals(expected, solid.getPixel(solid.width / 2, solid.height / 5))
            setStyle(picked.copy(material = CardMaterial.Frosted))
            val glass = snapshot("message-user-bubble")
            val pixel = glass.getPixel(glass.width / 2, glass.height / 5)
            assertTrue(android.graphics.Color.blue(pixel) - android.graphics.Color.green(pixel) > 25)
            setStyle(picked)
            val returned = snapshot("message-user-bubble")
            assertEquals(expected, returned.getPixel(returned.width / 2, returned.height / 5))
        }
        store.update { MessageStyle() }
        assertEquals(MessageStyle(), MessageStyleStore(isolated).style.value)
        store.update { it.withPalette(MessageTone.Dark, it.dark, userSelected = true) }
        val reopened = MessageStyleStore(isolated).style.value
        assertEquals(setOf(MessageTone.Dark), reopened.chosenUserPalettes)
        assertFalse(reopened.usesAutomaticUserTint)
        assertTrue(reopened.copy(tone = MessageTone.Light).usesAutomaticUserTint)
    }

    @Test fun aCustomTimelineAccentStillTintsTheUneditedUserBubble() {
        val accent = Color.Green
        screen.activityRule.scenario.onActivity { activity ->
            activity.setContent {
                HydrionTheme {
                    val scheme = conversationColors(MessageTone.Dark).copy(primary = accent)
                    MessageCanvas(MessageStyle(), Modifier.fillMaxWidth(), scheme = scheme) {
                        UserBubble(question, "", Mode.Chat)
                    }
                }
            }
        }
        val shot = snapshot("message-user-bubble")
        val sampled = shot.getPixel(shot.width / 2, shot.height / 5)
        assertEquals(0, android.graphics.Color.red(sampled))
        assertEquals(0, android.graphics.Color.blue(sampled))
        assertEquals(255 * .15f, android.graphics.Color.green(sampled).toFloat(), 1f)
    }

    @Test fun assistantHeaderFooterAndMenuUseTheReferencePhoneGeometry() {
        val vm = open()
        screen.runOnIdle { vm.openConversation(recorded.id) }
        fun action(id: Int) = screen.onNodeWithContentDescription(label(id)).getUnclippedBoundsInRoot()
        val timeline = screen.onNodeWithTag("message-timeline").getUnclippedBoundsInRoot()
        val face = screen.onNodeWithTag("turn-assistant-avatar", true).getUnclippedBoundsInRoot()
        val name = screen.onNodeWithText(recorded.messages.last().model, useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertEquals(24.dp, face.right - face.left)
        assertEquals(timeline.left + 12.dp, face.left)
        assertEquals(face.right + 8.dp, name.left)
        val body = screen.onNodeWithTag("message-assistant-body").getUnclippedBoundsInRoot()
        val copy = action(R.string.turn_copy_reply)
        val retry = action(R.string.turn_retry)
        val token = screen.onNodeWithText("30 tokens").getUnclippedBoundsInRoot()
        assertEquals(timeline.left + 20.dp, body.left)
        screen.onNodeWithContentDescription(label(R.string.turn_translate)).assertDoesNotExist()
        assertEquals(28.dp, copy.right - copy.left)
        assertEquals(34.dp, retry.left - copy.left)
        assertTrue(token.top >= copy.bottom)
        val usage = screen.onNodeWithTag("turn-usage-row-${recorded.messages.last().id}").getUnclippedBoundsInRoot()
        assertEquals(copy.left, usage.left)
        assertTrue(token.right <= timeline.right - 20.dp)
        more()
        val sheet = hasAnyAncestor(hasTestTag("turn-action-sheet"))
        val avatar = screen.onNode(sheet and hasTestTag("turn-assistant-avatar"), true).getUnclippedBoundsInRoot()
        val byline = screen.onNode(sheet and hasText(recorded.messages.last().model), true).getUnclippedBoundsInRoot()
        assertEquals(24.dp, avatar.right - avatar.left)
        assertEquals(avatar.right + 8.dp, byline.left)
        val first = screen.onNode(hasText(label(R.string.turn_select_copy)) and hasClickAction()).getUnclippedBoundsInRoot()
        val second = screen.onNode(hasText(label(R.string.turn_copy_markdown_source)) and hasClickAction()).getUnclippedBoundsInRoot()
        assertEquals(12.dp, first.left)
        assertEquals(44.dp, first.bottom - first.top)
        assertTrue(second.top - first.bottom <= 1.dp)
    }

    @Test fun narrowLargeTextFooterWrapsAndKeepsRevisionsAndUsageInteractive() {
        val first = answer.copy(timing = ReplyTiming(null, null, 1250))
        val last = answer.copy(text = "Last revision", timing = ReplyTiming(0, null, null))
        open(width = 224.dp, fontScale = 1.6f, initial = usageChat(first, last))
        val copy = screen.onNodeWithContentDescription(label(R.string.turn_copy_reply)).getUnclippedBoundsInRoot()
        val next = screen.onNodeWithContentDescription(label(R.string.turn_next))
        val usage = screen.onNode(hasText(label(R.string.turn_usage)) and hasClickAction())
        assertTrue(next.getUnclippedBoundsInRoot().top >= copy.bottom)
        assertTrue(usage.getUnclippedBoundsInRoot().top >= next.getUnclippedBoundsInRoot().bottom)
        assertTrue(usage.getUnclippedBoundsInRoot().right <= 224.dp - 20.dp)
        next.performClick()
        screen.onNodeWithText("Last revision").assertIsDisplayed()
        usage.performScrollTo().performClick()
        assertUsageRows(R.string.turn_usage_ttft_short to label(R.string.thread_not_recorded))
    }

    @Test fun deletingMiddleVersionKeepsContextAndForkCopiesOnlyTheSurvivingVisibleRevision() {
        val vm = open()
        more()
        tap(R.string.turn_set_start)
        screen.onNodeWithText(label(R.string.turn_start)).assertIsDisplayed()
        more()
        tap(R.string.turn_delete_version)
        screen.onNodeWithText(label(R.string.turn_confirm_one)).assertIsDisplayed()
        confirm(R.string.drawer_delete)
        screen.onNodeWithText("Last revision").assertIsDisplayed()
        screen.onNodeWithText("2/2").assertIsDisplayed()
        screen.onNodeWithText(label(R.string.turn_start)).assertIsDisplayed()
        val beforeFork = screen.runOnIdle { vm.state.value.current }
        more()
        screen.onNodeWithText(label(R.string.turn_delete_all)).assertIsNotEnabled()
        tap(R.string.turn_fork)
        screen.onNodeWithText("Last revision").assertIsDisplayed()
        screen.onNodeWithText("2/2").assertDoesNotExist()
        screen.runOnIdle {
            val branch = vm.state.value.current
            val source = vm.state.value.history.single { it.id == original.id }
            assertNotEquals(source.id, branch.id)
            assertEquals(listOf(question.text, "Last revision"), branch.messages.map { it.text })
            assertEquals(branch.messages.last().id, branch.contextStart)
            assertEquals(branch.messages.first().id, branch.messages.last().replyTo)
            assertEquals(beforeFork, source)
            vm.openConversation(original.id)
        }
        screen.onNodeWithText("2/2").assertIsDisplayed()
        screen.onNodeWithContentDescription(label(R.string.turn_previous)).performClick()
        screen.onNodeWithText("First revision").assertIsDisplayed()
        screen.onNodeWithText("1/2").assertIsDisplayed()
    }

    @Test fun deletingOtherVersionsThenAllVersionsOnlyAffectsTheChosenReplySlot() {
        val vm = open()
        more()
        tap(R.string.turn_delete_others)
        confirm(R.string.drawer_delete)
        screen.onNodeWithText(answer.text).assertIsDisplayed()
        screen.onNodeWithText("2/3").assertDoesNotExist()
        more()
        tap(R.string.turn_edit)
        screen.onNode(hasSetTextAction() and hasText(answer.text)).performTextReplacement("Edited in the bubble")
        confirm(R.string.settings_save)
        screen.onNodeWithText("2/2").assertIsDisplayed()
        screen.onNodeWithText("Edited in the bubble").assertIsDisplayed()
        more()
        tap(R.string.turn_delete_all)
        screen.onNodeWithText(label(R.string.turn_delete_reply_all)).assertIsDisplayed()
        confirm(R.string.drawer_delete)
        screen.onNodeWithText(question.text).assertIsDisplayed()
        screen.onNodeWithText("Edited in the bubble").assertDoesNotExist()
        screen.runOnIdle {
            assertEquals(listOf(question.id), vm.state.value.current.messages.map { it.id })
            assertTrue(vm.state.value.current.versions.isEmpty())
            assertNotNull(vm.state.value.history.find { it.id == recorded.id })
        }
    }

    @Test fun multiSelectCanRemoveOneDisplayedRevisionWithoutDeletingThePrompt() {
        val vm = open()
        more()
        tap(R.string.turn_selection)
        screen.onNode(hasText(question.text) and isToggleable()).performClick()
        val one = screen.activity.getString(R.string.turn_delete_selected, 1)
        screen.onNode(hasText(one) and hasClickAction()).performClick()
        confirm(R.string.drawer_delete)
        screen.runOnIdle {
            val chat = vm.state.value.current
            assertEquals(listOf(question.text, "Last revision"), chat.messages.map { it.text })
            assertEquals(1, chat.versions.getValue(answer.id).selected)
        }
    }

    @Test fun translatedRevisionCanCollapseAndClearWithoutChangingItsSourceOrOtherRevisions() {
        val vm = open()
        screen.onNodeWithContentDescription(label(R.string.turn_next)).performClick()
        val heading = screen.activity.getString(R.string.turn_translation_in, "English")
        screen.onNodeWithText("Saved translation").performScrollTo().assertIsDisplayed()
        screen.onNodeWithText(heading).performClick()
        screen.onNodeWithText("Saved translation").assertDoesNotExist()
        screen.onNodeWithText(heading).performClick()
        screen.onNodeWithText("Saved translation").assertIsDisplayed()
        more()
        tap(R.string.turn_translate)
        confirm(R.string.turn_translation_clear)
        screen.onNodeWithText("Saved translation").assertDoesNotExist()
        screen.onNodeWithText("Last revision").assertIsDisplayed()
        screen.runOnIdle {
            val chat = vm.state.value.current
            assertEquals(2, chat.versions.getValue(answer.id).others.size)
            assertNull(chat.messages.last().translation)
        }
    }

    @Test
    @OptIn(ExperimentalTestApi::class)
    @Config(shadows = [HeadlessMagnifier::class])
    fun selectCopyCopiesOnlyTheLongPressedWordAndCanThenCopyTheEntireReply() {
        open()
        more()
        tap(R.string.turn_select_copy)
        val body = screen.onNode(hasText(answer.text) and hasAnyAncestor(hasTestTag("turn-action-sheet")))
        val layouts = mutableListOf<TextLayoutResult>()
        body.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val word = layouts.single().getBoundingBox(answer.text.indexOf("revision") + 2).center
        body.performTouchInput { longClick(word) }
        body.performKeyInput { keyDown(Key.CtrlLeft); pressKey(Key.C); keyUp(Key.CtrlLeft) }
        val clipboard = screen.activity.getSystemService(ClipboardManager::class.java)
        screen.runOnIdle { assertEquals("revision", clipboard.primaryClip?.getItemAt(0)?.text?.toString()) }
        confirm(R.string.turn_copy_all)
        screen.runOnIdle { assertEquals(answer.text, clipboard.primaryClip!!.getItemAt(0).text.toString()) }
    }

    @Test fun sourceCopyAndWebPreviewUseOnlyTheChosenReply() {
        val vm = open()
        val source = "# Fixture heading\n\n<b>literal markup</b> [sample](https://example.invalid)\n"
        screen.runOnIdle { vm.editMessage(answer.id, source) }
        more()
        tap(R.string.turn_select_copy)
        screen.onNodeWithText(source).assertIsDisplayed()
        confirm(android.R.string.ok)
        more()
        tap(R.string.turn_copy_markdown_source)
        screen.runOnIdle {
            val clipboard = screen.activity.getSystemService(ClipboardManager::class.java)
            assertEquals(source, clipboard.primaryClip!!.getItemAt(0).text.toString())
        }
        more()
        tap(R.string.turn_web_preview)
        val dialog = hasAnyAncestor(isDialog())
        screen.onNode(dialog and hasText(label(R.string.turn_web_preview)) and !hasClickAction()).assertIsDisplayed()
        val loading = dialog and SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)
        screen.waitUntil("The selected reply's preview payload is rendered", 10_000) {
            screen.onAllNodes(loading, useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
        }
        screen.onNode(dialog and hasText(label(R.string.turn_web_unavailable))).assertDoesNotExist()
        val web = screen.runOnIdle {
            val window = requireNotNull(ShadowDialog.getLatestDialog()?.window)
            val view = window.decorView.allViews.filterIsInstance<WebView>().single()
            assertFalse(view.settings.javaScriptEnabled)
            assertFalse(view.settings.allowFileAccess)
            assertFalse(view.settings.allowContentAccess)
            assertTrue(view.settings.blockNetworkLoads)
            val loaded = shadowOf(view).lastLoadData
            assertEquals("text/html", loaded.mimeType)
            val html = Base64.decode(loaded.data, Base64.DEFAULT).decodeToString()
            assertTrue(html.contains("<h1>Fixture heading</h1>"))
            assertTrue(html.contains("&lt;b&gt;literal markup&lt;/b&gt;"))
            assertFalse(html.contains("example.invalid"))
            assertFalse(html.contains(question.text))
            view
        }
        confirm(android.R.string.ok)
        screen.runOnIdle { assertTrue(shadowOf(web).wasDestroyCalled()) }
    }

    @Test fun totalOnlyHistoryOpensWithUnknownDetailsWhileEmptyRevisionsStayEmpty() {
        val legacy = answer.copy(totalTokens = 99_999)
        val modern = answer.copy(text = "Structured total", usage = TokenUsage(totalTokens = 100_000))
        val zero = answer.copy(text = "Zero total", usage = TokenUsage(totalTokens = 0), timing = ReplyTiming(null, null, null))
        val empty = answer.copy(text = "No statistics", usage = TokenUsage(), timing = ReplyTiming(null, null, null))
        val detailed = answer.copy(text = "Measured cache", usage = TokenUsage(totalTokens = 123_456, cachedInputTokens = 0))
        open(initial = usageChat(modern, zero, detailed, empty, legacy))
        val next = screen.onNodeWithContentDescription(label(R.string.turn_next))
        for (text in listOf("100.00k tokens", "0 tokens", "123.46k tokens")) {
            screen.onNodeWithText(text).assertIsDisplayed().assertHasClickAction()
            next.performClick()
        }
        screen.onNodeWithText(empty.text).assertIsDisplayed()
        screen.onNodeWithText(label(R.string.turn_usage)).assertDoesNotExist()
        screen.onNodeWithText("0 tokens").assertDoesNotExist()
        next.performClick()
        screen.onNodeWithText("99999 tokens").assertHasClickAction().performClick()
        val missing = label(R.string.thread_not_recorded)
        assertUsageRows(R.string.thread_context to missing, R.string.turn_usage_ttft_short to missing)
        assertUsageLegend()
        assertIncompleteUsage()
    }

    @Test fun partialUsageShowsMeasuredZerosAndOmitsAnUnmeasurableRate() {
        val reply = answer.copy(usage = TokenUsage(outputTokens = 0), timing = ReplyTiming(0, null, 0))
        open(initial = usageChat(reply))
        confirm(R.string.turn_usage)
        val missing = label(R.string.thread_not_recorded)
        assertUsageRows(R.string.thread_context to missing, R.string.turn_tps to missing,
            R.string.turn_usage_ttft_short to missing, R.string.turn_elapsed to "0.0s")
        assertUsageLegend()
        assertIncompleteUsage()
    }

    @Test fun zeroInputLeavesOneMeasuredOutputSegmentWithoutAWindowPercentage() {
        open(initial = usageChat(answer.copy(usage = TokenUsage(inputTokens = 0, cachedInputTokens = 0, outputTokens = 12))))
        screen.onNodeWithTag("turn-usage-button").performClick()
        assertUsageRows(R.string.thread_context to "12")
        assertUsageLegend(R.string.turn_output to "12")
        val pixels = usageBarPixels()
        assertTrue("Output fills the bar when it is the only measured category",
            (1 until pixels.lastIndex).all { pixels[it] == pixels[pixels.size / 2] })
    }

    // Pin the rendered dark conversation primary and surfaceContainerHighest independently of the renderer.
    private val cachedUsageInk = 0xFF9FCDF4.toInt()
    private val remainingUsageTrack = 0xFF333840.toInt()

    @Test fun zeroUsageWithAKnownWindowHasOnlyAnEmptyTrack() {
        open(initial = usageChat(answer.copy(parameters = mapOf("context_window_tokens" to "200"),
            usage = TokenUsage(inputTokens = 0, cachedInputTokens = 0, outputTokens = 0))))
        setStyle(MessageStyle(tone = MessageTone.Dark))
        openUsageAtItsAnchor()
        assertUsageRows(R.string.thread_context to "0 / 200 · 0%")
        assertUsageLegend()
        val pixels = usageBarPixels()
        assertTrue("A zero receipt paints the neutral window only",
            (1 until pixels.lastIndex).all { pixels[it] == remainingUsageTrack })
    }

    @Test fun aKnownContextWindowCannotSubstituteForMissingCacheUsage() {
        open(initial = usageChat(answer.copy(parameters = mapOf("context_window_tokens" to "200"),
            usage = TokenUsage(inputTokens = 80, outputTokens = 20))))
        screen.onNodeWithTag("turn-usage-button").performClick()
        assertUsageRows(R.string.thread_context to "100 / 200 · 50%")
        assertUsageLegend(R.string.turn_output to "20")
        assertIncompleteUsage()
    }

    private fun assertIncompleteUsage() {
        screen.onNodeWithTag("usage-context-bar", useUnmergedTree = true).assertDoesNotExist()
        screen.onNode(hasAnyAncestor(hasTestTag("turn-usage-panel")) and
            hasText(label(R.string.turn_usage_breakdown_incomplete))).assertIsDisplayed()
    }

    private fun usageBarPixels(): IntArray {
        val bars = screen.onAllNodesWithTag("usage-context-bar", useUnmergedTree = true)
        val bounds = bars.assertCountEquals(1)[0].assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        return screen.runOnIdle {
            val image = WindowInspector.getGlobalWindowViews().last().drawToBitmap()
            try {
                IntArray(bounds.width.roundToInt()) { x -> image.getPixel(bounds.left.roundToInt() + x, bounds.center.y.toInt()) }
            } finally { image.recycle() }
        }
    }

    @Test fun noCacheHitsPaintOneUnbrokenMissSegment() = checkCacheTrackPixels(hits = 0)
    @Test fun allCacheHitsPaintOneUnbrokenHitSegment() = checkCacheTrackPixels(hits = 64)
    @Test fun oneCacheHitHasAVisibleMarkerAndAnExactLegendCount() = checkCacheTrackPixels(hits = 1)
    @Test fun aSubpixelShareStillHasOneVisibleMarkerAndOneGap() = checkCacheTrackPixels(hits = 1, total = 1_000_000)

    private fun checkCacheTrackPixels(hits: Int, total: Int = 64) {
        open(initial = usageChat(answer.copy(usage = TokenUsage(inputTokens = total.toLong(),
            cachedInputTokens = hits.toLong(), outputTokens = 0))))
        setStyle(MessageStyle(tone = MessageTone.Dark))
        screen.onNodeWithTag("turn-usage-button").performClick()
        val numbers = java.text.NumberFormat.getIntegerInstance(screen.activity.resources.configuration.locales[0])
        assertUsageRows(R.string.thread_context to numbers.format(total))
        val entries = buildList {
            if (hits > 0) add(R.string.turn_usage_cached_short to numbers.format(hits))
            if (total > hits) add(R.string.turn_input to numbers.format(total - hits))
        }
        assertUsageLegend(*entries.toTypedArray())
        val row = usageBarPixels()
        val hitColor = cachedUsageInk
        if (hits == 1) {
            val firstMiss = row.indexOf(row[row.size / 2])
            val lastHit = row.lastIndexOf(hitColor)
            assertEquals("Small positive categories retain an 8dp marker", 8 * screen.density.density,
                row.count { it == hitColor }.toFloat(), 2f)
            assertEquals("There is a single 2dp gap", 2 * screen.density.density, (firstMiss - lastHit - 1).toFloat(), 2f)
            assertTrue("Uncached input occupies the rest of the bar",
                (firstMiss until row.lastIndex).all { row[it] == row[row.size / 2] })
        } else {
            val fill = row[row.size / 2]
            assertEquals(hits == total, fill == hitColor)
            assertTrue((1 until row.lastIndex).all { row[it] == fill })
        }
    }

    @Test fun zeroOutputOverPositiveElapsedTimeShowsAZeroRate() {
        val reply = answer.copy(usage = TokenUsage(outputTokens = 0), timing = ReplyTiming(null, null, 1005))
        open(initial = usageChat(reply))
        confirm(R.string.turn_usage)
        assertUsageRows(R.string.turn_tps to "0.0 tok/s", R.string.turn_elapsed to "1.0s")
        assertUsageLegend()
    }

    @Test fun englishUsageBriefShowsMeasuredPartitionsAndScope() = checkUsageBrief("Usage", twoRequests = false)

    @Test @Config(qualifiers = "zh-rCN-h915dp")
    fun chineseUsageBriefShowsMeasuredPartitionsAndScope() = checkUsageBrief("用量", twoRequests = true)

    private fun checkUsageBrief(title: String, twoRequests: Boolean) {
        val rounds = buildList {
            if (twoRequests) add(RequestTimeline(1, startedMs = 500, toolMs = listOf(550), endedMs = 750))
            add(RequestTimeline(if (twoRequests) 2 else 1, startedMs = 1000, firstBodyMs = 1200, endedMs = 1750))
        }
        val reply = answer.copy(parameters = mapOf("context_window_tokens" to "1024"),
            usage = TokenUsage(inputTokens = 176, cachedInputTokens = 32, outputTokens = 48, totalTokens = 224),
            requestTimeline = rounds)
        open(initial = usageChat(reply))
        setStyle(MessageStyle(tone = MessageTone.Dark))
        screen.onNodeWithText("224 tokens").assertHasClickAction()
        openUsageAtItsAnchor()
        assertEquals(title, label(R.string.turn_usage_popup_title))
        assertUsageRows(R.string.thread_context to "224 / 1.0K · 22%", R.string.turn_tps to "64.0 tok/s",
            R.string.turn_elapsed to "0.8s", R.string.turn_usage_ttft_short to label(R.string.thread_not_recorded))
        val steps = screen.onNode(hasAnyAncestor(hasTestTag("turn-usage-panel")) and hasText(label(R.string.turn_usage_request_steps)))
        if (twoRequests) steps.assertTextEquals(label(R.string.turn_usage_request_steps), "2") else steps.assertDoesNotExist()
        assertUsageLegend(R.string.turn_usage_cached_short to "32", R.string.turn_input to "144", R.string.turn_output to "48")
        val row = usageBarPixels()
        val gap = 2 * screen.density.density
        val paint = row.size - 3 * gap
        val marker = 8 * screen.density.density
        val cached = maxOf(marker, paint * 32 / 1024)
        val input = maxOf(marker, paint * 144 / 1024)
        val output = maxOf(marker, paint * 48 / 1024)
        val widths = listOf(cached, input, output, paint - cached - input - output)
        var left = 0f
        val fills = widths.map { width ->
            val color = row[(left + width / 2).toInt()]
            assertEquals("Segment start", left, row.indexOf(color).toFloat(), 2f)
            assertEquals("Segment end", left + width, row.lastIndexOf(color) + 1f, 2f)
            left += width + gap
            color
        }
        assertEquals(4, fills.distinct().size)
        assertEquals(cachedUsageInk, fills.first())
        assertEquals(remainingUsageTrack, fills.last())
        val legendBounds = listOf("cached", "input", "output").map {
            screen.onNodeWithTag("usage-legend-$it").fetchSemanticsNode().boundsInRoot
        }
        val swatches = screen.runOnIdle {
            val image = WindowInspector.getGlobalWindowViews().last().drawToBitmap()
            try {
                legendBounds.map { box -> image.getPixel((box.left + 3 * screen.density.density).toInt(), box.center.y.toInt()) }
            } finally { image.recycle() }
        }
        assertEquals("Each legend marker identifies its matching segment", fills.take(3), swatches)
        for (tag in listOf("usage-input-bar", "usage-window-bar", "usage-output-bar"))
            screen.onNodeWithTag(tag, useUnmergedTree = true).assertDoesNotExist()
    }

    @Test @Config(qualifiers = "en-rUS-w260dp-h915dp-xhdpi")
    fun narrowLargeTextUsageLegendWrapsAndKeepsEachExactCount() {
        val reply = answer.copy(usage = TokenUsage(inputTokens = 123_456, cachedInputTokens = 100_000,
            outputTokens = 150_000, totalTokens = 273_456))
        open(width = 224.dp, fontScale = 1.8f, initial = usageChat(reply))
        openUsageAtItsAnchor()
        assertUsageRows(R.string.thread_context to "273,456")
        val entries = listOf(R.string.turn_usage_cached_short to "100,000", R.string.turn_input to "23,456",
            R.string.turn_output to "150,000")
        assertUsageLegend(*entries.toTypedArray())
        val inside = hasAnyAncestor(hasTestTag("usage-context-legend"))
        val boxes = entries.map { (labelId, count) ->
            val text = screen.onNode(inside and hasText(count), useUnmergedTree = true)
            val item = screen.onNode(inside and hasText(label(labelId))).getUnclippedBoundsInRoot()
            val result = layoutOf(text)
            val last = result.getBoundingBox(count.lastIndex)
            val measured = "$count in $item, text=${result.size}, lines=${result.lineCount}, " +
                "overflowWidth=${result.didOverflowWidth}, overflowHeight=${result.didOverflowHeight}, last=$last"
            assertFalse(measured, result.hasVisualOverflow)
            assertEquals(measured, 1, result.lineCount)
            assertTrue(measured, last.right <= result.size.width && last.bottom <= result.size.height)
            item
        }
        assertTrue("Legend items wrap inside the popup", boxes.last().top >= boxes.first().bottom)
    }

    @OptIn(ExperimentalComposeUiApi::class, ExperimentalTestApi::class)
    @Test @Config(qualifiers = "en-rUS-w407dp-h915dp-xxhdpi")
    fun stepTouchesKeepCardPixelsWhileFocusAndOtherButtonsStillGiveFeedback() {
        val reply = answer.copy(thought = "Review the checklist",
            toolCalls = listOf(ReplyToolCall("file_search", ToolCallState.Completed, answer.text.length, result = "One public match.")))
        open(initial = usageChat(reply))
        screen.onNodeWithText("Show 1 more step").performClick()
        fun button(text: String) = screen.onNode(hasText(text) and hasClickAction())
        val thought = screen.onNodeWithTag("step-thought-header:0").assertHasClickAction()
            .assert(hasText(label(R.string.turn_thinking)) and hasText(reply.thought))
        val detail = thoughtDetailText(0, reply.thought)
        val tool = button("file_search")
        val summary = button("One public match.")
        // A software window capture can omit the RenderThread ripple even when the drawable is active.
        fun nativeRipplePressed() = screen.runOnIdle {
            screen.activity.window.decorView.allViews.any {
                val ripple = it.background as? RippleDrawable
                ripple != null && android.R.attr.state_pressed in ripple.state
            }
        }
        fun press(node: SemanticsNodeInteraction, tag: String, release: Boolean = true) {
            val resting = snapshot(tag)
            node.assertHasClickAction().performTouchInput { down(center) }
            screen.mainClock.advanceTimeBy(240)
            val held = snapshot(tag)
            val ripple = nativeRipplePressed()
            node.performTouchInput { if (release) up() else cancel() }
            assertFalse("Touch started a ripple on $tag", ripple)
            assertTrue("Touch changed the $tag pixels", resting.sameAs(held))
        }

        for (tone in MessageTone.entries) {
            setStyle(MessageStyle(tone = tone))
            summary.assertDoesNotExist()
            press(thought, "message-thought")
            detail.assertIsDisplayed()
            press(thought, "message-thought", release = false)
            detail.assertIsDisplayed()
            press(tool, "message-tool-chain")
            screen.onNodeWithTag("turn-action-sheet").assertIsDisplayed()
            screen.onNodeWithContentDescription(label(R.string.turn_close_details)).performClick()
            press(toolDetailToggle(-1), "message-tool-chain")
            press(summary, "message-tool-chain")
            screen.onNodeWithTag("turn-action-sheet").assertIsDisplayed()
            screen.onNodeWithContentDescription(label(R.string.turn_close_details)).performClick()
            summary.assertIsDisplayed()
            press(toolDetailToggle(-1), "message-tool-chain")
            summary.assertDoesNotExist()
            press(thought, "message-thought")
            detail.assertDoesNotExist()
            thought.assert(hasText(reply.thought))
        }

        val copy = screen.onNodeWithContentDescription(label(R.string.turn_copy_reply))
        copy.performTouchInput { down(center) }
        screen.mainClock.advanceTimeBy(240)
        val copyRipple = nativeRipplePressed()
        copy.performTouchInput { cancel() }
        assertTrue("The ordinary reply button must still show its press", copyRipple)

        val resting = snapshot("message-thought")
        screen.runOnIdle { assertTrue(inputMode.requestInputMode(InputMode.Keyboard)) }
        screen.runOnIdle { assertEquals(InputMode.Keyboard, inputMode.inputMode) }
        thought.performSemanticsAction(SemanticsActions.RequestFocus)
        thought.assertIsFocused()
        screen.mainClock.advanceTimeBy(200)
        assertFalse("Keyboard focus must remain visible", resting.sameAs(snapshot("message-thought")))
        thought.performKeyInput { pressKey(Key.Enter) }
        detail.assertIsDisplayed()
        tool.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        tool.performKeyInput { pressKey(Key.Enter) }
        screen.onNodeWithTag("turn-action-sheet").assertIsDisplayed()
        screen.onNodeWithContentDescription(label(R.string.turn_close_details)).performClick()
        toolDetailToggle(-1).performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        toolDetailToggle(-1).performKeyInput { pressKey(Key.Enter) }
        summary.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        summary.performKeyInput { pressKey(Key.Enter) }
        screen.onNodeWithTag("turn-action-sheet").assertIsDisplayed()
    }

    @Test @Config(qualifiers = "en-rUS-w407dp-h915dp-xxhdpi")
    fun expandedStepsKeepTheirInsetsConnectorAndRecordedToolDetails() {
        val thought = "Check the inventory\nbefore handoff."
        val first = "inventory_lookup"
        val last = "catalog_lookup"
        val reply = answer.copy(text = "Done", thought = thought, toolCalls = listOf(
            ReplyToolCall(first, ToolCallState.Completed, 0, arguments = "{}", result = "Found a lamp."),
            ReplyToolCall(last, ToolCallState.Completed, 0, result = "Second result.")))
        val conversation = Conversation(messages = listOf(reply))
        val vm = open(initial = conversation)
        val saved = screen.runOnIdle { vm.state.value.current }
        setStyle(MessageStyle(tone = MessageTone.Dark))
        fun header(text: String) = screen.onNode(hasText(text) and hasClickAction())
        fun rect(text: String) = screen.onNodeWithText(text, useUnmergedTree = true).fetchSemanticsNode().boundsInWindow
        val card = screen.onNodeWithTag("message-thought")
        val title = label(R.string.turn_thinking)
        val position = label(R.string.turn_tool_before_body)
        val density = screen.density.density
        screen.onNodeWithText("Show 3 more steps").performClick()
        val original = card.fetchSemanticsNode().boundsInWindow
        assertReplyCardEdges()
        fun checkBody(tag: String, headerText: String, bodyText: String, next: String?) {
            val headerBox = header(headerText).fetchSemanticsNode().boundsInWindow
            val body = rect(bodyText)
            val bounds = card.fetchSemanticsNode().boundsInWindow
            val detail = hasTestTag("step-inline-detail:$tag")
            val section = screen.onNode(detail, useUnmergedTree = true).fetchSemanticsNode().boundsInWindow
            val divider = screen.onNode(hasTestTag("step-detail-divider") and hasAnyAncestor(detail),
                useUnmergedTree = true).fetchSemanticsNode().boundsInWindow
            assertEquals(headerBox.bottom, section.top, 1f)
            assertEquals(4 * density, divider.top - section.top, 1f)
            assertEquals(rect(headerText).left, divider.left, 1f)
            assertEquals(32 * density, divider.left - bounds.left, 1f)
            assertEquals(divider.left, body.left, 1f)
            assertTrue("Detail content starts below the divider", body.top >= divider.bottom + 6 * density - 1)
            val bottom = if (next != null) header(next).fetchSemanticsNode().boundsInWindow.top else bounds.bottom - 4 * density
            assertEquals(section.bottom, bottom, 1f)
            assertEquals(8 * density, section.bottom - body.bottom, 1f)
            val bitmap = snapshot("message-thought")
            val x = (12 * density).roundToInt()
            val fill = parseColor("#000000")
            try {
                for (y in section.top.roundToInt() until section.bottom.roundToInt()) {
                    val row = y - bounds.top.roundToInt()
                    assertTrue("The left rail crosses the expanded detail at row $row",
                        (x - 1..x + 1).all { bitmap.getPixel(it, row) == fill })
                }
                assertNotEquals("The divider is painted inside the detail column", fill,
                    bitmap.getPixel((divider.center.x - bounds.left).toInt(), (divider.center.y - bounds.top).toInt()))
            } finally { bitmap.recycle() }
        }
        screen.onNodeWithText(thought).assertDoesNotExist()
        screen.onNodeWithText("Found a lamp.").assertDoesNotExist()
        screen.onNodeWithText("Second result.").assertDoesNotExist()
        header(title).performClick()
        assertReplyCardEdges()
        checkBody("thought:0", title, thought, first)
        assertEquals(12f, textLayout(thought).layoutInput.style.fontSize.value)
        toolDetailToggle(-1).performClick()
        checkBody("tool:-1", first, "Found a lamp.", last)
        assertEquals(12f, textLayout("Found a lamp.").layoutInput.style.fontSize.value)
        header(first).performClick()
        val sheet = hasAnyAncestor(hasTestTag("turn-action-sheet"))
        screen.onNode(sheet and hasText(first), useUnmergedTree = true).assertIsDisplayed()
        screen.onNode(sheet and hasText(label(R.string.turn_tool_done)), useUnmergedTree = true).assertIsDisplayed()
        screen.onNode(sheet and hasText(position), useUnmergedTree = true).assertIsDisplayed()
        screen.onNode(sheet and hasText("{}"), useUnmergedTree = true).assertIsDisplayed()
        screen.onNode(sheet and hasText("Found a lamp."), useUnmergedTree = true).assertIsDisplayed()
        screen.onNodeWithContentDescription("Close details").performClick()
        toolDetailToggle(-1).performClick()
        screen.onNodeWithText("Found a lamp.").assertDoesNotExist()
        header(title).performClick()
        screen.onNodeWithText(thought).assertDoesNotExist()
        toolDetailToggle(-2).performClick()
        checkBody("tool:-2", last, "Second result.", null)
        header(last).performClick()
        screen.onNode(sheet and hasText("Second result."), useUnmergedTree = true).assertIsDisplayed()
        screen.onNodeWithContentDescription("Close details").performClick()
        toolDetailToggle(-2).performClick()
        screen.onNodeWithText("Second result.").assertDoesNotExist()
        assertEquals(original, card.fetchSemanticsNode().boundsInWindow)
        screen.runOnIdle { assertEquals(saved, vm.state.value.current) }
    }

    @Test @Config(qualifiers = "zh-rCN-w393dp-h842dp-night-xhdpi")
    fun chineseStepTimersSeparateMeasuredSecondsFromMissingObservations() {
        val body = "完成。"
        val firstThought = "准备。"
        val thought = firstThought + "复核。"
        val tools = listOf("list_dir", "read_file", "get_time_info", "web_search")
        val reply = answer.copy(text = body, thought = thought, toolCalls = tools.mapIndexed { slot, name ->
            ReplyToolCall(name, ToolCallState.Completed, bodyOffset = 0, slot = slot)
        }, replySteps = listOf(
            ReplyStep.Thought(0, 0, 0, firstThought.length, observedMs = 0L),
            ReplyStep.Tool(0, 750L), ReplyStep.Tool(1, 1250L), ReplyStep.Tool(2, 2000L), ReplyStep.Tool(3),
            ReplyStep.Thought(1, body.length, firstThought.length, thought.length)
        ))
        open(initial = Conversation(messages = listOf(reply)))
        screen.onNodeWithText("显示 5 个步骤").performScrollTo().performClick()
        val turn = hasAnyAncestor(hasTestTag("message-turn-" + reply.id))
        val bars = screen.onAllNodes(turn and hasTestTag("step-duration-bar"), useUnmergedTree = true)
        bars.assertCountEquals(4)
        fun barColors(index: Int, vararg at: Float): List<Int> {
            val bounds = bars[index].performScrollTo().fetchSemanticsNode().boundsInWindow
            return screen.runOnIdle {
                val frame = screen.activity.window.decorView.drawToBitmap()
                try { at.map { frame.getPixel((bounds.left + bounds.width * it).roundToInt(), bounds.center.y.roundToInt()) } }
                finally { frame.recycle() }
            }
        }
        // The four measured steps occupy 0, 750, 1250 and 2000 ms of the same 4000 ms scale.
        val zeroTrack = barColors(0, .05f, .50f, .95f)
        assertEquals("Measured zero has no filled interval", 1, zeroTrack.distinct().size)
        val (ink, track) = barColors(1, .18f, .20f)
        assertEquals("Tool and thought share the same inactive track", zeroTrack.first(), track)
        assertNotEquals(track, ink)
        assertEquals(listOf(track, ink, ink, track), barColors(2, .18f, .20f, .49f, .51f))
        assertEquals(listOf(track, ink, ink), barColors(3, .49f, .51f, .95f))
        screen.onAllNodes(turn and (hasTestTag("step-thought-indeterminate") or hasTestTag("step-tool-indeterminate")),
            useUnmergedTree = true).assertCountEquals(0)
        fun row(name: String) = screen.onNode(turn and hasText(name) and hasClickAction())
        for ((slot, seconds) in listOf("0.8s", "1.3s", "2.0s").withIndex()) {
            row(tools[slot]).assertTextEquals(tools[slot])
            val time = hasAnyAncestor(hasTestTag("step-tool-time:$slot"))
            screen.onNode(turn and time and hasText(seconds), useUnmergedTree = true).assertExists()
        }
        row("web_search").assertTextEquals("web_search", label(R.string.turn_tool_done))
        screen.onNode(turn and hasTestTag("step-tool-time:3"), useUnmergedTree = true).assertDoesNotExist()
        val title = label(R.string.turn_thinking)
        val first = screen.onNode(turn and hasTestTag("step-thought-header:0") and hasClickAction())
        val last = screen.onNode(turn and hasTestTag("step-thought-header:1") and hasClickAction())
        val measuredTime = hasAnyAncestor(hasTestTag("step-thought-time:0"))
        first.assertTextEquals(title, "准备")
        last.assertTextEquals(title, "复核")
        screen.onNode(measuredTime and hasText("0.0s"), useUnmergedTree = true).assertExists()
        screen.onNode(turn and hasTestTag("step-thought-time:1"), useUnmergedTree = true).assertDoesNotExist()
        first.performScrollTo().performClick()
        thoughtDetailText(0, firstThought).assertIsDisplayed()
        first.assertTextEquals(title, "准备")
        screen.onNode(measuredTime and hasText("0.0s"), useUnmergedTree = true).assertExists()
    }

    @Test @Config(qualifiers = "zh-rCN-w393dp-h842dp-night-xhdpi")
    fun chineseShellCardsShowLiteralExitOnlyWhenTheCodeWasRecorded() {
        val outputs = listOf("""{"exitCode":2}""", """{"stdout":"仅有标准输出"}""", """{"exitCode":0}""")
        val reply = answer.copy(text = "样例已完成。", toolCalls = outputs.mapIndexed { slot, result ->
            ReplyToolCall("shell", ToolCallState.Completed, bodyOffset = 0, result = result, slot = slot)
        })
        open(initial = Conversation(messages = listOf(reply)))
        val chain = hasAnyAncestor(hasTestTag("message-tool-chain"))
        fun exitLabels() = screen.onAllNodes(chain and hasText("exit ", substring = true), useUnmergedTree = true)
        exitLabels().assertCountEquals(0)
        screen.onNodeWithText("显示 3 个步骤").performClick()
        screen.onNode(chain and hasText("仅有标准输出")).assertDoesNotExist()
        toolDetailToggle(1).performClick()
        screen.onNode(chain and hasText("仅有标准输出")).assertIsDisplayed()
        screen.onNode(chain and hasText("exit 0")).assertIsDisplayed()
        exitLabels().assertCountEquals(2)
        screen.onNode(chain and hasText("exit 2")).assertIsDisplayed()
        screen.onNode(chain and hasText("退出码", substring = true), useUnmergedTree = true).assertDoesNotExist()
    }

    @Test @Config(qualifiers = "en-rUS-w320dp-h915dp-xxhdpi")
    fun narrowToolSummaryOpensTheFullSelectableRecord() {
        val body = "Follow up."
        val name = "inventory_lookup_" + "checkpoint_".repeat(8)
        val summary = "A complete, selectable result for the inventory team. ".repeat(3).trimEnd()
        val reply = answer.copy(text = body, toolCalls = listOf(ReplyToolCall(name, ToolCallState.Completed, body.length, result = summary)))
        open(width = 174.dp, fontScale = 1.8f, initial = Conversation(messages = listOf(reply)))
        assertReplyCardEdges("message-tool-chain")
        screen.onNodeWithText(summary).assertDoesNotExist()
        val toggle = toolDetailToggle(-1).performScrollTo().assertHasClickAction()
        val hit = toggle.fetchSemanticsNode().boundsInWindow
        assertTrue("The disclosure must have a physical tap target at large font scale: $hit", hit.width > 0 && hit.height > 0)
        toggle.performTouchInput { click(center) }
        screen.onNodeWithTag("turn-action-sheet").assertDoesNotExist()
        toggle.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, label(R.string.turn_expanded)))
        val detail = hasAnyAncestor(hasTestTag("step-inline-detail:tool:-1"))
        val preview = screen.onNode(detail and hasText(summary), useUnmergedTree = true).performScrollTo().assertIsDisplayed()
        val inline = layoutOf(preview)
        assertEquals(4, inline.lineCount)
        assertTrue(inline.isLineEllipsized(3))
        screen.onNode(hasText(summary) and hasClickAction()).performClick()
        val sheet = hasAnyAncestor(hasTestTag("turn-action-sheet"))
        for (value in listOf(name, summary)) {
            val node = screen.onNode(sheet and hasText(value), useUnmergedTree = true)
            node.performScrollTo().assertIsDisplayed()
            assertFalse(layoutOf(node).hasVisualOverflow)
        }
        screen.onNodeWithContentDescription("Close details").performClick()
        screen.onNodeWithText(summary).assertIsDisplayed()
    }

    @Test fun expandingAThoughtAndTwoToolStepsPreservesTheirOrderAroundVisibleText() {
        val reply = answer.copy(text = "🙂Done", thought = "Review both entries", tool = "Chosen offline option",
            toolCalls = listOf(ReplyToolCall("catalog_lookup", ToolCallState.Requested, 0),
                ReplyToolCall("file_search", ToolCallState.Completed, 2),
                ReplyToolCall("archived_lookup", ToolCallState.Incomplete)))
        val fixture = Conversation(title = "Ordered steps", messages = listOf(question, reply), modelRoutes = emptyMap())
        val vm = open(initial = fixture)
        screen.onNodeWithText("Show 2 more steps").performClick()
        screen.onNodeWithText("Show 1 more step").performClick()
        screen.onNodeWithText("Chosen offline option").assertIsDisplayed()
            .assert(!hasAnyAncestor(hasTestTag("message-thought") or hasTestTag("message-tool-chain")))
        val thought = screen.onNodeWithTag("step-thought-header:0")
            .assert(hasText(label(R.string.turn_thinking)) and hasText(reply.thought)).assertHasClickAction()
        val detail = thoughtDetailText(0, reply.thought)
        detail.assertDoesNotExist()
        thought.performClick()
        detail.assertIsDisplayed()
        val search = screen.onNodeWithText("file_search")
        search.performClick()
        val recordedOffset = screen.activity.getString(R.string.turn_tool_position, 1)
        screen.onNodeWithText(recordedOffset).assertIsDisplayed()
        screen.onNodeWithContentDescription(label(R.string.turn_close_details)).performClick()
        val topToBottom = listOf(detail.getUnclippedBoundsInRoot()) + listOf(
            "catalog_lookup", "🙂", "file_search", "Done", label(R.string.turn_tool_position_unknown), "archived_lookup"
        ).map { screen.onNodeWithText(it).getUnclippedBoundsInRoot() }
        topToBottom.zipWithNext().forEach { (previous, next) -> assertTrue(previous.bottom <= next.top) }
        thought.performClick()
        detail.assertDoesNotExist()
        thought.assert(hasText(reply.thought))
        screen.onNodeWithText("archived_lookup").performClick()
        val sheet = hasAnyAncestor(hasTestTag("turn-action-sheet"))
        screen.onNode(sheet and hasText(label(R.string.turn_tool_incomplete)), useUnmergedTree = true).assertIsDisplayed()
        for (absent in listOf(R.string.turn_tool_arguments, R.string.turn_tool_result, R.string.turn_tool_offset_label))
            screen.onNode(sheet and hasText(label(absent)), useUnmergedTree = true).assertDoesNotExist()
        screen.onNodeWithContentDescription(label(R.string.turn_close_details)).performClick()
        screen.runOnIdle { assertEquals(fixture, vm.state.value.current) }
    }

    @Test fun toolBeforeTextKeepsMeasuredOutputAndOmitsUnattributedRates() {
        val vm = open()
        screen.runOnIdle { vm.openConversation(recorded.id) }
        screen.onNodeWithText("Show 2 more steps").performClick()
        screen.onNodeWithText("catalog_lookup").assertIsDisplayed()
        screen.onNodeWithText(label(R.string.turn_tool_requested)).assertIsDisplayed()
        val tool = screen.onNodeWithText("catalog_lookup")
        val body = screen.onNodeWithText("Answer")
        assertTrue(tool.getUnclippedBoundsInRoot().bottom <= body.getUnclippedBoundsInRoot().top)
        tool.performClick()
        screen.onNodeWithText(label(R.string.turn_tool_before_body)).assertIsDisplayed()
        screen.onNodeWithContentDescription(label(R.string.turn_close_details)).performClick()
        screen.onNodeWithText(label(R.string.turn_tool_before_body)).assertDoesNotExist()
        screen.onNodeWithText("30 tokens").performClick()
        assertUsageRows(R.string.thread_context to "30", R.string.turn_usage_ttft_short to label(R.string.thread_not_recorded),
            R.string.turn_elapsed to "0.2s", R.string.turn_tps to label(R.string.thread_not_recorded))
        assertUsageLegend(R.string.turn_input to "20", R.string.turn_output to "10")
    }

    @Test @Config(qualifiers = "en-rUS-w407dp-h915dp-xxhdpi")
    fun standaloneThinkingCardFillsReplyWhileReversingOrSnappingWithSystemMotion() {
        val reply = answer.copy(thought = "Short thought.")
        open(initial = Conversation(messages = listOf(reply)))
        setStyle(MessageStyle())
        screen.onNodeWithText("Show 1 more step").performClick()
        val card = screen.onNodeWithTag("message-thought")
        val header = screen.onNode(hasText(label(R.string.turn_thinking)) and hasClickAction())
        fun height() = card.getUnclippedBoundsInRoot().let { (it.bottom - it.top).value }
        val clock = screen.mainClock
        fun toggle() {
            header.performSemanticsAction(SemanticsActions.OnClick)
            clock.advanceTimeByFrame()
            screen.waitForIdle() // Android measures the new content before the first size animation frame.
        }
        fun systemScale(scale: Float) = org.robolectric.util.ReflectionHelpers.callStaticMethod<Any?>(
            android.animation.ValueAnimator::class.java, "setDurationScale",
            org.robolectric.util.ReflectionHelpers.ClassParameter.from(Float::class.javaPrimitiveType, scale))
        val oldScale = android.animation.ValueAnimator.getDurationScale()
        val closed = height()
        assertReplyCardEdges()
        clock.autoAdvance = false
        try {
            systemScale(1f)
            toggle()
            clock.advanceTimeBy(112)
            val during = height()
            assertReplyCardEdges()
            clock.advanceTimeBy(320)
            val expanded = height()
            assertTrue("closed=$closed during=$during expanded=$expanded", during > closed && during < expanded)
            assertReplyCardEdges()
            toggle()
            clock.advanceTimeBy(96)
            assertTrue(height() in (closed + 1f)..(expanded - 1f))
            toggle()
            clock.advanceTimeBy(360)
            assertEquals(expanded, height(), .5f)
            systemScale(0f)
            toggle()
            clock.advanceTimeByFrame()
            assertEquals(closed, height(), .5f)
            assertReplyCardEdges()
            toggle()
            clock.advanceTimeByFrame()
            assertEquals(expanded, height(), .5f)
        } finally {
            systemScale(oldScale)
            clock.autoAdvance = true
        }
    }

    @Test fun imageConversationInheritsTheBodyAndHeadingSizesAtLargeFontScale() {
        val reply = answer.copy(text = "### Caption\n\nA landscape.")
        open(fontScale = 1.5f, initial = Conversation(mode = Mode.Image, messages = listOf(question, reply)))
        for ((id, text) in listOf(question.id to question.text, reply.id to "Caption", reply.id to "A landscape.")) {
            screen.onNodeWithTag("message-timeline").performScrollToKey(id)
            val input = textLayout(text).layoutInput
            assertEquals(text, 15.sp, input.style.fontSize)
            assertEquals(text, 24.sp, input.style.lineHeight)
            assertEquals(text, 1.5f, input.density.fontScale, .01f)
        }
    }

    @Test @Config(qualifiers = "en-rUS-w407dp-h915dp-xxhdpi")
    fun largeTextChatKeepsSixHeadingLevelsAndTheRecordedSheetScale() {
        val headings = (1..6).map { "Heading $it" }
        val body = headings.mapIndexed { i, name -> "#".repeat(i + 1) + " " + name }.joinToString("\n\n") +
            "\n\nParagraph **body** with `inline`\n\n```kotlin\nplain_sample\n```"
        val reply = answer.copy(text = body, thought = "Review **soil** with `sample`", toolCalls = listOf(ReplyToolCall("lookup", ToolCallState.Completed, 0,
            arguments = "{}", result = "A sample result.")))
        open(fontScale = 1.5f, initial = Conversation(messages = listOf(reply)))
        screen.onNodeWithText("Show 2 more steps").performScrollTo().performClick()
        fun size(text: String) = textLayout(text).layoutInput.style.fontSize.value
        val paragraph = textLayout("Paragraph body with inline").layoutInput
        assertChatTextStyle(paragraph.style, weight = 380)
        assertTrue(paragraph.text.spanStyles.any {
            it.item.fontWeight?.weight == 600 &&
                paragraph.text.text.substring(it.start, it.end) == "body"
        })
        val code = paragraph.text.spanStyles.single { it.item.fontFamily == androidx.compose.ui.text.font.FontFamily.Monospace }.item
        assertEquals(15.7f * .86f, code.fontSize.value, .001f)
        assertEquals(androidx.compose.ui.text.font.FontWeight.Normal, code.fontWeight)
        for ((name, reference) in headings.zip(listOf(22.765f, 19.939f, 17.741f, 15.7f, 14.758f, 13.816f))) {
            assertEquals(name, reference, size(name), .002f)
            assertEquals(name, 600, textLayout(name).layoutInput.style.fontWeight?.weight)
        }
        assertEquals(500, textLayout("lookup").layoutInput.style.fontWeight?.weight)
        assertEquals(13f, size("plain_sample"), .01f)
        val thoughtHeader = screen.onNodeWithTag("step-thought-header:0")
        thoughtHeader.performScrollTo().performClick()
        val reading = layoutOf(thoughtDetailText(0, "Review soil with sample")).layoutInput
        assertEquals(12.sp, reading.style.fontSize)
        assertEquals(16.sp, reading.style.lineHeight)
        assertEquals(1.5f, reading.density.fontScale, .01f)
        assertTrue(reading.text.spanStyles.any { it.item.fontWeight?.weight == 600 && reading.text.substring(it.start, it.end) == "soil" })
        assertTrue(reading.text.spanStyles.any { it.item.fontFamily == androidx.compose.ui.text.font.FontFamily.Monospace && reading.text.substring(it.start, it.end) == "sample" })
        thoughtHeader.performClick()
        screen.onNodeWithText("A sample result.").assertDoesNotExist()
        toolDetailToggle(-1).performScrollTo().performClick()
        val result = textLayout("A sample result.").layoutInput
        assertEquals(12.sp, result.style.fontSize)
        assertEquals(16.sp, result.style.lineHeight)
        assertEquals(1.5f, result.density.fontScale, .01f)
        assertEquals(1.5f, paragraph.density.fontScale, .01f)
        screen.onNode(hasText("lookup") and hasClickAction()).performClick()
        val sheet = hasAnyAncestor(hasTestTag("turn-action-sheet"))
        fun sheetSize(value: String) = layoutOf(screen.onNode(sheet and hasText(value), useUnmergedTree = true)).layoutInput.style.fontSize.value
        assertEquals(15f, sheetSize("lookup"), .01f)
        assertEquals(12f, sheetSize("Arguments"), .01f)
        assertEquals(12f, sheetSize("A sample result."), .01f)
    }

    @Test fun livePingDetailsKeepASelectedWhileBReturnsFirst() = checkLivePingDetails(selectedIndex = 0)

    @Test fun livePingDetailsUpdateBAndStayOnBAfterAReturns() = checkLivePingDetails(selectedIndex = 1)

    @Test fun streamingThoughtKeepsTheReplyEdgesWhenCollapsedAndAfterCompletion() {
        val resumeStream = CompletableDeferred<Unit>()
        val wire = requireNotNull(javaClass.getResource("/responses/deepseek-reasoning-text.sse")).readText()
        val repository = object : GenerationRepository {
            override fun generate(mode: Mode, request: Message, retry: Boolean, history: List<Message>, systemPrompt: String) = flow {
                readResponsesEvents(wire.reader().buffered(), request) { message ->
                    emit(message)
                    if (message.status.isActive && message.thought.isNotBlank()) resumeStream.await()
                }
            }
        }
        val session = openStreamingReply(repository, "Check the date")
        awaitHost { session.state.value.current.messages.last().thought.isNotBlank() }
        val replyId = session.state.value.current.messages.last().id
        val time = screen.onNodeWithTag("turn-time-$replyId", true).assertIsDisplayed()
        val timestamp = layoutOf(time).layoutInput.text.text
        assertTrue(time.getUnclippedBoundsInRoot().top >=
            screen.onNodeWithTag("message-thought").getUnclippedBoundsInRoot().bottom)
        screen.onNodeWithTag("turn-actions-$replyId").assertDoesNotExist()
        val header = screen.onNodeWithTag("step-thought-header:0")
            .assert(hasText(label(R.string.turn_thinking))).assertHasClickAction()
        fun hasState(id: Int) = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, label(id))
        val preview = screen.onNodeWithTag("step-thought-preview:0", useUnmergedTree = true)
        val full = screen.onNodeWithTag("step-thought-full:0", useUnmergedTree = true)
        header.assert(hasState(R.string.turn_collapsed))
        preview.assertIsDisplayed()
        full.assertDoesNotExist()
        val initialEdges = horizontalEdges("message-thought")
        header.performClick()
        header.assert(hasState(R.string.turn_expanded))
        full.assertIsDisplayed()
        preview.assertDoesNotExist()
        val expanded = horizontalEdges("message-thought")
        header.performClick()
        header.assert(hasState(R.string.turn_collapsed))
        preview.assertIsDisplayed()
        full.assertDoesNotExist()
        assertEquals(initialEdges, horizontalEdges("message-thought"))
        screen.runOnIdle { resumeStream.complete(Unit) }
        awaitHost { !session.state.value.isGenerating }
        screen.onNodeWithText("Monday.").assertIsDisplayed()
        time.assertTextEquals(timestamp).assert(hasAnyAncestor(hasTestTag("turn-actions-$replyId")))
        screen.onNodeWithTag("step-thought-header:0").assertDoesNotExist()
        screen.onNodeWithText("Show 1 more step").performClick()
        val restored = screen.onNodeWithTag("step-thought-header:0")
        restored.assert(hasState(R.string.turn_collapsed))
        restored.assertTextEquals(label(R.string.turn_thinking), "Checked the date")
        preview.assertDoesNotExist()
        full.assertDoesNotExist()
        assertReplyCardEdges()
        assertEquals(horizontalEdges("message-assistant-body").second, expanded.second)
        assertEquals(horizontalEdges("message-thought"), expanded)
        assertEquals(initialEdges, expanded)
    }

    private fun openStreamingReply(repository: GenerationRepository, prompt: String): ConversationSession {
        val session = ConversationSession(screen.activity.lifecycleScope, repository, {})
        screen.activityRule.scenario.onActivity { activity ->
            val vm = ViewModelProvider(activity)[HubViewModel::class.java]
            activity.setContent {
                HydrionTheme { ProvideMessageStyle { MessageList(vm, session.state.collectAsState().value, "", null, 0) } }
            }
            session.setDraft(prompt)
            session.send("Fixture", emptyMap(), null, null, remoteModel = RemoteModel("fixture", "chat"))
        }
        return session
    }

    private fun checkLivePingDetails(selectedIndex: Int) {
        val nextFrame = Channel<Unit>()
        val wire = requireNotNull(javaClass.getResource("/responses/live-same-name-pings.sse")).readText()
        val repository = object : GenerationRepository {
            override fun generate(mode: Mode, request: Message, retry: Boolean, history: List<Message>, systemPrompt: String) = flow {
                readResponsesEvents(wire.reader().buffered(), request) { message ->
                    emit(message)
                    // Let the UI observe each status and result separately, starting with both calls running.
                    if (message.status.isActive && message.toolCalls.size == 2) nextFrame.receive()
                }
            }
        }
        val session = openStreamingReply(repository, "Ping A and B")

        val headers = screen.onAllNodes(hasClickAction() and hasText("ping"))
        headers.assertCountEquals(2)[selectedIndex].performClick()
        val sheet = screen.onNodeWithTag("turn-action-sheet")
        val originalSheet = sheet.assertIsDisplayed().fetchSemanticsNode().id
        val inSheet = hasAnyAncestor(hasTestTag("turn-action-sheet"))
        fun field(value: String) = screen.onNode(inSheet and hasText(value), useUnmergedTree = true)
        fun advance() = screen.runOnIdle { nextFrame.trySend(Unit).getOrThrow() }

        val ids = listOf("A", "B")
        val selected = ids[selectedIndex]
        fun checkFrame(completed: Set<String>, returned: Set<String>) {
            // Check the other response really reached the session before asserting the open sheet stayed put.
            val calls = screen.runOnIdle { session.state.value.current.messages.last().toolCalls }
            assertEquals(listOf(0, 1), calls.map { it.slot })
            screen.onAllNodesWithTag("step-running-progress", useUnmergedTree = true).assertCountEquals(0)
            assertEquals(originalSheet, sheet.assertIsDisplayed().fetchSemanticsNode().id)
            field("ping").assertIsDisplayed()
            for ((i, id) in ids.withIndex()) {
                assertEquals(if (id in completed) ToolCallState.Completed else ToolCallState.Running, calls[i].state)
                assertEquals(if (id in returned) "pong-$id" else null, calls[i].result)
                val arguments = field(JSONObject().put("echo", id).toString(2))
                if (id == selected) arguments.assertIsDisplayed() else arguments.assertDoesNotExist()
                val result = field("pong-$id")
                if (id == selected && id in returned) result.assertIsDisplayed() else result.assertDoesNotExist()
            }
            val running = field(label(R.string.turn_tool_running))
            val done = field(label(R.string.turn_tool_done))
            if (selected in completed) {
                done.assertIsDisplayed()
                running.assertDoesNotExist()
            } else {
                running.assertIsDisplayed()
                done.assertDoesNotExist()
            }
            val resultLabel = field(label(R.string.turn_tool_result))
            if (selected in returned) resultLabel.assertIsDisplayed() else resultLabel.assertDoesNotExist()
        }

        val neither = emptySet<String>()
        val onlyB = setOf("B")
        val both = ids.toSet()
        checkFrame(neither, neither)
        advance()
        checkFrame(onlyB, neither)
        advance()
        checkFrame(onlyB, onlyB)
        advance()
        checkFrame(both, onlyB)
        advance()
        checkFrame(both, both)
        advance()
        screen.runOnIdle { assertEquals(Generation.Completed, session.state.value.current.messages.last().status) }
        checkFrame(both, both)
    }

    @Test fun reopenedReplyOpensTheMatchingResultForEachSameNamedCallWithOneTap() = runBlocking {
        val peer = LocalMcpFixture()
        fun rpc(id: Int?, method: String, params: JSONObject = JSONObject()) =
            peer.receive(JSONObject().put("jsonrpc", "2.0").put("id", id).put("method", method).put("params", params))
        rpc(1, "initialize", JSONObject("""{"protocolVersion":"2025-11-25","clientInfo":{"name":"fixture","version":"1"},"capabilities":{}}"""))
        rpc(null, "notifications/initialized")
        val name = rpc(2, "tools/list")!!.getJSONObject("result").getJSONArray("tools").getJSONObject(0).getString("name")
        val inputs = listOf(JSONObject(), JSONObject().put("mode", "unexpected"))
        val outputs = inputs.mapIndexed { i, args -> rpc(i + 3, "tools/call", JSONObject().put("name", name).put("arguments", args))!! }
        val first = outputs[0].getJSONObject("result").getJSONArray("content").getJSONObject(0).getString("text")
        val second = outputs[1].getJSONObject("error").getString("message")
        val repo = object : GenerationRepository {
            override fun generate(mode: Mode, request: Message, retry: Boolean, history: List<Message>, systemPrompt: String) = flow {
                val stream = ResponsesEventAccumulator(request)
                suspend fun event(type: String, data: JSONObject) { stream.accept(data.toString(), type).deliver { emit(it) } }
                suspend fun item(index: Int, stage: String, call: JSONObject) =
                    event("response.output_item.$stage", JSONObject().put("output_index", index).put("item", call))
                event("response.reasoning_text.done", JSONObject().put("output_index", 0).put("text", "Inspect the shelf."))
                for (i in inputs.indices) item(i + 1, "added", JSONObject().put("id", "item-$i").put("type", "mcp_call")
                    .put("name", name).put("arguments", inputs[i].toString()).put("status", "in_progress"))
                item(2, "done", JSONObject().put("id", "item-1").put("type", "mcp_call").put("error", second).put("status", "failed"))
                item(1, "done", JSONObject().put("id", "item-0").put("type", "mcp_call").put("output", first).put("status", "completed"))
                event("response.reasoning_text.done", JSONObject().put("output_index", 3).put("text", "Review the counts."))
                event("response.output_text.done", JSONObject().put("output_index", 4).put("text", "Two calls recorded."))
                event("response.completed", JSONObject().put("response", JSONObject().put("status", "completed")))
            }
        }
        val session = ConversationSession(this, repo, {})
        session.setDraft("Check two local fixture requests.")
        session.send("Fixture", emptyMap(), null, null, remoteModel = RemoteModel("fixture", "chat"))
        val saved = session.state.first { !it.isGenerating }.current
        val vm = open(initial = saved)
        fun expandChain() {
            val button = screen.onAllNodesWithText("Show 4 more steps")
            if (button.fetchSemanticsNodes().isNotEmpty()) button[0].performClick()
        }
        expandChain()
        val thoughts = screen.onAllNodes(hasText(label(R.string.turn_thinking)) and hasClickAction())
        thoughts.assertCountEquals(2)
        thoughts[1].performClick()
        screen.onNodeWithText("Review the counts.").assertIsDisplayed()
        screen.onNodeWithText("Inspect the shelf.").assertDoesNotExist()
        val steps = screen.onAllNodes(hasText(name) and hasClickAction())
        steps.assertCountEquals(2)
        assertTrue(steps[0].getUnclippedBoundsInRoot().top < steps[1].getUnclippedBoundsInRoot().top)
        val sheet = hasAnyAncestor(hasTestTag("turn-action-sheet"))
        for (i in inputs.indices) {
            screen.runOnIdle { vm.openConversation(recorded.id) }
            screen.onNodeWithText("Answer").assertIsDisplayed()
            screen.runOnIdle { vm.openConversation(saved.id) }
            expandChain()
            steps[i].performClick()
            val expected = if (i == 0) first else second
            for (text in listOf(name, inputs[i].toString(2), expected,
                label(if (i == 0) R.string.turn_tool_done else R.string.turn_tool_failed))) {
                screen.onNode(sheet and hasText(text), useUnmergedTree = true).assertIsDisplayed()
            }
            screen.onNode(sheet and hasText(if (i == 0) second else first), useUnmergedTree = true).assertDoesNotExist()
            screen.onNodeWithContentDescription(label(R.string.turn_close_details)).performClick()
        }
        assertEquals(saved.messages.last().toolCalls, vm.state.value.current.messages.last().toolCalls)
    }

    /** Start at the same send entry point as the composer. Only the provider frames and clock are fixtures. */
    private fun recordedChat() = runBlocking {
        var clock = 1000L
        val repository = object : GenerationRepository {
            override fun generate(mode: Mode, request: Message, retry: Boolean, history: List<Message>, systemPrompt: String) = flow {
                val wire = ResponsesEventAccumulator(request)
                emit(wire.message)
                suspend fun frame(at: Long, type: String, json: String) {
                    clock = 1000L + at
                    wire.accept(json, type).deliver { emit(it) }
                }
                frame(4, "response.created", "{}")
                frame(12, "response.output_item.added", """{"item":{"id":"c","type":"function_call","name":"catalog_lookup"}}""")
                frame(45, "response.reasoning_text.delta", """{"output_index":1,"delta":"Working"}""")
                frame(80, "response.output_text.delta", """{"output_index":2,"delta":" "}""")
                frame(140, "response.output_text.done", """{"output_index":2,"text":"Answer"}""")
                frame(200, "response.completed", """{"response":{"usage":{"input_tokens":20,"output_tokens":10,
                    "input_tokens_details":{"cached_tokens":0},"output_tokens_details":{"reasoning_tokens":4}}}}""")
            }
        }
        val session = ConversationSession(this, repository, {}, monotonicMs = { clock })
        session.setDraft("Timing question")
        session.send("Fixture model", emptyMap(), null, null, remoteModel = RemoteModel("fixture", "chat"))
        session.state.first { !it.isGenerating }.current
    }
}

// The host has no Android display surface for the floating selection lens. Compose still performs
// word hit-testing and selection and writes the result to Android's ClipboardManager.
@Implements(Magnifier::class)
class HeadlessMagnifier {
    @Implementation protected fun show(x: Float, y: Float) = Unit
    @Implementation protected fun show(x: Float, y: Float, lensX: Float, lensY: Float) = Unit
    @Implementation protected fun dismiss() = Unit
}
