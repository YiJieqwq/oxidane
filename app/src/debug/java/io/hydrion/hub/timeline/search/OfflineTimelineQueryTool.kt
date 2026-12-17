package io.hydrion.hub.timeline.search

import android.util.JsonReader
import android.util.JsonToken
import java.io.IOException
import java.io.StringReader
import java.time.ZoneId
import java.util.Locale
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** Private offline function-call entry. The host supplies the caller and fresh grants out of band. */
internal class OfflineTimelineQueryTool(
    private val currentThread: UUID,
    private val data: TimelineToolData,
    private val zone: ZoneId,
    private val permissions: () -> TimelineReadScope = { TimelineReadScope.current(currentThread) },
) {
    companion object {
        const val NAME = "timeline_query"
        private const val defaultLimit = 10
        private const val maxLimit = 20

        fun definition(): JSONObject = JSONObject("""
            {"type":"function","strict":false,
             "description":"Read visible Timeline facts. Search with a Timeline expression, or get a hit by its returned id and thread_id. The default scope is the current thread. Repeat the same query with next_cursor to continue.",
             "parameters":{"type":"object","additionalProperties":false,"required":["op"],"properties":{
               "op":{"type":"string","enum":["search","get"]},
               "query":{"type":"string","description":"Required for search, including subsequent pages. Use in:text or in:tool_name to limit a group's keywords to visible text or the recorded tool name. Use has: or no: with exit, code or error to test whether that fact records the field. turn, generation (gen), attempt and date accept inclusive start..end ranges. Dates use the display time zone. Timestamps use their UTC offsets."},
               "limit":{"type":"integer","minimum":1,"maximum":20},
               "cursor":{"type":"string"},
               "thread_id":{"type":"string","description":"Thread UUID for get. Omit for the current thread."},
               "id":{"type":"string","description":"Exact fact reference returned by search. Required for get."}
             }}}
        """).put("name", NAME)
    }

    private data class Access(val threads: Set<UUID>, val all: Boolean)
    private data class Page(val query: String, val access: Access, val size: Int, val offset: Int)
    private val pages = LinkedHashMap<String, Page>()

    private fun access(): Access? {
        val trusted = permissions()
        if (currentThread !in trusted.granted || currentThread !in data.threadIds) return null
        return Access(trusted.granted.intersect(data.threadIds), trusted.crossThreadRequests)
    }

    private fun retain(page: Page): String = synchronized(pages) {
        pages.entries.firstOrNull { it.value == page }?.key ?: UUID.randomUUID().toString().also { id ->
            if (pages.size == 64) pages.remove(pages.keys.first())
            pages[id] = page
        }
    }

    /** Uses the completed Responses function_call / function_call_output envelopes. */
    fun invoke(call: JSONObject): JSONObject {
        val callId = call.opt("call_id") as? String
        if (callId.isNullOrBlank() || callId.length > 256 || callId.any(Char::isISOControl)) return failure("invalid_call")
        val result = when {
            call.opt("type") != "function_call" || (call.has("status") && call.opt("status") != "completed") -> failure("invalid_call")
            call.opt("name") != NAME -> failure("unknown_tool")
            else -> try {
                flatArguments(call.opt("arguments") as? String)?.let(::execute) ?: failure("invalid_arguments")
            } catch (_: AmbiguousTimelineFact) { failure("unavailable") }
        }
        return JSONObject().put("type", "function_call_output").put("call_id", callId).put("output", result.toString())
    }

    private fun execute(args: JSONObject): JSONObject = when (args.opt("op")) {
        "search" -> search(args)
        "get" -> get(args)
        else -> failure("invalid_arguments")
    }

    private fun search(args: JSONObject): JSONObject {
        if (args.keys().asSequence().any { it !in searchKeys }) return failure("invalid_arguments")
        val raw = args.opt("query") as? String ?: return failure("invalid_arguments")
        if (raw.isBlank()) return invalidQuery(QueryIssue.INCOMPLETE, 0)
        val parsed = parseTimelineQuery(raw, zone)
        if (parsed is ParsedQuery.Invalid) return invalidQuery(parsed.issue, parsed.position)
        val query = (parsed as ParsedQuery.Valid).query
        val allowed = access() ?: return failure("unavailable")

        val page = if (args.has("cursor")) {
            val id = args.opt("cursor") as? String ?: return failure("invalid_arguments")
            synchronized(pages) { pages[id] }?.takeIf { it.query == raw && it.access == allowed }
                ?: return failure("invalid_cursor")
        } else null
        val limit = if (args.has("limit")) args.opt("limit") as? Int ?: return failure("invalid_arguments")
            else page?.size ?: defaultLimit
        if (limit !in 1..maxLimit) return failure("invalid_arguments")
        if (page != null && page.size != limit) return failure("invalid_cursor")

        val scope = TimelineReadScope.granted(setOf(currentThread), allowed.threads, allowed.all)
        val checkedReader = TimelineSearchSource { thread ->
            if (allowed != access() || thread !in allowed.threads) throw AccessChanged()
            data.read(thread)
        }
        val found = try {
            TimelineSearch(scope, checkedReader, zone).facts(query)
        } catch (_: AccessChanged) { return failure("unavailable") }
        if (found.issue != null || allowed != access()) return failure("unavailable")

        val hits = found.hits
        val offset = page?.offset ?: 0
        if (offset > hits.size) return failure("invalid_cursor")
        val end = offset + minOf(limit, hits.size - offset)
        val items = JSONArray()
        for (i in offset until end) items.put(hits[i].summary())
        val response = JSONObject().put("ok", true).put("hits", items).put("total", hits.size)
        if (end < hits.size) response.put("next_cursor", retain(Page(raw, allowed, limit, end)))
        return response
    }

    private fun get(args: JSONObject): JSONObject {
        if (args.keys().asSequence().any { it !in getKeys }) return failure("invalid_arguments")
        val id = args.opt("id") as? String ?: return failure("invalid_arguments")
        if (id.isBlank() || id.length > 2048) return failure("invalid_arguments")
        val owner = if (args.has("thread_id")) {
            val value = args.opt("thread_id") as? String ?: return failure("invalid_arguments")
            if (!isTimelineThreadId(value)) return failure("invalid_arguments")
            UUID.fromString(value)
        } else currentThread
        val allowed = access() ?: return failure("unavailable")
        if (owner !in allowed.threads || !id.startsWith(owner.toString() + "/")) return failure("unavailable")
        val row = data.detail(owner, id) ?: return failure("unavailable")
        if (allowed != access() || row.thread != owner || row.reference != id) return failure("unavailable")
        val content = row.content.clipped(2048)
        val item = row.summary().put("ordinal", row.number).put("label", row.label.clipped(160)).put("content", content)
            .put("content_truncated", content != row.content).put("turn", row.turn)
            .put("generation", row.generation).put("attempt", row.attempt)
            .put("phase", row.phase).put("from", row.from).put("state", row.state)
            .put("http_code", row.httpCode).put("exit_code", row.exitCode)
        row.error?.let { item.put("recorded_error", JSONObject().put("source", it.source.name.lowercase(Locale.ROOT))
            .put("identifier", it.identifier?.clipped(160))) }
        return JSONObject().put("ok", true).put("item", item)
    }
}

private val searchKeys = setOf("op", "query", "limit", "cursor")
private val getKeys = setOf("op", "thread_id", "id")
private class AccessChanged : RuntimeException()
private val whitespace = Regex("""\s+""")

private fun SearchRecord.summary(): JSONObject {
    val text = content.ifBlank { label }.ifBlank { listOfNotNull(type ?: layer, state, phase).joinToString(" · ") }
    return JSONObject().put("thread_id", thread.toString()).put("id", reference)
        .put("object", layer).put("type", type ?: JSONObject.NULL).put("time", time?.toString() ?: JSONObject.NULL)
        .put("summary", text.clipped(160).replace(whitespace, " ").trim())
}

private fun String.clipped(max: Int): String {
    if (length <= max || codePointCount(0, length) <= max) return this
    return substring(0, offsetByCodePoints(0, max - 1)) + "…"
}

private fun failure(code: String) = JSONObject().put("ok", false).put("error", JSONObject().put("code", code))
private fun invalidQuery(reason: QueryIssue, position: Int) = failure("invalid_query").also {
    it.getJSONObject("error").put("reason", reason.name.lowercase(Locale.ROOT)).put("position", position)
}

/** Reject duplicate keys, implicit coercions, nested values and trailing input before dispatch. */
private fun flatArguments(raw: String?): JSONObject? {
    if (raw == null || raw.length > 16_384) return null
    return try {
        JsonReader(StringReader(raw)).use { reader ->
            val args = JSONObject()
            reader.beginObject()
            while (reader.hasNext()) {
                val name = reader.nextName()
                if (args.has(name)) return null
                when (reader.peek()) {
                    JsonToken.STRING -> args.put(name, reader.nextString())
                    JsonToken.NUMBER -> args.put(name, reader.nextString().toIntOrNull() ?: return null)
                    else -> return null
                }
            }
            reader.endObject()
            args.takeIf { reader.peek() == JsonToken.END_DOCUMENT }
        }
    } catch (_: IOException) { null }
    catch (_: IllegalStateException) { null }
}
