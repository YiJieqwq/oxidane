package io.hydrion.hub.timeline.preview

import android.os.Looper
import android.view.ViewGroup
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.text.input.TextFieldValue
import io.hydrion.hub.MainActivity
import io.hydrion.hub.R
import io.hydrion.hub.model.Message
import io.hydrion.hub.model.Role
import io.hydrion.hub.timeline.*
import io.hydrion.hub.ui.ChatReadingAnchor
import io.hydrion.hub.ui.ConversationReadingPosition
import io.hydrion.hub.ui.LocalConversationReading
import io.hydrion.hub.ui.LocalThreadPageSearch
import io.hydrion.hub.ui.LocalTimelinePreviewTotal
import io.hydrion.hub.ui.ThreadPageSearch
import io.hydrion.hub.ui.composer.TimelineSearchField
import io.hydrion.hub.ui.theme.HydrionTheme
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w360dp-h720dp-night-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TimelineSearchRaceTest {
    @get:Rule val screen = createAndroidComposeRule<MainActivity>()

    @Test fun clearWhileLoadingAnotherWindowKeepsTheReadingPosition() = race("")

    @Test fun replaceWithNoHitsWhileLoadingAnotherWindowKeepsTheReadingPosition() = race("is:turn id:99")

    @Test fun draggingShowsOnlyTheLoadedRevisionTotalAndNeverStartsASearch() {
        val store = CopyReader()
        val search = ThreadPageSearch()
        val revision = mutableLongStateOf(1)
        val release = CompletableDeferred<Unit>()
        screen.runOnIdle { screen.activity.findViewById<ViewGroup>(android.R.id.content).removeAllViews() }
        screen.setContent {
            HydrionTheme {
                CompositionLocalProvider(LocalTimelinePreviewTotal provides { search.totalTurns = it }) {
                    val current = revision.longValue
                    TurnPageList(store.threadId, refresh = current, read = { _, before, resources, zone ->
                        if (current == 2L) release.await()
                        store.timelinePage(store.threadId, null, TurnWindow.Before(before), resources, zone)
                            .copy(totalTurns = if (current == 1L) 27 else 28)
                    })
                    TimelineSearchField(search, R.string.timeline_search_hint, opened = 0f,
                        active = false, transferFocus = false)
                }
            }
        }
        val total = screen.onNodeWithTag("page-search-total", true)
        await { search.totalTurns == 27 }
        total.assertTextEquals("27")
        try {
            screen.runOnIdle { revision.longValue = 2L }
            screen.waitForIdle()
            total.assertDoesNotExist()
        } finally { release.complete(Unit) }
        await { search.totalTurns == 28 }
        total.assertTextEquals("28")
        screen.onNodeWithTag("page-search-editor", true).assertDoesNotExist()
        screen.runOnIdle {
            assertEquals(null, search.scopeThread)
            assertEquals(null, search.scan)
            assertEquals(0, search.items.size)
        }
    }

    private fun race(replacement: String) {
        val store = CopyReader()
        val reading = ConversationReadingPosition { true }.apply {
            captureChat = { ChatReadingAnchor("user27", 0, "Q27", false) }
        }
        val search = ThreadPageSearch()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Unit>()
        screen.runOnIdle { screen.activity.findViewById<ViewGroup>(android.R.id.content).removeAllViews() }
        screen.setContent {
            HydrionTheme {
                CompositionLocalProvider(LocalConversationReading provides reading, LocalThreadPageSearch provides search) {
                    TurnPageList(store.threadId, read = { previous, before, resources, zone ->
                        store.timelinePage(store.threadId, previous, TurnWindow.Before(before), resources, zone)
                    }, navigate = { previous, move, resources, zone ->
                        val page = store.timelinePage(store.threadId, previous, move, resources, zone)
                        // Hold only the search landing. The scanner's Before reads and the next query stay live.
                        if (move == TurnWindow.Around("Q1")) {
                            started.complete(Unit)
                            try { release.await() } finally { finished.complete(Unit) }
                        }
                        page
                    })
                }
            }
        }
        await { search.totalTurns == 27 }
        val last = screen.onNodeWithTag("preview-card:Q27", useUnmergedTree = true)
        val top = last.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top
        val anchor = screen.runOnIdle { reading.timelineTurn ?: "Q27" }
        screen.runOnIdle { search.edit(TextFieldValue("is:turn id:1")) }
        try {
            await { started.isCompleted }
            screen.runOnIdle { search.edit(TextFieldValue(replacement)) }
            await {
                search.needle == replacement && search.matches.isEmpty() && search.problem == null &&
                    if (replacement.isEmpty()) search.scan == null
                    else search.scan?.query === search.query && search.scan?.result != null
            }
        } finally {
            release.complete(Unit)
        }
        await { finished.isCompleted }
        assertEquals(top, last.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top, 1f)
        screen.runOnIdle {
            assertEquals(anchor, reading.timelineTurn ?: "Q27")
            search.edit(TextFieldValue("is:turn id:2"))
        }
        await { screen.onAllNodesWithTag("page-match:Q2", true).fetchSemanticsNodes().isNotEmpty() }
        screen.onNodeWithTag("page-match:Q2", true).assertIsDisplayed()
        screen.runOnIdle {
            assertEquals("Q2", search.matches.single().turn)
            assertEquals("Q2", reading.timelineTurn)
        }
    }

    private fun await(condition: () -> Boolean) {
        screen.waitUntil(15_000) {
            shadowOf(Looper.getMainLooper()).idle()
            // The barrier can change off the Compose test clock, even when no UI
            // assertion is fetching semantics. Apply pending snapshot writes each frame.
            Snapshot.sendApplyNotifications()
            condition()
        }
        screen.waitForIdle()
    }

    /** At the normal 24-turn window size, the last page excludes both Q1 and Q2. */
    private class CopyReader : RecordedTimelineSource, RecordedTimelineView {
        override val threadId = "312ecdf6-8280-4532-929b-961231ba913a"
        override val watermark = 0L
        private val rows = (1..27).map { n ->
            val prompt = Message("user$n", Role.User, "Question $n")
            val turn = TimelineTurn("Q$n", n.toLong(), null)
            val recorded = RecordedChatTurn(turn, emptyList(), null, emptyList(), listOf(prompt.sourceId), emptyList())
            TimelineCardFacts(DisplayGeneration(emptyList(), null, null), recorded, emptyList(), emptySet(),
                emptyMap(), listOf(prompt), RequestWriteSnapshot.at(watermark, emptyList<EventHead>(), { it }) { emptySet() },
                emptyMap())
        }

        override suspend fun openCardView(thread: String, at: Long?) = this
        override suspend fun landmarks(numbers: List<Long>) = emptyList<RailLandmark>()

        override suspend fun cards(window: TurnWindow, limit: Int): TimelineCardWindow {
            val page = when (window) {
                is TurnWindow.Before -> rows.filter { it.recorded.turn.cursor < window.cursor }.takeLast(limit)
                is TurnWindow.After -> rows.filter { it.recorded.turn.cursor > window.cursor }.take(limit)
                is TurnWindow.Around -> {
                    val index = rows.indexOfFirst { it.recorded.turn.id == window.turnId }
                    check(index >= 0)
                    rows.drop(index.coerceAtMost((rows.size - limit).coerceAtLeast(0))).take(limit)
                }
            }
            return TimelineCardWindow(page, "Q1", "Q27", range = null, totalTurns = rows.size)
        }
    }
}
