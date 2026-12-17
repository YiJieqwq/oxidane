package io.hydrion.hub.timeline.search

import io.hydrion.hub.model.*
import io.hydrion.hub.timeline.preview.FieldNotesSearchSource
import io.hydrion.hub.timeline.preview.fieldNotesObservations
import io.hydrion.hub.timeline.preview.fieldNotesThread
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OfflineTimelineQueryToolTest {
    private val a = UUID.fromString("10000000-0000-4000-8000-000000000001")
    private val b = UUID.fromString("10000000-0000-4000-8000-000000000002")
    private val c = UUID.fromString("10000000-0000-4000-8000-000000000003")
    private val missing = UUID.fromString("10000000-0000-4000-8000-000000000004")
    private val moment = Instant.parse("2026-11-29T09:10:28Z")
    private val begin = SearchRecord(a, "turn/west", "sample", "event", 250, 12, 2, 1, moment,
        content = "Read site A", type = "function_call", from = "assistant", phase = "begin", sourceId = "survey.start")
    private val end = begin.copy(number = 251, time = moment.plusSeconds(2), content = "Site A is ready, apple:banana",
        type = "function_call_output", from = "tool", phase = "end", exitCode = 0, sourceId = "survey.end")
    private val note = begin.copy(target = "note", number = 252, time = null, content = "🌱".repeat(2200),
        type = "text", sourceId = null)
    private var policy = TimelineReadScope.current(a)
    private val loads = mutableListOf<UUID>()
    private val reads = mutableListOf<UUID>()
    private val details = mutableListOf<UUID>()
    private var afterRead: () -> Unit = {}
    private val snapshot = SyntheticTimelineSnapshot(mapOf(
        a to TimelineSearchSource { loads += it; listOf(begin, end, note, end) },
        b to TimelineSearchSource { loads += it; listOf(begin.copy(thread = b, content = "Read site B"),
            end.copy(thread = b, content = "Site B is ready"), note.copy(thread = c)) },
        c to TimelineSearchSource { loads += it; listOf(note.copy(thread = c, content = "Hidden third site")) },
    ))
    private val data = object : TimelineToolData by snapshot {
        override fun read(thread: UUID) = snapshot.read(thread).also { reads += thread; afterRead() }
        override fun detail(thread: UUID, id: String) = snapshot.detail(thread, id).also { details += thread; afterRead() }
    }
    private fun tool() = OfflineTimelineQueryTool(a, data, ZoneOffset.UTC) { policy }
    private val service = tool()

    private fun frame(args: String) = JSONObject().put("type", "function_call").put("call_id", "call-fixture")
        .put("name", "timeline_query").put("status", "completed").put("arguments", args)
    private fun invoke(args: JSONObject, endpoint: OfflineTimelineQueryTool = service): JSONObject {
        val output = endpoint.invoke(frame(args.toString()))
        assertEquals("call-fixture", output.getString("call_id"))
        assertEquals("function_call_output", output.getString("type"))
        return JSONObject(output.getString("output"))
    }
    private fun search(query: String, limit: Int? = null, cursor: String? = null) = invoke(
        JSONObject().put("op", "search").put("query", query).put("limit", limit).put("cursor", cursor))
    private fun get(id: String, thread: UUID? = null) = invoke(
        JSONObject().put("op", "get").put("id", id).put("thread_id", thread?.toString()))
    private fun JSONObject.hits(): List<JSONObject> {
        assertTrue(toString(), getBoolean("ok"))
        val array = getJSONArray("hits")
        return List(array.length(), array::getJSONObject)
    }
    private fun error(response: JSONObject, code: String) {
        assertFalse(response.getBoolean("ok"))
        assertEquals(code, response.getJSONObject("error").getString("code"))
        for (field in listOf("thread_id", "hits", "item", "total", "next_cursor")) assertFalse(response.has(field))
    }
    private fun grantBoth(all: Boolean = true) {
        // Even when a future sidebar defaults to all readable threads, the tool defaults to its caller.
        policy = TimelineReadScope.granted(setOf(a, b), setOf(a, b), allowAll = all)
    }

    @Test fun theExistingResponsesEnvelopePairsOneReadOnlyFunctionWithItsCall() {
        val definition = OfflineTimelineQueryTool.definition()
        assertEquals("timeline_query", definition.getString("name"))
        assertEquals("function", definition.getString("type"))
        val call = frame("""{"op":"search","query":"is:evt id:250"}""")
        val message = Message(role = Role.Assistant)
        fun observed(items: JSONArray): ReplyToolCall {
            val event = JSONObject().put("type", "response.completed").put("response",
                JSONObject().put("status", "completed").put("output", items))
            return ResponsesEventAccumulator(message).accept(event.toString(), "").snapshot!!.toolCalls.single()
        }
        assertEquals(ToolCallState.Requested, observed(JSONArray().put(call)).state)
        assertTrue(loads.isEmpty())
        val output = service.invoke(call)
        val recorded = observed(JSONArray().put(call).put(output))
        assertEquals("timeline_query", recorded.name)
        assertEquals(ToolCallState.Completed, recorded.state)
        val hit = JSONObject(recorded.result!!).hits().single()
        assertEquals("Read site A", hit.getString("summary"))
        assertEquals(moment.toString(), hit.getString("time"))
        assertEquals("event", hit.getString("object"))
        assertEquals("function_call", hit.getString("type"))
        assertEquals(a.toString(), hit.getString("thread_id"))
        val item = get(hit.getString("id")).getJSONObject("item")
        assertEquals("begin", item.getString("phase"))
        assertEquals(hit.getString("id"), item.getString("id"))
        assertEquals(listOf(a), loads)
        // Exercise the actual live offer and its allowlist with the same synthetic call.
        val offered = JSONObject().apply { offerQuestions(completions = false, encryptedReasoning = false) }.getJSONArray("tools")
        assertEquals(1, offered.length())
        assertEquals(ASK_USER, offered.getJSONObject(0).getString("name"))
        assertThrows(AskUserFailure::class.java) { AskWireRound().responses(JSONArray().put(call), { 0 }, 1) }
    }

    @Test fun specificAndAllScopesAreCheckedBeforeContentOrCountAndDoNotRevealMembership() {
        policy = TimelineReadScope.granted(setOf(a), setOf(a, missing), allowAll = false)
        val denied = search("type:fc OR thread:" + b)
        val absent = search("type:fc OR thread:" + missing)
        error(denied, "unavailable")
        assertEquals(denied.toString(), absent.toString())
        error(search("thread:all OR -thread:" + c), "unavailable")
        assertTrue(reads.isEmpty())
        assertTrue(loads.isEmpty())
        grantBoth(all = false)
        assertEquals(listOf(a.toString()), search("-thread:" + c + " is:event id:250").hits().map { it.getString("thread_id") })
        assertEquals(listOf(b.toString()), search("thread:" + b + " is:event id:250").hits().map { it.getString("thread_id") })
        error(search("thread:all"), "unavailable")
        grantBoth()
        val all = search("thread:all is:evt id:250")
        assertEquals(2, all.getInt("total"))
        val hits = all.hits()
        assertEquals(listOf(a.toString(), b.toString()), hits.map { it.getString("thread_id") })
        assertEquals(2, hits.map { it.getString("id") }.distinct().size)
        assertEquals("Read site B", get(hits.last().getString("id"), b).getJSONObject("item").getString("content"))
        error(get(hits.first().getString("id"), b), "unavailable")
        error(get(hits.last().getString("id")), "unavailable")
        assertFalse(c in loads || missing in loads)
    }

    @Test fun getRechecksFreshGrantsAndLocatesTheSpecificFactEvenOnASharedCard() {
        grantBoth()
        val hits = search("thread:" + b + " type:fc OR (thread:" + b + " type:fco)").hits()
        assertEquals(2, hits.size)
        val first = hits[0].getString("id")
        val second = hits[1].getString("id")
        assertNotEquals(first, second)
        val result = get(second, b).getJSONObject("item")
        assertEquals("end", result.getString("phase"))
        assertEquals(0, result.getInt("exit_code"))
        assertEquals("Site B is ready", result.getString("content"))
        assertEquals(first, search("thread:" + b + " phase:begin").hits().single().getString("id"))
        val fresh = tool()
        assertEquals(second, invoke(JSONObject().put("op", "get").put("thread_id", b.toString()).put("id", second),
            fresh).getJSONObject("item").getString("id"))
        details.clear()
        policy = TimelineReadScope.current(a)
        val denied = get(second, b)
        val absent = get(missing.toString() + "/x/event/e", missing)
        error(denied, "unavailable")
        assertEquals(denied.toString(), absent.toString())
        error(get("251", b), "unavailable")
        error(get(second, a), "unavailable")
        assertTrue(details.isEmpty())
    }

    @Test fun presenceSearchRejectsInvalidOrUnauthorizedBranchesBeforeReading() {
        val raw = "has:exit OR -no:payload"
        val invalid = search(raw)
        error(invalid, "invalid_query")
        assertEquals(raw.indexOf("payload"), invalid.getJSONObject("error").getInt("position"))
        error(search("no:error OR (thread:$b has:exit)"), "unavailable")
        assertTrue(reads.isEmpty())
        assertTrue(loads.isEmpty())

        assertEquals(listOf(begin.reference, note.reference), search("no:exit").hits().map { it.getString("id") })
        val recorded = search("has:exit (no:code OR has:error)").hits().single().getString("id")
        assertEquals(end.reference, recorded)
        assertEquals(0, get(recorded).getJSONObject("item").getInt("exit_code"))
        assertTrue(search("type:fc has:exit").hits().isEmpty())
        assertFalse(get(begin.reference).getJSONObject("item").has("exit_code"))

        grantBoth()
        val other = search("thread:$b has:exit").hits().single().getString("id")
        details.clear()
        policy = TimelineReadScope.current(a)
        error(get(other, b), "unavailable")
        assertTrue(details.isEmpty())
    }

    @Test fun cursorsBindQuerySessionLimitAndAuthorizedSetBeforeAnyRead() {
        grantBoth()
        val raw = "thread:all is:evt sort:time-desc"
        val first = search(raw, 1)
        val cursor = first.getString("next_cursor")
        assertEquals(5, first.getInt("total"))
        val second = search(raw, cursor = cursor)
        assertEquals(second.toString(), search(raw, 1, cursor).toString())
        assertNotEquals(first.hits().first().getString("id"), second.hits().first().getString("id"))
        val ids = first.hits().map { it.getString("id") }.toMutableList()
        var page = second
        while (true) {
            ids += page.hits().map { it.getString("id") }
            if (!page.has("next_cursor")) break
            assertTrue(ids.size < 6)
            page = search(raw, cursor = page.getString("next_cursor"))
        }
        assertEquals(search(raw).hits().map { it.getString("id") }, ids)
        assertEquals(5, ids.distinct().size)
        assertTrue(page.hits().last().isNull("time"))

        reads.clear()
        error(search("thread:all is:event sort:time-asc", 1, cursor), "invalid_cursor")
        error(search(raw, 2, cursor), "invalid_cursor")
        error(search(raw, 1, cursor + "x"), "invalid_cursor")
        error(invoke(JSONObject().put("op", "search").put("query", raw).put("cursor", cursor), tool()), "invalid_cursor")
        policy = TimelineReadScope.granted(setOf(a), setOf(a))
        error(search(raw, cursor = cursor), "invalid_cursor")
        policy = TimelineReadScope.granted(setOf(a), setOf(a, b, c))
        error(search(raw, cursor = cursor), "invalid_cursor")
        assertTrue(reads.isEmpty())
    }

    @Test fun invalidQueriesHavePositionsAndNeverExecuteWhereasValidNoHitsHaveAZeroTotal() {
        for ((query, position) in listOf("type:no_such" to 5, "is:evt OR" to 9, "is:evt unknown:value" to 7,
            "(type:text" to 10, "is:event )" to 9, "title OR sort:time-asc" to 9, "🪴 OR nope:x" to 6,
            "is:event id:12x" to 12, "天气 apple:banana" to 3, "" to 0)) {
            val result = search(query)
            error(result, "invalid_query")
            assertEquals(query, position, result.getJSONObject("error").getInt("position"))
        }
        assertTrue(reads.isEmpty())
        val empty = search("is:evt id:99999")
        assertTrue(empty.hits().isEmpty())
        assertEquals(0, empty.getInt("total"))
        assertFalse(empty.has("error") || empty.has("next_cursor"))
        assertEquals(listOf(a), reads)
        val literal = search("keyword:\"apple:banana\"").hits().single()
        assertEquals("function_call_output", literal.getString("type"))
    }

    @Test fun rangesPageBothEndpointFactsInStableOrderAndRecheckGrants() {
        val raw = "thread:all turn:12..20 date:2026-11-29T10:10:28+01:00..2026-11-29T04:10:30-05:00 " +
            "(type:fc OR type:fco) sort:time-asc"
        error(search(raw), "unavailable")
        error(search("turn:12..20 OR (thread:$b date:2026-11-01..2026-11-30)"), "unavailable")
        val badRanges = listOf(
            "天气 OR turn:20..12" to "12", "-gen:1..9223372036854775808" to "9223372036854775808",
            "is:turn OR date:\"2025-11-01..2025-11-31\"" to "2025-11-31",
        )
        for ((query, badEnd) in badRanges) {
            val response = search(query)
            error(response, "invalid_query")
            assertEquals(query.indexOf(badEnd), response.getJSONObject("error").getInt("position"))
        }
        assertTrue(reads.isEmpty())
        assertTrue(loads.isEmpty())

        grantBoth()
        val expected = listOf(begin.reference, begin.copy(thread = b).reference, end.reference, end.copy(thread = b).reference)
        var page = search(raw, 1)
        val cursor = page.getString("next_cursor")
        for ((index, id) in expected.withIndex()) {
            assertEquals(4, page.getInt("total"))
            assertEquals(id, page.hits().single().getString("id"))
            if (index < expected.lastIndex) page = search(raw, cursor = page.getString("next_cursor"))
        }
        assertFalse(page.has("next_cursor"))
        assertEquals(expected[1], search(raw, cursor = cursor).hits().single().getString("id"))
        assertTrue(search("turn:13..20 date:2026-11-29..2026-11-30").hits().isEmpty())
        reads.clear()
        error(search(raw.replace("12..20", "12..19"), cursor = cursor), "invalid_cursor")
        policy = TimelineReadScope.current(a)
        error(search(raw, cursor = cursor), "invalid_cursor")
        error(get(expected[1], b), "unavailable")
        assertTrue(reads.isEmpty())
        assertTrue(details.isEmpty())
    }

    @Test fun fieldNotesProposalAndResultHaveTwoAddressablePagesAndOneUiDestination() {
        val source = FieldNotesSearchSource(fieldNotesObservations("fixture-settings"),
            RuntimeEnvironment.getApplication().resources, ZoneOffset.UTC)
        val store = SyntheticTimelineSnapshot(mapOf(fieldNotesThread to source))
        val endpoint = OfflineTimelineQueryTool(fieldNotesThread, store, ZoneOffset.UTC)
        val query = "is:event (id:250 OR id:270)"
        val args = JSONObject().put("op", "search").put("query", query).put("limit", 1)
        val first = invoke(args, endpoint)
        val second = invoke(args.put("cursor", first.getString("next_cursor")), endpoint)
        assertEquals(2, first.getInt("total"))
        assertEquals(2, second.getInt("total"))
        assertFalse(second.has("next_cursor"))
        val proposal = first.hits().single()
        val result = second.hits().single()
        assertNotEquals(proposal.getString("id"), result.getString("id"))
        fun detail(hit: JSONObject) = invoke(JSONObject().put("op", "get").put("id", hit.getString("id"))
            .put("thread_id", hit.getString("thread_id")), endpoint).getJSONObject("item")
        val proposed = detail(proposal)
        val finished = detail(result)
        assertEquals(250, proposed.getInt("ordinal"))
        assertEquals(270, finished.getInt("ordinal"))
        assertTrue(result.getString("summary").contains("succeeded"))
        assertEquals("read_sample_depths", proposed.getString("content"))
        assertEquals("function_call", proposed.getString("type"))
        assertEquals("function_call_output", finished.getString("type"))
        assertEquals("succeeded", finished.getString("state"))
        assertFalse(finished.toString().contains("fixture-only"))
        val ui = TimelineSearch(TimelineReadScope.current(fieldNotesThread), store, ZoneOffset.UTC)
        assertEquals(listOf("field-call"), ui.find(query).hits.map { it.target })
    }

    @Test fun toolArgumentsAndProjectionAreBoundedAndOnlyExposePublicFields() {
        val raws = listOf("""{"op":"search","query":"is:evt OR","query":"type:text"}""",
            """{"op":"search","query":"type:text","limit":"1"}""", """{"op":"search","query":"type:text","scope":["all"]}""",
            """{"op":"search","query":"type:text","thread_id":"all"}""", """{"op":"get","id":"x","thread_id":"1-2-3-4-5"}""",
            """{"op":"get","id":250}""", """{"op":"search","query":"type:text"}extra""",
            """{"op":"search","query":"type:text","limit":21}""", """{"op":"write"}""")
        for (raw in raws) error(JSONObject(service.invoke(frame(raw)).getString("output")), "invalid_arguments")
        error(JSONObject(service.invoke(frame("{}").put("status", "in_progress")).getString("output")), "invalid_call")
        error(JSONObject(service.invoke(frame("{}").put("name", "other")).getString("output")), "unknown_tool")
        assertTrue(loads.isEmpty())
        val hit = search("is:evt id:252").hits().single()
        val summary = hit.getString("summary")
        assertEquals(160, summary.codePointCount(0, summary.length))
        assertTrue(summary.endsWith("…"))
        assertEquals(setOf("thread_id", "id", "object", "type", "time", "summary"), hit.keys().asSequence().toSet())
        val item = get(hit.getString("id")).getJSONObject("item")
        val content = item.getString("content")
        assertEquals(2048, content.codePointCount(0, content.length))
        assertTrue(content.endsWith("…"))
        assertTrue(item.getBoolean("content_truncated"))
        assertTrue(item.isNull("time"))
        assertFalse(item.has("exit_code") || item.has("http_code"))
    }

    @Test fun fieldQualifiedSearchReturnsRecordedFactsAndGetRechecksTheirOwner() {
        val source = FieldNotesSearchSource(fieldNotesObservations("fixture-settings"),
            RuntimeEnvironment.getApplication().resources, ZoneOffset.UTC)
        val store = SyntheticTimelineSnapshot(mapOf(a to TimelineSearchSource { emptyList() }, fieldNotesThread to source))
        val reader = object : TimelineToolData by store {
            override fun read(thread: UUID) = store.read(thread).also { reads += thread }
            override fun detail(thread: UUID, id: String) = store.detail(thread, id).also { details += thread }
        }
        val endpoint = OfflineTimelineQueryTool(a, reader, ZoneOffset.UTC) { policy }
        fun lookup(raw: String) = invoke(JSONObject().put("op", "search").put("query", raw), endpoint)
        fun detail(id: String) = invoke(JSONObject().put("op", "get").put("thread_id", fieldNotesThread.toString())
            .put("id", id), endpoint)
        val owner = "thread:$fieldNotesThread"
        val either = "(depth in:text) OR (in:tool_name depth AND $owner)"
        error(lookup(either), "unavailable")
        error(lookup("depth in:unsupported"), "invalid_query")
        assertTrue(reads.isEmpty())

        policy = TimelineReadScope.granted(setOf(a), setOf(a, fieldNotesThread))
        val textId = lookup("$owner is:event in:text depth").hits().single().getString("id")
        val toolId = lookup("$owner is:event in:tool_name depth").hits().single().getString("id")
        assertEquals(241, detail(textId).getJSONObject("item").getInt("ordinal"))
        assertEquals(250, detail(toolId).getJSONObject("item").getInt("ordinal"))
        assertEquals(setOf(textId, toolId), lookup("$owner is:event ((depth in:text) OR (depth in:tool_name))")
            .hits().map { it.getString("id") }.toSet())
        // 240 is the opening event. 270 is the raw result, on the same UI row as the proposal.
        for (field in listOf("text", "tool_name")) {
            assertTrue(lookup("$owner is:event (id:240 OR id:270) depth in:$field").hits().isEmpty())
        }

        reads.clear()
        details.clear()
        policy = TimelineReadScope.current(a)
        error(lookup(either), "unavailable")
        error(detail(toolId), "unavailable")
        assertTrue(reads.isEmpty())
        assertTrue(details.isEmpty())
    }

    @Test fun aRevocationDuringReadingWithholdsPartialCountsAndDetails() {
        grantBoth()
        afterRead = { policy = TimelineReadScope.current(a) }
        error(search("thread:all type:fc"), "unavailable")
        assertEquals(listOf(a), reads)
        assertEquals(listOf(a), loads)
        grantBoth()
        error(get(begin.copy(thread = b).reference, b), "unavailable")
        assertEquals(listOf(b), details)
    }

    @Test fun conflictingSourceIdentitiesCannotResolveToAnArbitraryDetail() {
        val conflict = SyntheticTimelineSnapshot(mapOf(a to TimelineSearchSource {
            listOf(begin, begin.copy(content = "A different fact at the same reference"))
        }))
        val endpoint = OfflineTimelineQueryTool(a, conflict, ZoneOffset.UTC)
        error(invoke(JSONObject().put("op", "search").put("query", "is:event"), endpoint), "unavailable")
        error(invoke(JSONObject().put("op", "get").put("id", begin.reference), endpoint), "unavailable")
    }

    @Test fun validLongSourceKeysRemainRetrievableAcrossFreshSnapshots() {
        val original = begin.copy(turnKey = "甲".repeat(512), sourceId = "乙".repeat(512))
        fun reopen() = OfflineTimelineQueryTool(a, SyntheticTimelineSnapshot(mapOf(a to TimelineSearchSource {
            listOf(original)
        })), ZoneOffset.UTC)
        val hit = invoke(JSONObject().put("op", "search").put("query", "is:event id:250"), reopen()).hits().single()
        val id = hit.getString("id")
        assertTrue(id.length < 128)
        val detail = invoke(JSONObject().put("op", "get").put("id", id), reopen()).getJSONObject("item")
        assertEquals(id, detail.getString("id"))
        assertEquals(original.content, detail.getString("content"))
    }
}
