package io.hydrion.hub.timeline.search

import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.Locale

internal enum class KeywordField(val key: String) { TEXT("text"), TOOL_NAME("tool_name") }
internal enum class RangeKind { ORDINAL, DATE }

internal enum class Filter(val key: String, val values: List<String> = emptyList(),
    val aliases: Map<String, String> = emptyMap(), val rangeKind: RangeKind? = null) {
    OBJECT("is", listOf("turn", "generation", "attempt", "event", "item"),
        mapOf("evt" to "event", "gen" to "generation")),
    TYPE("type", listOf("text", "reasoning", "function_call", "function_call_output", "input", "steer",
        "edit", "compaction", "injection", "error"), mapOf("fc" to "function_call", "fco" to "function_call_output")),
    FROM("from", listOf("user", "assistant", "developer", "system", "tool"),
        mapOf("asst" to "assistant", "dev" to "developer", "sys" to "system")),
    STATE("state", listOf("pending", "running", "completed", "succeeded", "failed", "cancelled",
        "interrupted", "unknown", "submitted", "accepted", "applied")),
    PHASE("phase", listOf("begin", "end")),
    IN("in", KeywordField.entries.map { it.key }),
    HAS("has", recordedFieldChecks.keys.toList()), NO("no", recordedFieldChecks.keys.toList()),
    KEYWORD("keyword"), ID("id"), TURN("turn", rangeKind = RangeKind.ORDINAL),
    GENERATION("generation", rangeKind = RangeKind.ORDINAL), ATTEMPT("attempt", rangeKind = RangeKind.ORDINAL),
    CODE("code"), EXIT("exit"), ERROR("error"), BEFORE("before"), AFTER("after"),
    DATE("date", rangeKind = RangeKind.DATE), THREAD("thread"),
    SORT("sort", listOf("time-asc", "time-desc"));

    fun canonical(value: String): String {
        val word = value.lowercase(Locale.ROOT)
        return aliases[word] ?: word
    }

    companion object {
        fun named(name: String): Filter? = if (name.equals("gen", true)) GENERATION else entries.find { it.key.equals(name, true) }
    }
}

internal enum class QueryIssue { INCOMPLETE, SYNTAX, FILTER, VALUE, FIELD, SORT, LIMIT, SCOPE }
internal enum class TimeOrder { ASC, DESC }

internal sealed interface TimeBound {
    data class Day(val date: LocalDate) : TimeBound
    data class Moment(val instant: Instant) : TimeBound

    fun compareObservation(time: Instant, zone: ZoneId): Int = when (this) {
        is Day -> time.atZone(zone).toLocalDate().compareTo(date)
        is Moment -> time.compareTo(instant)
    }

    fun isAfter(end: TimeBound, zone: ZoneId): Boolean = when (this) {
        is Moment -> end.compareObservation(instant, zone) > 0
        is Day -> when (end) {
            is Day -> date > end.date
            is Moment -> compareObservation(end.instant, zone) < 0
        }
    }

    companion object {
        fun parse(raw: String): TimeBound? = try {
            if (raw.length == 10) Day(LocalDate.parse(raw)) else Moment(OffsetDateTime.parse(raw).toInstant())
        } catch (_: DateTimeException) { null }
    }
}

internal sealed interface Expression {
    data class Test(val filter: Filter, val value: String, val number: Long? = null,
        val ordinals: LongRange = LongRange.EMPTY, val timeBound: TimeBound? = null, val through: TimeBound? = null) : Expression
    data class Exclude(val term: Test) : Expression
    data class All(val terms: List<Expression>) : Expression
    data class AnyOf(val terms: List<Expression>) : Expression
    data class InField(val field: KeywordField, val expression: Expression) : Expression
}

// A qualifier must bind a keyword on every alternative. Inner field scopes bind their own words.
private fun Expression.requiresUnboundKeyword(): Boolean = when (this) {
    is Expression.Test -> filter == Filter.KEYWORD
    is Expression.Exclude -> term.filter == Filter.KEYWORD
    is Expression.All -> terms.any { it.requiresUnboundKeyword() }
    is Expression.AnyOf -> terms.all { it.requiresUnboundKeyword() }
    is Expression.InField -> false
}
internal data class TimelineQuery(val expression: Expression, val order: TimeOrder?, val zone: ZoneId)
internal sealed interface ParsedQuery {
    data class Valid(val query: TimelineQuery) : ParsedQuery
    data class Invalid(val issue: QueryIssue, val position: Int) : ParsedQuery
}

private class QueryFailure(val issue: QueryIssue, val position: Int) : RuntimeException()
private enum class Symbol { TERM, OPEN, CLOSE, MINUS, AND, OR }
private data class Lexeme(val symbol: Symbol, val start: Int, val name: String? = null, val value: String = "",
    val quotedValue: Boolean = false)
internal const val maxQueryLength = 2048
private val identifier = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
internal fun isTimelineThreadId(value: String) = identifier.matches(value)
private val ordinal = Regex("[0-9]+")
internal fun positiveOrdinal(raw: String): Long? = raw.takeIf(ordinal::matches)?.toLongOrNull()?.takeIf { it > 0 }
private val signedInteger = Regex("-?[0-9]+")
private val legacyTurn = Regex("""(?:#([1-9][0-9]*)|Turn\s+([1-9][0-9]*)|第\s*([1-9][0-9]*)\s*轮)""", RegexOption.IGNORE_CASE)

private class Lexer(private val input: String) {
    private var at = 0
    private fun fail(issue: QueryIssue): Nothing = throw QueryFailure(issue, at)
    private fun boundary(c: Char) = c.isWhitespace() || c == '(' || c == ')'

    private fun quoted(): String {
        at++
        val text = StringBuilder()
        while (at < input.length) {
            val c = input[at++]
            if (c == '"') {
                if (at < input.length && !boundary(input[at])) fail(QueryIssue.SYNTAX)
                if (text.isBlank()) fail(QueryIssue.VALUE)
                return text.toString()
            }
            if (c == '\\') {
                if (at == input.length) fail(QueryIssue.INCOMPLETE)
                val escaped = input[at++]
                if (escaped != '\\' && escaped != '"') throw QueryFailure(QueryIssue.SYNTAX, at - 1)
                text.append(escaped)
            } else text.append(c)
        }
        fail(QueryIssue.INCOMPLETE)
    }

    private fun term(): Lexeme {
        val start = at
        if (input[at] == '"') return Lexeme(Symbol.TERM, start, value = quoted())
        while (at < input.length && !boundary(input[at]) && input[at] !in ":\"") at++
        val word = input.substring(start, at)
        if (word.isEmpty()) fail(QueryIssue.SYNTAX)
        if (at < input.length && input[at] == ':') {
            at++
            if (at == input.length || boundary(input[at])) fail(QueryIssue.INCOMPLETE)
            if (input[at] == '"') return Lexeme(Symbol.TERM, start, word, quoted(), quotedValue = true)
            val valueStart = at
            while (at < input.length && !boundary(input[at]) && input[at] != '"') at++
            if (at < input.length && input[at] == '"') fail(QueryIssue.SYNTAX)
            return Lexeme(Symbol.TERM, start, word, input.substring(valueStart, at))
        }
        if (at < input.length && input[at] == '"') fail(QueryIssue.SYNTAX)
        return when {
            word.equals("AND", true) -> Lexeme(Symbol.AND, start)
            word.equals("OR", true) -> Lexeme(Symbol.OR, start)
            else -> Lexeme(Symbol.TERM, start, value = word)
        }
    }

    fun tokens(): List<Lexeme> = buildList {
        while (at < input.length) {
            if (input[at].isWhitespace()) { at++; continue }
            if (size == 128) fail(QueryIssue.LIMIT)
            val symbol = when (input[at]) {
                '(' -> Symbol.OPEN
                ')' -> Symbol.CLOSE
                '-' -> Symbol.MINUS
                else -> null
            }
            if (symbol == null) add(term()) else { add(Lexeme(symbol, at)); at++ }
        }
    }
}

private fun rangeTest(token: Lexeme, key: Filter, kind: RangeKind, zone: ZoneId): Expression.Test {
    val raw = token.value
    val separator = raw.indexOf("..")
    val lower = if (separator < 0) raw else raw.substring(0, separator)
    val upperStart = if (separator < 0) raw.length else separator + 2
    fun fail(offset: Int, issue: QueryIssue = QueryIssue.VALUE): Nothing {
        val valueStart = token.start + token.name!!.length + 1 + (if (token.quotedValue) 1 else 0)
        throw QueryFailure(issue, valueStart + offset)
    }
    fun upper(): String {
        if (upperStart == raw.length) fail(upperStart, QueryIssue.INCOMPLETE)
        return raw.substring(upperStart)
    }
    return when (kind) {
        RangeKind.ORDINAL -> {
            val first = positiveOrdinal(lower) ?: fail(0)
            val last = if (separator < 0) first else positiveOrdinal(upper()) ?: fail(upperStart)
            if (last < first) fail(upperStart)
            Expression.Test(key, raw, ordinals = first..last)
        }
        RangeKind.DATE -> {
            val first = TimeBound.parse(lower) ?: fail(0)
            val last = TimeBound.parse(upper()) ?: fail(upperStart)
            try {
                if (first.isAfter(last, zone)) fail(upperStart)
            } catch (_: DateTimeException) { fail(upperStart) }
            Expression.Test(key, raw, timeBound = first, through = last)
        }
    }
}

private fun test(token: Lexeme, zone: ZoneId): Expression.Test {
    fun fail(issue: QueryIssue): Nothing {
        val offset = if (issue == QueryIssue.FILTER || token.name == null) 0 else token.name.length + 1
        throw QueryFailure(issue, token.start + offset)
    }
    val key = token.name?.let { Filter.named(it) ?: fail(QueryIssue.FILTER) } ?: Filter.KEYWORD
    key.rangeKind?.let { return rangeTest(token, key, it, zone) }
    val value = if (key == Filter.KEYWORD) token.value else key.canonical(token.value)
    if (key.values.isNotEmpty() && value !in key.values) {
        if (key.values.any { it.startsWith(value) }) fail(QueryIssue.INCOMPLETE)
        fail(QueryIssue.VALUE)
    }
    val number = when (key) {
        Filter.ID -> positiveOrdinal(value) ?: fail(QueryIssue.VALUE)
        Filter.CODE -> value.takeIf { it.length == 3 && ordinal.matches(it) }?.toLongOrNull()
            ?.takeIf { it in 100..599 } ?: fail(QueryIssue.VALUE)
        Filter.EXIT -> value.takeIf(signedInteger::matches)?.toIntOrNull()?.toLong() ?: fail(QueryIssue.VALUE)
        else -> null
    }
    if (key == Filter.THREAD && value != "all" && !isTimelineThreadId(value)) fail(QueryIssue.VALUE)
    if (key == Filter.BEFORE || key == Filter.AFTER) {
        return Expression.Test(key, value, timeBound = TimeBound.parse(token.value) ?: fail(QueryIssue.VALUE))
    }
    return Expression.Test(key, value, number)
}

private class Parser(private val words: List<Lexeme>, private val end: Int, private val zone: ZoneId) {
    private var at = 0
    private val next get() = words.getOrNull(at)?.symbol
    private fun fail(issue: QueryIssue): Nothing = throw QueryFailure(issue, words.getOrNull(at)?.start ?: end)

    fun expression(): Expression {
        if (words.isEmpty()) return Expression.All(emptyList())
        val expression = alternatives(0)
        if (at != words.size) fail(QueryIssue.SYNTAX)
        return expression
    }

    private fun alternatives(depth: Int): Expression {
        var field: KeywordField? = null
        var fieldPosition = 0

        fun conjunction(): Expression {
            val terms = mutableListOf<Expression>()
            while (true) {
                val word = words.getOrNull(at)
                if (word != null && word.name.equals(Filter.IN.key, ignoreCase = true)) {
                    if (field != null) throw QueryFailure(QueryIssue.FIELD, word.start)
                    val value = test(word, zone).value
                    field = KeywordField.entries.first { it.key == value }
                    fieldPosition = word.start
                    at++
                } else terms += operand(depth)
                if (next == null || next == Symbol.CLOSE || next == Symbol.OR) break
                if (next == Symbol.AND) at++
            }
            if (terms.isEmpty()) throw QueryFailure(QueryIssue.FIELD, fieldPosition)
            return if (terms.size == 1) terms.first() else Expression.All(terms)
        }

        val terms = mutableListOf(conjunction())
        while (next == Symbol.OR) { at++; terms += conjunction() }
        val expression = if (terms.size == 1) terms.first() else Expression.AnyOf(terms)
        val selected = field ?: return expression
        if (!expression.requiresUnboundKeyword()) throw QueryFailure(QueryIssue.FIELD, fieldPosition)
        return Expression.InField(selected, expression)
    }

    private fun operand(depth: Int): Expression {
        return when (next) {
            null -> fail(QueryIssue.INCOMPLETE)
            Symbol.TERM -> test(words[at++], zone)
            Symbol.MINUS -> {
                at++
                if (next == null) fail(QueryIssue.INCOMPLETE)
                if (next != Symbol.TERM) fail(QueryIssue.SYNTAX)
                if (words[at].name.equals(Filter.IN.key, ignoreCase = true)) fail(QueryIssue.FIELD)
                Expression.Exclude(test(words[at++], zone))
            }
            Symbol.OPEN -> {
                if (depth >= 12) fail(QueryIssue.LIMIT)
                at++
                val inner = alternatives(depth + 1)
                if (next == null) fail(QueryIssue.INCOMPLETE)
                if (next != Symbol.CLOSE) fail(QueryIssue.SYNTAX)
                at++
                inner
            }
            else -> fail(QueryIssue.SYNTAX)
        }
    }
}

internal fun parseTimelineQuery(raw: String, zone: ZoneId): ParsedQuery {
    if (raw.length > maxQueryLength) return ParsedQuery.Invalid(QueryIssue.LIMIT, maxQueryLength)
    // Preserve the existing explicit card shortcuts. A number by itself is always content.
    val shortcut = legacyTurn.matchEntire(raw.trim())?.groups?.drop(1)?.filterNotNull()?.single()
    if (shortcut != null) {
        val number = shortcut.value.toLongOrNull() ?: return ParsedQuery.Invalid(QueryIssue.VALUE,
            raw.indexOfFirst { !it.isWhitespace() } + shortcut.range.first)
        return ParsedQuery.Valid(TimelineQuery(Expression.All(listOf(Expression.Test(Filter.OBJECT, "turn"),
            Expression.Test(Filter.ID, shortcut.value, number))), null, zone))
    }
    return try {
        val words = Lexer(raw).tokens()
        var order: TimeOrder? = null
        var depth = 0
        val expression = words.filterIndexed { index, word ->
            when (word.symbol) { Symbol.OPEN -> depth++; Symbol.CLOSE -> depth--; else -> Unit }
            if (!word.name.equals("sort", true)) return@filterIndexed true
            if (depth != 0 || order != null || words.getOrNull(index - 1)?.symbol in setOf(Symbol.MINUS, Symbol.OR, Symbol.AND) ||
                words.getOrNull(index + 1)?.symbol in setOf(Symbol.OR, Symbol.AND)) throw QueryFailure(QueryIssue.SORT, word.start)
            order = when (word.value.lowercase(Locale.ROOT)) {
                "time-asc" -> TimeOrder.ASC
                "time-desc" -> TimeOrder.DESC
                else -> throw QueryFailure(QueryIssue.SORT, word.start + "sort:".length)
            }
            false
        }
        ParsedQuery.Valid(TimelineQuery(Parser(expression, raw.length, zone).expression(), order, zone))
    } catch (failure: QueryFailure) { ParsedQuery.Invalid(failure.issue, failure.position) }
}
