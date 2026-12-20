package io.hydrion.hub.timeline.query

import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId

/** Public ordinals and explicitly recorded metadata for one searchable fact. */
internal data class TimelineRecord(
    val kind: String,
    val id: Long?,
    val turn: Long?,
    val generation: Long? = null,
    val attempt: Long? = null,
    val type: String? = null,
    val from: String? = null,
    val state: String? = null,
    val evt: String? = null,
    val code: Int? = null,
    val exit: Int? = null,
    val error: String? = null,
    val timeMs: Long? = null,
    val seq: Long? = null,
)

internal enum class QuerySort { TIME_ASC, TIME_DESC }
internal enum class QueryProblem { INCOMPLETE, SYNTAX, UNKNOWN_KEY, INVALID_VALUE, INVALID_RANGE, INVALID_DATE, SCOPE, SORT, LIMIT }

private typealias Match = (TimelineRecord?, String, String) -> Boolean

// Labels (including a localized date) remain searchable. A literal number or keyword
// searches the body, so a generated turn number or request reference cannot match it.
private fun literal(value: String, explicit: Boolean = false): Match {
    val bodyOnly = explicit || decimal.matches(value)
    return { _, label, body -> (if (bodyOnly) body else label).contains(value, ignoreCase = true) }
}

/** The caller must authorize [thread] before reading or counting any records. */
internal class TimelineQuery private constructor(
    val problem: QueryProblem? = null,
    val thread: String? = null,
    val sort: QuerySort? = null,
    val structured: Boolean = false,
    val terms: List<String> = emptyList(),
    val fields: Set<String> = emptySet(),
    val invalidField: String? = null,
    val options: List<Pair<String, String>> = emptyList(),
    private val match: Match = { _, _, _ -> false },
) {
    fun matches(record: TimelineRecord?, text: String, body: String = text): Boolean = match(record, text, body)

    companion object {
        val values: Map<String, List<String>> = linkedMapOf(
            "is" to listOf("turn", "item", "event", "generation", "attempt"),
            "type" to listOf("text", "reasoning", "function_call", "function_call_output", "compaction",
                "message_edit", "request", "response", "input", "steer", "injection", "error"),
            "from" to listOf("user", "assistant", "developer", "system", "tool"),
            "state" to listOf("completed", "interrupted", "stopped", "unsent", "failed", "running"),
            "evt" to listOf("begin", "end"),
            "keyword" to emptyList(), "id" to emptyList(), "turn" to emptyList(),
            "generation" to emptyList(), "attempt" to emptyList(),
            "after" to emptyList(), "before" to emptyList(), "date" to emptyList(),
            "code" to emptyList(), "exit" to emptyList(), "error" to emptyList(),
            "thread" to listOf("all"), "sort" to listOf("time-asc", "time-desc"),
        )
        val keyAliases = mapOf("gen" to "generation", "phase" to "evt")
        val aliases = mapOf(
            "is" to mapOf("evt" to "event", "gen" to "generation"),
            "type" to mapOf("fc" to "function_call", "fco" to "function_call_output", "edit" to "message_edit"),
            "from" to mapOf("asst" to "assistant", "dev" to "developer", "sys" to "system"),
        )

        fun parse(input: String, zone: ZoneId = ZoneId.systemDefault()): TimelineQuery {
            return try {
                if (input.length > 2048) fail(QueryProblem.LIMIT)
                val raw = input.trim()
                if (raw.isEmpty()) return TimelineQuery()
                val tokens = Lexer(raw).tokens()
                // Preserve the literal, localized date/time phrase on existing turn headers.
                if (tokens.all { it.isPlain } && (tokens.size == 1 || clock.containsMatchIn(raw))) {
                    return TimelineQuery(terms = listOf(raw), match = literal(raw))
                }
                val parser = Parser(tokens, zone)
                val match = parser.parse()
                TimelineQuery(null, parser.thread, parser.sort, true, parser.terms.toList(),
                    tokens.mapNotNullTo(mutableSetOf()) { it.key },
                    options = tokens.mapNotNull { token ->
                        val key = token.key ?: return@mapNotNull null
                        if (values[key].isNullOrEmpty()) return@mapNotNull null
                        val name = token.value.lowercase()
                        key to (aliases[key]?.get(name) ?: name)
                    }, match = match)
            } catch (failure: QueryFailure) {
                TimelineQuery(problem = failure.problem, structured = true, invalidField = failure.key)
            }
        }
    }
}

private class QueryFailure(val problem: QueryProblem, val key: String? = null) : RuntimeException()
private fun fail(problem: QueryProblem): Nothing = throw QueryFailure(problem)
private val clock = Regex("""\b[0-9]{1,2}:[0-9]{2}:[0-9]{2}\b""")
private val keyPattern = Regex("[a-zA-Z_][a-zA-Z0-9_-]*")
private val threadId = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
private val errorCode = Regex("[a-z0-9_][a-z0-9_.-]*")
private val signed = Regex("-?[0-9]+")
private val decimal = Regex("[0-9]+")

private enum class Symbol { TERM, AND, OR, MINUS, OPEN, CLOSE }
private data class Token(val symbol: Symbol, val key: String? = null, val value: String = "", val quoted: Boolean = false) {
    val isPlain get() = symbol == Symbol.TERM && key == null && !quoted
}

private class Lexer(private val input: String) {
    private var at = 0
    private fun boundary() = at == input.length || input[at].isWhitespace() || input[at] == '(' || input[at] == ')'

    fun tokens(): List<Token> = buildList {
        while (at < input.length) {
            if (input[at].isWhitespace()) {
                at++
                continue
            }
            if (size >= 128) fail(QueryProblem.LIMIT)
            val marker = when (input[at]) {
                '-' -> Symbol.MINUS
                '(' -> Symbol.OPEN
                ')' -> Symbol.CLOSE
                else -> null
            }
            if (marker == null) add(term()) else {
                add(Token(marker))
                at++
            }
        }
    }

    private fun term(): Token {
        val start = at
        while (!boundary() && input[at] != ':' && input[at] != '"') at++
        val prefix = input.substring(start, at)
        val url = input.startsWith("://", at)
        val key = if (input.getOrNull(at) == ':' && !url && keyPattern.matches(prefix)) {
            val name = prefix.lowercase()
            at++
            TimelineQuery.keyAliases[name] ?: name
        } else {
            at = start
            null
        }
        if (key != null && key !in TimelineQuery.values) fail(QueryProblem.UNKNOWN_KEY)
        if (boundary()) fail(QueryProblem.INCOMPLETE)
        if (input[at] == '"') return Token(Symbol.TERM, key, quoted(), quoted = true)
        val valueStart = at
        var urlParens = 0
        while (at < input.length && !input[at].isWhitespace()) {
            when (input[at]) {
                '"' -> fail(QueryProblem.SYNTAX)
                '(' -> if (url) urlParens++ else break
                ')' -> if (urlParens > 0) urlParens-- else break
            }
            at++
        }
        val value = input.substring(valueStart, at)
        if (key == null && value.equals("OR", true)) return Token(Symbol.OR)
        if (key == null && value.equals("AND", true)) return Token(Symbol.AND)
        return Token(Symbol.TERM, key, value)
    }

    private fun quoted(): String {
        at++
        val value = StringBuilder()
        while (at < input.length) {
            when (val c = input[at++]) {
                '"' -> {
                    if (!boundary()) fail(QueryProblem.SYNTAX)
                    if (value.isBlank()) fail(QueryProblem.INVALID_VALUE)
                    return value.toString()
                }
                '\\' -> {
                    if (at == input.length) fail(QueryProblem.INCOMPLETE)
                    val escaped = input[at++]
                    if (escaped != '"' && escaped != '\\') fail(QueryProblem.SYNTAX)
                    value.append(escaped)
                }
                else -> value.append(c)
            }
        }
        fail(QueryProblem.INCOMPLETE)
    }
}

// Validate the presence of a positive is: on every id: branch without distributing AND over OR.
private class Condition(val hasKind: Boolean = false, val needsKind: Boolean = false, val matches: Match)

private class Parser(private val tokens: List<Token>, private val zone: ZoneId) {
    private var at = 0
    private val next get() = tokens.getOrNull(at)?.symbol
    val terms = linkedSetOf<String>()
    var thread: String? = null
    var sort: QuerySort? = null

    private fun take(symbol: Symbol): Boolean {
        if (next != symbol) return false
        at++
        return true
    }

    fun parse(): Match {
        val root = alternatives(0, false)
        if (at != tokens.size) fail(QueryProblem.SYNTAX)
        if (root.needsKind) fail(QueryProblem.INVALID_VALUE)
        return root.matches
    }

    private fun alternatives(depth: Int, negative: Boolean): Condition {
        val choices = mutableListOf(conjunction(depth, negative))
        while (take(Symbol.OR)) choices.add(conjunction(depth, negative))
        if (choices.size == 1) return choices.first()
        if (depth == 0 && thread != null) fail(QueryProblem.SCOPE)
        if (depth == 0 && sort != null) fail(QueryProblem.SORT)
        return Condition(choices.all { it.hasKind }, choices.any { it.needsKind }) { record, text, body ->
            choices.any { it.matches(record, text, body) }
        }
    }

    private fun conjunction(depth: Int, negative: Boolean): Condition {
        val required = mutableListOf(operand(depth, negative))
        while (next != null && next != Symbol.CLOSE && next != Symbol.OR) {
            take(Symbol.AND)
            required.add(operand(depth, negative))
        }
        if (required.size == 1) return required.first()
        val hasKind = required.any { it.hasKind }
        return Condition(hasKind, !hasKind && required.any { it.needsKind }) { record, text, body ->
            required.all { it.matches(record, text, body) }
        }
    }

    private fun operand(depth: Int, negative: Boolean): Condition {
        val exclude = take(Symbol.MINUS)
        val condition = when {
            take(Symbol.OPEN) -> {
                if (depth >= 12) fail(QueryProblem.LIMIT)
                val inner = alternatives(depth + 1, negative xor exclude)
                if (!take(Symbol.CLOSE)) fail(QueryProblem.INCOMPLETE)
                inner
            }
            next == Symbol.TERM -> {
                val token = tokens[at++]
                when (token.key) {
                    "thread", "sort" -> option(token, depth == 0 && !exclude)
                    null, "keyword" -> {
                        if (negative == exclude) terms.add(token.value)
                        Condition(matches = literal(token.value, explicit = token.key == "keyword"))
                    }
                    else -> field(token.key, token.value, zone)
                }
            }
            next == null -> fail(QueryProblem.INCOMPLETE)
            else -> fail(QueryProblem.SYNTAX)
        }
        if (!exclude) return condition
        return Condition(needsKind = condition.needsKind) { record, text, body -> !condition.matches(record, text, body) }
    }

    private fun option(token: Token, allowed: Boolean): Condition {
        val value = token.value.lowercase()
        if (token.key == "thread") {
            if (!allowed || thread != null || (value != "all" && !threadId.matches(value))) fail(QueryProblem.SCOPE)
            thread = value
        } else {
            if (!allowed || sort != null) fail(QueryProblem.SORT)
            sort = when (value) {
                "time-asc" -> QuerySort.TIME_ASC
                "time-desc" -> QuerySort.TIME_DESC
                else -> fail(QueryProblem.SORT)
            }
        }
        return Condition { _, _, _ -> true }
    }
}

private fun field(key: String, raw: String, zone: ZoneId): Condition {
    val word = raw.lowercase()
    val value = TimelineQuery.aliases[key]?.get(word) ?: word
    val choices = TimelineQuery.values.getValue(key)
    if (choices.isNotEmpty() && value !in choices) {
        if (choices.any { it.startsWith(value) }) fail(QueryProblem.INCOMPLETE)
        fail(QueryProblem.INVALID_VALUE)
    }

    fun check(test: (TimelineRecord) -> Boolean) = Condition(key == "is", key == "id") { record, _, _ ->
        record != null && test(record)
    }
    return when (key) {
        "is" -> check { it.kind.equals(value, true) }
        "type" -> check { it.type.equals(value, true) }
        "state" -> check { it.state.equals(value, true) }
        "from" -> check { it.from.equals(value, true) }
        "evt" -> check { it.evt.equals(value, true) }
        "id" -> {
            val id = positive(value) ?: fail(QueryProblem.INVALID_VALUE)
            check { it.id == id }
        }
        "turn", "generation", "attempt" -> {
            val first = positive(value.substringBefore("..")) ?: fail(QueryProblem.INVALID_RANGE)
            val last = positive(value.substringAfter("..")) ?: fail(QueryProblem.INVALID_RANGE)
            if (first > last) fail(QueryProblem.INVALID_RANGE)
            val range = first..last
            when (key) {
                "turn" -> check { it.turn != null && it.turn in range }
                "generation" -> check { it.generation != null && it.generation in range }
                else -> check { it.attempt != null && it.attempt in range }
            }
        }
        "code" -> {
            val code = value.takeIf { it.length == 3 && decimal.matches(it) }?.toIntOrNull()
                ?.takeIf { it in 100..599 } ?: fail(QueryProblem.INVALID_VALUE)
            check { it.code == code }
        }
        "exit" -> {
            val exit = value.takeIf(signed::matches)?.toIntOrNull() ?: fail(QueryProblem.INVALID_VALUE)
            check { it.exit == exit }
        }
        "error" -> {
            if (!errorCode.matches(value)) fail(QueryProblem.INVALID_VALUE)
            check { it.error.equals(value, true) }
        }
        "after", "before", "date" -> {
            val range = timeFilter(key, raw, zone)
            check { it.timeMs != null && range(Instant.ofEpochMilli(it.timeMs)) }
        }
        else -> fail(QueryProblem.UNKNOWN_KEY)
    }
}

private fun positive(raw: String): Long? = raw.takeIf(decimal::matches)?.toLongOrNull()?.takeIf { it > 0 }

// Day boundaries are computed once in the display time zone, including short and long DST days.
private fun timeFilter(key: String, raw: String, zone: ZoneId): (Instant) -> Boolean {
    fun bound(value: String, last: Boolean): Instant = try {
        if (value.length != 10) OffsetDateTime.parse(value).toInstant() else {
            val date = LocalDate.parse(value)
            if (last) date.plusDays(1).atStartOfDay(zone).toInstant().minusNanos(1)
            else date.atStartOfDay(zone).toInstant()
        }
    } catch (_: DateTimeException) {
        throw QueryFailure(QueryProblem.INVALID_DATE, key)
    }

    when (key) {
        "before" -> {
            val end = bound(raw, last = false)
            return { it < end }
        }
        "after" -> {
            val start = bound(raw, last = true)
            return { it > start }
        }
        else -> {
            if (".." !in raw && raw.length != 10) throw QueryFailure(QueryProblem.INVALID_DATE, key)
            val start = bound(raw.substringBefore(".."), last = false)
            val end = bound(raw.substringAfter(".."), last = true)
            if (start > end) throw QueryFailure(QueryProblem.INVALID_RANGE, key)
            return { it >= start && it <= end }
        }
    }
}
