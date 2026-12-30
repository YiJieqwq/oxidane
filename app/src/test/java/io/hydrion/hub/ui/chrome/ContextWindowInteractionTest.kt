package io.hydrion.hub.ui.chrome

import android.animation.ValueAnimator
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.provider.MediaStore
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.InputMethodManager
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.roundToIntRect
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.drawToBitmap
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import io.hydrion.hub.ui.HydrionApp
import io.hydrion.hub.ui.openConversationTimeline
import io.hydrion.hub.ui.returnFromTimeline
import io.hydrion.hub.ui.openInteractionContext
import io.hydrion.hub.ui.contextBack
import io.hydrion.hub.ui.closeInteractionContext
import io.hydrion.hub.ui.assertChatTextStyle
import io.hydrion.hub.ui.assertFlatChatEdges
import io.hydrion.hub.ui.assertGlassEditor
import io.hydrion.hub.ui.assertHeaderGlassTint
import io.hydrion.hub.MainActivity
import io.hydrion.hub.R
import io.hydrion.hub.model.*
import io.hydrion.hub.provider.ProviderStore
import io.hydrion.hub.provider.externalModelId
import io.hydrion.hub.provider.deepSeekProvider
import io.hydrion.hub.ui.ChatPanelMotionMillis
import io.hydrion.hub.ui.composer.WorkspacePanelState
import io.hydrion.hub.ui.composer.connectionInfo
import io.hydrion.hub.ui.messages.MessageStyleStore
import io.hydrion.hub.ui.messages.MessageTone
import io.hydrion.hub.ui.messages.ProvideMessageStyle
import io.hydrion.hub.ui.theme.HydrionTheme
import org.junit.After
import org.junit.Before
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.util.ReflectionHelpers
import kotlin.math.abs
import kotlin.math.roundToInt

// Seed only Robolectric's private app directory before the normal Activity restores its workspace.
private val observedTimelineFixtures = setOf("search-thread", "rail-thread", "axis-thread-long-0123456789-1234567890")

open class ContextWindowFixture : Application() {
    override fun onCreate() {
        super.onCreate()
        val base = deepSeekProvider.models.first()
        val known = base.copy(profile = base.profile.copy(contextWindowTokens = 1000))
        val opaque = base.copy(id = "fixture-opaque", profile = base.profile.copy(externalId = "fixture-opaque"))
        val provider = deepSeekProvider.copy(models = listOf(known, opaque))
        ProviderStore(this).apply {
            saveDefaults(provider, "", mapOf(Mode.Chat to known.id))
            setPerChatModel(true)
        }
        fun chat(id: String, model: String, usage: TokenUsage?, times: List<RequestTimeline> = emptyList()): Conversation {
            val route = RemoteModel(provider.id, model)
            val q = Message(id = id + "-q", role = Role.User, text = "A fixture question")
            val a = Message(id = id + "-a", role = Role.Assistant, replyTo = q.id, text = "A fixture reply", remoteModel = route,
                parameters = mapOf("model" to provider.models.single { it.id == model }.externalModelId), usage = usage,
                requestTimeline = times)
            return Conversation(id = id, title = id, messages = listOf(q, a), modelRoutes = mapOf(Mode.Chat to route))
        }
        val sample = chat("Reading", known.id, TokenUsage(200, 50, 250, 90, 20))
        val over = chat("Over", known.id, TokenUsage(inputTokens = 1250, totalTokens = 1400))
        val unknown = chat("Unknown", opaque.id, TokenUsage(inputTokens = 27), listOf(
            RequestTimeline(1, 100, toolMs = listOf(210), endedMs = 250), RequestTimeline(2, 900, 1100)))
        val totalOnly = chat("Total only", known.id, TokenUsage(totalTokens = 999))
        val code = "word ".repeat(72)
        val rich = sample.messages.last().copy(id = "axis-a1", sourceId = "axis-a1", thought = "Reflect", text = "First paragraph. Last paragraph.",
            toolCalls = listOf(ReplyToolCall("read_file", ToolCallState.Completed, 17, result = "fixture petals", slot = 4),
                ReplyToolCall("shell", ToolCallState.Completed, 17, slot = 6)),
            replySteps = listOf(ReplyStep.Thought(0, 0, 0, 7, 900), ReplyStep.Tool(4, 5), ReplyStep.Tool(6, 3)),
            requestTimeline = listOf(RequestTimeline(1, 100, toolMs = listOf(260), endedMs = 330), RequestTimeline(2, 900, 1100)))
        val q2 = Message(id = "axis-q2", role = Role.User, text = "Second sample")
        val notes = (1..24).joinToString("\n\n") { "Fixture observation $it." }
        val legacy = Message(id = "axis-a2", role = Role.Assistant, text = "$notes\n\n~~~text\n$code\n~~~", thought = "Legacy",
            replyTo = q2.id, toolCalls = listOf(ReplyToolCall("old", ToolCallState.Completed)))
        val axis = sample.copy(id = "axis-thread-long-0123456789-1234567890", title = "Axis fixture",
            updatedAt = 1_700_000_000_000L, messages = listOf(sample.messages.first().copy(createdAt = 1_700_000_000_000L), rich,
                rich.copy(id = "axis-continue", sourceId = "axis-continue", text = "Continuation with a second observation about the flowers in the garden.", thought = "", toolCalls = emptyList(),
                    replySteps = emptyList(), continuesAssistant = true), q2, legacy))
        val longThread = sample.copy(id = "long-thread", title = "Long fixture")
        val searchable = sample.copy(id = "search-thread", title = "Wildflower journal", messages = (1..22).flatMap { n ->
            val prompt = Message(id = "find-q$n", role = Role.User, text = "Journal day $n")
            val tools = if (n == 18 || n == 22) listOf("petal_lookup_petal_lookup", "stem", "leaf", "soil") else emptyList()
            val before = if (tools.isEmpty()) "Field note $n." else (1..27).joinToString("\n\n") { "Field note $n, paragraph $it." }
            val calls = tools.mapIndexed { slot, name -> ReplyToolCall(name, ToolCallState.Completed, before.length,
                arguments = """{"private":"hidden-fixture-sentinel"}""", slot = slot) }
            val reply = Message(id = "find-a$n", role = Role.Assistant, replyTo = prompt.id,
                text = before + if (tools.isEmpty()) "" else " Later that day.", toolCalls = calls,
                replySteps = calls.indices.map { ReplyStep.Tool(it) })
            listOf(prompt, reply)
        })
        val chosen = searchable.messages.first { it.id == "find-a18" }
        val rail = searchable.copy(id = "rail-thread", contextStart = "find-q12",
            messages = searchable.messages.mapIndexed { i, m -> m.copy(createdAt = 1_700_000_000_000L + i.toLong() * i * 60_017) },
            versions = mapOf(chosen.id to MessageVersions(1, listOf(chosen.copy(sourceId = "find-a18-archived", text = "Archived revision")))))
        val lost = sample.copy(id = "missing-binding", title = "Missing binding", environmentId = "00000000-0000-4000-8000-000000000001")
        val owner = LocalAssistant.Default.copy(chatModel = sample.modelRoutes?.get(Mode.Chat))
        seed(SavedWorkspace(history = listOf(sample, over, unknown, totalOnly, axis, lost, longThread, searchable, rail),
            drafts = mapOf(sample.id to Draft(text = "Existing draft")), assistants = listOf(owner), lastThreads = mapOf(owner.id to sample.id)))
    }

    internal open fun seed(workspace: SavedWorkspace) {
        val store = ThreadChatStore(AppRestoreStore.current(this).threads(filesDir))
        // Index these synthetic saved turns without inventing a dispatch or a completed request.
        workspace.history.filterNot { it.id in observedTimelineFixtures }.forEach(store::stageFork)
        check(store.write(HistoryChanges().full(workspace)))
    }
}

class PickerFixture : ContextWindowFixture() {
    val granted = mutableSetOf<Uri>()
    override fun checkUriPermission(uri: Uri, pid: Int, uid: Int, modeFlags: Int) =
        if (uri in granted && modeFlags == Intent.FLAG_GRANT_READ_URI_PERMISSION) android.content.pm.PackageManager.PERMISSION_GRANTED
        else super.checkUriPermission(uri, pid, uid, modeFlags)
}

class SqliteHeaderFixture : ContextWindowFixture() {
    internal override fun seed(workspace: SavedWorkspace) {
        val original = workspace.history.single { it.title == "Axis fixture" }
        val chat = original.copy(messages = original.messages.map { it.copy(sourceId = it.id) })
        val store = ThreadChatStore(AppRestoreStore.current(this).threads(filesDir))
        check(store.write(HistoryChanges().full(SavedWorkspace(history = listOf(chat),
            assistants = workspace.assistants, lastThreads = mapOf(chat.assistantId to chat.id)))))
    }
}

/** The release pager opens thread SQLite; these gesture checks only need one conversation and its draft. */
class SqliteNavigationFixture : Application() {
    override fun onCreate() {
        super.onCreate()
        val base = deepSeekProvider.models.first()
        val known = base.copy(profile = base.profile.copy(contextWindowTokens = 1000))
        val provider = deepSeekProvider.copy(models = listOf(known))
        val route = RemoteModel(provider.id, known.id)
        ProviderStore(this).apply {
            saveDefaults(provider, "", mapOf(Mode.Chat to known.id))
            setPerChatModel(true)
        }
        val question = Message(role = Role.User, text = "A fixture question")
        val answer = Message(role = Role.Assistant, text = "A fixture reply", replyTo = question.id, remoteModel = route,
            parameters = mapOf("model" to known.externalModelId), usage = TokenUsage(200, 50, 250, 90, 20))
        val chat = Conversation(id = "Reading", title = "Reading", messages = listOf(question, answer), modelRoutes = mapOf(Mode.Chat to route))
        val store = ThreadChatStore(AppRestoreStore.current(this).threads(filesDir))
        store.stageFork(chat)
        check(store.write(HistoryChanges().full(SavedWorkspace(history = listOf(chat),
            drafts = mapOf(chat.id to Draft(text = "Existing draft"))))))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = ContextWindowFixture::class, qualifiers = "en-rUS-w407dp-h915dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@OptIn(ExperimentalTestApi::class)
class ContextWindowInteractionTest {
    // Keep the test recomposer on the same duration scale as Android's animator.
    @get:Rule val screen = createAndroidComposeRule<MainActivity>(effectContext = object : MotionDurationScale {
        override val scaleFactor get() = ValueAnimator.getDurationScale()
    })
    private val fixtureOwner = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }

    @Before fun openSeededWorkspace() {
        screen.activityRule.scenario.onActivity { activity ->
            // Each Robolectric Application owns its seeded history. The AndroidViewModel factory
            // can outlive that Application when several Activity fixtures run in one test worker.
            val factory = object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = HubViewModel(activity.application) as T
            }
            ViewModelProvider(fixtureOwner, factory)[HubViewModel::class.java]
            activity.setContent { CompositionLocalProvider(LocalViewModelStoreOwner provides fixtureOwner) { HydrionApp() } }
        }
    }

    @After fun closeSeededWorkspace() { screen.runOnUiThread { fixtureOwner.viewModelStore.clear() } }

    private fun tag(name: String) = screen.onNodeWithTag(name, useUnmergedTree = true)

    private fun awaitNode(matcher: SemanticsMatcher): SemanticsNodeInteraction {
        screen.waitUntil(10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            screen.onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        return screen.onNode(matcher, useUnmergedTree = true)
    }

    private fun publishSampleTurns() {
        val vm = model()
        val chat = vm.state.value.current
        check(chat.id in observedTimelineFixtures)
        val store = requireNotNull(vm.threadStore)
        runBlocking {
            for (reply in chat.messages.filter { it.role == Role.Assistant }) {
                val prompt = chat.messages.single { it.id == reply.replyTo }
                val request = ChatDispatch(store, chat.id, reply) { true }
                request.inputs = listOf(prompt)
                request.beforeWrite(local = true)
                request.finish(io.hydrion.hub.timeline.Outcome.COMPLETED)
            }
        }
    }
    private fun layoutStyle(node: SemanticsNodeInteraction): androidx.compose.ui.text.TextStyle {
        val layouts = mutableListOf<TextLayoutResult>()
        node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        return layouts.single().layoutInput.style
    }
    private fun textInk(node: SemanticsNodeInteraction) = layoutStyle(node).color.toArgb()
    private fun part(type: ContextPart) = screen.onNodeWithTag("context-part-" + type.name)
    private fun chip() = tag("conversation-chip")
    private fun identity() = tag("header-identity")
    private fun summaryScroll() = screen.onNode(hasScrollAction() and hasAnyAncestor(hasTestTag("context-window")), useUnmergedTree = true)

    private fun paintedFrame(check: (Bitmap) -> Unit) = screen.runOnIdle {
        val bitmap = screen.activity.window.decorView.drawToBitmap()
        try { check(bitmap) } finally { bitmap.recycle() }
    }

    private fun navigationFrame(name: String) {
        System.getenv("HYDRION_NAV_PREVIEW_DIR")?.let { dir ->
            paintedFrame { image ->
                java.io.File(dir, "${image.width}-$name.png").outputStream().use {
                    check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
                }
            }
        }
    }

    private fun checkSideTitle(page: String) {
        val title = identity().fetchSemanticsNode().boundsInWindow
        val width = screen.activity.window.decorView.width
        val left = tag("header-drawer-capsule").fetchSemanticsNode().boundsInWindow
        val more = tag("header-actions-capsule").fetchSemanticsNode().boundsInWindow
        assertEquals("Keep the title at the same leading edge on $page", left.left + 52f * screen.density.density, title.left, 1f)
        assertTrue("Title must clear both actions on $page", title.right < more.left && left.right < title.left)
        println("$page at ${width}px: title ${title.left}..${title.right}, center=${title.center.x}")
        navigationFrame(page)
    }

    private fun checkPageBackground(expected: Int) {
        val y = tag("floating-header").fetchSemanticsNode().boundsInWindow.bottom.roundToInt() +
            (8f * screen.density.density).roundToInt()
        paintedFrame { pixels ->
            // Sample the gap before the first turn, including the pager seam.
            for (x in 0 until pixels.width) assertEquals("Page background at ($x,$y)", expected, pixels.getPixel(x, y))
        }
    }

    private data class ScrollInk(val track: IntRange, val thumb: IntRange) {
        val visibleShare get() = (thumb.last - thumb.first + 1f) / (track.last - track.first + 1f)
    }

    /** Sample the painted edge against its adjacent empty padding, clear of text and the token bar. */
    private fun scrollbarInk(): ScrollInk? {
        val panel = tag("context-window").fetchSemanticsNode().boundsInWindow.roundToIntRect()
        val density = screen.density.density
        return screen.runOnIdle {
            val bitmap = screen.activity.window.decorView.drawToBitmap()
            try {
                val x = (panel.right - 5.5f * density).toInt()
                val background = (panel.right - 10.5f * density).toInt()
                val inset = minOf((14f * density).roundToInt(), panel.height / 4)
                val track = mutableListOf<Int>()
                val thumb = mutableListOf<Int>()
                for (y in panel.top + inset until panel.bottom - inset) {
                    val difference = abs(Color.red(bitmap.getPixel(x, y)) - Color.red(bitmap.getPixel(background, y)))
                    if (difference > 10) track += y
                    if (difference > 75) thumb += y
                }
                if (track.isEmpty()) null else {
                    assertTrue("Visible rail without a thumb", thumb.isNotEmpty())
                    ScrollInk(track.first()..track.last(), thumb.first()..thumb.last())
                }
            } finally {
                bitmap.recycle()
            }
        }
    }
    private fun awaitText(text: String) {
        try {
            screen.waitUntil(10000) {
                shadowOf(Looper.getMainLooper()).idle()
                screen.onAllNodesWithText(text, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
        } catch (timeout: ComposeTimeoutException) {
            val state = screen.runOnIdle { model().state.value }
            throw AssertionError("Missing '$text', current=" + state.current.title + ", saved=" + state.history.map { it.title }, timeout)
        }
    }
    // Drive the Activity's real inset consumer. Robolectric supplies no physical keyboard.
    private fun keyboard(dp: Int) = screen.runOnUiThread {
        val density = screen.density.density
        val content = screen.activity.findViewById<View>(android.R.id.content)
        val frame = WindowInsetsCompat.Builder(ViewCompat.getRootWindowInsets(content) ?: WindowInsetsCompat.CONSUMED)
            .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, (dp * density).roundToInt()))
            .setVisible(WindowInsetsCompat.Type.ime(), dp > 0).build()
        ViewCompat.dispatchApplyWindowInsets(content, frame)
    }

    private fun holdChip() = chip().performTouchInput { longClick() }
    private fun back() = screen.runOnIdle { screen.activity.onBackPressedDispatcher.onBackPressed() }
    private fun model() = ViewModelProvider(fixtureOwner)[HubViewModel::class.java]

    @Test @Config(application = SqliteNavigationFixture::class, qualifiers = "zh-rCN-w393dp-h851dp-mdpi")
    fun timelineBackDismissesOnlyTheImeThenReturnsDirectlyHome() {
        openFixture("Reading")
        val field = tag("page-search-editor")
        val query = "字".repeat(240)
        screen.openConversationTimeline()
        field.performTouchInput { click() }
        keyboard(250)
        field.performTextReplacement("310")

        // Legacy key path: offer Back to the view tree before simulating the IME consuming it.
        screen.runOnIdle {
            val decor = screen.activity.window.decorView
            for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                assertFalse(decor.dispatchKeyEventPreIme(KeyEvent(action, KeyEvent.KEYCODE_BACK)))
            }
        }
        keyboard(0)
        tag("thread-timeline").assertIsDisplayed()
        field.assertIsNotFocused().assertTextContains("310")
        // Focus can be gone a frame before the IME. The activity must still stay on this page.
        keyboard(180)
        back()
        tag("thread-timeline").assertIsDisplayed()
        keyboard(0)
        field.performTouchInput { click() }
        keyboard(250)
        field.performTextReplacement("一\n二\n三\n四\n五")
        val fiveLines = field.fetchSemanticsNode().boundsInWindow.height
        field.performTextReplacement(query)
        field.assertIsFocused()
        // The field scrolls all 240 characters within the same five visible lines.
        assertEquals(fiveLines, field.fetchSemanticsNode().boundsInWindow.height, 1f)
        val raised = tag("composer-capsule").fetchSemanticsNode().boundsInWindow

        // Activity fallback while the platform still reports a visible keyboard.
        back()
        tag("thread-timeline").assertIsDisplayed()
        field.assertTextContains(query)
        keyboard(0)
        field.assertIsNotFocused().assertTextContains(query)
        val parked = tag("composer-capsule").fetchSemanticsNode().boundsInWindow
        assertTrue("Search docks after IME dismissal: $raised to $parked",
            parked.bottom > raised.bottom && parked.width < raised.width)
        assertEquals("A nonempty search keeps its five visible lines and controls", raised.height, parked.height, 1f)
        screen.mainClock.autoAdvance = false
        try {
            back()
            val width = screen.activity.window.decorView.width
            val offsets = mutableListOf<Float>()
            repeat(24) {
                screen.mainClock.advanceTimeByFrame()
                tag("thread-info").assertDoesNotExist()
                val node = screen.onAllNodesWithTag("thread-timeline", useUnmergedTree = true).fetchSemanticsNodes().singleOrNull()
                node?.boundsInWindow?.left?.let { x ->
                    if (x in width * .1f..width * .9f) {
                        if (offsets.isEmpty()) navigationFrame("back-in-motion")
                        offsets.add(x)
                    }
                }
            }
            println("Timeline return, width=$width: intermediate x=$offsets")
            assertTrue("Visible timeline-to-home motion: $offsets", offsets.distinct().size >= 2)
            assertEquals(offsets.sorted(), offsets)
        } finally { screen.mainClock.autoAdvance = true }
        tag("header-drawer-capsule").assertIsDisplayed()
        val draft = screen.onNode(hasSetTextAction() and hasTestTag("chat-draft-editor"))
        draft.assertIsNotFocused().assertTextContains("Existing draft")

        // Reopening by gesture keeps this thread's query. Swipe and system Back still lead home.
        screen.openConversationTimeline()
        field.assertIsNotFocused().assertTextContains(query)
        screen.returnFromTimeline()
        tag("header-drawer-capsule").assertIsDisplayed()
        screen.openConversationTimeline()
        tag("thread-timeline").performTouchInput { swipeRight() }
        tag("thread-timeline").assertDoesNotExist()
        tag("header-drawer-capsule").assertIsDisplayed()
        screen.openConversationTimeline()
        back()
        tag("thread-timeline").assertDoesNotExist()
        tag("header-drawer-capsule").assertIsDisplayed()
        draft.performClick().assertIsFocused()
        keyboard(250)
        back()
        keyboard(0)
        tag("header-drawer-capsule").assertIsDisplayed()
        draft.assertIsNotFocused().assertTextContains("Existing draft")
    }

    private fun exposedDrawerWidth(): Float {
        val sheet = screen.onAllNodesWithTag("drawer-sheet", useUnmergedTree = true)
            .fetchSemanticsNodes().singleOrNull()?.boundsInWindow ?: return 0f
        val windowWidth = screen.activity.window.decorView.width.toFloat()
        return (minOf(sheet.right, windowWidth) - maxOf(sheet.left, 0f)).coerceAtLeast(0f)
    }

    @Test @Config(application = SqliteNavigationFixture::class, qualifiers = "en-rUS-w407dp-h915dp-mdpi")
    fun aRightSwipeStartingOnTimelineNeverRevealsTheDrawer() {
        openFixture("Reading")
        val clock = screen.mainClock
        val root = screen.onRoot()
        val width = root.fetchSemanticsNode().size.width.toFloat()
        val timeline = screen.activity.getString(R.string.conversation_timeline)
        fun enterDuringSlide() {
            screen.onNodeWithContentDescription(timeline).performClick()
            clock.advanceTimeUntil(1_000) {
                val node = screen.onAllNodesWithTag("thread-timeline", useUnmergedTree = true).fetchSemanticsNodes().singleOrNull()
                node != null && node.boundsInWindow.left in width * .08f..width * .35f
            }
        }
        fun returnSwipe(start: Float, stepMs: Long) {
            val offsets = mutableListOf<Float>()
            root.performTouchInput { down(percentOffset(start, .55f)) }
            repeat(8) { index ->
                val x = start + (.96f - start) * (index + 1) / 8
                root.performTouchInput { moveTo(percentOffset(x, .55f), stepMs) }
                clock.advanceTimeByFrame()
                offsets.add(exposedDrawerWidth())
            }
            root.performTouchInput { up() }
            repeat(30) {
                clock.advanceTimeByFrame()
                offsets.add(exposedDrawerWidth())
            }
            assertTrue("Drawer exposed during Timeline swipe from $start at $stepMs ms/step: $offsets",
                offsets.all { it == 0f })
            tag("header-drawer-capsule").assertIsDisplayed()
            tag("thread-timeline").assertDoesNotExist()
        }
        clock.autoAdvance = false
        try {
            // Touch the visible Timeline while the opening slide still has Chat as its settled page.
            enterDuringSlide()
            returnSwipe(.40f, 12)
            enterDuringSlide()
            root.performTouchInput {
                down(percentOffset(.45f, .55f))
                moveTo(percentOffset(.51f, .55f), 24)
            }
            clock.advanceTimeByFrame()
            assertEquals(0f, exposedDrawerWidth(), 0f)
            root.performTouchInput { cancel() }
            repeat(30) {
                clock.advanceTimeByFrame()
                assertEquals("Drawer after a cancelled transition", 0f, exposedDrawerWidth(), 0f)
            }
            if (screen.onAllNodesWithTag("thread-timeline").fetchSemanticsNodes().isNotEmpty()) {
                returnSwipe(.19f, 20)
            }
            tag("header-drawer-capsule").assertIsDisplayed()
            for ((start, ms) in listOf(.13f to 80L, .28f to 10L, .20f to 30L)) {
                screen.onNodeWithContentDescription(timeline).performClick()
                clock.advanceTimeBy(600)
                returnSwipe(start, ms)
            }
            // Cancelling a slight drag never grants the drawer the rest of the pointer stream.
            screen.onNodeWithContentDescription(timeline).performClick()
            clock.advanceTimeBy(600)
            root.performTouchInput {
                down(percentOffset(.25f, .55f))
                moveTo(percentOffset(.29f, .55f), 120)
                cancel()
            }
            clock.advanceTimeBy(600)
            assertEquals(0f, exposedDrawerWidth(), 0f)
            tag("thread-timeline").assertIsDisplayed()
            returnSwipe(.22f, 20)
            root.performTouchInput { swipe(percentOffset(.18f, .55f), percentOffset(.94f, .55f), 350) }
            clock.advanceTimeBy(600)
            assertTrue("A new Chat swipe opens the drawer", exposedDrawerWidth() > width * .7f)
        } finally { clock.autoAdvance = true }
    }

    @Test fun sideSearchFindsOriginalRowsAndRevealsOffscreenToolsInTheirOwnTurns() {
        openFixture("search-thread")
        publishSampleTurns()
        val original = screen.runOnIdle { model().state.value.current.messages }
        screen.openConversationTimeline()
        val field = tag("page-search-editor")
        val count = tag("page-search-count")
        fun countSp(): Float {
            val layout = mutableListOf<TextLayoutResult>()
            count.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layout) }
            return layout.single().layoutInput.style.fontSize.value
        }
        assertEquals(12f, countSp(), 0f)
        fun checkHint(hint: String) {
            val node = screen.onNode(hasText(hint) and hasAnyAncestor(hasTestTag("page-search-editor")), useUnmergedTree = true)
            assertChatTextStyle(layoutStyle(node.assertIsDisplayed()), weight = 400)
        }
        tag("thread-timeline").assertIsDisplayed()
        // Searchable requests, body blocks and calls share their parent turn's number.
        awaitNode(hasTestTag("page-search-count") and hasText("22")).assertIsDisplayed()
        tag("page-search-total").assertTextEquals("22")
        assertEquals(12f, countSp(), 0f)
        tag("preview-step:source:find-a18:tool:0").assertDoesNotExist()
        field.performClick()
        keyboard(240)
        field.performTextReplacement("PETAL_LOOKUP")
        fun verify(n: Int, position: Int) {
            count.assertTextEquals("$position/2")
            tag("page-search-total").assertTextEquals("22")
            assertEquals(14f, countSp(), 0f)
            val hit = awaitNode(hasTestTag("page-match:source:find-a$n:tool:0")).assertIsDisplayed()
            hit.assert(hasAnyDescendant(hasText("petal_lookup_petal_lookup")))
            val capsule = tag("composer-capsule")
            val list = tag("thread-timeline-list")
            fun reached() = hit.fetchSemanticsNode().boundsInWindow.let { row ->
                row.height > 12 && row.bottom <= capsule.fetchSemanticsNode().boundsInWindow.top + 1
            }
            try {
                // Expanding the target card and bringing the highlighted row into view use separate frames.
                screen.waitUntil(10_000) { reached() }
            } catch (timeout: ComposeTimeoutException) {
                throw AssertionError("Turn $n, match $position: row=" + hit.fetchSemanticsNode().boundsInWindow +
                    ", composer=" + capsule.fetchSemanticsNode().boundsInWindow + ", list=" + list.fetchSemanticsNode().boundsInWindow, timeout)
            }
            screen.onNode(hasAnyAncestor(hasTestTag("preview-card:turn:find-q$n")) and hasText("Turn $n"),
                useUnmergedTree = true).assertExists()
            field.assertIsFocused()
        }
        verify(18, 1)
        screen.onNodeWithContentDescription("Next match").performTouchInput { click() }
        verify(22, 2)
        screen.onNodeWithContentDescription("Previous match").performTouchInput { click() }
        verify(18, 1)
        field.performTextReplacement("paragraph 26")
        count.assertTextEquals("1/2")
        val bodyHit = awaitNode(hasTestTag("page-match:source:find-a18:text:0"))
        bodyHit.assertIsDisplayed().assert(hasAnyDescendant(hasText("Field note 18, paragraph 1.", substring = true)))
        bodyHit.assert(!hasAnyDescendant(hasText("paragraph 26", substring = true)))
        field.performTextReplacement("hidden-fixture-sentinel")
        count.assertTextEquals("0/0")
        screen.onNodeWithContentDescription("Next match").assertIsNotEnabled()
        screen.onNodeWithContentDescription("Clear search").performTouchInput { click() }
        awaitNode(hasTestTag("page-search-count") and hasText("22")).assertIsDisplayed()
        assertEquals("", field.fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        checkHint("Search items")
        tag("thread-timeline-list").performScrollToIndex(3)
        screen.onNodeWithText("Journal day 4", useUnmergedTree = true).assertIsDisplayed()
        screen.returnFromTimeline()
        tag("header-drawer-capsule").assertIsDisplayed()
        screen.runOnIdle { assertEquals(original, model().state.value.current.messages) }
    }

    @Test @Config(application = SqliteNavigationFixture::class, qualifiers = "en-rUS-w407dp-h915dp-night-mdpi")
    fun headerFindKeepsDraftSelectionOnClose() = checkFindSelection("Message input", systemBack = false)

    @Test @Config(application = SqliteNavigationFixture::class, qualifiers = "zh-rCN-w407dp-h915dp-night-mdpi")
    fun headerFindKeepsReversedDraftSelectionOnBack() =
        checkFindSelection("消息输入框", systemBack = true, selection = TextRange(7, 2))

    @Test @Config(application = SqliteNavigationFixture::class, qualifiers = "en-rUS-w407dp-h915dp-night-mdpi")
    fun attachmentFindStillKeepsDraftSelectionOnBack() =
        checkFindSelection("Message input", systemBack = true, attachment = true)

    @Test @Config(application = SqliteNavigationFixture::class, qualifiers = "en-rUS-w407dp-h915dp-night-mdpi")
    fun closingFindNeverRestoresAnEarlierDraftOrItsSelection() {
        openFixture("Reading")
        val draft = tag("chat-draft-editor")
        draft.performClick().performTextInputSelection(TextRange(2, 7))
        tag("header-more").performTouchInput { click() }
        screen.onNode(hasText(screen.activity.getString(R.string.header_find)) and hasAnyAncestor(isPopup()))
            .performTouchInput { click() }
        val search = tag("chat-find-editor")
        search.performClick().assertIsFocused()
        draft.performClick().performTextReplacement("New draft")
        draft.performTextInputSelection(TextRange(1, 4))
        draft.performTextInputSelection(TextRange(3))
        search.performClick().assertIsFocused()
        back()
        search.assertDoesNotExist()
        val data = draft.fetchSemanticsNode().config
        assertEquals("New draft", data[SemanticsProperties.EditableText].text)
        assertEquals(TextRange(3), data[SemanticsProperties.TextSelectionRange])
    }

    @Test @Config(application = SqliteNavigationFixture::class, qualifiers = "zh-rCN-w407dp-h915dp-night-mdpi")
    fun closeFindWithDraftFocusedKeepsReversedRange() {
        val range = TextRange(7, 2)
        val draft = openFindFromDraft(range)
        draft.assertIsFocused()
        closeFindButton().performTouchInput { click() }
        assertDraftAfterFind(draft, "Existing draft", range)
    }

    @Test @Config(application = SqliteNavigationFixture::class, qualifiers = "en-rUS-w407dp-h915dp-night-mdpi")
    fun closeFindAfterReselectingEditedDraftKeepsNewRange() {
        val draft = openFindFromDraft(TextRange(2, 7))
        tag("chat-find-editor").performClick().performTextReplacement("fixture")
        screen.onNodeWithText("1/2").assertIsDisplayed()
        draft.performClick().performTextReplacement("Edited draft")
        val range = TextRange(1, 5)
        draft.performTextInputSelection(range)
        draft.assertIsFocused()
        closeFindButton().performTouchInput { click() }
        assertDraftAfterFind(draft, "Edited draft", range)
    }

    @Test @Config(application = SqliteNavigationFixture::class, qualifiers = "en-rUS-w407dp-h915dp-night-mdpi")
    fun closeFindInSameFrameAsReversedSelection() = selectAndCloseInOneFrame(TextRange(6, 1))

    @Test @Config(application = SqliteNavigationFixture::class, qualifiers = "en-rUS-w407dp-h915dp-night-mdpi")
    fun closeAttachmentFindInSameFrameAsCaretMove() = selectAndCloseInOneFrame(TextRange(3), attachment = true)

    private fun selectAndCloseInOneFrame(range: TextRange, attachment: Boolean = false) {
        val draft = openFindFromDraft(TextRange(2, 7), attachment)
        tag("chat-find-editor").performClick().assertIsFocused()
        draft.performClick().performTextInputSelection(TextRange(1, 5))
        draft.assertIsFocused()
        // No idle or recomposition between the user's final selection and closing Find.
        val select = checkNotNull(draft.fetchSemanticsNode().config[SemanticsActions.SetSelection].action)
        val close = checkNotNull(closeFindButton().fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        screen.runOnUiThread {
            check(select(range.start, range.end, true))
            check(close())
        }
        assertDraftAfterFind(draft, "Existing draft", range)
    }

    @Test @Config(application = SqliteNavigationFixture::class, qualifiers = "en-rUS-w407dp-h915dp-night-mdpi")
    fun closeFindWhileReplacingDraftInSameFrame() = editAndCloseInOneFrame("New")

    @Test @Config(application = SqliteNavigationFixture::class, qualifiers = "en-rUS-w407dp-h915dp-night-mdpi")
    fun closeFindWhileClearingDraftInSameFrame() = editAndCloseInOneFrame("")

    private fun editAndCloseInOneFrame(text: String) {
        val draft = openFindFromDraft(TextRange(2, 7))
        val replace = checkNotNull(draft.assertIsFocused().fetchSemanticsNode().config[SemanticsActions.SetText].action)
        val close = checkNotNull(closeFindButton().fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        screen.runOnUiThread {
            check(replace(AnnotatedString(text)))
            check(close())
        }
        assertDraftAfterFind(draft, text, TextRange(text.length))
    }

    private fun openFindFromDraft(range: TextRange, attachment: Boolean = false): SemanticsNodeInteraction {
        openFixture("Reading")
        val draft = screen.onNode(hasTestTag("chat-draft-editor") and hasSetTextAction())
        draft.performClick()
        keyboard(240)
        draft.performSemanticsAction(SemanticsActions.SetSelection) { check(it(range.start, range.end, true)) }
        if (attachment) {
            tag("chat-composer-attach").performTouchInput { click() }
            keyboard(0)
            tag("chat-attachments-page").assertIsDisplayed()
            screen.onNodeWithText(screen.activity.getString(R.string.chat_find_in_page)).performTouchInput { click() }
        } else {
            tag("header-more").performTouchInput { click() }
            screen.onNode(hasText(screen.activity.getString(R.string.header_find)) and hasAnyAncestor(isPopup()))
                .performTouchInput { click() }
        }
        tag("chat-find-editor").assertIsDisplayed()
        assertEquals(range, draft.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
        return draft
    }

    private fun closeFindButton() =
        screen.onNodeWithContentDescription(screen.activity.getString(R.string.chat_find_close)).assertIsDisplayed()

    private fun assertDraftAfterFind(draft: SemanticsNodeInteraction, text: String, range: TextRange) {
        fun checkDraft() {
            val config = draft.assertIsNotFocused().fetchSemanticsNode().config
            assertEquals(text, config[SemanticsProperties.EditableText].text)
            assertEquals(range, config[SemanticsProperties.TextSelectionRange])
        }
        tag("chat-find-editor").assertDoesNotExist()
        checkDraft()
        screen.mainClock.advanceTimeByFrame()
        keyboard(0)
        screen.mainClock.advanceTimeBy(640)
        checkDraft()
        screen.runOnIdle { assertEquals(text, model().state.value.draft.text) }
        draft.performClick().performTextInputSelection(TextRange(0))
        assertEquals(TextRange(0), draft.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
    }

    private fun checkFindSelection(
        label: String, systemBack: Boolean, attachment: Boolean = false, selection: TextRange = TextRange(2, 7),
    ) {
        openFixture("Reading")
        val draft = screen.onNode(hasTestTag("chat-draft-editor") and hasSetTextAction())
        fun checkDraft() {
            val data = draft.assertContentDescriptionEquals(label).fetchSemanticsNode().config
            assertEquals("Existing draft", data[SemanticsProperties.EditableText].text)
            assertEquals(selection, data[SemanticsProperties.TextSelectionRange])
        }
        draft.performClick()
        keyboard(240)
        // performTextInputSelection orders the endpoints by min/max. Keep the direction here.
        draft.performSemanticsAction(SemanticsActions.SetSelection) {
            check(it(selection.start, selection.end, true))
        }
        draft.assertIsFocused()
        checkDraft()
        if (attachment) {
            tag("chat-composer-attach").performTouchInput { click() }
            keyboard(0)
            tag("chat-attachments-page").assertIsDisplayed()
            screen.onNodeWithText(screen.activity.getString(R.string.chat_find_in_page)).performTouchInput { click() }
        } else {
            tag("header-more").performTouchInput { click() }
            screen.onNode(hasText(screen.activity.getString(R.string.header_find)) and hasAnyAncestor(isPopup()))
                .performTouchInput { click() }
        }
        val search = tag("chat-find-editor").assertIsDisplayed()
        search.performClick().assertIsFocused()
        draft.assertIsNotFocused()
        checkDraft()
        search.performTextReplacement("no-such-result")
        screen.onNodeWithText("0/0").assertIsDisplayed()
        search.performTextClearance()
        checkDraft()
        search.performTextReplacement("fixture")
        screen.onNodeWithText("1/2").assertIsDisplayed()
        checkDraft()
        if (systemBack) {
            keyboard(0)
            back()
        } else screen.onNodeWithContentDescription(screen.activity.getString(R.string.chat_find_close))
            .performTouchInput { click() }
        search.assertDoesNotExist()
        checkDraft()
        screen.mainClock.advanceTimeBy(512)
        checkDraft()
        draft.performClick().performTextInputSelection(TextRange(1))
        assertEquals(TextRange(1), draft.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
    }

    @Test @Config(application = SqliteNavigationFixture::class, qualifiers = "en-rUS-w407dp-h915dp-night-mdpi")
    fun homeActionsOpenTimelineAndSearchTheCurrentChatFromItsAttachmentPanel() {
        openFixture("Reading")
        val draft = screen.onNode(hasTestTag("chat-draft-editor") and hasSetTextAction())
        val plus = tag("chat-composer-attach")
        val panel = tag("chat-attachments-page")
        screen.onNodeWithContentDescription(screen.activity.getString(R.string.header_actions)).assertHasClickAction()
        tag("header-new-icon").assertDoesNotExist()
        tag("header-action-divider").assertDoesNotExist()
        tag("thread-indicator").assertHasClickAction()
        navigationFrame("home-actions")
        screen.onNodeWithContentDescription(screen.activity.getString(R.string.conversation_timeline)).performTouchInput { click() }
        tag("thread-timeline").assertIsDisplayed()
        navigationFrame("timeline-actions")
        screen.returnFromTimeline()
        draft.performClick()
        keyboard(240)
        draft.performTextInputSelection(TextRange(2, 7))
        plus.performTouchInput { click() }
        keyboard(0)
        panel.assertIsDisplayed()
        back()
        draft.assertIsFocused().assertTextContains("Existing draft")
        assertEquals(TextRange(2, 7), draft.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
        keyboard(240)
        back()
        keyboard(0)
        plus.performTouchInput { click() }
        panel.assertIsDisplayed()
        val actions = listOf("Camera", "Images", "Upload file")
        val labels = screen.onAllNodes(hasAnyAncestor(hasTestTag("chat-attachments-page")) and
            SemanticsMatcher.keyIsDefined(SemanticsProperties.Text), useUnmergedTree = true).fetchSemanticsNodes()
            .flatMap { node -> node.config[SemanticsProperties.Text].map { it.text } }
        assertEquals(actions + "Find in page", labels)
        val tiles = actions.map { label -> screen.onNode(hasText(label) and hasClickAction())
            .assertIsDisplayed().fetchSemanticsNode().boundsInWindow }
        assertTrue(tiles.zipWithNext().all { (a, b) -> a.right <= b.left + 1 && a.top == b.top && abs(a.width - b.width) <= 1 })
        navigationFrame("attachment-actions")
        val grip = tag("chat-attachments-grip").fetchSemanticsNode().boundsInRoot.center
        val height = tag("composer-capsule").fetchSemanticsNode().boundsInRoot.height
        screen.onRoot().performTouchInput { swipe(grip, grip + Offset(0f, height * .65f), 400) }
        panel.assertDoesNotExist()
        draft.assertIsNotFocused().assertTextContains("Existing draft")
        plus.performTouchInput { click() }
        screen.onNodeWithText("Find in page").performTouchInput { click() }
        panel.assertDoesNotExist()
        val search = tag("chat-find-editor")
        val hint = screen.onNode(hasText("Find in page") and hasAnyAncestor(hasTestTag("chat-find-editor")), useUnmergedTree = true)
        assertChatTextStyle(layoutStyle(hint))
        search.performClick().performTextInput("fixture")
        assertChatTextStyle(layoutStyle(search))
        screen.onNodeWithText("1/2").assertIsDisplayed()
        screen.onNodeWithContentDescription(screen.activity.getString(R.string.chat_find_next)).performTouchInput { click() }
        screen.onNodeWithText("2/2").assertIsDisplayed()
        tag("page-search-editor").assertDoesNotExist()
        screen.onNodeWithContentDescription(screen.activity.getString(R.string.chat_find_close)).performTouchInput { click() }
        draft.assertTextContains("Existing draft")
    }

    @Test @Config(application = PickerFixture::class)
    fun attachmentChoicesUseTheirRealActivityContractsAndPreserveTheDraft() {
        openFixture("Reading")
        val activity = screen.activity
        requireNotNull(activity.contentResolver.acquireContentProviderClient("${activity.packageName}.images")).close()
        val host = shadowOf(activity)
        fun launch(label: String): Intent {
            tag("chat-composer-attach").performTouchInput { click() }
            screen.onNodeWithText(label).performTouchInput { click() }
            return requireNotNull(host.nextStartedActivityForResult).intent
        }
        for ((label, mime) in listOf("Images" to "image/*", "Upload file" to "*/*")) {
            val intent = launch(label)
            assertEquals(Intent.ACTION_OPEN_DOCUMENT, intent.action)
            assertArrayEquals(arrayOf(mime), intent.getStringArrayExtra(Intent.EXTRA_MIME_TYPES))
            assertTrue(intent.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false))
            screen.runOnIdle { host.receiveResult(intent, Activity.RESULT_CANCELED, null) }
        }
        val capture = launch("Camera")
        assertEquals(MediaStore.ACTION_IMAGE_CAPTURE, capture.action)
        @Suppress("DEPRECATION")
        val output = requireNotNull(capture.getParcelableExtra<Uri>(MediaStore.EXTRA_OUTPUT))
        assertEquals(activity.packageName + ".images", output.authority)
        assertEquals("camera", output.pathSegments.first())
        screen.runOnIdle {
            val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
            try {
                activity.contentResolver.openOutputStream(output)!!.use { assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 85, it)) }
            } finally { bitmap.recycle() }
            host.receiveResult(capture, Activity.RESULT_OK, Intent())
        }
        screen.runOnIdle {
            val draft = model().state.value.draft
            assertEquals("Existing draft", draft.text)
            assertEquals(output.toString(), draft.attachments.single().uri)
        }
        val cancelled = launch("Camera")
        screen.runOnIdle { host.receiveResult(cancelled, Activity.RESULT_CANCELED, Intent()) }
        screen.runOnIdle {
            assertEquals(1, java.io.File(activity.filesDir, "camera-attachments").listFiles()!!.size)
            assertEquals(1, model().state.value.draft.attachments.size)
        }
        val galleryFile = java.io.File(activity.cacheDir, "copies/gallery.jpg").apply {
            parentFile!!.mkdirs()
            activity.contentResolver.openInputStream(output)!!.use { input -> outputStream().use { input.copyTo(it) } }
        }
        val note = java.io.File(activity.cacheDir, "copies/note.txt").apply { writeText("Local attachment fixture") }
        val authority = "fixture.documents"
        val sources = listOf(galleryFile, note).associateBy { Uri.parse("content://$authority/openable/" + it.name) }
        val provider = object : android.content.ContentProvider() {
            override fun onCreate() = true
            override fun getType(uri: Uri) = if (sources.getValue(uri) == galleryFile) "image/jpeg" else "text/plain"
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                selectionArgs: Array<out String>?, sortOrder: String?) =
                android.database.MatrixCursor(arrayOf(android.provider.OpenableColumns.DISPLAY_NAME, android.provider.OpenableColumns.SIZE)).apply {
                    val file = sources.getValue(uri)
                    addRow(arrayOf<Any>(file.name, file.length()))
                }
            override fun openFile(uri: Uri, mode: String): android.os.ParcelFileDescriptor {
                check(mode == "r" && uri in (activity.application as PickerFixture).granted)
                return android.os.ParcelFileDescriptor.open(sources.getValue(uri), android.os.ParcelFileDescriptor.MODE_READ_ONLY)
            }
            override fun insert(uri: Uri, values: android.content.ContentValues?): Uri? = error("read only")
            override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = error("read only")
            override fun update(uri: Uri, values: android.content.ContentValues?, selection: String?, selectionArgs: Array<out String>?) = error("read only")
        }
        provider.attachInfo(activity, android.content.pm.ProviderInfo().apply { this.authority = authority })
        org.robolectric.shadows.ShadowContentResolver.registerProviderInternal(authority, provider)
        for ((uri, source) in sources) {
            val request = launch(if (source == galleryFile) "Images" else "Upload file")
            screen.runOnIdle {
                (activity.application as PickerFixture).granted += uri
                host.receiveResult(request, Activity.RESULT_OK, Intent().setData(uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
            }
            screen.waitUntil(10_000) {
                shadowOf(Looper.getMainLooper()).idle()
                model().state.value.draft.attachments.any { it.name == source.name }
            }
            val selected = model().state.value.draft.attachments.single { it.name == source.name }
            assertEquals(provider.getType(uri), selected.mimeType)
            assertEquals(activity.packageName + ".images", Uri.parse(selected.uri).authority)
            assertNotEquals(uri.toString(), selected.uri)
            assertArrayEquals(source.readBytes(), activity.contentResolver.openInputStream(Uri.parse(selected.uri))!!.use { it.readBytes() })
        }
        assertEquals("Existing draft", model().state.value.draft.text)
    }

    @Test fun chatStaysUnderTheMovingDrawerOnFastAndSlowSwipes() {
        openFixture("Reading")
        val root = screen.onRoot()
        val width = root.fetchSemanticsNode().size.width
        // Keep the actual message's coordinates even when the overlay hides Chat from accessibility.
        val text = screen.onNodeWithText("A fixture question", useUnmergedTree = true).assertIsDisplayed()
            .fetchSemanticsNode().layoutInfo.coordinates
        fun messagePosition() = screen.runOnUiThread { check(text.isAttached); text.localToWindow(Offset.Zero) }
        val original = messagePosition()
        navigationFrame("drawer-overlay-closed")
        val clock = screen.mainClock
        clock.autoAdvance = false
        try {
            for (stepMs in listOf(12L, 90L)) {
                root.performTouchInput { down(percentOffset(.07f, .5f)) }
                for (x in listOf(.17f, .32f, .59f, .92f)) {
                    root.performTouchInput { moveTo(percentOffset(x, .5f), stepMs) }
                    clock.advanceTimeByFrame()
                    if (x == .32f) {
                        assertTrue("Held drawer should be partially visible", exposedDrawerWidth() in 1f..width * .45f)
                        if (stepMs == 12L) navigationFrame("drawer-overlay-held")
                    }
                    assertEquals("The message stays fixed under the moving sheet, step=$stepMs x=$x", original, messagePosition())
                }
                root.performTouchInput { up() }
                clock.advanceTimeBy(600)
                assertTrue("Swipe opened the visible sheet", exposedDrawerWidth() > width * .7f)
                assertEquals(original, messagePosition())
                if (stepMs == 12L) navigationFrame("drawer-overlay-open")
                root.performTouchInput { click(percentOffset(.95f, .50f)) }
                clock.advanceTimeBy(600)
                assertEquals("Tapping the scrim closes the sheet", 0f, exposedDrawerWidth(), 0f)
                assertEquals(original, messagePosition())
            }
        } finally { clock.autoAdvance = true }
    }

    @Test fun drawerSearchRequiresATapWhenOpeningWithALaggingIme() {
        openFixture("Reading")
        val root = screen.onNode(isRoot() and hasAnyDescendant(hasTestTag("drawer-workspace")), useUnmergedTree = true)
        val field = screen.onNode(hasSetTextAction() and hasTestTag("chat-draft-editor"))
        val filter = hasSetTextAction() and hasContentDescription(screen.activity.getString(R.string.drawer_search))
        val ime = shadowOf(screen.activity.getSystemService(InputMethodManager::class.java))
        val selection = TextRange(7)
        val clock = screen.mainClock
        for (stepMs in listOf(12L, 90L)) {
            field.performClick().performTextInputSelection(selection)
            field.assertIsFocused()
            keyboard(300)
            screen.waitForIdle()
            assertTrue("The chat input opened the platform keyboard", ime.isSoftInputVisible)
            val visibility = mutableListOf<Boolean>()
            ime.setSoftInputVisibilityHandler { visible -> visibility += visible }
            fun checkPassive(phase: String) {
                val nodes = screen.onAllNodes(filter, useUnmergedTree = true).fetchSemanticsNodes()
                assertFalse("Drawer search stole focus during $phase, step=$stepMs",
                    nodes.any { it.config.contains(SemanticsProperties.Focused) && it.config[SemanticsProperties.Focused] })
                assertFalse("Keyboard reopened during $phase, step=$stepMs: $visibility", true in visibility)
            }
            clock.autoAdvance = false
            try {
                root.performTouchInput { down(percentOffset(.07f, .47f)) }
                val flick = stepMs == 12L
                val stops = if (flick) listOf(.13f, .20f, .29f, .40f) else listOf(.21f, .34f, .55f, .73f, .94f)
                for (x in stops) {
                    root.performTouchInput { moveTo(percentOffset(x, .47f), stepMs) }
                    clock.advanceTimeByFrame()
                    checkPassive("held at $x")
                }
                if (flick) {
                    val sheetWidth = tag("drawer-sheet").fetchSemanticsNode().size.width
                    assertTrue("Velocity must open the drawer from below its midpoint", exposedDrawerWidth() in 1f..(sheetWidth / 2f - 1f))
                    field.assertIsFocused()
                }
                root.performTouchInput { up() }
                repeat(28) {
                    clock.advanceTimeByFrame()
                    checkPassive("settling frame $it")
                }
                assertTrue("Drawer stays open despite the old 300dp IME inset", exposedDrawerWidth() > screen.activity.window.decorView.width * .7f)
                screen.onNode(hasTestTag("chat-draft-editor") and hasSetTextAction(), useUnmergedTree = true)
                    .assertIsNotFocused()
                assertTrue("Opening the drawer hid the source keyboard: $visibility", false in visibility)
                assertFalse("The keyboard remains hidden until search is tapped", ime.isSoftInputVisible)
                keyboard(0)
                clock.advanceTimeBy(240)
                checkPassive("after the delayed inset clears")
            } finally {
                ime.setSoftInputVisibilityHandler { }
                clock.autoAdvance = true
            }
            val search = screen.onNode(filter)
            search.assertIsNotFocused().performTouchInput { click() }
            search.assertIsFocused().performTextReplacement("Reading")
            search.assertTextContains("Reading")
            assertEquals("Searching never edits the chat draft", "Existing draft", model().state.value.draft.text)
            root.performTouchInput { click(percentOffset(.96f, .47f)) }
            field.assertIsDisplayed().assertTextContains("Existing draft")
            assertEquals(selection, field.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
        }
    }

    @Test fun reversingAShallowDrawerDragKeepsTheComposerFocused() {
        openFixture("Reading")
        val root = screen.onNode(isRoot() and hasAnyDescendant(hasTestTag("drawer-workspace")), useUnmergedTree = true)
        val field = screen.onNode(hasSetTextAction() and hasTestTag("chat-draft-editor"))
        val selection = TextRange(3, 7)
        field.performClick().performTextInputSelection(selection)
        field.assertIsFocused()
        keyboard(300)
        val clock = screen.mainClock
        clock.autoAdvance = false
        try {
            root.performTouchInput {
                down(percentOffset(.07f, .46f))
                moveTo(percentOffset(.17f, .46f), 120)
                moveTo(percentOffset(.29f, .46f), 120)
            }
            clock.advanceTimeByFrame()
            assertTrue("Held below the opening threshold", exposedDrawerWidth() in 1f..screen.activity.window.decorView.width * .30f)
            field.assertIsFocused()
            root.performTouchInput { moveTo(percentOffset(.08f, .46f), 160); up() }
            clock.advanceTimeBy(600)
            assertEquals(0f, exposedDrawerWidth(), 0f)
            field.assertIsFocused().assertTextContains("Existing draft")
            assertEquals(selection, field.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
        } finally { clock.autoAdvance = true }
    }

    @Test fun drawerSearchHintAndTypedQueryUseTheComposerSize() {
        openFixture("Reading")
        tag("header-drawer-capsule").performTouchInput { click() }
        val hint = screen.activity.getString(io.hydrion.hub.R.string.drawer_search)
        val field = screen.onNode(hasSetTextAction() and hasContentDescription(hint))
        assertChatTextStyle(layoutStyle(screen.onNodeWithText(hint, useUnmergedTree = true)))
        field.performClick().performTextInput("Reading")
        assertChatTextStyle(layoutStyle(field))
    }

    @Test fun drawerLongPressOffersRenamePinAndDeleteForTheOpenChat() {
        openFixture("Reading")
        tag("header-drawer-capsule").performTouchInput { click() }
        tag("drawer-conversation-list").performScrollToNode(hasText("Reading"))
        screen.onNode(hasText("Reading") and hasClickAction() and hasAnyAncestor(hasTestTag("drawer-conversation-list")))
            .performTouchInput { longClick() }
        for (action in listOf(R.string.drawer_rename, R.string.drawer_pin, R.string.drawer_delete)) {
            screen.onNode(hasText(screen.activity.getString(action)) and hasClickAction())
                .performScrollTo().assertIsDisplayed().assertIsEnabled()
        }
    }
    private fun systemScale(scale: Float) = ReflectionHelpers.callStaticMethod<Any?>(ValueAnimator::class.java, "setDurationScale",
        ReflectionHelpers.ClassParameter.from(Float::class.javaPrimitiveType, scale))
    private fun openFixture(id: String) {
        val vm = screen.runOnIdle { model() }
        screen.waitUntil(10000) {
            shadowOf(Looper.getMainLooper()).idle()
            vm.workspaceLoad.value == WorkspaceLoad.Ready
        }
        screen.runOnIdle {
            assertTrue("Missing fixture $id in ${screen.activity.application.javaClass.simpleName}: ${vm.state.value.history.map { it.id }}",
                vm.state.value.history.any { it.id == id })
            vm.openConversation(id)
        }
        val title = vm.state.value.current.title
        screen.waitUntil(10000) {
            shadowOf(Looper.getMainLooper()).idle()
            screen.onAllNodes(hasText(title) and hasAnyAncestor(hasTestTag("conversation-chip")), useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun assertProfileInputLabelRemoved() {
        for (label in listOf(R.string.context_estimated, R.string.context_reported, R.string.context_unreported)) {
            tag("profile-thread").assert(!hasAnyDescendant(hasText(screen.activity.getString(label))))
        }
    }

    @Test fun profileDisclosuresKeepRowsFixedAndRevealFromTheTop() {
        openFixture("Reading")
        chip().performTouchInput { click() }
        tag("thread-context-bar").assertIsDisplayed()
        fun checkMotion(header: String, first: String, next: String) {
            val toggle = tag(header).assertIsDisplayed()
            val heading = toggle.fetchSemanticsNode().boundsInRoot
            fun followingTop() = tag(next).fetchSemanticsNode().positionInRoot.y
            fun tapAndSample() {
                toggle.performTouchInput { click() }
                // Let the subcomposed profile complete its Android layout after each frame.
                repeat(5) {
                    screen.mainClock.advanceTimeByFrame()
                    screen.waitForIdle()
                }
            }
            val closed = followingTop()
            screen.mainClock.autoAdvance = false
            try {
                tapAndSample()
                toggle.assert(hasStateDescription(screen.activity.getString(R.string.turn_expanded)))
                val row = tag(first).assertIsDisplayed()
                val opening = row.fetchSemanticsNode().boundsInRoot
                val halfway = followingTop()
                screen.mainClock.advanceTimeBy(400)
                val opened = followingTop()
                val resting = row.fetchSemanticsNode().boundsInRoot
                assertTrue(closed < halfway && halfway < opened)
                assertEquals(resting.topLeft, opening.topLeft)
                assertEquals(resting.width, opening.width, 1f)
                tapAndSample()
                toggle.assert(hasStateDescription(screen.activity.getString(R.string.turn_collapsed)))
                val closing = row.fetchSemanticsNode().boundsInRoot
                assertTrue(followingTop() > closed && followingTop() < opened)
                assertEquals(resting.topLeft, closing.topLeft)
                assertEquals(resting.width, closing.width, 1f)
                assertEquals(heading, toggle.fetchSemanticsNode().boundsInRoot)
                screen.mainClock.advanceTimeBy(400)
                row.assertDoesNotExist()
                assertEquals(closed, followingTop(), 1f)
            } finally { screen.mainClock.autoAdvance = true }
        }
        checkMotion("thread-context", "context-part-Cached", "profile-manage-card")
        checkMotion("profile-manage-context", "profile-context-auto", "profile-environment")
    }

    @Test @Config(qualifiers = "zh-rCN-w400dp-h869dp-night-xxhdpi")
    fun profileShowsTheCurrentThreadsInputAndItsAvailableBreakdown() {
        openFixture("Reading")
        screen.runOnUiThread {
            val content = screen.activity.findViewById<View>(android.R.id.content)
            val bars = WindowInsetsCompat.Type.statusBars()
            ViewCompat.dispatchApplyWindowInsets(content, WindowInsetsCompat.Builder()
                .setInsets(bars, Insets.of(0, 144, 0, 0)).setVisible(bars, true).build())
        }
        val owner = screen.runOnIdle { model().state.value }
        navigationFrame("profile-header")
        val context = tag("thread-context")
        val manage = tag("profile-manage-context")
        val collapsed = hasStateDescription(screen.activity.getString(R.string.turn_collapsed))
        val expanded = hasStateDescription(screen.activity.getString(R.string.turn_expanded))
        fun show() {
            chip().performTouchInput { click() }
            tag("thread-context-bar").assertIsDisplayed()
            tag("context-segments").assert(hasAnyAncestor(hasTestTag("profile-thread")))
            context.assertHasClickAction().assert(collapsed)
            manage.assertHasClickAction().assert(collapsed)
            tag("context-part-Free").assertDoesNotExist()
            tag("profile-history-estimate").assertDoesNotExist()
            assertProfileInputLabelRemoved()
            context.performTouchInput { click() }
            context.assert(expanded)
            manage.assert(collapsed)
            assertProfileInputLabelRemoved()
        }
        show()
        tag("context-part-Messages").assertDoesNotExist()
        tag("context-part-Unattributed").assertDoesNotExist()
        tag("context-part-Cached").assert(hasAnyDescendant(hasText("90"))).assert(hasAnyDescendant(hasText("9%")))
        tag("context-part-Uncached").assert(hasAnyDescendant(hasText("110"))).assert(hasAnyDescendant(hasText("11%")))
        tag("context-part-Free").assert(hasAnyDescendant(hasText("800")))
        val bar = tag("context-segments").fetchSemanticsNode().boundsInRoot
        paintedFrame { pixels ->
            fun at(f: Float) = pixels.getPixel((bar.left + bar.width * f).roundToInt(), bar.center.y.roundToInt())
            assertNotEquals(at(.04f), at(.14f))
            assertNotEquals(at(.18f), at(.22f))
            assertEquals(at(.22f), at(.85f))
        }
        navigationFrame("profile-receipt")
        val rows = listOf("auto", "compress", "history", "images", "clear").map { tag("profile-context-" + it) }
        rows.forEach { it.assertDoesNotExist() }
        manage.performScrollTo().performTouchInput { click() }
        manage.assert(expanded)
        context.assert(expanded).performTouchInput { click() }
        context.assert(collapsed).assert(hasAnyDescendant(hasText("200 / 1,000", substring = true)))
        tag("context-part-Cached").assertDoesNotExist()
        tag("context-segments").assertIsDisplayed()
        manage.assert(expanded)
        rows.last().performScrollTo().assertIsDisplayed()
        navigationFrame("profile-context-management")
        val card = tag("profile-manage-card").assert(!hasClickAction())
        val frame = card.fetchSemanticsNode().boundsInWindow.roundToIntRect()
        val header = manage.fetchSemanticsNode().boundsInWindow.roundToIntRect()
        val options = rows.map { it.fetchSemanticsNode().boundsInWindow.roundToIntRect() }
        assertEquals(frame.top, header.top)
        assertEquals(frame.width, header.width)
        assertTrue(options.all { it.top >= header.bottom && it.bottom < frame.bottom &&
            it.left > frame.left && frame.right - it.right == it.left - frame.left })
        // The gutter belongs to the same surface from the heading through the last option.
        paintedFrame { image ->
            val x = (frame.left + options.first().left) / 2
            val fill = image.getPixel(x, header.center.y)
            assertNotEquals(image.getPixel(frame.left - 2, header.center.y), fill)
            assertEquals(fill, image.getPixel(frame.center.x, header.bottom))
            for (option in options) assertEquals(fill, image.getPixel(x, option.center.y))
        }
        for (row in rows) {
            row.assertIsNotEnabled().assert(!hasClickAction()).performTouchInput { click() }
            screen.onNode(isDialog()).assertDoesNotExist()
            screen.onNode(isPopup()).assertDoesNotExist()
        }
        manage.performScrollTo().performTouchInput { click() }
        rows.forEach { it.assertDoesNotExist() }
        assertEquals(manage.fetchSemanticsNode().boundsInRoot, card.fetchSemanticsNode().boundsInRoot)
        context.assert(collapsed)
        navigationFrame("profile-summary")
        tag("thread-profile").assertIsDisplayed()
        tag("chat-tools-group:agent-tools").performScrollTo().assertIsDisplayed()
        navigationFrame("profile-controls")
        back()
        assertEquals(owner.current, screen.runOnIdle { model().state.value.current })
        assertEquals(owner.draft, screen.runOnIdle { model().state.value.draft })
        openFixture("Unknown")
        show()
        tag("context-part-Unattributed").assert(hasAnyDescendant(hasText("27")))
        tag("context-part-Free").assert(hasStateDescription(screen.activity.getString(R.string.context_unmeasured)))
        back()
        openFixture("Over")
        show()
        tag("context-part-Unattributed").assert(hasAnyDescendant(hasText("125%")))
        tag("context-part-Free").assert(hasAnyDescendant(hasText("0")))
        back()
        openFixture("Total only")
        show()
        tag("context-part-Unattributed").assertDoesNotExist()
        for (key in listOf("Free", "Messages", "Tools", "Skills", "System", "Memory", "Search", "Attachments")) {
            tag("context-part-" + key).assert(hasStateDescription(screen.activity.getString(R.string.context_unmeasured)))
            screen.onAllNodes(hasAnyAncestor(hasTestTag("context-part-" + key)) and hasText("—"),
                useUnmergedTree = true).assertCountEquals(1)
        }
        tag("profile-history-estimate").assertExists()
        navigationFrame("profile-unmeasured")
    }

    @Test @Config(qualifiers = "zh-rCN-w400dp-h869dp-night-xxhdpi")
    fun profileSegmentsUseAnEstimateOnlyUntilTheProviderReports() {
        openFixture("Reading")
        val estimate = RequestInputEstimate(messages = 200, system = 100, tools = 50)
        val reading = androidx.compose.runtime.mutableStateOf(ContextUsage(null, 1000, estimate))
        val profile = ThreadProfileState().apply { show(ProfileEntry.Title) }
        val panel = WorkspacePanelState()
        screen.runOnIdle {
            val vm = model()
            val chat = vm.state.value.current
            val agent = vm.state.value.assistants.first { it.id == chat.assistantId }
            screen.activity.setContent {
                HydrionTheme {
                    ProvideMessageStyle {
                        ThreadProfile(vm, profile, panel, chat, agent, chat.title, null, null,
                            connectionInfo(null, null, null), reading.value, null, null, null, null)
                    }
                }
            }
        }
        fun count(key: String, expected: String) =
            tag("context-part-" + key).assert(hasAnyDescendant(hasText(expected)))
        val context = tag("thread-context")
        context.assert(hasAnyDescendant(hasText("≈350 / 1,000", substring = true)))
        tag("context-part-Messages").assertDoesNotExist()
        assertProfileInputLabelRemoved()
        context.performTouchInput { click() }
        assertProfileInputLabelRemoved()
        count("Messages", "200")
        count("Tools", "50")
        count("System", "100")
        count("Free", "650")
        tag("context-part-Unattributed").assertDoesNotExist()
        val bar = tag("context-segments").fetchSemanticsNode().boundsInRoot
        paintedFrame { pixels ->
            val keys = listOf(.1f, .22f, .3f, .45f)
            val colors = keys.map { pixels.getPixel((bar.left + bar.width * it).roundToInt(), bar.center.y.roundToInt()) }
            assertEquals(4, colors.distinct().size)
        }
        navigationFrame("profile-estimate")
        tag("profile-manage-context").performScrollTo().performTouchInput { click() }
        tag("thread-profile").performTouchInput {
            down(percentOffset(.65f, .72f))
            moveTo(percentOffset(.65f, .43f), 280)
            advanceEventTime(240)
            up()
        }
        tag("profile-context-clear").assertIsDisplayed()
        navigationFrame("profile-manage-estimate")
        screen.runOnIdle { reading.value = reading.value.copy(reported = TokenUsage(inputTokens = 230)) }
        context.assert(hasAnyDescendant(hasText("230 / 1,000", substring = true)))
        context.assert(!hasAnyDescendant(hasText("≈", substring = true)))
        assertProfileInputLabelRemoved()
        for (part in listOf("Messages", "Tools", "System")) tag("context-part-" + part).assertDoesNotExist()
        count("Unattributed", "230")
        count("Free", "770")
    }

    @Test @Config(qualifiers = "en-rUS-w400dp-h869dp-night-xxhdpi")
    fun unboundWorkspaceKeepsTheSameCircularSurfacesForAllThreeProfileActions() {
        openFixture("missing-binding")
        chip().performTouchInput { click() }
        for (name in listOf("profile-back", "profile-more")) {
            val button = tag(name).assertIsDisplayed().fetchSemanticsNode().boundsInWindow.roundToIntRect()
            paintedFrame { image ->
                assertHeaderGlassTint(image.getPixel(button.center.x, button.top + 5), name)
                assertFlatChatEdges(image, button, name, density = screen.density.density)
            }
        }
        tag("profile-action:Settings").performScrollTo().assertIsEnabled()
        tag("profile-action:Files").assertIsNotEnabled()
        tag("profile-action:Terminal").assertIsNotEnabled()
        val centers = listOf("Settings", "Files", "Terminal").map {
            tag("profile-action:$it").assertIsDisplayed().fetchSemanticsNode().boundsInRoot.center
        }
        val colors = io.hydrion.hub.ui.conversationColors(MessageStyleStore(screen.activity).style.value.tone)
        // Probe outside the 18 dp glyph, inside the 36 dp circle and just beyond its diagonal.
        val offset = 14f * screen.density.density
        paintedFrame { bitmap ->
            for (center in centers) {
                fun pixel(x: Int, y: Int) = bitmap.getPixel((center.x + x * offset).roundToInt(),
                    (center.y + y * offset).roundToInt())
                for (sign in listOf(-1, 1)) {
                    assertEquals(colors.surfaceContainerHighest.toArgb(), pixel(sign, 0))
                    assertEquals(colors.surfaceContainerHighest.toArgb(), pixel(0, sign))
                    assertEquals(colors.surfaceContainer.toArgb(), pixel(sign, sign))
                    assertEquals(colors.surfaceContainer.toArgb(), pixel(sign, -sign))
                }
            }
        }
    }

    @Test fun opensFromTheChipAboveAFocusedDraftAndNavigatesToTheRealAssistantLimit() {
        openFixture("Reading")
        val field = screen.onNodeWithTag("chat-draft-editor")
        field.performClick().assertIsFocused().assertTextContains("Existing draft")
        val anchor = identity().fetchSemanticsNode().boundsInRoot
        holdChip()
        screen.onNodeWithText("200 / 1,000 · 20%").assertIsDisplayed()
        screen.onNodeWithTag("thread-created").assertTextContains("Not recorded")
        screen.onNodeWithTag("thread-active").assertTextContains("Last active")
        tag("thread-copy").assertHasClickAction()
        part(ContextPart.Unattributed).assertDoesNotExist()
        tag("header-assistant-avatar").assert(hasStateDescription("This request’s input · Server reported · 200 / 1000"))
        val panel = tag("context-window").fetchSemanticsNode().boundsInRoot
        assertTrue("anchor=$anchor panel=$panel", panel.top >= anchor.bottom && panel.left <= anchor.center.x && panel.right >= anchor.center.x)
        val density = screen.density.density
        assertEquals(12f * density, panel.left, 1f)
        assertEquals("The wide summary stays centred in the window", screen.activity.window.decorView.width / 2f, panel.center.x, 1f)
        tag("thread-copy").assertIsDisplayed()
        assertEquals(0f, summaryScroll().fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].maxValue(), 0f)
        tag("thread-copy").assertIsDisplayed()
        assertNull("Fully visible summary must have no painted scrollbar", scrollbarInk())
        println("Full summary: x=" + panel.left / density + ".." + panel.right / density + " dp, height=" + panel.height / density + " dp")
        assertEquals(anchor, identity().fetchSemanticsNode().boundsInRoot)
        val bar = tag("thread-context-bar").fetchSemanticsNode().boundsInRoot
        val bitmap = screen.runOnIdle { screen.activity.window.decorView.drawToBitmap() }
        fun ink(x: Float) = bitmap.getPixel((bar.left + bar.width * x).roundToInt(), bar.center.y.roundToInt())
        assertNotEquals(ink(.15f), ink(.30f))
        assertEquals(ink(.30f), ink(.90f))
        bitmap.recycle()
        field.assertIsFocused().performTextReplacement("Existing draft with edits")
        screen.onNodeWithText("200 / 1,000 · 20%").assertIsDisplayed()
        back()
        tag("context-window").assertDoesNotExist()
        field.assertIsFocused().assertTextContains("Existing draft with edits")
        holdChip()
        tag("thread-context").performScrollTo().performTouchInput { click() }
        screen.onNodeWithContentDescription("Limit chat context").assertIsDisplayed().assertIsOff().performClick()
        screen.onNode(hasSetTextAction() and hasText("64")).performTextReplacement("3")
        screen.onNodeWithText("Save").performClick()
        screen.runOnIdle {
            assertEquals(3, model().state.value.assistants.single().contextLimit)
            assertEquals("Existing draft with edits", model().state.value.draft.text)
        }
        holdChip()
        tag("header-actions-capsule").performTouchInput { click() }
        screen.onNodeWithText(screen.activity.getString(R.string.conversation_timeline)).performClick()
        tag("thread-timeline").assertIsDisplayed()
        tag("context-window").assertDoesNotExist()
    }

    @Test @Config(sdk = [35], application = ContextWindowFixture::class, qualifiers = "en-rUS-w320dp-h640dp-mdpi")
    fun narrowSummaryLeavesTheLiveEditorReachableWithAndWithoutTheKeyboard() {
        openFixture("Reading")
        val field = screen.onNodeWithTag("chat-draft-editor")
        val density = screen.density.density
        fun bounds(id: String) = tag(id).fetchSemanticsNode().boundsInRoot
        fun openAndMeasure(label: String): Float {
            val editor = bounds("composer-capsule")
            val message = bounds("message-turn-Reading-a")
            val anchor = identity().fetchSemanticsNode().boundsInRoot
            holdChip()
            val panel = bounds("context-window")
            assertEquals(12f * density, panel.left, 1f)
            assertEquals("v45 right edge on a 320 dp window", 308f * density, panel.right, 1f)
            assertEquals(anchor.bottom + 4f * density, panel.top, 1f)
            assertTrue("panel=$panel editor=$editor", editor.top - panel.bottom >= 12f * density - 1f)
            assertEquals(editor, bounds("composer-capsule"))
            assertEquals(message, bounds("message-turn-Reading-a"))
            println("$label: summary " + panel.width / density + " x " + panel.height / density +
                " dp, gap " + (editor.top - panel.bottom) / density + " dp")
            return panel.height
        }
        keyboard(0)
        val closedEditorTop = bounds("composer-capsule").top
        val closedHeight = openAndMeasure("IME hidden")
        val parkedPanelLeft = bounds("context-window").left
        assertTrue("The folded editor is inset further", parkedPanelLeft < bounds("composer-capsule").left)
        field.performTouchInput { click() }
        tag("context-window").assertDoesNotExist()
        field.assertIsFocused().performTextReplacement("Keep editing this draft")
        val caret = TextRange(4)
        field.performTextInputSelection(caret)
        keyboard(345)
        assertTrue("IME inset must actually move the editor", bounds("composer-capsule").top < closedEditorTop - 180f * density)
        val openHeight = openAndMeasure("IME shown")
        assertEquals("Both opened summaries use the actual expanded composer edge", bounds("composer-capsule").left, parkedPanelLeft, 1f)
        assertTrue(openHeight < closedHeight)
        val range = summaryScroll().fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
        assertEquals(0f, range.value(), 0f)
        val first = requireNotNull(scrollbarInk()) { "Scrollbar missing before first scroll" }
        assertEquals(first.track.first.toFloat(), first.thumb.first.toFloat(), 2f)
        assertEquals(openHeight / (openHeight + range.maxValue()), first.visibleShare, .025f)
        assertEquals(caret, field.assertIsFocused().fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
        field.performTextInput("!")
        tag("context-window").assertIsDisplayed()
        field.assertTextContains("Keep! editing this draft")
        keyboard(366)
        val smaller = bounds("context-window")
        assertTrue(smaller.height < openHeight)
        assertTrue(smaller.bottom <= bounds("composer-capsule").top - 12f * density + 1f)
        val top = requireNotNull(scrollbarInk())
        assertTrue(top.visibleShare < first.visibleShare)
        val scroll = summaryScroll()
        scroll.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, range.maxValue() / 2) }
        val middle = requireNotNull(scrollbarInk())
        assertEquals(.5f, range.value() / range.maxValue(), .02f)
        assertEquals(top.track, middle.track)
        assertEquals((middle.track.first + middle.track.last) / 2f, (middle.thumb.first + middle.thumb.last) / 2f, 2f)
        // On the shortest rail, subpixel translation changes the thresholded thumb by one pixel.
        assertEquals((top.thumb.last - top.thumb.first).toFloat(), (middle.thumb.last - middle.thumb.first).toFloat(), 1f)
        // Flick past the top edge of this now very short viewport, as on a compact phone.
        scroll.performTouchInput { swipe(center, center - Offset(0f, 96f * density), 105) }
        val bottom = requireNotNull(scrollbarInk())
        assertEquals(range.maxValue(), range.value(), 1f)
        assertEquals(bottom.track.last.toFloat(), bottom.thumb.last.toFloat(), 2f)
        tag("thread-copy").assertIsDisplayed()
        println("Painted scrollbar: first=" + first.thumb + ", resized=" + top.thumb +
            ", middle=" + middle.thumb + ", bottom=" + bottom.thumb + ", track=" + bottom.track)

        back()
        field.assertIsFocused().assertTextContains("Keep! editing this draft")
        screen.openInteractionContext()
        screen.onNodeWithText("Context preview").assertDoesNotExist()
        screen.onNodeWithText("Usage details").assertDoesNotExist()
        screen.onNodeWithText("Context Management").performScrollTo().performTouchInput { click() }
        screen.onNodeWithContentDescription("Limit chat context").assertIsDisplayed()
        screen.runOnIdle { assertEquals("Keep! editing this draft", model().state.value.draft.text) }
    }

    @Test @Config(sdk = [35], application = ContextWindowFixture::class, qualifiers = "zh-rCN-w360dp-h720dp")
    fun unknownLimitAndOverageRemainDistinctWithReducedMotionAndRealHeaderNavigation() {
        val previousScale = ValueAnimator.getDurationScale()
        val style = MessageStyleStore.shared(screen.activity)
        val original = style.style.value
        try {
            systemScale(0f)
            openFixture("Over")
            screen.runOnIdle { style.update { it.copy(tone = MessageTone.Light) } }
            // Finish the thread/appearance transition before measuring the reduced-motion popup.
            screen.waitForIdle()
            holdChip()
            screen.onNodeWithText("1,250 / 1,000 · 125%").assertIsDisplayed()
            part(ContextPart.Free).assertDoesNotExist()
            val anchor = identity().fetchSemanticsNode().boundsInRoot
            assertTrue(tag("context-window").fetchSemanticsNode().boundsInRoot.top >= anchor.bottom)
            val bar = tag("thread-context-bar").fetchSemanticsNode().boundsInRoot
            val bitmap = screen.runOnIdle { screen.activity.window.decorView.drawToBitmap() }
            assertEquals(bitmap.getPixel((bar.left + bar.width * .1f).roundToInt(), bar.center.y.roundToInt()),
                bitmap.getPixel((bar.left + bar.width * .9f).roundToInt(), bar.center.y.roundToInt()))
            bitmap.recycle()
            holdChip()
            tag("context-window").assertDoesNotExist()
            screen.mainClock.autoAdvance = true
            openFixture("Unknown")
            holdChip()
            screen.onNodeWithText("27 / 上限未知").assertIsDisplayed()
            screen.onNodeWithText("本轮请求输入 · 服务端实报").assertIsDisplayed()
            back()
            screen.openInteractionContext()
            part(ContextPart.Free).assertTextContains("未统计")
            part(ContextPart.Unattributed).assertTextContains("27")
            screen.onNodeWithTag("context-usage-summary").performScrollTo().performClick()
            screen.onNodeWithText("请求时间轴").performScrollTo().performClick()
            screen.onNodeWithText("第 1 次请求").assertExists()
            screen.onNodeWithText("工具调用 1").performScrollTo().assertTextContains("+110 ms")
            screen.onNodeWithText("第 2 次请求").assertExists()
            screen.onNodeWithText("回复首字（可见正文）").performScrollTo().assertTextContains("+200 ms")
            screen.onAllNodesWithText("请求结束").assertCountEquals(1)
            repeat(2) { screen.contextBack() }
            screen.closeInteractionContext()
            tag("context-window").assertDoesNotExist()
            openFixture("Total only")
            holdChip()
            screen.onNodeWithText("— / 1,000").assertIsDisplayed()
            screen.onNodeWithText("本轮请求输入 · 未统计").assertIsDisplayed()
            back()
            screen.openInteractionContext()
            awaitText("≈10")
            screen.onNodeWithTag("context-visible-history").assertTextContains("≈10")
            part(ContextPart.Free).assertTextContains("未统计")
            part(ContextPart.Unattributed).assertDoesNotExist()
            screen.onNodeWithTag("context-usage-summary").performScrollTo().performTouchInput { click() }
            screen.onNodeWithTag("usage-estimate").assertTextContains("无可比估算")
            screen.onNodeWithTag("usage-reported-input").assertTextContains("未回传")
            screen.onNodeWithTag("usage-reported-total").assertTextContains("999")
            screen.onNodeWithTag("usage-input-difference").assertDoesNotExist()
            screen.onNodeWithText("请求时间轴").performScrollTo().performTouchInput { click() }
            screen.onNodeWithText("这条回复没有已记录的请求时间点。").assertIsDisplayed()
            screen.onNodeWithText("发起请求").assertDoesNotExist()
            screen.contextBack()
            screen.onNodeWithTag("context-usage-details").assertExists()
            screen.contextBack()
            screen.onNodeWithText("— / 1,000").assertIsDisplayed()
        } finally {
            screen.mainClock.autoAdvance = true
            systemScale(previousScale)
            screen.runOnIdle { style.update { original } }
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w407dp-h915dp-night")
    fun titleGlyphsStayVisibleOnEveryReturnFrameByTapAndBack() {
        openFixture("Reading")
        val field = screen.onNodeWithTag("chat-draft-editor")
        field.performClick()
        val draft = field.fetchSemanticsNode().config[SemanticsProperties.EditableText].text
        assertTrue("Fixture needs a draft with an interior caret", draft.length > 4)
        val caret = TextRange(4)
        field.performTextInputSelection(caret)
        val title = screen.onNode(hasText("Reading") and hasAnyAncestor(hasTestTag("conversation-chip")),
            useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.roundToIntRect()
        // The node locates the title. Sample the composited window so an overlay hiding its
        // glyphs is visible to the assertion even when the text node is still present.
        fun titlePixels() = screen.runOnIdle {
            val bitmap = screen.activity.window.decorView.drawToBitmap()
            try {
                IntArray(title.width * title.height).also {
                    bitmap.getPixels(it, 0, title.width, title.left, title.top, title.width, title.height)
                }
            } finally {
                bitmap.recycle()
            }
        }
        val reference = titlePixels()
        val glyphs = reference.indices.filter { Color.luminance(reference[it]) > .8f }
        assertTrue("No title ink in the closed reference: ${glyphs.size} pixels", glyphs.size >= 20)

        val previousScale = ValueAnimator.getDurationScale()
        val scale = .5f
        val clock = screen.mainClock
        val countsByRoute = mutableMapOf<String, List<Int>>()
        try {
            systemScale(scale)
            clock.autoAdvance = false
            for ((route, close) in mapOf("title tap" to ::holdChip, "system back" to ::back)) {
                holdChip()
                clock.advanceTimeByFrame()
                screen.waitForIdle()
                clock.advanceTimeBy(ChatPanelMotionMillis.toLong())
                screen.onNodeWithText("200 / 1,000 · 20%").assertIsDisplayed()
                close()
                // Include the frames that dispatch the close and the first settled frames.
                val finish = clock.currentTime + (ChatPanelMotionMillis * scale).toLong() + 64
                val counts = mutableListOf<Int>()
                while (clock.currentTime < finish) {
                    clock.advanceTimeByFrame()
                    val pixels = titlePixels()
                    counts += glyphs.count { Color.luminance(pixels[it]) > .6f }
                }
                countsByRoute[route] = counts
                tag("context-window").assertDoesNotExist()
                field.assertIsFocused().assertTextContains(draft)
                assertEquals(caret, field.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
            }
        } finally {
            clock.autoAdvance = true
            systemScale(previousScale)
        }
        assertTrue("Visible title pixels per frame (reference ${glyphs.size}): $countsByRoute",
            countsByRoute.values.all { frames -> frames.all { it >= glyphs.size * .95f } })
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h640dp-mdpi")
    fun longThreadAndWorkspaceNamesLeaveTheShortcutsReachableAndHandleAMissingBinding() {
        openFixture("long-thread")
        val vm = screen.runOnIdle { model() }
        val title = "这是用于核对两行标题的合成会话".repeat(6)
        val name = "长工作环境名称".repeat(7)
        val store = vm.environments
        val env = runBlocking {
            store.saveContainer(null, "Synthetic", null)
            store.createEnvironment(store.catalog().containers.single().id, name)
            store.catalog().environments.single()
        }
        screen.runOnIdle {
            vm.rename("long-thread", title)
            vm.viewModelScope.launch { vm.bindEnvironment("long-thread", env.id) }
        }
        awaitText(name)
        holdChip()
        val titleNode = screen.onNode(hasText(title) and hasAnyAncestor(hasTestTag("context-window")), useUnmergedTree = true)
        val titleBounds = titleNode.fetchSemanticsNode().boundsInRoot
        val editBounds = tag("thread-agent-configuration").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue(titleBounds.right <= editBounds.left + 1)
        titleNode.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { get ->
            val result = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            assertTrue(get(result))
            assertEquals(2, result.single().lineCount)
        }
        screen.onNodeWithTag("thread-environment").assertTextContains(name).assertHasClickAction()
        tag("thread-context").performScrollTo().assertIsDisplayed()
        back()
        openFixture("missing-binding")
        holdChip()
        awaitText("环境不可用")
        screen.onNodeWithTag("thread-environment").assertTextContains("环境不可用")
        back()
        screen.onNodeWithTag("status-environment", true).performSemanticsAction(SemanticsActions.OnLongClick)
        screen.onNodeWithTag("panel-action:Files").assertIsNotEnabled()
        screen.onNodeWithTag("panel-action:Terminal").assertIsNotEnabled()
        screen.onNodeWithTag("panel-action:Path").assertDoesNotExist()
        screen.onNodeWithTag("workspace-status", true).assertIsDisplayed()
        screen.onNodeWithTag("status-environment").assert(
            SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "工作区异常"))
    }

    @Test fun floatingActionsUseTheStoredThreadAndLeaveUnboundWorkspacesUnbound() {
        val id = "axis-thread-long-0123456789-1234567890"
        openFixture(id)
        val vm = screen.runOnIdle { model() }
        val before = vm.state.value.current
        holdChip()
        tag("thread-copy").performScrollTo().performClick()
        val clipboard = screen.activity.getSystemService(android.content.ClipboardManager::class.java)
        assertEquals(id, clipboard.primaryClip!!.getItemAt(0).text.toString())
        tag("thread-environment").performClick()
        screen.onNodeWithText(screen.activity.getString(io.hydrion.hub.R.string.settings_environments)).assertIsDisplayed()
        screen.onNodeWithContentDescription("Back").performClick()
        screen.onNode(isDialog()).assertDoesNotExist()
        assertEquals(before, vm.state.value.current)
        holdChip()
        tag("thread-rename").assertIsDisplayed()
        tag("thread-rename").performTouchInput { click() }
        screen.onNode(hasSetTextAction() and hasAnyAncestor(isDialog())).performTextReplacement("Renamed fixture")
        screen.onNodeWithText("Save").performClick()
        screen.onNodeWithTag("conversation-chip").assertTextContains("Renamed fixture")
        assertEquals(id, vm.state.value.current.id)
    }

    @Test fun timelineRailScopesOnlyNavigationWhileSearchAndTheConversationStayIntact() {
        openFixture("rail-thread")
        publishSampleTurns()
        val original = screen.runOnIdle { model().state.value.current }
        fun selectedContext(chat: Conversation) = model().contextMessages(chat).withinChatContext(chat.contextStart, null)
        val context = screen.runOnIdle { selectedContext(original) }
        assertEquals("find-q12", context.first().id)
        assertEquals(1, original.versions.getValue("find-a18").selected)
        screen.openConversationTimeline()
        val list = tag("thread-timeline-list")
        tag("timeline-rail-mode").assertDoesNotExist()
        val rail = tag("timeline-rail")
        val count = tag("page-search-count")
        fun card(n: Int) = tag("preview-card:turn:find-q$n")
        awaitNode(hasTestTag("page-search-count") and hasText("22")).assertIsDisplayed()
        tag("timeline-rail-dates").assertDoesNotExist()
        val actions = rail.fetchSemanticsNode().config[SemanticsActions.CustomActions]
        fun navigate(label: Int) {
            val action = actions.single { it.label == screen.activity.getString(label) }
            screen.runOnIdle { assertTrue(action.action()) }
        }
        navigate(io.hydrion.hub.R.string.timeline_rail_last)
        card(22).assertIsDisplayed()
        navigate(io.hydrion.hub.R.string.timeline_rail_first)
        card(1).assertIsDisplayed()
        rail.performSemanticsAction(SemanticsActions.SetProgress) { it(12.5f / 22) }
        awaitNode(hasTestTag("preview-card:turn:find-q13"))
        val y = card(13).fetchSemanticsNode().boundsInRoot.top
        // A down away from the visible turns previews its date immediately. Cancellation must not seek.
        rail.performTouchInput { down(Offset(centerX, 0f)) }
        tag("timeline-rail-dates").assertIsDisplayed()
        assertEquals(y, card(13).fetchSemanticsNode().boundsInRoot.top, 1f)
        rail.performTouchInput { cancel() }
        tag("timeline-rail-time").assertDoesNotExist()
        assertEquals(y, card(13).fetchSemanticsNode().boundsInRoot.top, 1f)
        card(1).assertDoesNotExist()

        val field = tag("page-search-editor")
        field.performClick().performTextReplacement("PETAL_LOOKUP")
        count.assertTextEquals("1/2")
        awaitNode(hasTestTag("page-match:source:find-a18:tool:0")).assertIsDisplayed()
        screen.onNodeWithContentDescription("Next match").performTouchInput { click() }
        count.assertTextEquals("2/2")
        awaitNode(hasTestTag("page-match:source:find-a22:tool:0")).assertIsDisplayed()
        val stamp = java.time.format.DateTimeFormatter.ofPattern("MMM d, uuuu, HH:mm:ss", java.util.Locale.US)
            .withZone(java.time.ZoneId.systemDefault())
        val prompts = original.messages.filter { it.role == Role.User }
        fun date(n: Int) = stamp.format(java.time.Instant.ofEpochMilli(prompts[n - 1].createdAt))
        fun tip(n: Int) = awaitNode(hasTestTag("timeline-rail-time") and hasText(date(n))).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        // Keep the same physical pointer down across assertions, including a reversal and both endpoints.
        rail.performTouchInput { down(percentOffset(.5f, .52f)) }
        tag("timeline-rail-dates").assertIsDisplayed()
        val middle = tip(12)
        fun placedMarks() = screen.onAllNodesWithTag("timeline-rail-date-mark", useUnmergedTree = true)
            .fetchSemanticsNodes().map { it.boundsInRoot }.filter { it.height > 0f }.sortedBy { it.top }
        // The current turn can already be in memory while the independently indexed date marks are read.
        try {
            screen.waitUntil(10_000) { placedMarks().size >= 2 }
        } catch (timeout: ComposeTimeoutException) {
            throw AssertionError("Expected multiple dated marks for 22 synthetic turns; marks=" + placedMarks() +
                ", tip=$middle, rail=" + rail.fetchSemanticsNode().boundsInRoot, timeout)
        }
        val labels = placedMarks()
        assertTrue("Several date marks fit beside the held rail: $labels", labels.size in 2..5)
        assertTrue(labels.zipWithNext().all { (a, b) -> a.bottom < b.top })
        assertTrue(labels.all { it.bottom < middle.top || it.top > middle.bottom })
        rail.performTouchInput { moveTo(percentOffset(.5f, .3f)) }
        assertTrue(tip(7).top < middle.top)
        card(7).assertIsDisplayed()
        navigationFrame("full-rail-date")
        rail.performTouchInput { moveTo(Offset(centerX, height - 1f)) }
        assertTrue(tip(22).top > middle.top)
        card(22).assertIsDisplayed()
        rail.performTouchInput { moveTo(Offset(centerX, 0f)) }
        assertTrue(tip(1).bottom < middle.top)
        card(1).assertIsDisplayed()
        rail.performTouchInput { up() }
        tag("timeline-rail-time").assertDoesNotExist()
        tag("timeline-rail-dates").assertDoesNotExist()
        card(1).assertIsDisplayed()
        field.assertTextContains("PETAL_LOOKUP")
        count.assertTextEquals("2/2")
        val scroll = { list.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value() }
        assertEquals(0f, scroll(), 0f)
        // A gesture that starts on the cards never activates the full rail.
        list.performTouchInput { down(Offset(54.dp.toPx(), height * .8f)) }
        tag("timeline-rail-dates").assertDoesNotExist()
        list.performTouchInput { moveTo(Offset(54.dp.toPx(), height * .26f), 450) }
        tag("timeline-rail-time").assertDoesNotExist()
        list.performTouchInput { up() }
        assertTrue(scroll() > 0f)
        screen.onNodeWithContentDescription("Clear search").performTouchInput { click() }
        awaitNode(hasTestTag("page-search-count") and hasText("22")).assertIsDisplayed()
        screen.runOnIdle {
            assertEquals(original, model().state.value.current)
            assertEquals(context, selectedContext(model().state.value.current))
        }
    }

    @Test fun timelineRailHandlesASingleTurnAndAnEmptyChat() {
        openFixture("Reading")
        screen.openConversationTimeline()
        tag("timeline-rail-mode").assertDoesNotExist()
        val rail = tag("timeline-rail")
        rail.performTouchInput { down(center) }
        val singleTime = tag("timeline-rail-time").assertIsDisplayed().fetchSemanticsNode().config[SemanticsProperties.Text]
        rail.performTouchInput { moveTo(Offset(centerX, 0f)) }
        assertEquals(singleTime, tag("timeline-rail-time").fetchSemanticsNode().config[SemanticsProperties.Text])
        rail.performTouchInput { up() }
        tag("timeline-rail-time").assertDoesNotExist()
        awaitNode(hasTestTag("preview-card:turn:Reading-q")).assertIsDisplayed()
        back()
        screen.runOnIdle { model().newConversation() }
        screen.openConversationTimeline()
        awaitNode(hasText(screen.activity.getString(R.string.recorded_empty))).assertIsDisplayed()
        tag("timeline-rail").assertDoesNotExist()
        tag("timeline-rail-mode").assertDoesNotExist()
        tag("page-search-count").assertTextEquals("0")
    }

    @Test fun findInConversationRevealsAFoldedToolWithoutForgettingTheOpenedThoughtGroup() {
        openFixture("axis-thread-long-0123456789-1234567890")
        val list = tag("message-timeline")
        list.performScrollToKey("axis-a1")
        val turn = hasAnyAncestor(hasTestTag("message-turn-axis-a1"))
        fun firstStep() = screen.onNode(turn and hasTestTag("step-thought-header:0"))
        fun tools() = screen.onNode(turn and hasText("Show 2 more steps"))
        fun readFile() = screen.onNode(turn and hasText("read_file") and hasClickAction())
        screen.onNode(turn and hasText("Show 1 more step")).performScrollTo().performClick()
        firstStep().assertExists()
        tools().assertExists()
        readFile().assertDoesNotExist()
        tag("header-more").performTouchInput { click() }
        screen.onNode(hasText(screen.activity.getString(R.string.header_find)) and hasAnyAncestor(isPopup()))
            .performTouchInput { click() }
        tag("chat-find-editor").performTextReplacement("read_file")
        screen.onNodeWithText("1/1").assertIsDisplayed()
        readFile().assertIsDisplayed()
        firstStep().assertExists()
        screen.onNodeWithContentDescription(screen.activity.getString(R.string.chat_find_close)).performTouchInput { click() }
        list.performScrollToKey("axis-a1")
        readFile().assertDoesNotExist()
        tools().assertExists()
        firstStep().assertExists()
        screen.onNode(turn and hasText("Collapse")).performClick()
        firstStep().assertDoesNotExist()
    }

    @Test fun recordedTurnCardsKeepTheToolBetweenCompactBodyStepsAndOneContinuousAxis() {
        openFixture("axis-thread-long-0123456789-1234567890")
        publishSampleTurns()
        val header = tag("floating-header").fetchSemanticsNode().boundsInWindow
        tag("message-timeline").performScrollToKey("axis-a1")
        screen.onNode(hasAnyAncestor(hasTestTag("message-turn-axis-a1")) and hasText("Show 2 more steps"))
            .performScrollTo().performClick()
        screen.onNode(hasText("read_file") and hasClickAction()).performScrollTo().performClick()
        tag("turn-action-sheet").assertIsDisplayed()
        screen.onNode(hasAnyAncestor(hasTestTag("turn-action-sheet")) and hasText("fixture petals", substring = true),
            useUnmergedTree = true).assertExists()
        screen.onNodeWithContentDescription(screen.activity.getString(R.string.turn_close_details)).performClick()
        tag("message-timeline").performScrollToKey("axis-a2")
        val code = screen.onNode(hasText("word word", substring = true) and hasScrollAction(), useUnmergedTree = true)
        code.performScrollTo().performTouchInput { swipeLeft() }
        assertTrue(code.fetchSemanticsNode().config[SemanticsProperties.HorizontalScrollAxisRange].value() > 0)
        tag("thread-info").assertDoesNotExist()
        screen.openConversationTimeline()
        assertEquals(header, tag("floating-header").fetchSemanticsNode().boundsInWindow)
        val firstId = "turn:Reading-q"
        val lastId = "turn:axis-q2"
        val first = hasTestTag("preview-card:$firstId")
        val last = hasTestTag("preview-card:$lastId")
        val list = tag("thread-timeline-list")
        list.performScrollToKey(firstId)
        val firstCard = awaitNode(first)
        val stamp = java.time.format.DateTimeFormatter.ofPattern("MMM d, uuuu, HH:mm:ss", java.util.Locale.US)
            .withZone(java.time.ZoneId.systemDefault()).format(java.time.Instant.ofEpochMilli(1_700_000_000_000L))
        firstCard.assert(hasAnyDescendant(hasText("Turn 1")) and hasAnyDescendant(hasText(stamp)))
        firstCard.assert(hasAnyDescendant(hasText("A fixture question")))
        awaitNode(last).assert(hasAnyDescendant(hasText("Turn 2")) and hasAnyDescendant(hasText("Second sample")))
        tag("preview-card:turn:axis-continue").assertDoesNotExist()
        fun checkJoint() {
            val before = tag("preview-rail:$firstId").fetchSemanticsNode().boundsInWindow
            val divider = tag("preview-end:$firstId").fetchSemanticsNode().boundsInWindow
            val after = tag("preview-rail:$lastId").fetchSemanticsNode().boundsInWindow
            assertEquals(before.bottom, divider.top, 1f)
            assertEquals(divider.bottom, after.top, 1f)
            val x = (before.left + 8 * screen.density.density).roundToInt()
            val pixels = screen.runOnIdle { screen.activity.window.decorView.drawToBitmap() }
            try {
                // The neutral tracks and completed node share one axis, separated by breathing room.
                val y = divider.center.y.roundToInt()
                val density = screen.density.density
                val neutral = 0xFF89909C.toInt()
                assertEquals(neutral, pixels.getPixel(x, (before.bottom - 4 * density).toInt()))
                assertEquals(neutral, pixels.getPixel(x, (after.top + 4 * density).toInt()))
                assertEquals(0xFFF4F5F7.toInt(), pixels.getPixel(x, y))
                for (side in listOf(-1, 1)) {
                    val outside = (side * 5 * density).roundToInt()
                    assertEquals(android.graphics.Color.BLACK, pixels.getPixel(x, y + outside))
                    assertEquals(android.graphics.Color.BLACK, pixels.getPixel(x + outside, y))
                }
            } finally { pixels.recycle() }
        }
        checkJoint()
        navigationFrame("timeline-stops")
        tag("preview-toggle:$firstId").performClick()
        val previous = screen.onNode(hasContentDescription("Previous version") and hasAnyAncestor(first), useUnmergedTree = true)
        previous.performClick()
        fun step(id: String) = awaitNode(hasTestTag("preview-step:source:axis-a1:$id"))
        val beforeTool = step("text:1")
        beforeTool.assert(hasAnyDescendant(hasText("First paragraph.")))
        val tool = step("tool:4").assert(hasAnyDescendant(hasText("read_file")))
        val afterTool = step("text:3").assert(hasAnyDescendant(hasText("Last paragraph.")))
        assertTrue(beforeTool.fetchSemanticsNode().boundsInRoot.top < tool.fetchSemanticsNode().boundsInRoot.top)
        assertTrue(tool.fetchSemanticsNode().boundsInRoot.top < afterTool.fetchSemanticsNode().boundsInRoot.top)
        tool.assert(!hasClickAction())
        screen.onNode(hasContentDescription("Next version") and hasAnyAncestor(first), useUnmergedTree = true).performClick()
        awaitNode(hasTestTag("preview-step:source:axis-continue:text:0"))
            .assert(hasAnyDescendant(hasText("Continuation with a second observation", substring = true)))
        tag("preview-toggle:$firstId").performClick()
        checkJoint()
        list.performScrollToKey(lastId)
        tag("preview-toggle:$lastId").performClick()
        screen.onNode(hasAnyAncestor(last) and hasText("Fixture observation 1.", substring = true),
            useUnmergedTree = true).assertIsDisplayed()
        tag("preview-end:$lastId").performScrollTo().assertIsDisplayed()
        holdChip()
        tag("context-window").assertIsDisplayed()
        back()
        tag("thread-timeline").assertIsDisplayed()
        back()
        tag("thread-info").assertDoesNotExist()
        tag("header-drawer-capsule").assertIsDisplayed()
        tag("conversation-pages").performTouchInput { swipeRight() }
        tag("drawer-conversation-list").assertIsDisplayed()
    }

    @Test @Config(application = SqliteHeaderFixture::class, qualifiers = "zh-rCN-w407dp-h915dp-mdpi")
    fun longReplyRemainsVisibleBetweenTheCapsulesAndClearBelowTheHeader() {
        openFixture("axis-thread-long-0123456789-1234567890")
        val styles = MessageStyleStore.shared(screen.activity)
        val original = styles.style.value
        val list = tag("message-timeline")
        val field = screen.onNodeWithTag("chat-draft-editor")
        val subtitle = chip()
        screen.onNode(hasText("未绑定") and hasAnyAncestor(hasTestTag("floating-header")), true).assertDoesNotExist()
        try {
            // A colored bubble makes the underlying reply independently visible in the gap beside the capsule.
            screen.runOnIdle { styles.update { it.copy(assistantBubble = true,
                dark = it.dark.copy(assistant = it.dark.assistant.copy(background = "#C42C82"))) } }
            val differences = listOf(0, 240).map { ime ->
                if (ime > 0) field.performClick().assertIsFocused().performTextReplacement("临时草稿")
                keyboard(ime)
                list.performScrollToIndex(0)
                val bounds = subtitle.fetchSemanticsNode().boundsInWindow.roundToIntRect()
                val reference = screen.runOnIdle { screen.activity.window.decorView.drawToBitmap() }
                val gapX = ((tag("header-drawer-capsule").fetchSemanticsNode().boundsInWindow.right +
                    identity().fetchSemanticsNode().boundsInWindow.left) / 2).roundToInt()
                val y = bounds.center.y
                try {
                    list.performScrollToIndex(4)
                    list.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 280f * screen.density.density) }
                    val scrolled = screen.runOnIdle { screen.activity.window.decorView.drawToBitmap() }
                    try {
                        val gap = scrolled.getPixel(gapX, y)
                        assertTrue("Long reply visible beside subtitle, IME=$ime: ${Color.red(gap)},${Color.green(gap)}",
                            Color.red(gap) > Color.green(gap))
                        assertNotEquals(reference.getPixel(gapX, y), gap)
                        assertEquals(bounds, subtitle.fetchSemanticsNode().boundsInWindow.roundToIntRect())
                        val plate = scrolled.getPixel(bounds.right - 3, bounds.center.y)
                        val tint = Color.red(plate) - Color.green(plate)
                        // At mdpi the centre of the 6px gap falls on the "t" in "Fixture".
                        // Compare against the median background tint across the gap at the same height.
                        val gapTint = (gapX - 2..gapX + 2).map { x ->
                            val pixel = scrolled.getPixel(x, y)
                            Color.red(pixel) - Color.green(pixel)
                        }.sorted()[2]
                        assertTrue("Capsule protects its text: $tint vs $gapTint", tint < gapTint / 2)
                        // Measure from the visible capsule, excluding the header's transparent bottom padding.
                        val edge = identity().fetchSemanticsNode().boundsInWindow.bottom.roundToInt()
                        fun bubbleAt(dpBelow: Int) = scrolled.getPixel(gapX,
                            edge + with(screen.density) { dpBelow.dp.roundToPx() })
                        val bubble = 0xFFC42C82.toInt()
                        val inside = bubbleAt(12)
                        val visibleTint = (Color.red(inside) - Color.green(inside)).toFloat() /
                            (Color.red(bubble) - Color.green(bubble))
                        assertEquals("21% mask 12dp below the capsule, IME=$ime", .79f, visibleTint, .012f)
                        assertEquals("No mask 48dp below the capsule, IME=$ime", bubble, bubbleAt(48))
                        val ink = (bounds.left until bounds.right).maxOf { x ->
                            (bounds.top until bounds.bottom).maxOf { row -> Color.green(scrolled.getPixel(x, row)) }
                        }
                        assertTrue("Title ink remains bright", ink >= 220)
                        tint
                    } finally { scrolled.recycle() }
                } finally { reference.recycle() }
            }
            assertEquals("Stable background under the title in both layouts", differences.first().toFloat(), differences.last().toFloat(), 2f)
            field.assertIsFocused().assertTextContains("临时草稿")
        } finally { screen.runOnIdle { styles.update { original } } }
    }

    @Test @Config(application = SqliteNavigationFixture::class, qualifiers = "en-rUS-w400dp-h869dp-xxhdpi")
    fun roundHeaderKeepsTheThreePhysicalTargetsSeparate() = checkHeaderTouches()

    @Test @Config(application = SqliteNavigationFixture::class, qualifiers = "en-rUS-w320dp-h640dp-mdpi")
    fun shortHeaderKeepsTheThreePhysicalTargetsSeparate() = checkHeaderTouches()

    @Test @Config(application = SqliteNavigationFixture::class, qualifiers = "en-rUS-w840dp-h960dp-mdpi")
    fun leadingTitleAndSummaryShareAnAnchorOnWideScreens() {
        openFixture("Reading")
        fun bounds(id: String) = tag(id).fetchSemanticsNode().boundsInRoot
        val title = bounds("header-identity")
        val drawer = bounds("header-drawer-capsule")
        val menu = bounds("header-actions-capsule")
        assertEquals(drawer.right + 6f, title.left, 1f)
        holdChip()
        val popup = bounds("context-window")
        assertEquals(drawer.left, popup.left, 1f)
        assertTrue(popup.left <= title.left && popup.right >= title.right)
        back()
        chip().performTouchInput { click() }
        assertEquals(drawer.center, bounds("profile-back").center)
        assertEquals(menu.center, bounds("profile-more").center)
        back()
        assertEquals(title, bounds("header-identity"))
    }

    private fun checkHeaderTouches() {
        openFixture("Reading")
        val dp = screen.density.density
        fun bounds(id: String) = tag(id).fetchSemanticsNode().boundsInRoot
        val left = bounds("header-drawer-capsule")
        val right = bounds("header-actions-capsule")
        val compact = bounds("header-identity")
        val center = bounds("floating-header").center.x
        assertEquals(12f * dp, left.left, 1f)
        assertEquals(12f * dp, bounds("floating-header").right - right.right, 1f)
        assertEquals(6f * dp, compact.left - left.right, 1f)
        assertTrue(compact.right <= right.left - 6 * dp + 1f)
        navigationFrame("short-title")
        screen.runOnIdle { model().rename("Reading", "A long conversation title reaching both sides of the header") }
        val plate = bounds("header-identity")
        val avatar = bounds("header-assistant-avatar")
        assertEquals(6f * dp, plate.left - left.right, 1f)
        assertEquals(6f * dp, right.left - plate.right, 1f)
        assertEquals(center, plate.center.x, 1f)
        if (bounds("floating-header").width / dp >= 360) assertTrue(plate.width > compact.width)
        assertEquals(compact.height, plate.height, 1f)
        assertEquals(left, bounds("header-drawer-capsule"))
        assertEquals(right, bounds("header-actions-capsule"))
        navigationFrame("long-title")
        val title = bounds("conversation-chip")
        val editor = bounds("composer-capsule")
        assertEquals(46f * dp, left.width, 1f)
        assertEquals(left.width, right.width, 1f)
        assertEquals(42f * dp, avatar.width, 1f)
        assertEquals(avatar.width, avatar.height, 1f)
        assertTrue(avatar.right < title.left && title.bottom <= bounds("header-status").top + 1f)
        assertTrue(left.right < title.left && title.right < right.left)
        assertTrue(left.right < avatar.left && avatar.right < right.left)
        // Use root-relative touch dispatch, including the side-by-side avatar and the
        // inner edges of both side buttons. Do not invoke semantics on the target.
        fun tap(p: Offset) = screen.onRoot().performTouchInput { click(p) }
        for (point in listOf(avatar.center, Offset(avatar.center.x, avatar.top + dp), title.center)) {
            tap(point)
            tag("thread-profile").assertIsDisplayed()
            tag("context-window").assertDoesNotExist()
            val portrait = bounds("profile-portrait")
            if (point == title.center) assertTrue(portrait.width <= 96 * dp + 1)
            else assertTrue(portrait.width > 96 * dp)
            back()
            tag("thread-profile").assertDoesNotExist()
            assertEquals(editor, bounds("composer-capsule"))
            screen.onRoot().performTouchInput { longClick(point) }
            tag("context-window").assertIsDisplayed()
            assertEquals(editor, bounds("composer-capsule"))
            back()
            tag("context-window").assertDoesNotExist()
        }
        tap(Offset(left.right - 2f * dp, left.center.y))
        tag("drawer-sheet").assertIsDisplayed()
        tag("context-window").assertDoesNotExist()
        back()
        tap(Offset(right.left + 2f * dp, right.center.y))
        screen.onNodeWithText(screen.activity.getString(R.string.conversation_timeline)).assertIsDisplayed()
        tag("context-window").assertDoesNotExist()
    }

    @Test @Config(application = SqliteNavigationFixture::class, qualifiers = "en-rUS-w320dp-h640dp-mdpi")
    fun leadingThreadTitleKeepsItsThemeAndOneMenuRoutesBothPages() {
        openFixture("Reading")
        fun child(label: String) = screen.onNode(hasText(label) and hasAnyAncestor(hasTestTag("conversation-chip")), useUnmergedTree = true)
        fun ink(label: String) = textInk(child(label))
        fun bounds(node: SemanticsNodeInteraction) = node.fetchSemanticsNode().boundsInWindow.roundToIntRect()
        fun checkHeaderButton(name: String) {
            val b = tag(name).fetchSemanticsNode().boundsInWindow.roundToIntRect()
            assertEquals(b.width, b.height)
            paintedFrame { pixels ->
                val face = pixels.getPixel(b.left + 4, b.center.y)
                assertHeaderGlassTint(face, name)
                assertTrue("Visible button edge", Color.blue(pixels.getPixel(b.center.x, b.top)) > 0)
                assertFlatChatEdges(pixels, b, name, density = screen.density.density)
                assertEquals("No glow above $name", Color.BLACK, pixels.getPixel(b.center.x, b.top - 2))
                // At mdpi this pixel is inside a 16dp rounded square but outside a 46dp circle.
                val corner = pixels.getPixel(b.left + 5, b.top + 5)
                assertTrue("$name leaves the corner clear", Color.blue(corner) < Color.blue(face) / 2)
            }
        }
        val style = MessageStyleStore.shared(screen.activity)
        val original = style.style.value
        val header = tag("floating-header").fetchSemanticsNode().boundsInWindow
        try {
            tag("header-drawer-capsule").assertIsDisplayed()
            tag("header-actions-capsule").assertIsDisplayed()
            tag("header-assistant-avatar").assert(hasStateDescription("This request’s input · Server reported · 200 / 1000"))
            child("200").assertDoesNotExist()
            child("Not bound").assertDoesNotExist()
            val actionInk = 0xFFF0F2F5.toInt()
            assertEquals(0xFFF0F2F5.toInt(), ink("Reading"))
            for (name in listOf("header-drawer-capsule", "header-actions-capsule")) {
                checkHeaderButton(name)
            }
            val avatar = bounds(tag("header-assistant-avatar"))
            val plate = bounds(identity())
            assertEquals(42, avatar.width)
            assertEquals(avatar.width, avatar.height)
            assertEquals(avatar.center.y.toFloat(), plate.center.y.toFloat(), 1f)
            assertTrue(avatar.right < bounds(chip()).left)
            assertEquals(bounds(chip()).bottom, bounds(tag("header-status")).top)
            val actionIcons = mapOf(
                "Drawer" to bounds(tag("header-drawer-capsule")),
                "More" to bounds(tag("header-more-icon"))
            )
            tag("header-action-divider").assertDoesNotExist()
            tag("header-new-icon").assertDoesNotExist()
            val composer = bounds(tag("composer-capsule"))
            paintedFrame { pixels ->
                fun checkInk(name: String, area: IntRect, expected: Int) {
                    val brightest = (area.top until area.bottom).flatMap { y ->
                        (area.left until area.right).map { x -> pixels.getPixel(x, y) }
                    }.maxBy { Color.red(it) + Color.green(it) + Color.blue(it) }
                    assertEquals("$name paints its role color", expected, brightest)
                }
                for ((name, area) in actionIcons) checkInk(name, area, actionInk)
                val face = pixels.getPixel(plate.right - 6, plate.center.y)
                assertHeaderGlassTint(face, "Dark title")
                // The gap beside the avatar stays clear of glyphs at mdpi.
                assertFlatChatEdges(pixels, plate, "Dark title", x = avatar.right + 3, density = screen.density.density)
                assertGlassEditor(pixels, composer, "Composer")
            }
            screen.openConversationTimeline()
            val left = tag("header-drawer-capsule")
            for (name in listOf("header-drawer-capsule", "header-actions-capsule")) {
                checkHeaderButton(name)
            }
            assertEquals(plate, bounds(identity()))
            checkSideTitle("timeline")
            screen.onNodeWithText("Home").assertDoesNotExist()
            screen.onNodeWithContentDescription(screen.activity.getString(R.string.header_sidebar)).assertHasClickAction()
            holdChip()
            tag("context-window").assertIsDisplayed()
            back()
            tag("thread-timeline").assertIsDisplayed()
            assertEquals(header, tag("floating-header").fetchSemanticsNode().boundsInWindow)
            tag("header-next-page").assertDoesNotExist()
            tag("header-actions-capsule").assertIsDisplayed()
            left.performTouchInput { click() }
            tag("drawer-settings").assertIsDisplayed()
            back()
            tag("thread-timeline").assertIsDisplayed()
            screen.returnFromTimeline()
            tag("header-drawer-capsule").assertIsDisplayed()
            tag("header-more-icon").performTouchInput { click() }
            screen.onNodeWithText(screen.activity.getString(R.string.thread_export_current)).assertIsEnabled()
            screen.onNodeWithText(screen.activity.getString(R.string.drawer_new)).performClick()
            child(screen.activity.getString(R.string.header_new_chat)).assertIsDisplayed()
            screen.openConversationTimeline()
            tag("header-more-icon").performTouchInput { click() }
            screen.onNodeWithText(screen.activity.getString(R.string.thread_export_current)).assertDoesNotExist()
            screen.onNodeWithText(screen.activity.getString(R.string.header_image_mode)).assertIsDisplayed()
            screen.onNodeWithText(screen.activity.getString(R.string.thread_home)).performClick()
            tag("thread-timeline").assertDoesNotExist()
            tag("header-drawer-capsule").assertIsDisplayed()
            openFixture("Reading")
            screen.runOnIdle { style.update { it.copy(tone = MessageTone.Light) } }
            assertEquals(0xFF171D28.toInt(), ink("Reading"))
            child("Not bound").assertDoesNotExist()
            val light = bounds(identity())
            val gap = bounds(tag("header-assistant-avatar")).right + 3
            paintedFrame { pixels ->
                val face = pixels.getPixel(light.right - 6, light.center.y)
                assertTrue("Light tinted plate", Color.blue(face) > Color.red(face) && Color.red(face) > 200)
                assertFlatChatEdges(pixels, light, "Light title", x = gap, light = true)
            }
            checkPageBackground(0xFFF6F7F9.toInt())
            screen.openConversationTimeline()
            tag("thread-timeline").assertIsDisplayed()
            checkPageBackground(Color.WHITE)
        } finally { screen.runOnIdle { style.update { original } } }
    }

    @Test @Config(application = SqliteNavigationFixture::class, qualifiers = "zh-rCN-w407dp-h915dp-mdpi")
    fun darkPagesMeetAtBlackEdgesAndNavigationInkHasBalancedInsets() {
        openFixture("Reading")
        checkPageBackground(Color.BLACK)
        tag("header-drawer-capsule").performTouchInput { click() }
        val drawer = tag("drawer-sheet").assertIsDisplayed().fetchSemanticsNode().boundsInWindow.roundToIntRect()
        // Thread selection can move with history order and paints an edge-to-edge highlight.
        val clearRows = listOf("drawer-assistant-header", "drawer-new-chat").map {
            tag(it).fetchSemanticsNode().boundsInWindow.center.y.roundToInt()
        }
        paintedFrame { pixels ->
            for (y in clearRows) {
                assertEquals(0xFF212121.toInt(), pixels.getPixel(drawer.left + 2, y))
                assertEquals(0xFF212121.toInt(), pixels.getPixel(drawer.right - 3, y))
                assertEquals(0xFF424242.toInt(), pixels.getPixel(drawer.right - 2, y))
            }
        }
        back()
        fun navInk(name: String, label: String) {
            val pill = tag(name).fetchSemanticsNode().boundsInWindow.roundToIntRect()
            screen.onNode(hasContentDescription(label) and hasClickAction()).assertIsDisplayed()
            screen.onNodeWithText(label).assertDoesNotExist()
            paintedFrame { image ->
                val xs = (pill.left until pill.right).filter { x ->
                    (pill.top + 6 until pill.bottom - 6).any { y -> Color.red(image.getPixel(x, y)) > 175 }
                }
                assertTrue("Visible icon for $label", xs.isNotEmpty())
                val left = xs.first() - pill.left
                val right = pill.right - 1 - xs.last()
                println("$label visible left/right inset: $left/$right px at mdpi")
                assertTrue("Unbalanced $label insets: $left/$right", left >= 8 && right >= 8 && abs(left - right) <= 1)
            }
        }
        val timelineAction = screen.onNodeWithContentDescription(screen.activity.getString(R.string.conversation_timeline))
        timelineAction.assertIsDisplayed()
        screen.mainClock.autoAdvance = false
        try {
            timelineAction.performTouchInput { click() }
            screen.mainClock.advanceTimeByFrame()
            screen.mainClock.advanceTimeBy(80)
            val pager = tag("conversation-pages").fetchSemanticsNode().boundsInWindow
            val seam = tag("thread-timeline").fetchSemanticsNode().boundsInWindow.left
            assertTrue("Both pages visible during navigation: seam=$seam", seam > pager.left + 3 && seam < pager.right - 3)
            checkPageBackground(Color.BLACK)
        } finally { screen.mainClock.autoAdvance = true }
        screen.waitForIdle()
        navInk("header-drawer-capsule", screen.activity.getString(R.string.header_sidebar))
        checkSideTitle("timeline")
        tag("header-next-page").assertDoesNotExist()
        checkPageBackground(Color.BLACK)
    }

    @Test @Config(qualifiers = "en-rUS-w393dp-h852dp-mdpi")
    fun darkDrawerDividerAtMdpi() = checkDrawerDrag(density = 1f)

    @Test @Config(qualifiers = "en-rUS-w393dp-h852dp-xxhdpi")
    fun darkDrawerDividerAtXxhdpi() = checkDrawerDrag(density = 3f)

    @Test @Config(qualifiers = "ar-rEG-ldrtl-w393dp-h852dp-xhdpi")
    fun darkDrawerDividerFacesChatInRtl() = checkDrawerDrag(density = 2f, rtl = true)

    private data class ChatPixel(val x: Int, val y: Int, val original: Int) {
        fun assertUnderScrim(image: Bitmap, fraction: Float) {
            val drawn = image.getPixel(x, y)
            val keep = 1f - .32f * fraction
            for (shift in listOf(16, 8, 0)) {
                val before = (original ushr shift) and 255
                val after = (drawn ushr shift) and 255
                assertEquals("Chat pixel ($x,$y), fraction=$fraction, original=$original drawn=$drawn",
                    (before * keep).roundToInt().toFloat(), after.toFloat(), 1f)
            }
        }
    }

    private fun checkDrawerDrag(density: Float, rtl: Boolean = false) {
        openFixture("Reading")
        assertEquals(density, screen.density.density, 0f)
        val root = screen.onRoot()
        val width = root.fetchSemanticsNode().size.width
        val sign = if (rtl) -1 else 1
        val sheetColor = 0xFF212121.toInt()
        val divider = 0xFF424242.toInt()
        val actions = tag("header-actions-capsule").fetchSemanticsNode().boundsInWindow.roundToIntRect()
        val sheetWidth = minOf(.8f * width, 348 * density).roundToInt()
        lateinit var icon: ChatPixel
        lateinit var original: IntArray
        paintedFrame { image ->
            original = IntArray(image.width * image.height)
            image.getPixels(original, 0, image.width, 0, 0, image.width, image.height)
            val xs = if (rtl) actions.left until minOf(actions.right, width - sheetWidth)
                else maxOf(actions.left, sheetWidth) until actions.right
            icon = (actions.top until actions.bottom).firstNotNullOf { y ->
                xs.firstOrNull { x -> Color.green(image.getPixel(x, y)) >= 200 }
                    ?.let { x -> ChatPixel(x, y, image.getPixel(x, y)) }
            }
        }
        fun sample(partial: Boolean) {
            val node = tag("drawer-sheet").assertIsDisplayed().fetchSemanticsNode()
            val visible = node.boundsInWindow.roundToIntRect()
            val seam = if (rtl) visible.left else visible.right
            val chat = tag("drawer-workspace").fetchSemanticsNode().boundsInWindow.roundToIntRect()
            assertEquals("The drawer overlays the unchanged Chat viewport", 0, chat.left)
            assertEquals(width, chat.right)
            assertEquals(minOf(.8f * width, 348 * density), node.size.width.toFloat(), 1f)
            if (partial) assertTrue("Drawer held between anchors: $visible", visible.width in 3 until node.size.width)
            else assertEquals(node.size.width, visible.width)
            val firstChatPixel = if (rtl) seam - 1 else seam
            val fraction = visible.width.toFloat() / node.size.width
            // The selected conversation paints its highlight all the way to the moving divider.
            val sampleRows = listOf("Over", "Unknown").map { title ->
                screen.onNode(hasText(title) and hasClickAction() and hasAnyAncestor(hasTestTag("drawer-conversation-list")))
                    .assertIsNotSelected().assertIsDisplayed().fetchSemanticsNode().boundsInWindow.center.y.roundToInt()
            }
            paintedFrame { image ->
                icon.assertUnderScrim(image, fraction)
                for (y in sampleRows) {
                    for (distance in -8..5) {
                        val x = firstChatPixel + sign * distance
                        val pixel = image.getPixel(x, y)
                        when {
                            distance < -2 -> assertEquals("Sidebar fill at ($x,$y)", sheetColor, pixel)
                            distance < 0 -> assertEquals("Divider at ($x,$y)", divider, pixel)
                            // A message can also cross this seam. Its exact pixel should only dim.
                            else -> ChatPixel(x, y, original[y * image.width + x]).assertUnderScrim(image, fraction)
                        }
                    }
                }
                for (y in visible.top until visible.bottom) {
                    assertEquals(divider, image.getPixel(firstChatPixel - sign, y))
                    assertEquals(divider, image.getPixel(firstChatPixel - sign * 2, y))
                }
            }
        }
        checkPageBackground(Color.BLACK)
        root.performTouchInput {
            down(Offset(width * (if (rtl) .96f else .04f), center.y))
            repeat(2) { moveBy(Offset(width * .12f * sign, 0f)) }
        }
        try { sample(partial = true) } finally {
            root.performTouchInput { moveTo(Offset(width * (if (rtl) .08f else .92f), center.y)); up() }
        }
        sample(partial = false)
        back()
        paintedFrame { image -> assertEquals("Closing restores the same header glyph pixel", icon.original, image.getPixel(icon.x, icon.y)) }
        tag("header-drawer-capsule").performTouchInput { click() }
        tag("drawer-conversation-list").performScrollToNode(hasText("Over"))
        screen.onNode(hasText("Over") and hasAnyAncestor(hasTestTag("drawer-conversation-list")), useUnmergedTree = true)
            .performTouchInput { click() }
        screen.onNode(hasText("Over") and hasAnyAncestor(hasTestTag("conversation-chip")), useUnmergedTree = true)
            .assertIsDisplayed()
        checkPageBackground(Color.BLACK)
    }

    @Test fun lightDrawerKeepsItsExistingFlatEdge() {
        openFixture("Reading")
        val styles = MessageStyleStore.shared(screen.activity)
        val original = styles.style.value
        try {
            screen.runOnIdle { styles.update { it.copy(tone = MessageTone.Light) } }
            val root = screen.onRoot()
            val width = root.fetchSemanticsNode().size.width
            val x = width - (6 * screen.density.density).roundToInt()
            val y = tag("floating-header").fetchSemanticsNode().boundsInWindow.bottom.roundToInt() + 2
            lateinit var background: ChatPixel
            paintedFrame { image -> background = ChatPixel(x, y, image.getPixel(x, y)) }
            assertEquals("Confirmed light page before opening", 0xFFF6F7F9.toInt(), background.original)
            root.performTouchInput { down(percentOffset(.04f, .50f)); moveTo(percentOffset(.32f, .50f), 90) }
            val sheet = tag("drawer-sheet").assertIsDisplayed().fetchSemanticsNode()
            val fraction = exposedDrawerWidth() / sheet.size.width
            assertTrue(fraction > 0f && fraction < 1f)
            try { paintedFrame { background.assertUnderScrim(it, fraction) } }
            finally { root.performTouchInput { moveTo(percentOffset(.92f, .5f), 90); up() } }
            val bounds = tag("drawer-sheet").assertIsDisplayed().fetchSemanticsNode().boundsInWindow.roundToIntRect()
            paintedFrame { image ->
                background.assertUnderScrim(image, 1f)
                for (edge in bounds.right - 8 until bounds.right) assertEquals(Color.BLACK, image.getPixel(edge, bounds.center.y))
            }
            back()
            paintedFrame { assertEquals("Light page restored", background.original, it.getPixel(x, y)) }
        } finally { screen.runOnIdle { styles.update { original } } }
    }

    @Test @Config(qualifiers = "en-rUS-w399dp-h867dp-378dpi")
    fun drawerSelectionReachesTheDividerAndTheChatButtonKeepsItsFootprint() {
        openFixture("Reading")
        val vm = screen.runOnIdle { model() }
        val density = screen.density.density
        fun row(title: String) = screen.onNode(hasText(title) and hasClickAction() and
            hasAnyAncestor(hasTestTag("drawer-conversation-list")))
        tag("header-drawer-capsule").performTouchInput { click() }
        val list = tag("drawer-conversation-list")
        assertEquals(0xFFBFBFBF.toInt(), textInk(screen.onNodeWithText("Today", useUnmergedTree = true)))
        list.performScrollToNode(hasText("Reading"))
        val sheet = tag("drawer-sheet").fetchSemanticsNode().boundsInWindow.roundToIntRect()
        val selected = row("Reading").assertIsSelected().fetchSemanticsNode().boundsInWindow.roundToIntRect()
        assertEquals(sheet.left, selected.left)
        assertEquals(sheet.right, selected.right)
        assertEquals(48 * density, selected.height.toFloat(), 1f)
        val button = tag("drawer-new-chat").fetchSemanticsNode().boundsInWindow.roundToIntRect()
        val labelLeft = screen.onNode(hasText("Chat") and hasAnyAncestor(hasTestTag("drawer-new-chat")), useUnmergedTree = true)
            .fetchSemanticsNode().boundsInWindow.left
        assertEquals(113 * density, button.width.toFloat(), 1f)
        assertEquals(48 * density, button.height.toFloat(), 1f)
        assertEquals(32 * density, (button.left - sheet.left).toFloat(), 1f)
        paintedFrame { image ->
            for (y in listOf(selected.top, selected.center.y, selected.bottom - 1)) {
                for (x in listOf(sheet.left, sheet.left + 1, sheet.right - 3)) {
                    assertEquals("Square selection at ($x,$y)", 0xFF414141.toInt(), image.getPixel(x, y))
                }
                assertEquals(0xFF424242.toInt(), image.getPixel(sheet.right - 2, y))
            }
            val icon = android.graphics.Rect()
            val text = android.graphics.Rect()
            for (y in button.top until button.bottom) for (x in button.left until button.right) {
                val pixel = image.getPixel(x, y)
                if (minOf(Color.red(pixel), Color.green(pixel), Color.blue(pixel)) >= 190) {
                    (if (x < labelLeft) icon else text).union(x, y, x + 1, y + 1)
                }
            }
            // Compare the painted glyphs to the reference, normalized to the measured button width.
            val scale = button.width / 267f
            assertEquals(42 * scale, icon.width().toFloat(), 3f)
            assertEquals(42 * scale, icon.height().toFloat(), 3f)
            assertEquals(83 * scale, text.width().toFloat(), 5f)
            assertEquals(30 * scale, text.height().toFloat(), 3f)
            assertEquals(28 * scale, (text.left - icon.right).toFloat(), 4f)
            assertEquals(button.center.x.toFloat(), (icon.left + text.right) / 2f, 2 * density)
            assertEquals(button.center.y.toFloat(), icon.exactCenterY(), density)
            assertEquals(button.center.y.toFloat(), text.exactCenterY(), 2 * density)
            println("Drawer Chat: ${button.width}x${button.height} px, icon ${icon.width()}x${icon.height()}, " +
                "label ${text.width()}x${text.height()}, gap ${text.left - icon.right}")
        }
        list.performScrollToNode(hasText("Over"))
        row("Over").performTouchInput { click(Offset(1f, center.y)) }
        screen.waitUntil(5_000) { vm.state.value.current.id == "Over" }
        tag("header-drawer-capsule").performTouchInput { click() }
        row("Over").assertIsSelected()
        tag("drawer-new-chat").performTouchInput { click() }
        screen.waitUntil(5_000) { vm.state.value.current.messages.isEmpty() && vm.state.value.current.id != "Over" }
    }

    @Test @Config(qualifiers = "zh-rCN-w407dp-h915dp-mdpi")
    fun wholeAssistantHeaderTogglesAndChildEditorsKeepTheirOwnTarget() {
        openFixture("Reading")
        val vm = screen.runOnIdle { model() }
        val owners = screen.runOnIdle { assertTrue(vm.addAssistant("Fixture Iris")); vm.state.value.assistants }
        val current = vm.state.value.current.assistantId
        val other = owners.single { it.id != current }
        tag("header-drawer-capsule").performTouchInput { click() }
        val header = tag("drawer-assistant-header")
        val label = screen.onNodeWithText("全部助手", useUnmergedTree = true)
        label.assertDoesNotExist()
        header.performTouchInput { click(Offset(width - 2f, center.y)) }
        val child = tag("assistant-row-" + other.id)
        val rowLeft = child.assertIsDisplayed().fetchSemanticsNode().boundsInWindow.left
        val caption = label.assertIsDisplayed().fetchSemanticsNode().boundsInWindow.roundToIntRect()
        assertEquals(rowLeft + 4, caption.left.toFloat(), 1f)
        assertTrue(rowLeft > header.fetchSemanticsNode().boundsInWindow.left + 24)
        assertEquals(Color.WHITE, textInk(label))
        paintedFrame { image ->
            // Small antialiased glyphs need not have a fully opaque interior pixel.
            val peak = (caption.left until caption.right).maxOf { x -> (caption.top until caption.bottom).maxOf { y ->
                val pixel = image.getPixel(x, y)
                minOf(Color.red(pixel), Color.green(pixel), Color.blue(pixel))
            } }
            assertTrue("Visible label at $caption, peak=$peak", peak > 160)
        }
        header.performTouchInput { click(Offset(2f, center.y)) }
        label.assertDoesNotExist()
        header.performTouchInput { click(center) }
        for (owner in owners) {
            val edit = screen.activity.getString(R.string.assistant_edit, owner.name)
            screen.onNodeWithContentDescription(edit).performTouchInput { click() }
            val detail = hasTestTag("assistant-detail-" + owner.id)
            screen.onNode(detail).assertIsDisplayed()
            if (owner.id == current) tag("agent-thread-context").assertExists()
            else tag("agent-thread-context").assertDoesNotExist()
            assertEquals(current, vm.state.value.current.assistantId)
            screen.onNode(hasContentDescription(screen.activity.getString(R.string.settings_back)) and hasAnyAncestor(detail))
                .performTouchInput { click() }
            label.assertIsDisplayed()
        }
        child.performTouchInput { click() }
        screen.waitUntil(5_000) { vm.state.value.current.assistantId == other.id }
        tag("header-drawer-capsule").performTouchInput { click() }
        screen.onNode(hasText(other.name) and hasAnyAncestor(hasTestTag("drawer-assistant-header")), useUnmergedTree = true)
            .assertIsDisplayed()
        label.assertDoesNotExist()
        screen.onNode(hasText("Reading") and hasAnyAncestor(hasTestTag("drawer-conversation-list"))).assertDoesNotExist()
    }

    @Test fun panelTravelsDownFromThePillAndReturnsThroughAnIntermediateFrame() {
        openFixture("Reading")
        val previousScale = ValueAnimator.getDurationScale()
        val clock = screen.mainClock
        fun frame() = screen.runOnIdle { screen.activity.window.decorView.drawToBitmap() }
        fun startTransition() {
            // The header lives in a subcomposed Scaffold. Deliver its Android layout pass
            // before advancing the Compose clock to the frame we want to measure.
            clock.advanceTimeByFrame()
            screen.waitForIdle()
        }
        try {
            systemScale(1f)
            val anchor = identity().fetchSemanticsNode().boundsInRoot
            val center = anchor.center.x.roundToInt()
            val band = (anchor.right.roundToInt() + 2)..(anchor.right.roundToInt() + 10)
            val before = frame()
            clock.autoAdvance = false
            holdChip()
            startTransition()
            clock.advanceTimeBy(128)
            val opening = frame()
            clock.advanceTimeBy(450)
            val expanded = tag("context-window").fetchSemanticsNode().boundsInRoot.top.roundToInt()
            val surface = frame().getPixel(center, expanded + 2)
            // Closing removes the accessibility pane and leaves the pill unobstructed.
            // Track the painted shell just outside the pill where it still crosses the header.
            fun shellTop(bitmap: Bitmap): Int? = (anchor.top.roundToInt()..expanded + 4).firstOrNull { y ->
                band.count { x -> bitmap.getPixel(x, y) == surface } >= 7
            }
            assertNull("unopened surface", shellTop(before))
            assertTrue("expanded=$expanded anchor=$anchor", expanded >= anchor.bottom)
            val openingTop = shellTop(opening)
            assertTrue("opening=$openingTop expanded=$expanded", openingTop != null && openingTop > anchor.top && openingTop < expanded)
            back()
            startTransition()
            clock.advanceTimeBy(144)
            val closing = shellTop(frame())
            assertTrue("anchor=$anchor closing=$closing expanded=$expanded", closing != null && closing > anchor.top && closing < expanded)
            clock.advanceTimeBy(450)
            tag("context-window").assertDoesNotExist()
            assertNull("returned to the title pill", shellTop(frame()))
        } finally {
            clock.autoAdvance = true
            systemScale(previousScale)
        }
    }
}
