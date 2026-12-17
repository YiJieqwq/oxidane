package io.hydrion.hub.timeline.search

import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class TimelineQueryTest {
    private val local = UUID.fromString("10000000-0000-4000-8000-000000000001")
    private val second = UUID.fromString("10000000-0000-4000-8000-000000000002")
    private val privateThread = UUID.fromString("10000000-0000-4000-8000-000000000003")
    private val zone = ZoneId.of("America/New_York")
    private val scope = TimelineReadScope.current(local)
    private val time = Instant.parse("2025-11-02T05:30:00Z")
    private val proposal = SearchRecord(local, "t12", "probe", "event", 250, 12, 2, 1, time,
        content = "tidal survey", type = "function_call", from = "assistant", phase = "begin")
    private val result = proposal.copy(number = 253, time = time.plusSeconds(30), content = "",
        type = "function_call_output", from = "tool", phase = "end", state = "failed", exitCode = -2)
    private val quota = proposal.copy(target = "provider", number = 254, type = "error", from = "system",
        phase = "end", state = "failed", httpCode = 429, error = RecordedError(RecordedError.Source.API, "quota"),
        content = "", time = time.plusSeconds(100))
    private val fileError = quota.copy(target = "cache", number = 255, httpCode = null,
        error = RecordedError(RecordedError.Source.INTERNAL, "cache_write"), time = null)
    private val survey = proposal.copy(turn = 13, turnKey = "t13", target = "note", number = 2500,
        content = "shallow marker 250 on the \"west\" bank", type = "edit", from = "developer", phase = "end")
    private val old = survey.copy(target = "old", number = 480, content = "deep tidal marker",
        type = "compaction", from = "system", time = Instant.parse("2025-11-01T03:30:00Z"))
    private val added = survey.copy(target = "added", number = 505, content = "routing note",
        type = "injection", from = "developer")
    private val zero = result.copy(number = 506, target = "zero", exitCode = 0, state = "succeeded")
    private val g12 = SearchRecord(local, "t12", "g12", "generation", 2, 12, 2, label = "Version 2")
    private val g13 = g12.copy(turnKey = "t13", turn = 13, target = "g13")
    private val rows = listOf(proposal, result, quota, fileError, survey, old, added, zero, g12, g13)
    private val engine = TimelineSearch(scope, { rows }, zone)

    private fun hits(query: String, search: TimelineSearch = engine): List<String> {
        val result = search.find(query)
        assertNull(query, result.issue)
        return result.hits.map { it.target }
    }

    @Test fun precedenceGroupingExclusionAndQuotedPhrasesApplyToOneRecord() {
        assertEquals(listOf("provider", "cache", "note"),
            hits("type:error OR from:dev AND -type:injection"))
        assertEquals(listOf("note"), hits("(type:error OR from:dev) -type:injection -from:sys"))
        assertEquals(listOf("provider", "note"),
            hits("(code:429 or type:edit) AND -keyword:tidal"))
        assertEquals(listOf("probe"), hits("tidal (survey OR bank)"))
        assertEquals(listOf("note"), hits("keyword:\"shallow marker\" \"\\\"west\\\" bank\""))
        assertEquals(listOf("old"), hits("\"deep tidal\" from:sys"))
        assertEquals(emptyList<String>(), hits("type:fc state:failed"))
        assertEquals(emptyList<String>(), hits("type:fco state:failed code:429"))
        assertEquals(listOf("probe"), hits("is:evt id:250 OR (type:fco exit:-2) OR id:250"))
    }

    @Test fun numbersUseContentAndOrdinalsStayInTheirActualParentScope() {
        assertEquals(listOf("note"), hits("250"))
        assertEquals(listOf("note"), hits("keyword:250"))
        assertEquals(emptyList<String>(), hits("2 is:gen"))
        assertEquals(listOf("probe"), hits("is:event id:250"))
        assertEquals(listOf("note"), hits("is:evt id:2500"))
        assertEquals(emptyList<String>(), hits("id:25"))
        assertEquals(listOf("g12", "g13"), hits("is:gen id:2"))
        assertEquals(listOf("g12"), hits("turn:12 is:generation id:2"))
        assertEquals(listOf("probe"), hits("turn:12 gen:2 attempt:1 from:asst type:fc phase:begin"))
        assertEquals(listOf("old", "added"), hits("type:compaction OR type:injection"))
        assertEquals(listOf("note"), hits("from:dev type:edit"))
    }

    @Test fun fieldScopesMatchOnlyTheirWordsOnTheSameFact() {
        val body = survey.copy(label = "Observed", content = "Depth marker 250", visibleText = "Depth marker 250")
        val tool = proposal.copy(content = "read_depth", toolName = "read_depth")
        val metadata = result.copy(sourceId = "depth-result", label = "Completed step")
        val other = old.copy(content = "Shoreline", visibleText = "Shoreline")
        val search = TimelineSearch(scope, { listOf(body, tool, metadata, other) }, zone)
        fun numbers(raw: String): List<Long> {
            val parsed = parseTimelineQuery(raw, zone)
            assertTrue(raw, parsed is ParsedQuery.Valid)
            return search.facts((parsed as ParsedQuery.Valid).query).hits.map { it.number }
        }
        assertEquals(listOf(body.number, tool.number), numbers("depth"))
        assertEquals(listOf(body.number), numbers("in:text AND keyword:\"depth marker\" (from:dev OR from:asst)"))
        assertEquals(listOf(body.number), numbers("depth OR read in:text"))
        assertEquals(listOf(body.number), numbers("in:text (250 OR keyword:read)"))
        assertEquals(listOf(tool.number), numbers("(in:tool_name (DEPTH AND -skip)) type:fc"))
        assertEquals(listOf(other.number), numbers("-depth in:text"))
        assertEquals(listOf(body.number, tool.number), numbers("(depth in:text) OR (depth in:tool_name)"))
        assertEquals(listOf(body.number), numbers("keyword:\"Observed Depth\""))
        assertTrue(numbers("in:text keyword:\"Observed Depth\"").isEmpty())
        assertTrue(numbers("(depth in:tool_name) AND (marker in:text)").isEmpty())
        assertTrue(numbers("type:fco in:tool_name depth").isEmpty())
        assertTrue(numbers("id:253 (depth in:text OR completed)").isEmpty())
        assertTrue(numbers("in:tool_name 250").isEmpty())
    }

    @Test fun transportStatusProcessExitAndRecordedErrorsUseSeparateFields() {
        assertEquals(listOf("provider"), hits("code:429 error:api"))
        assertEquals(listOf("provider"), hits("error:quota"))
        assertEquals(listOf("cache"), hits("error:internal"))
        assertEquals(listOf("cache"), hits("error:cache_write"))
        assertEquals(emptyList<String>(), hits("code:200"))
        assertEquals(listOf("zero"), hits("exit:0 phase:end"))
        assertEquals(listOf("probe"), hits("exit:-2 from:tool state:failed"))
        assertEquals(emptyList<String>(), hits("exit:429 OR error:failed"))
        assertEquals(emptyList<String>(), hits("code:429 exit:0"))
    }

    @Test fun presenceUsesOnlyRecordedFieldsOnOneFactBeforeMergingUiTargets() {
        val internalWithoutId = fileError.copy(error = RecordedError(RecordedError.Source.INTERNAL, null))
        val ok = survey.copy(target = "ok", type = "text", httpCode = 200)
        val busy = quota.copy(target = "busy", number = 503, httpCode = 503, error = null)
        val search = TimelineSearch(scope, { listOf(proposal, result, zero, quota, internalWithoutId, ok, busy, g12) }, zone)

        assertEquals(listOf("probe", "zero"), hits("has:exit", search))
        assertEquals(listOf("probe"), hits("has:exit -exit:0", search))
        assertEquals(listOf("zero"), hits("has:exit AND exit:0", search))
        assertEquals(listOf("probe", "provider", "cache", "ok", "busy", "g12"), hits("no:exit", search))
        assertEquals(hits("no:exit", search), hits("-has:exit", search))
        assertEquals(hits("has:exit", search), hits("-no:exit", search))
        // The proposal and result share a target but have different exit-code presence.
        assertTrue(hits("phase:begin has:exit", search).isEmpty())
        assertTrue(hits("has:exit no:exit", search).isEmpty())

        assertEquals(listOf("provider", "ok", "busy"), hits("has:code", search))
        assertEquals(listOf("ok", "busy"), hits("has:code no:error", search))
        assertEquals(listOf("provider", "cache"), hits("has:error", search))
        assertEquals(listOf("cache"), hits("has:error no:code error:internal", search))
        assertEquals(listOf("provider"), hits("has:error (code:200 OR code:429)", search))
        assertEquals(listOf("probe", "cache"), hits("no:code (has:error OR has:exit) -exit:0", search))
    }

    @Test fun dateFiltersAndTimeSortUseRecordedTimesWithStableTiesAndUnknownLast() {
        val query = "id:250 OR type:error OR type:edit"
        assertEquals(listOf("probe", "provider", "cache", "note"), hits(query))
        val asc = listOf("probe", "note", "provider", "cache")
        val desc = listOf("provider", "probe", "note", "cache")
        assertEquals(asc, hits(query + " sort:time-asc"))
        assertEquals(desc, hits("sort:time-desc " + query))
        assertEquals(asc, hits(query + " sort:time-asc", TimelineSearch(scope, { rows.reversed() }, zone)))
        assertEquals(listOf("old"), hits("before:2025-11-01")) // 03:30 UTC was still October 31 locally.
        assertEquals(listOf("provider"), hits("after:2025-11-02T01:30:30-04:00"))
        assertEquals(emptyList<String>(), hits("after:2025-11-02"))
        assertEquals(emptyList<String>(), hits("is:event id:255 before:2026-01-01"))
    }

    @Test fun ordinalRangesIncludeBothEndpointsWithinTheRecordedParent() {
        fun record(turn: Long, generation: Long?, attempt: Long?) = SearchRecord(local, "t$turn", "t$turn", "event", 1, turn,
            generation = generation, attempt = attempt)
        val sample = listOf(record(11, 2, 1), record(12, 1, 1), record(16, 2, 2), record(20, 2, 1),
            record(21, null, null), record(Long.MAX_VALUE, 3, 1))
        val search = TimelineSearch(scope, { sample }, zone)
        assertEquals(listOf("t12", "t16", "t20"), hits("turn:12..20", search))
        assertEquals(hits("turn:20", search), hits("turn:20..20", search))
        assertEquals(listOf("t11", "t12", "t16", "t20"), hits("gen:1..2", search))
        assertEquals(listOf("t16"), hits("turn:12..20 gen:1..2 attempt:2..3", search))
        assertEquals(listOf("t12"), hits("turn:12..20 (generation:1 OR attempt:1..1) -turn:20..21", search))
        assertTrue(hits("turn:21 (gen:1..3 OR attempt:1..3)", search).isEmpty())
        assertEquals(listOf("t${Long.MAX_VALUE}"), hits("turn:${Long.MAX_VALUE}..${Long.MAX_VALUE}", search))
    }

    @Test fun dateRangesUseWholeLocalDaysAndInclusiveRecordedInstantsAcrossTheClockChange() {
        fun entry(id: String, at: String?) = survey.copy(target = id, time = at?.let(Instant::parse))
        val sample = listOf(entry("previous", "2025-11-02T03:59:59.999999999Z"), entry("midnight", "2025-11-02T04:00:00Z"),
            entry("first", "2025-11-02T05:30:00Z"), entry("second", "2025-11-02T06:30:00Z"),
            entry("last", "2025-11-03T04:59:59.999999999Z"), entry("tomorrow", "2025-11-03T05:00:00Z"), entry("missing", null))
        val ny = TimelineSearch(scope, { sample }, zone)
        val utc = TimelineSearch(scope, { sample }, ZoneId.of("UTC"))
        val day = "2025-11-02"
        val first = "2025-11-02T01:30:00-04:00"
        val second = "2025-11-02T01:30:00-05:00"
        assertEquals(listOf("midnight", "first", "second", "last"), hits("date:$day..$day", ny))
        assertEquals(listOf("previous", "midnight", "first", "second"), hits("date:$day..$day", utc))
        assertEquals(listOf("first", "second"), hits("date:$first..$second", ny))
        assertEquals(hits("date:$first..$second", ny), hits("date:$first..$second", utc))
        assertEquals(listOf("first"), hits("date:$first..2025-11-02T07:30:00+02:00", ny))
        assertEquals(listOf("midnight", "first"), hits("date:$day..$first", ny))
        assertEquals(listOf("second", "last"), hits("date:$second..$day", ny))
        assertEquals(listOf("last"), hits("date:$day..$day after:$second", ny))
        assertEquals(listOf("previous"), hits("before:$day", ny))
        assertEquals(listOf("tomorrow"), hits("after:$day", ny))
        assertTrue(hits("date:$first..$first before:$first", ny).isEmpty())
        assertTrue(hits("date:2024-02-29..2024-02-29", ny).isEmpty())
    }

    @Test fun invalidOrUnfinishedQueriesNeverReadOrCountContent() {
        val reads = mutableListOf<UUID>()
        val guarded = TimelineSearch(scope, { reads += it; rows }, zone)
        val invalid = listOf("type:", "(type:edit", "type:edit OR", "from:asst AND", "-", "\"abc", "()", "--type:edit",
            "type:steer)", "extra:word", "is:action", "is:ev", "id:0", "id:2.5", "id:1x", "code:99", "code:600",
            "exit:OK", "exit:2147483648", "thread:1-2-3-4-5", "thread:current", "thread:*", "before:2025-02-30",
            "sort:", "-sort:time-desc", "(sort:time-asc type:edit)", "sort:time-desc OR type:edit",
            "type:edit OR sort:time-desc", "sort:time-asc sort:time-desc", "sort:newest",
            "depth in:", "depth in:output", "depth in:text,tool_name", "in:text", "type:edit in:text",
            "-in:tool_name depth", "depth in:text in:tool_name", "in:text OR depth", "depth OR in:text",
            "in:text depth OR type:edit", "in:text (in:tool_name depth)",
            "has:", "no:co", "has:unknown", "no:exit,code", "type:fc OR -no:output",
            "turn:20..12", "turn:12..", "turn:..20", "turn:1..2..3", "turn:1...2", "gen:0..2", "id:1..2",
            "attempt:1..9223372036854775808", "turn:9223372036854775808..9223372036854775808",
            "date:2025-02-29..2025-03-01", "date:2024-02-29..2024-02-30", "date:2025-11-02", "date:2025-11-02..",
            "date:2025-11-02..2025-11-01", "is:turn OR -date:2025-11-02T12:00:00..2025-11-03",
            "date:2025-11-02..2025-11-03T00:00:00+25:00", "date:2025-11-02T01:30:00-05:00..2025-11-02T01:30:00-04:00",
            "date:2025-11-03..2025-11-03T04:59:59Z", "date:2025-11-03T05:00Z..2025-11-02",
            "(".repeat(13) + "text" + ")".repeat(13), "a ".repeat(130), "x".repeat(2049))
        for (raw in invalid) {
            val found = guarded.find(raw)
            assertNotNull(raw, found.issue)
            assertTrue(raw, found.hits.isEmpty())
        }
        assertTrue(guarded.find(" ").hits.isEmpty())
        assertTrue(reads.isEmpty())
    }

    @Test fun accessIsResolvedBeforeReadsOrCountsEvenWithUnionAndExclusion() {
        val reads = mutableListOf<UUID>()
        val source = TimelineSearchSource { id ->
            reads += id
            listOf(proposal.copy(thread = id), proposal.copy(thread = privateThread, target = "private"))
        }
        val localOnly = TimelineSearch(scope, source, zone)
        for (raw in listOf("thread:all", "type:fc OR (thread:" + second + " -type:text)")) {
            assertEquals(QueryIssue.SCOPE, localOnly.find(raw).issue)
            assertTrue(reads.isEmpty())
        }
        assertEquals(emptyList<String>(), hits("-thread:" + local + " type:fc", localOnly))
        assertTrue(reads.isEmpty())
        assertEquals(1, localOnly.total())
        assertEquals(listOf(local), reads)
        reads.clear()
        assertEquals(listOf("probe"), hits("(thread:" + local + " OR -thread:" + second + ") type:fc", localOnly))
        assertEquals(listOf(local), reads)
        reads.clear()
        val global = TimelineSearch(TimelineReadScope.granted(setOf(local), setOf(local, second)), source, zone)
        assertEquals(1, global.total())
        assertEquals(listOf(local), reads)
        reads.clear()
        assertEquals(listOf(second), global.find("thread:" + second).hits.map { it.thread })
        assertEquals(listOf(second), reads)
        reads.clear()
        assertEquals(listOf(local, second), global.find("thread:all type:fc").hits.map { it.thread })
        assertEquals(listOf(local, second), reads)
        reads.clear()
        assertEquals(QueryIssue.SCOPE, global.find("thread:all OR thread:" + privateThread).issue)
        assertTrue(reads.isEmpty())
    }

    @Test fun completionsReplaceOnlyTheChosenTokenAndOfferFullNames() {
        fun options(raw: String) = timelineCompletions(raw, raw.length, scope).map { it.text }
        assertTrue("is:generation" in options("is:gen"))
        assertTrue("from:assistant" in options("from:asst"))
        assertTrue("from:developer" in options("from:dev"))
        assertTrue("from:system" in options("from:sys"))
        assertTrue("type:function_call_output" in options("type:fco"))
        assertTrue("generation:" in options("gen"))
        assertTrue("generation:2" in options("gen:2"))
        assertTrue("date:" in options("dat"))
        assertTrue("turn:1..2" in options("turn:"))
        assertTrue("generation:2..2" in options("gen:2.."))
        assertTrue(options("gen:3..1").isEmpty())
        assertTrue(options("id:").none { ".." in it })
        assertTrue(options("date:2025-02-30..").isEmpty())
        val dates = "(is:event OR -date:2024-02-29..)"
        val range = timelineCompletions(dates, dates.lastIndex, scope).single()
        assertEquals(RangeKind.DATE, range.rangeHint)
        assertEquals("(is:event OR -date:2024-02-29..2024-02-29)", range.applyTo(dates))
        assertTrue("type:function_call_output" in options("type:fc"))
        assertFalse("sort:" in options("text sort:time-asc so"))
        assertTrue(options("(-sort:").isEmpty())
        assertTrue("OR" in options("text O"))
        assertFalse("thread:all" in options("thread:"))
        assertFalse("is:action" in options("is:"))
        assertTrue(options("keyword:\"still typing").isEmpty())
        for (key in listOf("has", "no")) {
            assertTrue("$key:" in options(key))
            assertEquals(listOf("$key:exit", "$key:code", "$key:error"), options("$key:"))
            assertTrue(options("$key:unknown").isEmpty())
        }
        val negated = "(has:code OR -no:er)"
        val missingError = timelineCompletions(negated, negated.lastIndex, scope).single { it.text == "no:error" }
        assertEquals("(has:code OR -no:error)", missingError.applyTo(negated))
        assertTrue("in:" in options("depth i"))
        assertEquals(listOf("in:text", "in:tool_name"), options("in:"))
        assertTrue(options("depth -in:").isEmpty())
        assertTrue(options("depth in:text in:").isEmpty())
        val fields = "(depth in:to) OR (depth in:text)"
        val field = timelineCompletions(fields, fields.indexOf(')'), scope).single { it.text == "in:tool_name" }
        assertEquals("(depth in:tool_name) OR (depth in:text)", field.applyTo(fields))
        val raw = "turn:12 (-is:evx OR type:fc)"
        val caret = raw.indexOf("evx") + 2
        val choice = timelineCompletions(raw, caret, scope).single { it.text == "is:event" }
        assertEquals("turn:12 (-is:event OR type:fc)", choice.applyTo(raw))
        assertEquals("turn:12 (-is:evx OR type:fc)", raw)
    }
}
