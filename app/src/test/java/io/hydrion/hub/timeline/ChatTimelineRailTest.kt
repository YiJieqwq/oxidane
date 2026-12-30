package io.hydrion.hub.timeline

import android.graphics.Color
import android.hardware.Sensor
import android.hardware.SensorManager
import android.os.Looper
import android.os.SystemClock
import android.view.View
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.drawToBitmap
import androidx.lifecycle.Lifecycle
import io.hydrion.hub.MainActivity
import io.hydrion.hub.ui.TouchRecorder
import io.hydrion.hub.R
import io.hydrion.hub.timeline.preview.ChatTimelinePage
import io.hydrion.hub.timeline.preview.page
import io.hydrion.hub.model.*
import io.hydrion.hub.ui.ChatReadingAnchor
import io.hydrion.hub.ui.ConversationReadingPosition
import io.hydrion.hub.ui.LocalConversationReading
import io.hydrion.hub.ui.LocalTimelineBars
import io.hydrion.hub.ui.chrome.ConversationTimeline
import io.hydrion.hub.ui.chrome.TimelineRailHost
import io.hydrion.hub.ui.chrome.TimelineRailSetting
import io.hydrion.hub.ui.chrome.rememberTimelineRailSetting
import io.hydrion.hub.ui.openConversationTimeline
import io.hydrion.hub.ui.returnFromTimeline
import io.hydrion.hub.ui.theme.HubStyle
import io.hydrion.hub.ui.theme.HydrionTheme
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.SensorEventBuilder
import org.robolectric.shadows.ShadowSensor
import org.robolectric.shadows.ShadowViewRootImpl

private const val IME_WINDOW = "en-rUS-w407dp-h904dp-night-xxhdpi"

// The counter and the visible destination can settle on different frames after a cross-window scan.
internal fun PlainChatFixture.awaitTimelineSearch(expected: String, target: SemanticsMatcher? = null) {
    val counter = hasTestTag("page-search-count") and hasText(expected)
    screen.waitUntil(15_000) {
        shadowOf(Looper.getMainLooper()).idle()
        screen.onAllNodes(counter, true).fetchSemanticsNodes().isNotEmpty() &&
            (target == null || screen.onAllNodes(target, true).fetchSemanticsNodes().isNotEmpty())
    }
}

// The v1 rule can resume a cross-window seek on the worker that read the cards.
// Queue the continuation on the UI test clock before observing the list and its semantics.
class ChatTimelineRailTest : PlainChatFixture(createAndroidComposeRule<MainActivity>()) {
    private fun recordedThreads(store: ThreadChatStore, count: Int, longLast: Boolean = false,
        prompt: (Int) -> String = { "Observation $it" }): Pair<Conversation, Conversation> {
        val rows = buildList {
            repeat(count) { i ->
                val input = Message(role = Role.User, text = prompt(i), createdAt = 1_700_000_000_000 + 1_000L * i)
                add(input)
                val answer = if (longLast && i == count - 1) "Long local answer. ".repeat(120) else "Local answer $i"
                add(Message(role = Role.Assistant, text = answer, replyTo = input.id))
            }
        }
        val chat = Conversation(title = "Source", messages = rows)
        val fork = chat.copyThrough(rows.lastIndex, "Local fork", chat.updatedAt, false)
        store.stageFork(fork)
        assertTrue(store.write(HistoryChanges().full(SavedWorkspace(history = listOf(chat, fork),
            drafts = mapOf(chat.id to Draft(text = "Saved before reading"))))))
        for ((user, assistant) in rows.chunked(2)) {
            val dispatch = ChatDispatch(store, chat.id, assistant) { true }
            dispatch.inputs = listOf(user)
            runBlocking {
                dispatch.beforeWrite(local = true)
                dispatch.finish(if (assistant == rows.last()) Outcome.INTERRUPTED else Outcome.COMPLETED)
            }
        }
        return chat to fork
    }

    private fun keyboard(dp: Int) {
        screen.runOnUiThread {
            val content = screen.activity.findViewById<View>(android.R.id.content)
            val type = WindowInsetsCompat.Type.ime()
            val insets = WindowInsetsCompat.Builder(ViewCompat.getRootWindowInsets(content) ?: WindowInsetsCompat.CONSUMED)
                .setInsets(type, Insets.of(0, 0, 0, (dp * screen.density.density).roundToInt()))
                .setVisible(type, dp > 0).build()
            ViewCompat.dispatchApplyWindowInsets(content, insets)
        }
        screen.waitForIdle()
    }

    @Test @Config(qualifiers = "en-rUS-w320dp-h720dp-night-mdpi", fontScale = 1.5f)
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun narrowSearchKeepsTheFullTurnTotalBesideMatchesAcrossWindowsAndKeyboardChanges() {
        val app = isolatedApp()
        val store = ThreadChatStore(AppRestoreStore.current(app).threads(app.filesDir))
        val (chat, _) = recordedThreads(store, 241) { if (it >= 239) "Larkspur $it" else "Observation $it" }
        val vm = attach(app, null, ResponsesTransport { error("Search opened a transport") })
        fun tag(name: String) = screen.onNodeWithTag(name, true)
        fun bounds(name: String) = tag(name).fetchSemanticsNode().boundsInRoot
        fun await(matcher: SemanticsMatcher) = screen.waitUntil(15_000) {
            shadowOf(Looper.getMainLooper()).idle()
            screen.onAllNodes(matcher, true).fetchSemanticsNodes().isNotEmpty()
        }
        val editor = tag("page-search-editor")
        val total = tag("page-search-total")
        val count = tag("page-search-count")
        val previous = screen.onNodeWithContentDescription(app.getString(R.string.page_search_previous))
        val next = screen.onNodeWithContentDescription(app.getString(R.string.page_search_next))
        val clear = screen.onNodeWithContentDescription(app.getString(R.string.page_search_clear))
        fun hint() = screen.onNode(hasText(app.getString(R.string.timeline_search_hint)) and
            hasAnyAncestor(hasTestTag("page-search-editor")), true).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        fun checkCounts(expected: String) {
            awaitTimelineSearch(expected)
            total.assertIsDisplayed().assertTextEquals("241")
            count.assertIsDisplayed().assertTextEquals(expected)
            val layout = mutableListOf<TextLayoutResult>()
            count.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layout) }
            assertFalse("Count $expected clipped", layout.single().hasVisualOverflow)
        }
        fun checkControls(position: Int) {
            checkCounts("$position/2")
            val bar = bounds("composer-capsule")
            val controls = listOf(tag("page-search-icon"), tag("timeline-filter"), previous, count, next, total)
                .map { it.assertIsDisplayed().fetchSemanticsNode().boundsInRoot }
            assertTrue(controls.all { it.left >= bar.left && it.right <= bar.right && it.bottom <= bar.bottom })
            assertTrue("Controls overlap at 320dp: $controls", controls.zipWithNext().all { (a, b) -> a.right <= b.left })
            controls.forEach { assertEquals(bar.bottom - 24f, it.center.y, 1f) }
            assertTrue(bounds("page-search-editor").bottom <= controls.minOf { it.top })
            assertTrue(clear.assertIsEnabled().fetchSemanticsNode().boundsInRoot.top < controls.first().top)
        }
        try {
            screen.runOnIdle { vm.openConversation(chat.id) }
            tag("message-timeline").performScrollToKey(chat.messages[200].id)
            screen.openConversationTimeline()
            await(hasTestTag("timeline-rail"))
            await(hasTestTag("page-search-total") and hasText("241"))
            checkCounts("241")
            val folded = bounds("composer-capsule")
            assertEquals(48f, folded.height, 1f)
            assertEquals(folded.center.x, hint().center.x, 1f)
            assertEquals(folded.center.y, hint().center.y, 1f)
            tag("timeline-filter").assertDoesNotExist()

            // Cross the 24-card window before searching. The total belongs to the whole thread.
            tag("timeline-rail").performTouchInput { click(Offset(centerX, height - 1f)) }
            await(hasTestTag("preview-card:" + chat.messages[480].chatTurnId()))
            total.assertTextEquals("241")
            editor.performTouchInput { click() }.assertIsFocused()
            keyboard(220)
            val raised = bounds("composer-capsule")
            assertTrue(raised.height >= 94f && raised.width > folded.width)
            assertEquals(raised.left + 15f, hint().left, 1f)
            assertEquals(bounds("page-search-editor").left, hint().left, 1f)
            assertTrue(hint().bottom <= bounds("timeline-filter").top)
            tag("timeline-filter").assertHasClickAction().assertIsEnabled()
            checkCounts("241")
            clear.assertDoesNotExist()

            editor.performTextReplacement("Larkspur")
            await(hasTestTag("page-match:" + chat.messages[478].chatTurnId()))
            checkControls(1)
            next.performTouchInput { click() }
            await(hasTestTag("page-match:" + chat.messages[480].chatTurnId()))
            checkControls(2)
            editor.assertIsFocused()
            keyboard(0)
            editor.assertIsNotFocused().assertTextContains("Larkspur")
            assertEquals(folded.width, bounds("composer-capsule").width, 1f)
            checkControls(2)
            previous.performTouchInput { click() }
            await(hasTestTag("page-match:" + chat.messages[478].chatTurnId()))
            checkControls(1)
            clear.performTouchInput { click() }
            editor.assertIsNotFocused()
            assertEquals("", editor.fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
            assertEquals(folded, bounds("composer-capsule"))
            assertEquals(folded.center.x, hint().center.x, 1f)
            checkCounts("241")
            next.assertDoesNotExist()
            previous.assertDoesNotExist()
            screen.returnFromTimeline()
            tag("thread-timeline").assertDoesNotExist()
            assertEquals("Saved before reading", vm.state.value.draft.text)
        } finally {
            screen.runOnIdle { owner.viewModelStore.clear() }
        }
    }

    private fun recordedRail(store: ThreadChatStore, chat: Conversation,
        reading: ConversationReadingPosition, feedback: TouchRecorder): SemanticsNodeInteraction {
        screen.runOnIdle {
            screen.activity.setContent {
                CompositionLocalProvider(LocalHapticFeedback provides feedback, LocalConversationReading provides reading) {
                    HydrionTheme { ChatTimelinePage(store, chat.id, store.revision) }
                }
            }
        }
        screen.waitUntil(12_000) {
            shadowOf(Looper.getMainLooper()).idle()
            screen.onAllNodesWithTag("timeline-rail", true).fetchSemanticsNodes().isNotEmpty()
        }
        return screen.onNodeWithTag("timeline-rail", true)
    }

    @Test @Config(qualifiers = "en-rUS-w360dp-h720dp-night-mdpi") @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun firstRailTapIsSilentWhenThePagerSettlesAfterTheCardsAreMeasured() {
        val app = isolatedApp()
        val store = ThreadChatStore(AppRestoreStore.current(app).threads(app.filesDir))
        val (chat, _) = recordedThreads(store, 21)
        val middle = chat.messages.filter { it.role == Role.User }[10]
        val atRest = mutableStateOf(false)
        val reading = ConversationReadingPosition { atRest.value }.apply {
            captureChat = { ChatReadingAnchor(middle.id, 0, middle.chatTurnId(), false) }
        }
        val feedback = TouchRecorder()
        val rail = recordedRail(store, chat, reading, feedback)
        val card = screen.onNodeWithTag("preview-card:" + middle.chatTurnId(), true)
        val before = card.assertIsDisplayed().fetchSemanticsNode().boundsInRoot

        // Only the pager settles. No scroll or layout change should be needed.
        screen.runOnIdle { atRest.value = true }
        assertEquals(before, card.fetchSemanticsNode().boundsInRoot)
        val progress = rail.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].current
        screen.runOnIdle {
            assertNull(reading.timelineTurn)
            feedback.expect()
        }
        rail.performTouchInput { click(center) }
        screen.runOnIdle {
            assertEquals(middle.chatTurnId(), reading.timelineTurn)
            feedback.expect()
        }
        assertEquals(.5f, progress, .001f)
        rail.performTouchInput { click(Offset(centerX, 1f)) }
        screen.runOnIdle {
            assertEquals(chat.messages.first().chatTurnId(), reading.timelineTurn)
            feedback.expect(HapticFeedbackType.SegmentTick)
        }
    }

    @Test @Config(qualifiers = "en-rUS-w360dp-h720dp-night-mdpi") @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun railTicksOnlyWhenCommittingADifferentTurn() {
        val app = isolatedApp()
        val store = ThreadChatStore(AppRestoreStore.current(app).threads(app.filesDir))
        val (chat, _) = recordedThreads(store, 3)
        val feedback = TouchRecorder()
        val events = feedback.pulses
        val rail = recordedRail(store, chat, ConversationReadingPosition { true }, feedback)
        fun expect(progress: Float, ticks: Int) {
            assertEquals(progress, rail.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].current, .001f)
            screen.runOnIdle { assertEquals(List(ticks) { HapticFeedbackType.SegmentTick }, events) }
        }
        expect(0f, 0)
        rail.performTouchInput { click(center) }
        expect(.5f, 1)
        rail.performTouchInput { click(center) }
        expect(.5f, 1)
        rail.performTouchInput { down(center); moveTo(percentOffset(.5f, .1f)) }
        expect(0f, 1)
        rail.performTouchInput { cancel() }
        expect(.5f, 1)

        // Let the last turn become current before release. The origin is still the middle turn.
        rail.performTouchInput { down(center); moveTo(percentOffset(.5f, .9f)) }
        expect(1f, 1)
        rail.performTouchInput { up() }
        expect(1f, 2)
    }

    @Test @Config(qualifiers = "en-rUS-w400dp-h869dp-night-mdpi")
    fun manualSwitchLocksDuringTouchAndRestoresThePhysicalEdgeInRtl() {
        val app = isolatedApp()
        val chat = Conversation(messages = listOf(Message("u", Role.User, "Question"),
            Message("a", Role.Assistant, "Answer", replyTo = "u")))
        val inbox = AskUserInbox({ chat.id }) { false }
        val feedback = TouchRecorder()
        val generation = mutableStateOf(0)
        lateinit var setting: TimelineRailSetting
        screen.runOnIdle {
            screen.activity.setContent {
                HydrionTheme {
                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl,
                        LocalContext provides app, LocalHapticFeedback provides feedback) {
                        key(generation.value) {
                            setting = rememberTimelineRailSetting()
                            TimelineRailHost(setting, shakeEnabled = false) { ConversationTimeline(chat, null, inbox) }
                        }
                    }
                }
            }
        }
        val rail = screen.onNodeWithTag("timeline-rail", true)
        val time = screen.onNodeWithTag("timeline-rail-time", true)
        fun axis() = rail.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.center.x
        assertEquals(376f, axis(), 1f)
        rail.performTouchInput { down(center) }
        screen.runOnIdle { setting.switch() }
        assertEquals(376f, axis(), 1f)
        assertEquals(336f, time.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.right, 1f)
        rail.performTouchInput { cancel() }
        screen.runOnIdle { feedback.expect() }
        assertEquals(376f, axis(), 1f)
        screen.runOnIdle { setting.switch() }
        assertEquals(24f, axis(), 1f)
        val previous = setting
        screen.runOnIdle { generation.value++ }
        assertEquals(24f, axis(), 1f)
        assertNotSame(previous, setting)
        rail.performTouchInput { down(center) }
        assertEquals(64f, time.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.left, 1f)
        rail.performTouchInput { cancel() }
        screen.runOnIdle { feedback.expect(HapticFeedbackType.SegmentTick) }
    }

    @Test @Config(sdk = [35], qualifiers = "en-rUS-w400dp-h869dp-night-mdpi")
    fun shakingSwitchesOnlyOnTheFocusedTimelineAndNeverMovesAHeldRail() {
        val app = isolatedApp()
        val store = ThreadChatStore(AppRestoreStore.current(app).threads(app.filesDir))
        val (chat, _) = recordedThreads(store, 13)
        val manager = shadowOf(requireNotNull(screen.activity.applicationContext.getSystemService(SensorManager::class.java)))
        val sensor = ShadowSensor.newInstance(Sensor.TYPE_ACCELEROMETER)
        manager.addSensor(sensor)
        val vm = attach(app, null, ResponsesTransport { error("Timeline navigation opened a transport") })
        val rail = screen.onNodeWithTag("timeline-rail", true)
        fun bounds() = rail.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        fun listeners(count: Int) {
            screen.waitForIdle()
            assertEquals(count, manager.listeners.count { manager.hasListener(it, sensor) })
        }
        fun focusWindow(focused: Boolean) {
            // Dispatch through the window root so hasWindowFocus and the view tree
            // observer used by Compose see the same state as the view callbacks.
            screen.runOnUiThread {
                Shadow.extract<ShadowViewRootImpl>(screen.activity.window.decorView.parent)
                    .callWindowFocusChanged(focused)
            }
            screen.runOnIdle { assertEquals(focused, screen.activity.hasWindowFocus()) }
        }
        var nanos = 0L
        fun shake() = screen.runOnIdle {
            nanos = maxOf(nanos, SystemClock.elapsedRealtimeNanos()) + 1_000_000_000L
            for (x in listOf(0f, 20f, -20f, 20f, -20f, 20f)) {
                nanos += 90_000_000L
                val sample = SensorEventBuilder.newBuilder().setSensor(sensor).setTimestamp(nanos)
                    .setValues(floatArrayOf(x, 0f, 9.81f)).build()
                manager.sendSensorEventToListeners(sample, sensor)
            }
        }
        try {
            screen.runOnIdle { vm.openConversation(chat.id) }
            listeners(0)
            screen.openConversationTimeline()
            screen.waitUntil(15_000) {
                shadowOf(Looper.getMainLooper()).idle()
                screen.onAllNodesWithTag("timeline-rail", true).fetchSemanticsNodes().isNotEmpty()
            }
            listeners(1)
            val left = bounds()
            assertEquals(24f, left.center.x, 1f)
            shake()
            val right = bounds()
            assertEquals(376f, right.center.x, 1f)
            assertEquals(left.top, right.top, 0f)
            assertEquals(left.bottom, right.bottom, 0f)
            rail.performTouchInput { down(center) }
            val label = screen.onNodeWithTag("timeline-rail-time", true)
            try {
                val tip = label.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                assertEquals(40f, right.center.x - tip.right, 1f)
                shake()
                assertEquals(right, bounds())
                assertEquals(tip, label.fetchSemanticsNode().boundsInRoot)
                rail.performTouchInput { moveTo(Offset(centerX, 1f)) }
                shake()
                assertEquals(right, bounds())
                label.assertIsDisplayed()
            } finally { rail.performTouchInput { cancel() } }
            label.assertDoesNotExist()
            assertEquals(right, bounds())
            rail.performTouchInput { down(center) }
            label.assertIsDisplayed()
            shake()
            assertEquals(right, bounds())
            rail.performTouchInput { up() }
            label.assertDoesNotExist()
            // Committing the middle turn scrolls the terminal dot out of view. The
            // resting track can resize vertically, but its physical edge must not change.
            val committed = bounds()
            assertEquals(right.center.x, committed.center.x, 0f)
            assertEquals(right.width, committed.width, 0f)
            focusWindow(false)
            listeners(0)
            focusWindow(true)
            listeners(1)
            screen.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
            listeners(0)
            screen.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            listeners(1)
            assertEquals(committed.center.x, bounds().center.x, 0f)
            screen.onNodeWithTag("header-drawer-capsule", true).performTouchInput { click() }
            listeners(0)
            screen.runOnUiThread { screen.activity.onBackPressedDispatcher.onBackPressed() }
            listeners(1)
            shake()
            assertEquals(left.center.x, bounds().center.x, 0f)
            assertEquals(committed.height, bounds().height, 0f)
            screen.returnFromTimeline()
            listeners(0)
            assertEquals("Saved before reading", vm.state.value.draft.text)
        } finally {
            manager.removeSensor(sensor)
            screen.runOnUiThread { owner.viewModelStore.clear() }
        }
    }

    @Test @Config(qualifiers = "en-rUS-w400dp-h869dp-night-mdpi") @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun heldRailReplacesEveryLocalStrokeIncludingThoseBehindBothFloatingBars() {
        val app = isolatedApp()
        val store = ThreadChatStore(AppRestoreStore.current(app).threads(app.filesDir))
        val (chat, _) = recordedThreads(store, 13)
        screen.runOnIdle {
            screen.activity.setContent {
                CompositionLocalProvider(LocalTimelineBars provides PaddingValues(top = 72.dp, bottom = 84.dp)) {
                    HydrionTheme { Surface { ChatTimelinePage(store, chat.id, store.revision) } }
                }
            }
        }
        fun tag(id: String) = screen.onNodeWithTag(id, true)
        fun bounds(id: String) = tag(id).fetchSemanticsNode().boundsInWindow
        screen.waitUntil(12_000) {
            shadowOf(Looper.getMainLooper()).idle()
            screen.onAllNodesWithTag("timeline-rail", true).fetchSemanticsNodes().isNotEmpty()
        }
        tag("thread-timeline-list").performScrollToIndex(4)
        val viewport = bounds("thread-timeline-list")
        val rail = tag("timeline-rail")
        val track = bounds("timeline-rail")
        val x = track.center.x.roundToInt()
        assertEquals(viewport.top + 72, track.top, 1f)
        assertEquals(viewport.bottom - 84, track.bottom, 1f)
        // Compare to the same scanline in the empty gutter, 16 px away so the
        // gradient's dither pattern has the same phase in both strips.
        fun outside() = screen.runOnIdle {
            val frame = screen.activity.window.decorView.drawToBitmap()
            try {
                fun ink(start: Float, end: Float) = (start.roundToInt() until end.roundToInt()).count { y ->
                    (x - 4 until x + 4).any { col -> frame.getPixel(col, y) != frame.getPixel(col - 16, y) }
                }
                ink(viewport.top, track.top) to ink(track.bottom, viewport.bottom)
            } finally { frame.recycle() }
        }
        val before = outside()
        assertTrue("Expected local strokes beyond both ends: $before", before.first > 32 && before.second > 32)
        rail.performTouchInput { down(center) }
        try {
            assertEquals(track, bounds("timeline-full-rail"))
            assertEquals(0 to 0, outside())
            val tip = bounds("timeline-rail-time")
            assertEquals(40f, tip.left - track.center.x, 1f)
            screen.runOnIdle {
                val frame = screen.activity.window.decorView.drawToBitmap()
                try {
                    val middle = frame.getPixel(tip.left.roundToInt() + 6, tip.center.y.roundToInt())
                    for (side in listOf(tip.left.roundToInt() + 3, tip.right.roundToInt() - 4)) {
                        assertNotEquals("Rounded time label", middle, frame.getPixel(side, tip.top.roundToInt() + 3))
                    }
                } finally { frame.recycle() }
            }
            for (last in listOf(false, true)) {
                rail.performTouchInput { moveTo(Offset(centerX, if (last) height - 1f else 1f)) }
                val target = if (last) chat.messages.last { it.role == Role.User } else chat.messages.first()
                tag("preview-card:" + target.chatTurnId()).assertIsDisplayed()
                assertEquals(track, bounds("timeline-full-rail"))
                assertEquals(0 to 0, outside())
            }
        } finally { rail.performTouchInput { cancel() } }
        assertEquals(before, outside())
    }

    @Test @Config(qualifiers = "en-rUS-w400dp-h869dp-night-mdpi") @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun shortRailKeepsItsPaintedStopsAndSeeksAtTheLastCircle() {
        val app = isolatedApp()
        val store = ThreadChatStore(AppRestoreStore.current(app).threads(app.filesDir))
        val (chat, _) = recordedThreads(store, 2)
        val reading = ConversationReadingPosition { true }
        screen.runOnIdle {
            screen.activity.setContent {
                CompositionLocalProvider(LocalConversationReading provides reading,
                    LocalTimelineBars provides PaddingValues(top = 72.dp, bottom = 84.dp)) {
                    HydrionTheme { Surface { ChatTimelinePage(store, chat.id, store.revision) } }
                }
            }
        }
        screen.waitUntil(12_000) {
            shadowOf(Looper.getMainLooper()).idle()
            screen.onAllNodesWithTag("timeline-rail", true).fetchSemanticsNodes().isNotEmpty()
        }
        val rail = screen.onNodeWithTag("timeline-rail", true)
        val time = screen.onNodeWithTag("timeline-rail-time", true)
        val viewport = screen.onNodeWithTag("thread-timeline-list", true).fetchSemanticsNode().boundsInWindow
        val x = rail.fetchSemanticsNode().boundsInWindow.center.x.roundToInt()
        val card = screen.onNodeWithTag("preview-card:" + chat.messages.first().chatTurnId(), true)
            .fetchSemanticsNode().boundsInWindow
        // Stay in the top padding, clear of text, rounded corners and the date grip.
        val columns = listOf(card.left + 32, card.center.x, card.right - 32)
        data class Frame(val stops: Pair<IntRange, IntRange>, val openingInk: Int, val cardInk: List<Int>)
        // Scan the full viewport, including the empty space below card two. The last stop
        // is hollow (interrupted), so include its sides instead of sampling just one column.
        fun frame(tip: Rect? = null): Frame = screen.runOnIdle {
            val bitmap = screen.activity.window.decorView.drawToBitmap()
            try {
                val rows = (viewport.top.roundToInt() until viewport.bottom.roundToInt()).filter { y ->
                    (x - 4 until x + 4).any { col -> Color.green(bitmap.getPixel(col, y)) > 96 }
                }
                val first = rows.first()
                val last = rows.last()
                val opening = first..rows.withIndex().takeWhile { (i, y) -> y == first + i }.last().value
                val closing = rows.asReversed().withIndex().takeWhile { (i, y) -> y == last - i }.last().value..last
                assertTrue("Expected two 8dp endpoints: $opening, $closing",
                    opening.count() in 7..9 && closing.count() in 7..9)
                if (tip != null) assertEquals("The date should paint above the scrim", HubStyle.Blue.toArgb(),
                    bitmap.getPixel(tip.left.roundToInt() + 6, tip.center.y.roundToInt()))
                Frame(opening to closing, bitmap.getPixel(x, opening.first + 4),
                    columns.map { bitmap.getPixel(it.roundToInt(), card.top.roundToInt() + 6) })
            } finally { bitmap.recycle() }
        }
        val resting = frame()
        assertEquals(1, resting.cardInk.distinct().size)
        assertTrue(Color.green(resting.cardInk.first()) > 20)
        fun IntRange.centerY() = (first + last + 1) / 2f
        val firstCenter = resting.stops.first.centerY()
        val lastCenter = resting.stops.second.centerY()
        assertTrue("Short rail must leave room below the second card", viewport.bottom - lastCenter > 200f)
        val initial = screen.runOnIdle { reading.timelineTurn }
        val target = chat.messages[2].chatTurnId()
        assertNotEquals(target, initial)
        fun dragToLast() {
            val origin = rail.fetchSemanticsNode().boundsInWindow.top
            // Start clear of both stops so the date grip cannot conceal either circle.
            val start = firstCenter + (lastCenter - firstCenter) / 3
            rail.performTouchInput { down(Offset(centerX, start - origin)) }
            val held = frame(time.assertIsDisplayed().fetchSemanticsNode().boundsInWindow)
            assertEquals("The pressed rail must retain both painted endpoint ranges", resting.stops, held.stops)
            assertEquals("Keep the rail above the scrim", resting.openingInk, held.openingInk)
            assertEquals("Uniform dimming from near to far: ${held.cardInk}", 1, held.cardInk.distinct().size)
            for (shift in listOf(16, 8, 0)) {
                val before = (resting.cardInk.first() ushr shift) and 255
                val after = (held.cardInk.first() ushr shift) and 255
                assertEquals("48% black scrim", before * .52f, after.toFloat(), 1f)
            }
            rail.performTouchInput { moveTo(Offset(centerX, lastCenter - origin)) }
            screen.runOnIdle { assertEquals(target, reading.timelineTurn) }
        }
        dragToLast()
        rail.performTouchInput { cancel() }
        time.assertDoesNotExist()
        screen.runOnIdle { assertEquals(initial, reading.timelineTurn) }
        assertEquals("Cancel restores the painted stops and the full card brightness", resting, frame())
        dragToLast()
        rail.performTouchInput { up() }
        time.assertDoesNotExist()
        screen.runOnIdle { assertEquals(target, reading.timelineTurn) }
    }

    @Test @Config(qualifiers = "en-rUS-w360dp-h720dp-night-mdpi") @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun firstRoundStopPreviewsAndReturnsToTheFirstTurn() = checkRoundStop(first = true)

    @Test @Config(qualifiers = "en-rUS-w360dp-h720dp-night-mdpi") @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun lastRoundStopPreviewsAndReturnsToTheLastTurn() = checkRoundStop(first = false)

    private fun checkRoundStop(first: Boolean) {
        val app = isolatedApp()
        val store = ThreadChatStore(AppRestoreStore.current(app).threads(app.filesDir))
        val count = 241
        val (chat, _) = recordedThreads(store, count)
        val target = if (first) chat.messages.first() else chat.messages[chat.messages.size - 2]
        val vm = attach(app, null, ResponsesTransport { error("Navigation opened a transport") })
        val stamp = DateTimeFormatter.ofPattern("MMM d, uuuu, HH:mm:ss", Locale.US).withZone(ZoneId.systemDefault())
        val expected = stamp.format(Instant.ofEpochMilli(target.createdAt))
        val time = screen.onNodeWithTag("timeline-rail-time", true)
        val rail = screen.onNodeWithTag("timeline-rail", true)
        fun await(matcher: SemanticsMatcher) = screen.waitUntil(12_000) {
            shadowOf(Looper.getMainLooper()).idle()
            screen.onAllNodes(matcher, true).fetchSemanticsNodes().isNotEmpty()
        }
        try {
            screen.runOnIdle { vm.openConversation(chat.id) }
            screen.onNodeWithTag("message-timeline").performScrollToKey(chat.messages[200].id)
            screen.openConversationTimeline()
            await(hasTestTag("timeline-rail"))
            fun press(inset: Float) = rail.performTouchInput {
                val offset = inset.dp.toPx()
                down(Offset(centerX, if (first) offset else height - offset))
            }
            press(.5f)
            await(hasTestTag("timeline-rail-time") and hasText(expected))
            rail.performTouchInput { cancel() }
            time.assertDoesNotExist()

            // The dense rail's endpoint centers are 4 dp from the ends, past the first slot.
            val height = rail.getUnclippedBoundsInRoot().let { (it.bottom - it.top).value }
            press(4f)
            await(hasTestTag("timeline-rail-time") and !hasText(app.getString(R.string.panel_loading)))
            val label = time.fetchSemanticsNode().config[SemanticsProperties.Text].single().text
            val preview = chat.messages.first { it.role == Role.User && stamp.format(Instant.ofEpochMilli(it.createdAt)) == label }
            rail.performTouchInput { up() }
            time.assertDoesNotExist()
            await(hasTestTag("preview-card:" + preview.chatTurnId()))
            val node = rail.fetchSemanticsNode()
            val progress = node.config[SemanticsProperties.ProgressBarRangeInfo].current
            val selected = (progress * (count - 1)).roundToInt() + 1
            screen.runOnUiThread { screen.activity.onBackPressedDispatcher.onBackPressed() }
            val shown = screen.onAllNodesWithTag("message-turn-" + target.id).fetchSemanticsNodes().isNotEmpty()
            println("Round stop heightDp=$height first=$first preview=$label turn=$selected targetPresent=$shown")
            assertEquals(if (first) 1 else count, selected)
            assertEquals(expected, label)
            screen.onNodeWithTag("message-turn-" + target.id).assertIsDisplayed()
        } finally {
            screen.runOnIdle { owner.viewModelStore.clear() }
        }
    }

    private enum class Landing { Last, ManualBottom, FlingToEnd, ReadNearEnd, Middle, CancelOverSearch, LongLast }

    @Test @Config(qualifiers = IME_WINDOW) @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun profileSystemBackPreservesTheLastTimelineTurnAboveTheIme() = checkProfileAnchor(Landing.Last, systemBack = true)

    @Test @Config(qualifiers = IME_WINDOW) @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun profileButtonPreservesTheLastTimelineTurnAboveTheIme() = checkProfileAnchor(Landing.Last)

    @Test @Config(qualifiers = IME_WINDOW) @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun profileKeepsTheManuallyReachedBottomAboveTheIme() = checkProfileAnchor(Landing.ManualBottom, systemBack = true)

    @Test @Config(qualifiers = IME_WINDOW) @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun profileAfterFlingToEndKeepsFollowingTheLastTurn() = checkProfileAnchor(Landing.FlingToEnd, systemBack = true)

    @Test @Config(qualifiers = IME_WINDOW) @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun profileDoesNotReplaceANearbyReadingPositionWithTheEnd() = checkProfileAnchor(Landing.ReadNearEnd)

    @Test @Config(qualifiers = IME_WINDOW) @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun profileKeepsAnEarlierTimelineTurnAboveTheIme() = checkProfileAnchor(Landing.Middle)

    @Test @Config(qualifiers = IME_WINDOW) @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun profileKeepsTheSearchHitAfterCancellingADragToTheEnd() = checkProfileAnchor(Landing.CancelOverSearch)

    @Test @Config(qualifiers = IME_WINDOW) @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun profileDoesNotSkipTheStartOfALongLastTurn() = checkProfileAnchor(Landing.LongLast, systemBack = true)

    @Test @Config(qualifiers = IME_WINDOW) @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun tallerKeyboardOnProfileReturnKeepsTheLastReplyVisible() =
        checkProfileAnchor(Landing.Last, systemBack = true, tallerReturn = true)

    @Test @Config(qualifiers = IME_WINDOW) @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun tallerKeyboardOnProfileReturnPreservesTheReadingPosition() =
        checkProfileAnchor(Landing.ReadNearEnd, tallerReturn = true)

    private fun checkProfileAnchor(landing: Landing, systemBack: Boolean = false, tallerReturn: Boolean = false) {
        val app = isolatedApp()
        val store = ThreadChatStore(AppRestoreStore.current(app).threads(app.filesDir))
        val (chat, _) = recordedThreads(store, 241, longLast = landing == Landing.LongLast)
        val vm = attach(app, null, ResponsesTransport { error("Navigation opened a transport") })
        val selection = TextRange(6, 10)
        val editor = screen.onNode(hasTestTag("chat-draft-editor") and hasSetTextAction())
        val last = chat.messages[chat.messages.lastIndex - 1]
        var target = when (landing) {
            Landing.Middle -> chat.messages[120 * 2]
            Landing.CancelOverSearch -> chat.messages[101 * 2]
            else -> last
        }
        fun tag(name: String) = screen.onNodeWithTag(name, true)
        fun await(name: String) = screen.waitUntil(15_000) {
            shadowOf(Looper.getMainLooper()).idle()
            screen.onAllNodesWithTag(name, true).fetchSemanticsNodes().isNotEmpty()
        }
        fun checkDraft() {
            editor.assertIsFocused().assertTextEquals("Saved before reading")
            assertEquals(selection, editor.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
            assertEquals("Saved before reading", vm.state.value.draft.text)
            assertEquals(chat.id, vm.state.value.current.id)
        }
        fun dock() = tag("composer-capsule").fetchSemanticsNode().boundsInRoot.top
        fun targetY(stage: String): Float {
            // A row can be composed and even "displayed" underneath the floating input.
            val header = tag("floating-header").fetchSemanticsNode().boundsInRoot.bottom
            val bottom = dock()
            val row = screen.onAllNodesWithText(target.text, useUnmergedTree = true)
                .fetchSemanticsNodes().singleOrNull()?.boundsInRoot
            val sample = "$landing systemBack=$systemBack $stage reading=$header..$bottom text=$row"
            println(sample)
            assertTrue(sample, row != null && row.height > 0 && row.top >= header && row.bottom <= bottom)
            return requireNotNull(row).top
        }
        try {
            screen.runOnIdle { vm.openConversation(chat.id) }
            editor.performClick()
            keyboard(332)
            editor.performTextInputSelection(selection)
            checkDraft()
            val list = tag("message-timeline")
            list.performScrollToKey(chat.messages[100 * 2].id)
            screen.openConversationTimeline()
            await("timeline-rail")
            val search = tag("page-search-editor").assertIsFocused()
            val cancelSeek = landing == Landing.CancelOverSearch
            if (cancelSeek) {
                search.performTextReplacement(target.text)
                awaitTimelineSearch("1/1", hasTestTag("page-match:" + target.chatTurnId()))
                tag("page-search-count").assertTextEquals("1/1")
                await("preview-card:" + target.chatTurnId())
            }
            val rail = tag("timeline-rail")
            rail.performTouchInput {
                down(percentOffset(.5f, .2f))
                moveTo(if (landing == Landing.Middle) center else Offset(centerX, height - .5.dp.toPx()), 320)
            }
            await("preview-card:" + (if (cancelSeek) last else target).chatTurnId())
            if (cancelSeek) {
                rail.performTouchInput { cancel() }
                await("preview-card:" + target.chatTurnId())
                search.assertTextContains(target.text)
                awaitTimelineSearch("1/1")
                tag("page-search-count").assertTextEquals("1/1")
            } else rail.performTouchInput { up() }
            screen.returnFromTimeline()
            tag("thread-timeline").assertDoesNotExist()
            checkDraft()
            var top = targetY("landed")
            val fling = landing == Landing.FlingToEnd
            val readBack = landing == Landing.ReadNearEnd
            if (fling || readBack) {
                // Move away by less than the IME handoff. For the fling, release
                // before reaching the end so only the last inertial frame gets there.
                list.performTouchInput {
                    val start = Offset(536f, 252f)
                    val distance = if (fling) 1008f else 866f
                    down(start)
                    for (step in 1..12) moveTo(start + Offset(0f, distance * step / 12f), 50)
                    advanceEventTime(240)
                    up()
                }
                target = chat.messages[239 * 2]
                val earlier = targetY("reading")
                if (fling) {
                    list.performTouchInput { swipe(Offset(536f, 1200f), Offset(536f, 357f), 215) }
                    target = last
                    assertEquals(top, targetY("fling"), 1f)
                } else top = earlier
                checkDraft()
            }
            if (landing == Landing.ManualBottom) {
                list.performTouchInput {
                    down(percentOffset(.35f, .2f))
                    moveTo(percentOffset(.35f, .39f), 400)
                    advanceEventTime(220)
                    up()
                }
                assertTrue(targetY("away") > top)
                list.performTouchInput { swipe(percentOffset(.35f, .46f), percentOffset(.35f, .12f), 340) }
                assertEquals(top, targetY("manual"), 1f)
                checkDraft()
            }
            val raised = dock()
            tag("conversation-chip").performTouchInput { click() }
            keyboard(0)
            tag("thread-profile").assertIsDisplayed()
            if (systemBack) screen.runOnUiThread { screen.activity.onBackPressedDispatcher.onBackPressed() }
            else tag("profile-back").performTouchInput { click() }
            tag("thread-profile").assertDoesNotExist()
            assertTrue(dock() > raised)
            if (tallerReturn) {
                // Observe the handoff before the fallback for an absent IME can mask a stale edge.
                val clock = screen.mainClock
                clock.autoAdvance = false
                try {
                    keyboard(425)
                    val start = clock.currentTime
                    for (sampleMs in listOf(304L, 752L, 1312L)) {
                        clock.advanceTimeBy(start + sampleMs - clock.currentTime)
                        screen.waitForIdle()
                        val delta = dock() - raised
                        assertTrue(delta < 0f)
                        if (!readBack) {
                            val answer = screen.onNodeWithText(chat.messages.last().text, substring = true, useUnmergedTree = true)
                                .fetchSemanticsNode().boundsInRoot
                            assertTrue("Last reply $answer behind Composer at ${dock()}", answer.height > 0f && answer.bottom <= dock())
                        }
                        assertEquals(if (readBack) top else top + delta, targetY("returning at ${sampleMs}ms"), 1f)
                    }
                } finally { clock.autoAdvance = true }
            }
            keyboard(332)
            checkDraft()
            assertEquals(raised, dock(), 1f)
            assertEquals(top, targetY("restored"), 1f)
            if (fling || readBack) {
                // A subsequent resize must still respect the user's scroll intent.
                keyboard(360)
                val delta = dock() - raised
                assertTrue(delta < 0f)
                assertEquals(if (fling) top + delta else top, targetY("taller"), 1f)
                keyboard(332)
                assertEquals(top, targetY("original"), 1f)
                checkDraft()
            }
        } finally {
            screen.runOnIdle { owner.viewModelStore.clear() }
        }
    }

    @Test fun turnTotalsUseVisibleCopiesAndThePageWatermarkEvenWhenTheRailHasHoles() {
        val app = isolatedApp()
        val store = ThreadChatStore(AppRestoreStore.current(app).threads(app.filesDir))
        val (chat, fork) = recordedThreads(store, 3)
        // Copies 1 and 3 survive. The second number stays reserved in the fork index.
        val sparse = fork.copy(messages = fork.messages.take(2) + fork.messages.takeLast(2))
        fun save(branch: Conversation) = assertTrue(store.write(HistoryChanges().full(
            SavedWorkspace(history = listOf(chat, branch), drafts = mapOf(chat.id to Draft(text = "Saved before reading"))))))
        save(sparse)
        runBlocking {
            suspend fun latest(thread: String, at: Long? = null) =
                store.page(thread, at, Long.MAX_VALUE, app.resources, ZoneId.systemDefault(), limit = 1)
            assertEquals(0, latest(chat.id, at = 0L).totalTurns)
            assertEquals(3, latest(chat.id).totalTurns)
            val before = latest(fork.id)
            assertEquals(1L..3L, before.railRange)
            assertEquals(2, before.totalTurns)
            assertEquals(fork.messages[4].chatTurnId(), before.cards.single().turn.id)

            val input = Message(role = Role.User, text = "New turn in the same fork")
            val reply = Message(role = Role.Assistant, replyTo = input.id, text = "Local reply")
            save(sparse.copy(messages = sparse.messages + input + reply))
            val dispatch = ChatDispatch(store, fork.id, reply) { true }
            dispatch.inputs = listOf(input)
            dispatch.beforeWrite(local = true)
            dispatch.finish(Outcome.COMPLETED)

            val pinned = latest(fork.id, before.at)
            assertEquals(2, pinned.totalTurns)
            assertEquals(before.cards.single().turn.id, pinned.cards.single().turn.id)
            val fresh = latest(fork.id)
            assertEquals(1L..4L, fresh.railRange)
            assertEquals(3, fresh.totalTurns)
            assertEquals(input.chatTurnId(), fresh.cards.single().turn.id)
        }
    }

    @Test fun pointerSeeksAcrossWindowsRestoresOnCancelAndReturnsToTheSelectedChatTurn() {
        val app = isolatedApp()
        val store = ThreadChatStore(AppRestoreStore.current(app).threads(app.filesDir))
        val count = 241
        val (chat, fork) = recordedThreads(store, count)
        val rows = chat.messages
        for (source in listOf(chat, fork)) runBlocking {
            val at = requireNotNull(store.snapshot(source.id)).use { it.at }
            val boundaries = requireNotNull(store.openCardView(source.id, at)).landmarks(listOf(1L, count.toLong()))
            assertEquals(listOf(source.messages.first().chatTurnId(), source.messages[source.messages.size - 2].chatTurnId()),
                boundaries.map { it.point.id })
            assertEquals(listOf(source.id == chat.id, false), boundaries.map { it.complete })
            val start = System.nanoTime()
            val first = boundaries.first().point.id
            val window = store.page(source.id, at, Long.MAX_VALUE, app.resources, ZoneId.systemDefault(),
                move = TurnWindow.Around(first))
            assertEquals(first, window.cards.first().turn.id)
            assertEquals(24, window.cards.size)
            assertEquals(count, window.totalTurns)
            println("Rail first-window projection: fork=${source.id == fork.id}, cards=${window.cards.size}, " +
                "elapsedMs=${(System.nanoTime() - start) / 1_000_000}")
        }
        val vm = attach(app, null, ResponsesTransport { error("Navigation opened a transport") })
        fun tag(id: String) = screen.onNodeWithTag(id, true)
        fun awaitTag(id: String) {
            try {
                screen.waitUntil(12_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    screen.onAllNodesWithTag(id, true).fetchSemanticsNodes().isNotEmpty()
                }
            } catch (timeout: ComposeTimeoutException) {
                // Keep the report limited to synthetic fixture ordinals and UI state.
                val tags = screen.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.TestTag), true)
                    .fetchSemanticsNodes().mapNotNull { it.config.getOrNull(SemanticsProperties.TestTag) }.toSet()
                val ordinals = listOf(chat, fork).map { source -> source.messages.chunked(2).mapIndexedNotNull { n, pair ->
                    n.takeIf { "preview-card:" + pair.first().chatTurnId() in tags }
                } }
                val failed = screen.onAllNodesWithText(app.getString(R.string.recorded_unavailable), useUnmergedTree = true)
                    .fetchSemanticsNodes().isNotEmpty()
                throw AssertionError("Visible rail card indices=$ordinals, error=$failed, held=" +
                    ("timeline-full-rail" in tags) + ", localRail=" + ("timeline-rail" in tags), timeout)
            }
            tag(id).assertIsDisplayed()
        }
        fun card(chat: Conversation, n: Int) = "preview-card:" + chat.messages[n * 2].chatTurnId()
        fun home() {
            screen.runOnUiThread { screen.activity.onBackPressedDispatcher.onBackPressed() }
            tag("message-timeline").assertIsDisplayed()
        }
        val rail = tag("timeline-rail")
        val time = tag("timeline-rail-time")
        val stamp = DateTimeFormatter.ofPattern("MMM d, uuuu, HH:mm:ss", Locale.US).withZone(ZoneId.systemDefault())
        fun expectTime(n: Int) {
            val label = stamp.format(Instant.ofEpochMilli(rows[n * 2].createdAt))
            screen.waitUntil(12_000) {
                shadowOf(Looper.getMainLooper()).idle()
                screen.onAllNodes(hasTestTag("timeline-rail-time") and hasText(label), true).fetchSemanticsNodes().isNotEmpty()
            }
            time.assertIsDisplayed().assertTextEquals(label)
        }
        try {
            screen.runOnIdle { vm.openConversation(chat.id) }
            tag("message-timeline").performScrollToKey(rows[100 * 2].id)
            screen.openConversationTimeline()
            awaitTag(card(chat, 100))
            val originalY = tag(card(chat, 100)).fetchSemanticsNode().boundsInRoot.top
            rail.performTouchInput { down(center) }
            tag("timeline-full-rail").assertIsDisplayed()
            expectTime(120)
            rail.performTouchInput { moveTo(Offset(centerX, 0f)) }
            expectTime(0)
            awaitTag(card(chat, 0))
            rail.performTouchInput { cancel() }
            time.assertDoesNotExist()
            awaitTag(card(chat, 100))
            assertEquals(originalY, tag(card(chat, 100)).fetchSemanticsNode().boundsInRoot.top, 1f)
            tag("timeline-rail-mode").assertDoesNotExist()

            val search = tag("page-search-editor")
            search.performClick().performTextReplacement("Observation 101")
            awaitTimelineSearch("1/1", hasTestTag("page-match:" + rows[101 * 2].chatTurnId()))
            tag("page-search-count").assertTextEquals("1/1")
            rail.performTouchInput { down(percentOffset(.5f, .52f)) }
            expectTime(125)
            screen.waitUntil(10_000) {
                screen.onAllNodesWithTag("timeline-rail-date-mark", true).fetchSemanticsNodes().count { it.boundsInRoot.height > 0f } >= 2
            }
            rail.performTouchInput { moveTo(Offset(centerX, height - 1f)) }
            expectTime(count - 1)
            awaitTag(card(chat, count - 1))
            rail.performTouchInput { moveTo(Offset(centerX, 0f)) }
            expectTime(0)
            awaitTag(card(chat, 0))
            rail.performTouchInput { up() }
            time.assertDoesNotExist()
            awaitTimelineSearch("1/1")
            tag("page-search-count").assertTextEquals("1/1")
            search.assertTextContains("Observation 101")
            home()
            tag("message-turn-" + rows.first().id).assertIsDisplayed()
            assertEquals("Saved before reading", vm.state.value.draft.text)

            screen.onNodeWithContentDescription(app.getString(R.string.conversation_timeline)).performClick()
            awaitTag("timeline-rail")
            screen.onNodeWithContentDescription("Clear search").performClick()
            rail.performTouchInput { down(center); moveTo(Offset(centerX, height - 1f)); up() }
            awaitTag(card(chat, count - 1))
            home()
            tag("message-turn-" + rows[rows.size - 2].id).assertIsDisplayed()

            screen.runOnIdle { vm.openConversation(fork.id) }
            screen.openConversationTimeline()
            awaitTag("timeline-rail")
            rail.performTouchInput { down(center); moveTo(Offset(centerX, 0f)) }
            awaitTag(card(fork, 0))
            time.assertTextEquals(app.getString(R.string.thread_not_recorded))
            rail.performTouchInput { up() }
            val list = tag("thread-timeline-list")
            val before = tag(card(fork, 0)).fetchSemanticsNode().boundsInRoot.top
            // The list draws behind the search field. Start beside the rail, above the dock.
            val area = list.fetchSemanticsNode().boundsInRoot
            val dock = tag("composer-capsule").fetchSemanticsNode().boundsInRoot
            val visibleBottom = minOf(area.bottom, dock.top) - area.top
            list.performTouchInput {
                down(Offset(44.dp.toPx(), visibleBottom * .82f))
                moveTo(Offset(44.dp.toPx(), height * .3f), 400)
            }
            time.assertDoesNotExist()
            list.performTouchInput { up() }
            val first = screen.onAllNodesWithTag(card(fork, 0), true).fetchSemanticsNodes().firstOrNull()
            assertTrue(first == null || first.boundsInRoot.top < before)
            val drawer = screen.onAllNodesWithTag("drawer-sheet", useUnmergedTree = true).fetchSemanticsNodes().singleOrNull()
            val viewport = screen.onRoot().fetchSemanticsNode().boundsInRoot
            if (drawer != null) {
                val left = drawer.positionInRoot.x
                val visible = minOf(viewport.right, left + drawer.size.width) - maxOf(viewport.left, left)
                assertTrue("Scrolling beside the rail must not expose the drawer", visible <= 1f)
            }
            rail.performTouchInput { click(Offset(centerX, height - 1f)) }
            awaitTag(card(fork, count - 1))
            home()
            tag("message-turn-" + fork.messages[fork.messages.size - 2].id).assertIsDisplayed()
        } finally {
            screen.runOnIdle { owner.viewModelStore.clear() }
        }
    }
}
