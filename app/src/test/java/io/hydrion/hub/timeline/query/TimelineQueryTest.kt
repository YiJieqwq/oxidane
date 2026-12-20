package io.hydrion.hub.timeline.query

import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TimelineQueryTest {
    private val zone = ZoneId.of("America/New_York")
    private val event = TimelineRecord("event", id = 123, turn = 250, generation = 2, attempt = 1,
        type = "function_call", from = "assistant", state = "completed", evt = "begin", seq = 789)
    private val threadId = "5a127834-1f04-4ab6-806d-c996945405fd"

    private fun parse(input: String): TimelineQuery = TimelineQuery.parse(input, zone).also {
        assertNull(input, it.problem)
    }

    private fun invalid(input: String, expected: QueryProblem? = null) {
        val query = TimelineQuery.parse(input, zone)
        assertNotNull(input, query.problem)
        if (expected != null) assertEquals(input, expected, query.problem)
        assertFalse(input, query.matches(event, input))
        assertNull(input, query.thread)
        assertNull(input, query.sort)
        assertTrue(input, query.terms.isEmpty())
    }

    @Test fun ordinaryTextKeepsClockAndUrlLiterals() {
        for (raw in listOf("连续中文", "2026年11月7日 15:09:03", "Nov 7, 2026, 15:09:03",
            "15:09:03", "2026-11-07T15:09:03Z", "https://example.invalid:8443/a_(b)?q=type:fc", "#123")) {
            val query = parse("  $raw  ")
            assertFalse(raw, query.structured)
            assertEquals(listOf(raw), query.terms)
            assertTrue(raw, query.matches(null, "prefix $raw end"))
            assertFalse(raw, query.matches(event, ""))
        }
        assertFalse(parse(" ").matches(event, "anything"))
        assertFalse(parse("Nov 7, 2026, 15:09:03").matches(event, "Nov 7, 2026, note 15:09:03"))
    }

    @Test fun wordsAndPhrasesDecodeOnceAndKeepPositiveHighlightTerms() {
        val raw = "keyword:\"blue \\\"sky\\\" \\\\ path\" 红色 -hidden -\"not here\""
        val query = parse(raw)
        assertTrue(query.structured)
        assertEquals(listOf("blue \"sky\" \\ path", "红色"), query.terms)
        assertTrue(query.matches(null, "红色 note BLUE \"sky\" \\ path"))
        assertFalse(query.matches(event, "红色 hidden blue \"sky\" \\ path"))
        assertTrue(parse("\"is:event\" \"OR\"").matches(null, "or is:event"))
        assertFalse(parse("\"is:event\"").matches(event, ""))
        assertTrue(parse("棕色 狐狸").matches(null, "狐狸的毛是棕色"))
    }

    @Test fun aliasesAreLocalToTheirKeyAndSuggestionsUseCanonicalNames() {
        assertTrue(parse("is:evt type:FC from:asst phase:begin gen:2").matches(event, ""))
        assertTrue(parse("is:gen type:edit from:dev").matches(
            event.copy(kind = "generation", type = "message_edit", from = "developer"), ""))
        assertTrue(parse("from:sys type:fco evt:end").matches(
            event.copy(from = "system", type = "function_call_output", evt = "end"), ""))
        TimelineQuery.aliases.forEach { (key, names) ->
            val values = TimelineQuery.values.getValue(key)
            names.forEach { (alias, full) ->
                assertTrue(full, full in values)
                assertFalse(alias, alias in values)
            }
        }
        assertTrue(TimelineQuery.keyAliases.values.all { it in TimelineQuery.values })
        invalid("evt:evt")
        invalid("type:gen")
    }

    @Test fun conjunctionBindsBeforeAlternativesAndExclusionAppliesToGroups() {
        val failed = event.copy(state = "failed")
        assertTrue(parse("type:fc or type:fco AND -state:failed").matches(failed, ""))
        val query = parse("(type:fc OR type:fco) -state:failed -(private OR hidden) ok")
        assertEquals(listOf("ok"), query.terms)
        assertTrue(query.matches(event, "ok"))
        assertFalse(query.matches(event, "ok private"))
        assertFalse(query.matches(failed, "ok"))
        assertFalse(query.matches(null, "ok"))
        assertFalse(parse("type:fc from:tool").matches(event, "from:tool"))
    }

    @Test fun onlyKindBoundOrdinalsReferToIdsAndSequenceNeverActsAsAnId() {
        for (raw in listOf("123", "keyword:123")) {
            assertTrue(parse(raw).matches(null, "body 123"))
            assertFalse(parse(raw).matches(event, "body"))
        }
        for (raw in listOf("is:event id:123", "id:123 (is:event OR is:item)", "is:event (id:123 OR id:234)")) {
            assertTrue(raw, parse(raw).matches(event, ""))
        }
        assertFalse(parse("is:event id:789").matches(event, "789"))
        assertFalse(parse("is:event id:123").matches(event.copy(id = null), "123"))
        assertTrue(parse("is:generation turn:250 id:2").matches(event.copy(kind = "generation", id = 2), ""))
        assertFalse(parse("is:turn id:250").matches(event, "250"))
        for (raw in listOf("id:123", "-is:turn id:123", "is:turn OR id:123", "(is:event OR type:fc) id:123",
            "is:turn id:123 OR id:456", "is:turn id:1..2")) invalid(raw, QueryProblem.INVALID_VALUE)
    }

    @Test fun inclusiveRangesUseRecordedParentsAndRejectMissingOrOverflowedValues() {
        val query = parse("turn:250..251 generation:1..2 attempt:1")
        assertTrue(query.matches(event, ""))
        assertTrue(query.matches(event.copy(turn = 251, generation = 1), ""))
        assertFalse(query.matches(event.copy(generation = null), "generation:1"))
        assertFalse(query.matches(event.copy(attempt = 2), ""))
        assertTrue(parse("turn:1..9223372036854775807").matches(event.copy(turn = Long.MAX_VALUE), ""))
        for (raw in listOf("turn:0", "gen:1..", "attempt:..1", "turn:2..1", "turn:1..2..3",
            "attempt:+4", "gen:9223372036854775808")) invalid(raw, QueryProblem.INVALID_RANGE)
    }

    @Test fun transportStatusProcessExitAndErrorAreDistinctRecordedFields() {
        val text = "HTTP 403 exit:1 context_length_exceeded"
        val withCode = event.copy(code = 403)
        val withExit = event.copy(exit = 1)
        val withError = event.copy(error = "context_length_exceeded")
        val queries = listOf("code:403", "exit:1", "error:context_length_exceeded")
        queries.forEachIndexed { index, raw ->
            val query = parse(raw)
            listOf(withCode, withExit, withError, event, null).forEachIndexed { row, record ->
                assertEquals(raw, index == row, query.matches(record, text))
            }
        }
        assertTrue(parse("exit:0").matches(event.copy(exit = 0), ""))
        assertTrue(parse("exit:-2").matches(event.copy(exit = -2), ""))
        for (raw in listOf("code:4xx", "code:099", "code:600", "exit:!=0", "exit:2147483648",
            "error:bad*")) invalid(raw, QueryProblem.INVALID_VALUE)
    }

    @Test fun wholeDayRangesUseTheDisplayZoneEvenWhenClocksRepeat() {
        fun at(instant: String) = event.copy(timeMs = Instant.parse(instant).toEpochMilli())
        val day = parse("date:2025-11-02..2025-11-02")
        assertNull(parse("date:2025-11-02").problem)
        assertEquals("date", TimelineQuery.parse("date:2025-11-02..2025-11-01", zone).invalidField)
        val first = at("2025-11-02T04:00:00Z")
        val last = at("2025-11-03T04:59:59.999Z")
        val after = at("2025-11-03T05:00:00Z")
        assertTrue(day.matches(first, ""))
        assertTrue(day.matches(last, ""))
        assertFalse(day.matches(after, ""))
        assertFalse(day.matches(event, "2025-11-02"))
        assertFalse(parse("after:2025-11-02").matches(last, ""))
        assertTrue(parse("after:2025-11-02").matches(after, ""))
        assertFalse(parse("before:2025-11-02").matches(first, ""))
        assertTrue(parse("before:2025-11-02").matches(at("2025-11-02T03:59:59.999Z"), ""))
        val hour = parse("date:2025-11-02T01:30:00-04:00..2025-11-02T01:30:00-05:00")
        assertTrue(hour.matches(at("2025-11-02T06:30:00Z"), ""))
        assertFalse(hour.matches(at("2025-11-02T06:30:00.001Z"), ""))
        assertTrue(parse("date:2025-11-02..2025-11-02T04:00:00Z").matches(first, ""))
        for (value in listOf("date:2026-11-18T09:00:00+08:00", "date:2026-11-18..bad")) {
            invalid(value, QueryProblem.INVALID_DATE)
            assertEquals("date", TimelineQuery.parse(value, zone).invalidField)
        }
        assertEquals("before", TimelineQuery.parse("before:2026-02-29", zone).invalidField)
        invalid("before:2026-02-29", QueryProblem.INVALID_DATE)
        invalid("after:2025-11-02T01:30:00", QueryProblem.INVALID_DATE)
        invalid("date:2025-11-02..2025-11-01", QueryProblem.INVALID_RANGE)
    }

    @Test fun scopeAndOrderAreUniqueGlobalOptionsOnly() {
        val query = parse("thread:$threadId (is:event OR is:item) sort:time-desc")
        assertEquals(threadId, query.thread)
        assertEquals(QuerySort.TIME_DESC, query.sort)
        assertTrue(query.matches(event, ""))
        assertEquals("all", parse("thread:all").thread)
        assertEquals(QuerySort.TIME_ASC, parse("sort:time-asc").sort)
        assertNull(parse("text").thread)
        assertNull(parse("text").sort)
        for (raw in listOf("thread:1-1-1-1-1", "thread:all thread:$threadId", "word OR thread:all",
            "(thread:all word)", "-thread:all", "thread:all a OR b")) invalid(raw, QueryProblem.SCOPE)
        for (raw in listOf("sort:asc", "sort:time-desc sort:time-asc", "a OR b sort:time-asc",
            "-sort:time-asc", "(sort:time-asc)")) invalid(raw, QueryProblem.SORT)
    }

    @Test fun numericTermsIgnoreDisplayMetadataEvenInsideACompoundQuery() {
        val full = "Turn #123 · Nov 7, 2026, 15:09:03 · lighthouse"
        for (raw in listOf("123", "keyword:123", "123 sort:time-desc", "123 OR keyword:harbor")) {
            assertFalse(raw, parse(raw).matches(null, full, "lighthouse"))
            assertTrue(raw, parse(raw).matches(null, full, "lighthouse 123"))
        }
        assertTrue(parse("lighthouse -123").matches(null, full, "lighthouse"))
        assertTrue(parse("Nov 7, 2026, 15:09:03").matches(null, full, "lighthouse"))
    }

    @Test fun invalidOrExcessiveInputNeverFallsBackToMatchingText() {
        for (raw in listOf("seq:123", "bad_key:123")) invalid(raw, QueryProblem.UNKNOWN_KEY)
        for (raw in listOf("is:action", "evt:123", "from:operator", "state:404", "type:unknown",
            "is:", "()", "((a)", "a)", "AND a", "a OR", "a AND OR b", "--a", "\"unterminated",
            "type:\"fc\"tail", "keyword:\"\"", "\"bad\\q\"", "thread:all sort:time-desc word is:action")) invalid(raw)
        for (raw in listOf("a".repeat(2049), "x ".repeat(129), "(".repeat(13) + "a" + ")".repeat(13))) {
            invalid(raw, QueryProblem.LIMIT)
        }
    }
}
