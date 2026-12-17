package io.hydrion.hub.timeline

import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.Test

class TurnPageTest {
    private class Snapshot(watermark: Long = 98L) : TurnPageReader<Long> {
        private val turns = mapOf("a" to 4L, "b" to 17L, "c" to 33L, "d" to 61L, "e" to 98L, "f" to 140L)
        private val visible = turns.values.filter { it <= watermark }
        val reads = mutableListOf<String>()

        override fun cursorOf(turn: Long) = turn

        override suspend fun older(beforeCursor: Long, limit: Int): List<Long> {
            reads += "older($beforeCursor, $limit)"
            return visible.filter { it < beforeCursor }.takeLast(limit)
        }

        override suspend fun newer(afterCursor: Long, limit: Int): List<Long> {
            reads += "newer($afterCursor, $limit)"
            return visible.filter { it > afterCursor }.take(limit)
        }

        override suspend fun windowAt(turnId: String, limit: Int): List<Long> {
            reads += "windowAt($turnId, $limit)"
            val anchor = turns[turnId]?.takeIf { it in visible } ?: return emptyList()
            return visible.filter { it <= anchor }.takeLast(limit)
        }

        fun page(window: TurnWindow, limit: Int): List<Long> {
            reads.clear()
            val read: suspend () -> List<Long> = { turnPage(window, limit) }
            var completion: Result<List<Long>>? = null
            read.startCoroutine(object : Continuation<List<Long>> {
                override val context = EmptyCoroutineContext
                override fun resumeWith(result: Result<List<Long>>) { completion = result }
            })
            return checkNotNull(completion) { "The in-memory reader must complete synchronously" }.getOrThrow()
        }
    }

    @Test fun directionalPagesUseExclusiveSparseCursorsInDisplayOrder() {
        val reader = Snapshot()
        assertEquals(listOf(17L, 33L), reader.page(TurnWindow.Before(61), 2))
        assertEquals(listOf("older(61, 2)"), reader.reads)
        assertEquals(listOf(61L, 98L), reader.page(TurnWindow.After(33), 2))
        assertEquals(listOf("newer(33, 2)"), reader.reads)
        assertEquals(emptyList<Long>(), reader.page(TurnWindow.After(98), 128))
        assertEquals(listOf("newer(98, 128)"), reader.reads)
    }

    @Test fun aroundReadsOnlyBoundedWindowsAndBackfillsWhenSuccessorsRunOut() {
        val reader = Snapshot()
        assertEquals(listOf(17L, 33L, 61L), reader.page(TurnWindow.Around("b"), 3))
        assertEquals(listOf("windowAt(b, 3)", "newer(17, 2)"), reader.reads)
        assertEquals(listOf(33L, 61L, 98L), reader.page(TurnWindow.Around("d"), 3))
        assertEquals(listOf("windowAt(d, 3)", "newer(61, 2)"), reader.reads)
        assertEquals(listOf(61L), reader.page(TurnWindow.Around("d"), 1))
        assertEquals(listOf("windowAt(d, 1)"), reader.reads)
    }

    @Test fun absentAndPostWatermarkAnchorsFallBackToLatestVisiblePage() {
        val reader = Snapshot(watermark = 61)
        for (id in listOf("missing", "e")) {
            assertEquals(listOf(33L, 61L), reader.page(TurnWindow.Around(id), 2))
            assertEquals(listOf("windowAt($id, 2)", "older(${Long.MAX_VALUE}, 2)"), reader.reads)
        }
    }

    @Test fun invalidLimitsFailBeforeAnyRead() {
        val reader = Snapshot()
        for (window in listOf(TurnWindow.Before(33), TurnWindow.After(33), TurnWindow.Around("c"))) {
            for (limit in listOf(-1, 0, 129)) {
                assertFailsWith<IllegalArgumentException> { reader.page(window, limit) }
                assertEquals(emptyList<String>(), reader.reads)
            }
        }
    }
}
