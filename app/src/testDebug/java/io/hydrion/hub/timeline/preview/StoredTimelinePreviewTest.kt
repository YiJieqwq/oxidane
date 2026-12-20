package io.hydrion.hub.timeline.preview

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.content.res.Configuration
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.roundToIntRect
import androidx.core.view.drawToBitmap
import io.hydrion.hub.R
import io.hydrion.hub.timeline.*
import io.hydrion.hub.ui.TurnTimeFormatter
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.SQLiteMode
import java.io.File
import java.text.SimpleDateFormat
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w430dp-h820dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@OptIn(ExperimentalTestApi::class)
class StoredTimelinePreviewTest {
    // Real SQLite reads finish on IO. Queue their UI continuations on the test clock's main thread.
    @get:Rule val screen = createAndroidComposeRule<SyntheticTimelinePreviewActivity>(effectContext = StandardTestDispatcher())
    private fun tag(id: String) = screen.onNodeWithTag(id, useUnmergedTree = true)
    private fun bounds(id: String) = tag(id).fetchSemanticsNode().boundsInWindow.roundToIntRect()
    private fun awaitTag(id: String) = screen.waitUntil(15_000) {
        screen.onAllNodesWithTag(id, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    }
    private fun capture() = screen.runOnIdle { screen.activity.window.decorView.drawToBitmap() }
    private fun assertFieldRail(bitmap: Bitmap): Int {
        val lane = bounds("preview-rail:field")
        val card = bounds("preview-card:field")
        assertEquals(card.top, lane.top)
        assertEquals(card.bottom, lane.bottom)
        val x = lane.left + 8 // mdpi fixture
        val colors = (card.top until card.bottom).map { bitmap.getPixel(x, it) }
        // One 20-second turn. The 0.5s before reasoning is unassigned; the 1s shared by tool and
        // reconnect is neutral. Network owns only [0,1] and [15,16] on the aggregate rail.
        // Adjacent text from two recorded versions splits at 17 seconds even though both are blue.
        val endpoints = listOf(1.0 to 0xFF74D6C5, 1.5 to 0xFF89909C, 3.0 to 0xFFBCA2EB,
            14.0 to 0xFFE7B66F, 15.0 to 0xFF89909C, 16.0 to 0xFF74D6C5, 17.0 to 0xFF88C4E8,
            20.0 to 0xFF88C4E8)
        var cursor = 0
        for ((seconds, ink) in endpoints) {
            val end = (card.height * (seconds / 20)).roundToInt()
            // The middle and all interior pixels retain their original time attribution.
            // Only the 2 px rounded caps and their 1 px insets can soften the edge pixels.
            if (end > cursor) {
                val peak = colors.subList(cursor, end).maxBy { Color.red(it) }
                val strength = Color.red(peak).toFloat() / Color.red(ink.toInt())
                assertTrue("A non-empty phase was erased at $seconds s", strength > .45f)
                assertEquals(Color.green(ink.toInt()) * strength, Color.green(peak).toFloat(), 2f)
                assertEquals(Color.blue(ink.toInt()) * strength, Color.blue(peak).toFloat(), 2f)
                if (end - cursor >= 5) {
                    for (i in cursor + 3 until end - 3) assertEquals("At row $i", ink.toInt(), colors[i])
                    if (cursor > 0) assertEquals(Color.BLACK, colors[cursor])
                    if (end < card.height) assertEquals(Color.BLACK, colors[end - 1])
                    val cap = card.top + cursor + if (cursor > 0) 1 else 0
                    assertTrue(Color.red(bitmap.getPixel(x - 2, cap)) < Color.red(bitmap.getPixel(x, cap)))
                }
            }
            cursor = end
        }
        assertEquals(card.height, cursor)
        assertEquals(Color.BLACK, bitmap.getPixel(x, card.top - 1))
        assertEquals(Color.BLACK, bitmap.getPixel(x, card.bottom))
        return card.height
    }

    private fun assertConcurrentConnectionsCountOnce(card: StoredTurnCard) {
        val connections = card.labels.lines.filter { it.id == "field-attempt1" || it.id == "field-attempt2" }
        val clock = requireNotNull(card.start).clockRun
        fun measured(line: CardLine, from: Long, to: Long) = line.copy(
            phase = RecordedPhase(line.id, RailTime(clock, from), RailTime(clock, to)))
        val overlapping = listOf(measured(connections.first(), 60_000, 63_000),
            measured(connections.last(), 62_000, 65_000))
        for (order in listOf(overlapping, overlapping.reversed())) {
            val projection = card.copy(labels = card.labels.copy(lines = order))
            assertEquals(TurnRail.Unavailable.OVERLAP, projection.timing)
            val bands = projection.railBands
            assertTrue(bands.zipWithNext().all { (before, after) -> before.to == after.from })
            assertEquals(1.0, bands.sumOf { it.to - it.from }, 1e-9)
            assertEquals(5.0 / 20, bands.filter { it.ink == PhaseInk.CONNECTION }.sumOf { it.to - it.from }, 1e-9)
        }
    }

    private fun assertConnection(id: String, label: String, duration: String, interval: ClosedRange<Double>? = null) {
        val inRow = hasAnyAncestor(hasTestTag("preview-step:$id") or hasTestTag("page-match:$id"))
        for (value in listOf(label, duration))
            screen.onNode(inRow and hasText(value), useUnmergedTree = true).assertIsDisplayed()
        val icon = bounds("preview-connection-icon:$id")
        val bitmap = capture()
        try {
            val teal = 0xFF74D6C5.toInt()
            assertTrue("The connection glyph is drawn", (icon.top until icon.bottom).any { y ->
                (icon.left until icon.right).any { x -> bitmap.getPixel(x, y) == teal }
            })
            if (interval == null) {
                tag("preview-duration:$id").assertDoesNotExist()
            } else {
                val bar = bounds("preview-duration:$id")
                val y = bar.top + bar.height / 2
                val painted = (0 until bar.width).filter { bitmap.getPixel(bar.left + it, y) == teal }
                assertTrue("The connection duration has visible ink", painted.isNotEmpty())
                assertEquals(bar.width * interval.start, painted.first().toDouble(), 2.0)
                assertEquals(bar.width * interval.endInclusive, (painted.last() + 1).toDouble(), 2.0)
            }
        } finally {
            bitmap.recycle()
        }
    }
    private fun assertNode(id: String, hollow: Boolean, bitmap: Bitmap) {
        val marker = bounds(id)
        val x = marker.left + 8
        val y = marker.top + marker.height / 2
        val ink = 0xFFF5F5F5.toInt()
        assertEquals(if (hollow) Color.BLACK else ink, bitmap.getPixel(x, y))
        for (side in listOf(-1, 1)) {
            // A hollow stop must still have ink on both sides. The old 14 dp dash is gone.
            assertTrue((1..4).any { Color.red(bitmap.getPixel(x + side * it, y)) > 170 })
            assertEquals(Color.BLACK, bitmap.getPixel(x + side * 5, y))
            val diagonal = if (side < 0) -4 else 3
            assertEquals(Color.BLACK, bitmap.getPixel(x + diagonal, y + diagonal))
        }
    }

    private fun assertJoin(bitmap: Bitmap, before: String, after: String) {
        val above = bounds("preview-card:$before")
        val below = bounds("preview-card:$after")
        val tick = bounds("preview-end:$before")
        val x = bounds("preview-rail:$before").left + 8
        assertEquals(x, bounds("preview-rail:$after").left + 8)
        assertEquals(above.bottom, tick.top)
        assertEquals(below.top, tick.bottom)
        assertEquals(12, tick.height)
        for (railX in x - 2 until x + 2) {
            assertEquals(Color.BLACK, bitmap.getPixel(railX, tick.top))
            assertEquals(Color.BLACK, bitmap.getPixel(railX, tick.bottom - 1))
        }
        assertNotEquals(Color.BLACK, bitmap.getPixel(x, above.bottom - 2))
        assertNotEquals(Color.BLACK, bitmap.getPixel(x, below.top + 2))
    }

    private fun fieldHeader(): List<Int> {
        val header = hasAnyAncestor(hasTestTag("preview-toggle:field"))
        val date = SimpleDateFormat("MMM d, yyyy, HH:mm:ss", Locale.US)
            .format(Date.from(Instant.parse("2025-11-29T19:24:47Z")))
        fun textBounds(text: String) = screen.onNode(header and hasText(text), useUnmergedTree = true)
            .assertIsDisplayed().fetchSemanticsNode().boundsInWindow.roundToIntRect()
        val number = textBounds("Turn 2")
        val stamp = textBounds(date)
        val prompt = textBounds("Survey the tidal pools")
        val facts = textBounds("Elapsed 20.00s 4 steps — tokens")
        val selector = textBounds("1/2")
        // The turn badge has 2dp vertical padding. Compare centers without rounding half pixels.
        assertEquals(number.top + number.bottom, stamp.top + stamp.bottom)
        assertTrue(number.right <= stamp.left && number.bottom < prompt.top && prompt.bottom < facts.top)
        assertTrue(facts.right <= selector.left && facts.bottom > selector.top && selector.bottom > facts.top)
        return listOf(stamp.left, prompt.top - number.top, facts.top - number.top)
    }

    private fun assertFieldVersion(selected: Int) {
        val field = hasAnyAncestor(hasTestTag("preview-card:field"))
        screen.onNode(field and hasText("$selected/2"), useUnmergedTree = true).assertIsDisplayed()
        val previous = screen.onNodeWithContentDescription(screen.activity.getString(R.string.turn_previous))
        val next = screen.onNodeWithContentDescription(screen.activity.getString(R.string.turn_next))
        if (selected == 1) {
            previous.assertIsNotEnabled()
            next.assertIsEnabled()
        } else {
            previous.assertIsEnabled()
            next.assertIsNotEnabled()
        }
    }

    @Test fun storedTurnsKeepTheirKeysSearchTargetsAndMeasuredRailsAcrossPages() {
        awaitTag("preview-card:field")
        tag("preview-card:atlas").assertDoesNotExist()
        tag("preview-opening:field").assertDoesNotExist()
        tag("preview-opening:sketch").assertDoesNotExist()
        tag("page-search-count").assertTextEquals("19")
        screen.onNode(hasText("Search items") and hasAnyAncestor(hasTestTag("page-search-editor")),
            useUnmergedTree = true).assertIsDisplayed()
        screen.onNode(hasText("1/1") and hasAnyAncestor(hasTestTag("preview-card:sketch")), useUnmergedTree = true).assertDoesNotExist()
        val foldedHeader = fieldHeader()
        val previous = screen.onNodeWithContentDescription(screen.activity.getString(R.string.turn_previous))
        val next = screen.onNodeWithContentDescription(screen.activity.getString(R.string.turn_next))
        assertFieldVersion(1)
        next.performTouchInput { click() }
        assertFieldVersion(2)
        tag("preview-toggle:field").assert(hasStateDescription(screen.activity.getString(R.string.turn_collapsed)))
        previous.performTouchInput { click() }
        assertFieldVersion(1)
        screen.onNodeWithText("Both pools are shallow.", substring = true).assertDoesNotExist()
        screen.onNodeWithText("The western pool drains first.").assertDoesNotExist()
        tag("preview-metrics:sketch").assertTextEquals("Elapsed — — steps — tokens")
        val res = screen.activity.resources
        for ((ms, expected) in mapOf(0L to "0.00s", 8_250L to "8.25s", 59_994L to "59.99s",
            59_995L to "1m 0.00s", 60_000L to "1m 0.00s", 68_250L to "1m 8.25s",
            3_599_994L to "59m 59.99s", 3_599_995L to "1h 0m 0.00s", 3_600_000L to "1h 0m 0.00s",
            3_608_250L to "1h 0m 8.25s", 3_723_450L to "1h 2m 3.45s")) {
            assertEquals("Elapsed $ms ms", expected, res.elapsedTime(ms))
        }
        val zero = RailTime("same", 10)
        assertEquals(0L, recordedMillis(zero, zero))
        assertNull(recordedMillis(zero, null))
        assertNull(recordedMillis(zero, RailTime("restart", 10)))
        assertNull(recordedMillis(zero, RailTime("same", 9)))
        val directory = File(screen.activity.cacheDir.listFiles()!!.single { it.name.startsWith("timeline-preview-") }, "tidal-notes")
        runBlocking {
            val config = Configuration(res.configuration).apply { setLocale(Locale.SIMPLIFIED_CHINESE) }
            val zh = screen.activity.createConfigurationContext(config).resources
            StoredTurnPreview.open(directory, fieldNotesConnectionTrace()).use { recorded ->
                val turn = recorded.windowAt("field", 1, zh, ZoneOffset.UTC).single()
                assertEquals("2025年11月29日 19:24:47", turn.labels.stamp)
                val english = recorded.windowAt("field", 1, res, ZoneOffset.UTC).single()
                assertEquals("Nov 29, 2025, 19:24:47", english.labels.stamp)
                fun stamp(iso: String, zone: String) =
                    turn.turn.copy(observedAtMs = Instant.parse(iso).toEpochMilli())
                        .startStamp(TurnTimeFormatter.from(zh, ZoneId.of(zone)))
                assertEquals("2026年12月2日 09:10:28", stamp("2026-12-02T01:10:28Z", "Asia/Shanghai"))
                // Like message timestamps, both folds of the clock show the same local wall time.
                assertEquals("2025年11月2日 01:10:28", stamp("2025-11-02T05:10:28Z", "America/New_York"))
                assertEquals("2025年11月2日 01:10:28", stamp("2025-11-02T06:10:28Z", "America/New_York"))
                val utc = TurnTimeFormatter.from(zh, ZoneOffset.UTC)
                assertEquals("—", turn.turn.copy(origin = Origin.RECOVERY).startStamp(utc))
                assertEquals("—", turn.turn.copy(observedAtMs = -1).startStamp(utc))
                assertEquals("1970年1月1日 00:00:00", turn.turn.copy(observedAtMs = 0).startStamp(utc))
                assertEquals("第 2 轮", turn.title(zh))
                assertEquals("用时 20.00秒 4 步 — 词元", turn.metrics(zh))
                assertEquals("首次连接尝试 1", turn.labels.lines.single { it.id == "field-attempt1" }.label)
                assertEquals("重新连接尝试 2", turn.labels.lines.single { it.id == "field-attempt2" }.label)
                assertConcurrentConnectionsCountOnce(turn)
                assertEquals("1分 8.25秒", zh.elapsedTime(68_250))
                assertEquals("1时 0分 8.25秒", zh.elapsedTime(3_608_250))
                assertEquals("搜索条目", zh.getString(R.string.timeline_search_hint))
            }
        }
        val folded = capture()
        val foldedHeight = assertFieldRail(folded)
        assertNode("preview-end:field", false, folded)
        assertNode("preview-end:sketch", true, folded)
        assertJoin(folded, "field", "sketch")
        val unknown = bounds("preview-card:sketch")
        val unknownX = bounds("preview-rail:sketch").left + 8
        assertTrue((unknown.top + 2 until unknown.bottom - 2).all { folded.getPixel(unknownX, it) == 0xFF89909C.toInt() })
        val closing = bounds("preview-end:sketch")
        assertEquals(Color.BLACK, folded.getPixel(unknownX, closing.bottom - 1))

        screen.mainClock.autoAdvance = false
        tag("preview-toggle:field").performTouchInput { click() }
        // LazyColumn subcomposes the expanded content during an Android layout pass.
        for (frame in 1..24) {
            screen.mainClock.advanceTimeByFrame()
            screen.waitForIdle()
            if (bounds("preview-card:field").height >= foldedHeight + 32) break
        }
        val halfway = capture()
        val halfwayHeight = assertFieldRail(halfway)
        assertJoin(halfway, "field", "sketch")
        halfway.recycle()
        screen.mainClock.autoAdvance = true
        screen.waitForIdle()
        val opened = capture()
        val openedHeight = assertFieldRail(opened)
        assertTrue("A native intermediate frame uses the moving card bounds", halfwayHeight in (foldedHeight + 1) until openedHeight)
        assertNode("preview-end:field", false, opened)
        assertJoin(opened, "field", "sketch")
        assertEquals(foldedHeader, fieldHeader())
        val steps = listOf("field-attempt1", "field-thought", "field-call", "field-attempt2", "field-reply")
            .map { bounds("preview-step:$it") }
        assertTrue(steps.zipWithNext().all { (a, b) -> a.bottom <= b.top })
        tag("preview-step:field-v2-reply").assertDoesNotExist()
        tag("preview-step:field-function").assertDoesNotExist()
        tag("preview-step:field-execution").assertDoesNotExist()
        val steer = screen.onNodeWithText("Include the north inlet.", useUnmergedTree = true).fetchSemanticsNode().boundsInWindow
        val reconnect = bounds("preview-step:field-attempt2")
        assertTrue("Late-written steer is displayed at its observed time", steer.bottom <= reconnect.top)
        assertConnection("field-attempt1", "Initial connection attempt 1", "1.0s", 0.0..0.05)
        assertConnection("field-attempt2", "Reconnection attempt 2", "2.0s", 0.70..0.80)
        for (label in listOf("Shared input", "Use metric units.", "Include the north inlet.", "read_sample_depths")) {
            screen.onNode(hasAnyAncestor(hasTestTag("preview-card:field")) and hasText(label), useUnmergedTree = true).assertIsDisplayed()
        }
        screen.onNodeWithText("The western pool drains first.").assertDoesNotExist()
        tag("preview-step:field-v2-attempt").assertDoesNotExist()
        next.performTouchInput { click() }
        assertFieldVersion(2)
        tag("preview-step:field-v2-reply").assertIsDisplayed()
        assertConnection("field-v2-attempt", "Initial connection attempt 1", "0.0s")
        for (other in listOf("field-call", "field-thought", "field-reply", "field-attempt1", "field-attempt2"))
            tag("preview-step:$other").assertDoesNotExist()
        for (other in listOf("Include the north inlet.", "Version 2")) {
            screen.onNodeWithText(other, useUnmergedTree = true).assertDoesNotExist()
        }
        for (visible in listOf("Survey the tidal pools", "Shared input", "Use metric units.", "Compare the two sites in one sentence.",
            "The western pool drains first.")) {
            screen.onNode(hasAnyAncestor(hasTestTag("preview-card:field")) and hasText(visible), useUnmergedTree = true).assertIsDisplayed()
        }
        // Browsing does not change the saved version. A later commit does not enter this screen's read horizon.
        runBlocking {
            StoredTurnPreview.open(directory).use { reopened ->
                assertEquals("field-v1", reopened.windowAt("field", 1, res, ZoneOffset.UTC).single().recordedGeneration)
            }
            ThreadTimeline.open(directory).use { recorder ->
                recorder.append(listOf(
                    Observation("late-turn", TimelineFact.Turn, 900_000),
                    Observation("late-version", TimelineFact.Generation("field"), 900_000),
                    Observation("late-input", TimelineFact.Input("late-version", "After the watermark"), 900_000),
                ))
            }
        }
        folded.recycle()
        opened.recycle()
        tag("preview-toggle:field").performClick()

        val editor = tag("page-search-editor").performClick()
        editor.performTextReplacement("#1")
        awaitTag("page-match:atlas")
        tag("page-match:atlas").assertIsDisplayed()
        tag("preview-newer").assertIsDisplayed()
        tag("preview-card:field").assertDoesNotExist()
        editor.performTextReplacement("Turn 2")
        awaitTag("page-match:field")
        assertFieldVersion(2)
        editor.performTextReplacement("Turn 3")
        awaitTag("page-match:sketch")
        tag("page-match:sketch").assertIsDisplayed()
        editor.performTextReplacement("sample_depths")
        awaitTag("page-match:field-call")
        tag("page-match:field-call").assertIsDisplayed()
        assertFieldVersion(1)
        tag("page-search-count").assertTextEquals("1/1")
        tag("preview-older").performClick()
        awaitTag("preview-opening:atlas")
        tag("page-match:field-call").assertIsSelected().assertIsDisplayed()
        assertFieldVersion(1)
        editor.performTextReplacement("western pool drains")
        awaitTag("page-match:field-v2-reply")
        tag("page-match:field-v2-reply").assertIsSelected().assertIsDisplayed()
        assertFieldVersion(2)
        editor.performTextReplacement("Use metric units")
        awaitTag("page-match:field-units")
        tag("page-match:field-units").assertIsSelected().assertIsDisplayed()
        tag("page-search-count").assertTextEquals("1/1")
        assertFieldVersion(2)
        screen.onNode(hasAnyAncestor(hasTestTag("preview-card:field")) and hasText("Turn 2"),
            useUnmergedTree = true).assertIsDisplayed()
        tag("preview-card:late-turn").assertDoesNotExist()
        tag("preview-newer").assertDoesNotExist()
        editor.performTextReplacement("after the watermark")
        tag("page-search-count").assertTextEquals("0/0")
        editor.performTextReplacement("fixture-only")
        tag("page-search-count").assertTextEquals("0/0")

        editor.performTextReplacement("#1")
        awaitTag("page-match:atlas")
        tag("page-match:atlas").assertIsDisplayed()
        val first = capture()
        assertNode("preview-opening:atlas", false, first)
        assertNode("preview-end:atlas", true, first)
        assertJoin(first, "atlas", "field")
        val opening = bounds("preview-opening:atlas")
        assertEquals(Color.BLACK, first.getPixel(opening.left + 8, opening.top))
        assertEquals(Color.BLACK, first.getPixel(opening.left + 8, opening.bottom - 1))
        assertEquals(0xFF88C4E8.toInt(), first.getPixel(opening.left + 8, opening.bottom + 2))
        first.recycle()
        editor.performTextReplacement("is:attempt turn:1")
        awaitTag("page-match:atlas-attempt")
        assertConnection("atlas-attempt", "Initial connection attempt 1", "Not recorded")
        editor.performTextReplacement("version")
        tag("page-search-count").assertTextEquals("1/4")
        screen.onNodeWithContentDescription("Next match").performClick()
        awaitTag("page-match:field-v1")
        tag("page-search-count").assertTextEquals("2/4")
        assertFieldVersion(1)
        screen.onNodeWithContentDescription("Next match").performClick()
        awaitTag("page-match:field-v2")
        assertFieldVersion(2)
        screen.onNodeWithContentDescription("Previous match").performClick()
        awaitTag("page-match:field-v1")
        screen.onNodeWithContentDescription("Previous match").performClick()
        awaitTag("page-match:atlas-v1")
        screen.onNodeWithContentDescription("Clear search").performClick()
        tag("page-search-count").assertTextEquals("19")
        System.getenv("HYDRION_TIMELINE_PREVIEW_DIR")?.let { saveComparison(File(it)) }
    }

    @Test fun structuredSearchCompletesAndVisitsTheOriginalStepAndVersion() {
        awaitTag("preview-card:field")
        tag("page-search-count").assertTextEquals("19")
        val editor = tag("page-search-editor").performClick()
        editor.performTextReplacement("is:ev")
        tag("timeline-query-issue").assertIsDisplayed()
        tag("page-search-count").assertTextEquals("0/0")
        tag("timeline-complete:is:event").assertIsDisplayed().performClick()
        editor.assert(hasText("is:event"))
        awaitTag("page-match:atlas")
        tag("timeline-query-issue").assertDoesNotExist()

        val alias = "is:evt id:250 type:fc from:asst"
        editor.performTextReplacement(alias)
        awaitTag("page-match:field-call")
        tag("page-match:field-call").assertIsSelected().assertIsDisplayed()
        editor.assert(hasText(alias))
        assertFieldVersion(1)
        tag("page-search-count").assertTextEquals("1/1")
        editor.performTextReplacement("type:fc state:succeeded")
        tag("page-search-count").assertTextEquals("0/0")
        editor.performTextReplacement("is:evt id:2500")
        tag("page-search-count").assertTextEquals("0/0")
        editor.performTextReplacement("turn:2..3 (is:event id:250 OR (id:296 gen:2)) sort:time-desc")
        awaitTag("page-match:field-v2-reply")
        assertFieldVersion(2)
        tag("page-search-count").assertTextEquals("1/2")
        screen.onNodeWithContentDescription("Next match").performClick()
        awaitTag("page-match:field-call")
        assertFieldVersion(1)
        tag("preview-newer").performClick()
        screen.waitUntil(15_000) { screen.onAllNodesWithTag("preview-newer").fetchSemanticsNodes().isEmpty() }
        tag("page-match:field-call").assertIsSelected().assertIsDisplayed()
        tag("page-search-count").assertTextEquals("2/2")
        editor.performTextReplacement("250")
        awaitTag("page-match:atlas-text")
        tag("page-match:atlas-text").assertIsSelected().assertIsDisplayed()
        tag("page-search-count").assertTextEquals("1/1")
        editor.performTextReplacement("type:steer state:applied")
        awaitTag("page-match:field-units")
        tag("page-search-count").assertTextEquals("1/2")
        editor.performTextReplacement("thread:all OR type:text")
        tag("timeline-query-issue").assertTextEquals(screen.activity.getString(R.string.timeline_query_scope))
        tag("page-search-count").assertTextEquals("0/0")
        tag("page-match:field-units").assertDoesNotExist()
        assertPresenceSearch(editor)
        assertRangeSearch(editor)
        screen.onNodeWithContentDescription("Clear search").performClick()
        tag("timeline-query-issue").assertDoesNotExist()
        tag("page-search-count").assertTextEquals("19")
    }

    @Test fun fieldCompletionMovesBetweenBodyAndToolWithoutMatchingTheRawResult() {
        awaitTag("preview-card:field")
        val editor = tag("page-search-editor").performClick()
        editor.performTextReplacement("depth in:tool_n")
        tag("timeline-query-issue").assertIsDisplayed()
        tag("timeline-complete:in:tool_name").performClick()
        editor.assert(hasText("depth in:tool_name"))
        awaitTag("page-match:field-call")
        tag("page-match:field-call").assertIsSelected().assertIsDisplayed()
        tag("page-search-count").assertTextEquals("1/1")

        editor.performTextReplacement("depth in:text")
        awaitTag("page-match:field-thought")
        tag("page-match:field-thought").assertIsSelected().assertIsDisplayed()
        tag("page-search-count").assertTextEquals("1/1")
        editor.performTextReplacement("(depth in:text) OR (depth in:tool_name)")
        tag("page-search-count").assertTextEquals("1/2")
        screen.onNodeWithContentDescription("Next match").performClick()
        awaitTag("page-match:field-call")
        tag("page-match:field-call").assertIsSelected().assertIsDisplayed()
        editor.performTextReplacement("id:270 in:text depth")
        tag("timeline-query-issue").assertDoesNotExist()
        tag("page-search-count").assertTextEquals("0/0")
        tag("page-match:field-call").assertDoesNotExist()
    }

    private fun assertPresenceSearch(editor: SemanticsNodeInteraction) {
        editor.performTextReplacement("type:fco no:ex")
        tag("timeline-query-issue").assertIsDisplayed()
        tag("timeline-complete:no:exit").performClick()
        editor.assert(hasText("type:fco no:exit"))
        awaitTag("page-match:field-call")
        tag("page-match:field-call").assertIsSelected().assertIsDisplayed()
        tag("page-search-count").assertTextEquals("1/1")

        editor.performTextReplacement("type:fco has:exit")
        tag("timeline-query-issue").assertDoesNotExist()
        tag("page-search-count").assertTextEquals("0/0")
        editor.performTextReplacement("is:turn id:1 no:exit")
        awaitTag("page-match:atlas")
        tag("page-match:atlas").assertIsSelected().assertIsDisplayed()
        editor.performTextReplacement("is:turn OR has:output")
        tag("timeline-query-issue").assertTextEquals(screen.activity.getString(R.string.timeline_query_value))
        tag("page-search-count").assertTextEquals("0/0")
    }

    private fun assertRangeSearch(editor: SemanticsNodeInteraction) {
        editor.performTextReplacement("is:turn turn:")
        screen.onNodeWithText(screen.activity.getString(R.string.timeline_query_ordinal_range_hint)).assertIsDisplayed()
        tag("timeline-complete:turn:1..2").performClick()
        editor.assert(hasText("is:turn turn:1..2"))
        awaitTag("page-match:atlas")
        tag("page-search-count").assertTextEquals("1/2")
        screen.onNodeWithContentDescription("Next match").performClick()
        awaitTag("page-match:field")
        tag("page-search-count").assertTextEquals("2/2")

        editor.performTextReplacement("is:turn date:")
        screen.onNodeWithText(screen.activity.getString(R.string.timeline_query_date_range_hint)).assertIsDisplayed()
        tag("timeline-complete:date:2025-11-29..2025-11-30").assertIsDisplayed()
        editor.performTextReplacement("is:turn (turn:1..2 OR turn:3) date:2025-11-29T20:23:47+01:00..2025-11-29T19:24:47Z")
        awaitTag("page-match:atlas")
        tag("page-search-count").assertTextEquals("1/2")
        screen.onNodeWithContentDescription("Next match").performClick()
        awaitTag("page-match:field")
        tag("page-match:field").assertIsSelected().assertIsDisplayed()
        editor.performTextReplacement("is:turn OR turn:2..1")
        tag("timeline-query-issue").assertTextEquals(screen.activity.getString(R.string.timeline_query_value))
        tag("page-search-count").assertTextEquals("0/0")
        editor.performTextReplacement("thread:all OR turn:1..2")
        tag("timeline-query-issue").assertTextEquals(screen.activity.getString(R.string.timeline_query_scope))
    }

    private fun saveComparison(output: File) {
        for (id in listOf("atlas", "field")) {
            val toggle = tag("preview-toggle:$id").performScrollTo()
            if (toggle.fetchSemanticsNode().config[SemanticsProperties.StateDescription] == screen.activity.getString(R.string.turn_expanded))
                toggle.performClick()
        }
        tag("preview-turn-list").performScrollToIndex(0)
        assertFieldVersion(1)
        val folded = capture()
        tag("preview-toggle:field").performClick()
        val opened = capture()
        screen.onNodeWithContentDescription(screen.activity.getString(R.string.turn_next)).performTouchInput { click() }
        assertFieldVersion(2)
        tag("preview-step:field-v2-reply").assertIsDisplayed()
        val frames = listOf(folded, opened, capture())
        val comparison = Bitmap.createBitmap(folded.width * frames.size, folded.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(comparison)
        frames.forEachIndexed { index, frame -> canvas.drawBitmap(frame, (index * frame.width).toFloat(), 0f, null) }
        File(output, "hydrion-timeline-sqlite-preview.png").outputStream().use {
            check(comparison.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
        frames.forEach { it.recycle() }
        comparison.recycle()
    }
}
