package io.hydrion.hub.ui.composer

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.PopupProperties
import io.hydrion.hub.R
import io.hydrion.hub.timeline.query.QueryProblem
import io.hydrion.hub.timeline.query.TimelineQuery
import io.hydrion.hub.ui.ThreadPageSearch

internal data class FilterCompletion(val start: Int, val end: Int, val key: String, val value: String) {
    /** Replace just the word at the caret, leaving quotes, negation and surrounding operators intact. */
    fun apply(input: TextFieldValue): TextFieldValue {
        val before = input.text.substring(0, start)
        val after = input.text.substring(end)
        // A trailing hyphen can be part of a search term. Only a standalone
        // exclusion operator should touch the next field.
        val negates = before.endsWith('-') && (before.length == 1 ||
            before[before.lastIndex - 1].let { it.isWhitespace() || it == '(' || it == ')' })
        val gap = if (before.isEmpty() || before.last().isWhitespace() || before.last() == '(' || negates) "" else " "
        val separator = if (value.isNotEmpty() && (after.isEmpty() || after.first() != ')')) " " else ""
        val prefix = before + gap + key + ":" + value + separator
        return TextFieldValue(prefix + if (separator.isEmpty()) after else after.trimStart(), TextRange(prefix.length))
    }
}

private val availableFields = linkedMapOf(
    "from" to R.string.timeline_filter_from, "is" to R.string.timeline_filter_object,
    "type" to R.string.timeline_filter_type, "state" to R.string.timeline_filter_state,
    "turn" to R.string.timeline_filter_turn, "generation" to R.string.timeline_filter_generation,
    "evt" to R.string.timeline_filter_boundary, "id" to R.string.timeline_filter_id,
    "attempt" to R.string.timeline_filter_attempt,
    "exit" to R.string.timeline_filter_exit, "after" to R.string.timeline_filter_after,
    "before" to R.string.timeline_filter_before, "date" to R.string.timeline_filter_date,
    "keyword" to R.string.timeline_filter_text, "sort" to R.string.timeline_filter_sort,
)

// These are valid query spellings but the chat store has no associated structured
// fact. Avoid advertising functions that can never produce a match in this reader.
private val unavailableValues = mapOf(
    "from" to setOf("developer"), "state" to setOf("unsent"),
    "type" to setOf("message_edit", "injection", "error"),
)

private const val MaxCompletionLength = 2048

/** Manual insertion always appends. Automatic suggestions may replace one unquoted value. */
internal fun timelineCompletions(input: TextFieldValue, manual: Boolean): List<FilterCompletion> {
    val text = input.text
    val pos = input.selection.min
    if (text.length > MaxCompletionLength) return emptyList()
    if (manual) return availableFields.keys.map { FilterCompletion(text.length, text.length, it, "") }
    if (!input.selection.collapsed) return emptyList()
    var start = 0
    var quoted = false
    var escaped = false
    for (i in 0 until pos) {
        val c = text[i]
        when {
            escaped -> escaped = false
            c == '\\' -> escaped = true
            c == '"' -> quoted = !quoted
            !quoted && (c.isWhitespace() || c in "()") -> start = i + 1
        }
    }
    if (quoted) return emptyList()
    if (text.getOrNull(start) == '-') start++
    if (start <= pos) {
        val token = text.substring(start, pos).lowercase()
        val field = token.substringBefore(':')
        val key = TimelineQuery.keyAliases[field] ?: field
        if (':' in token && key in availableFields) {
            val part = token.substringAfter(':')
            val aliases = TimelineQuery.aliases[key].orEmpty()
            var end = pos
            while (end < text.length && !text[end].isWhitespace() && text[end] !in "()") end++
            if ('"' in text.substring(start, end)) return emptyList()
            val values = TimelineQuery.values[key].orEmpty() - unavailableValues[key].orEmpty()
            if (part in values || part in aliases) return emptyList()
            return values.filter { v ->
                v.startsWith(part) || aliases.any { (abbr, canonical) -> v == canonical && abbr.startsWith(part) }
            }.map { FilterCompletion(start, end, key, it) }
        }
    }
    return emptyList()
}

private enum class FilterMenu { Automatic, Manual, Outside, Closed }

@Composable
internal fun TimelineFilterButton(search: ThreadPageSearch, enabled: Boolean, focus: () -> Unit) {
    val input = search.input
    var menu by remember(search, enabled, input) { mutableStateOf(FilterMenu.Automatic) }
    val manual = menu == FilterMenu.Manual
    val suggestions = remember(input, manual) { timelineCompletions(input, manual) }
    val open = enabled && suggestions.isNotEmpty() && (manual || menu == FilterMenu.Automatic && search.focused)
    val dismiss = { menu = FilterMenu.Closed }
    val colors = MaterialTheme.colorScheme
    BackHandler(enabled = open, onBack = dismiss)
    // Android can dispatch OUTSIDE to a non-focusable popup before the same DOWN
    // reaches its anchor. Close immediately, but keep that press owned until the
    // next input frame, independently of the popup's exit animation.
    if (menu == FilterMenu.Outside) LaunchedEffect(search, input) {
        withFrameNanos { }
        if (menu == FilterMenu.Outside) dismiss()
    }
    val closePress = if (open || menu == FilterMenu.Outside) Modifier.pointerInput(search, input) {
        awaitEachGesture {
            awaitFirstDown(pass = PointerEventPass.Initial).consume()
            dismiss()
        }
    } else Modifier
    Box {
        TimelineControlButton(onClick = { if (open) dismiss() else { menu = FilterMenu.Manual; focus() } },
            enabled = enabled, highlighted = open, available = input.text.length <= MaxCompletionLength,
            modifier = Modifier.testTag("timeline-filter").then(closePress)) {
            Icon(Icons.Outlined.Tune, stringResource(R.string.timeline_filter), Modifier.size(21.dp))
        }
        DropdownMenu(expanded = open, onDismissRequest = { if (open) menu = FilterMenu.Outside }, modifier = Modifier.width(258.dp)
            .heightIn(max = 256.dp).testTag("timeline-suggestions"),
            properties = PopupProperties(focusable = false), shape = MaterialTheme.shapes.large,
            containerColor = colors.surfaceContainerHighest) {
            for (option in suggestions) {
                val field = option.value.isEmpty()
                val alias = if (field) {
                    val name = stringResource(availableFields.getValue(option.key))
                    val short = TimelineQuery.keyAliases.entries.find { it.value == option.key }?.key
                    if (short == null) name else "$name · $short"
                } else TimelineQuery.aliases[option.key]?.entries?.find { it.value == option.value }?.key
                val title = if (field) option.key + ":" else option.value
                DropdownMenuItem(text = { Text(title, style = MaterialTheme.typography.labelLarge) },
                    modifier = Modifier.testTag("timeline-complete:" + option.key + ":" + option.value),
                    trailingIcon = alias?.let { { Text(it, style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant) } },
                    onClick = {
                        dismiss()
                        search.edit(option.apply(input))
                        focus()
                    })
            }
        }
    }
}

// Keep the query syntax, including ASCII separators, identical across app languages.
private const val EXAMPLE_DAY = "2026-11-18"
private const val EXAMPLE_RANGE = "$EXAMPLE_DAY..2026-11-20"

@Composable
internal fun TimelineQueryFeedback(search: ThreadPageSearch) {
    val warning = when (search.problem) {
        QueryProblem.INCOMPLETE -> R.string.timeline_filter_incomplete
        QueryProblem.SYNTAX -> R.string.timeline_filter_syntax
        QueryProblem.UNKNOWN_KEY -> R.string.timeline_filter_unknown
        QueryProblem.INVALID_VALUE -> R.string.timeline_filter_value
        QueryProblem.INVALID_RANGE -> if (search.query?.invalidField == "date") R.string.timeline_filter_day_range
            else R.string.timeline_filter_range
        QueryProblem.INVALID_DATE -> if (search.query?.invalidField == "date") R.string.timeline_filter_date_format
            else R.string.timeline_filter_date_error
        QueryProblem.SCOPE -> R.string.timeline_filter_scope
        QueryProblem.SORT -> R.string.timeline_filter_order
        QueryProblem.LIMIT -> R.string.timeline_filter_limit
        null -> null
    }
    val fields = search.query?.fields.orEmpty()
    val advice = when {
        search.checking || search.matches.isNotEmpty() -> null
        "code" in fields || "error" in fields -> R.string.timeline_filter_no_transport
        search.query?.options?.any { (key, value) ->
            value in unavailableValues[key].orEmpty()
        } == true -> R.string.timeline_filter_no_metadata
        else -> null
    }
    val message = when (warning) {
        R.string.timeline_filter_day_range -> stringResource(R.string.timeline_filter_day_range, EXAMPLE_RANGE)
        R.string.timeline_filter_date_format -> stringResource(R.string.timeline_filter_date_format, EXAMPLE_DAY, EXAMPLE_RANGE)
        null -> search.issue ?: advice?.let { stringResource(it) } ?: return
        else -> stringResource(warning)
    }
    Text(message, style = MaterialTheme.typography.bodySmall, modifier = Modifier
        .testTag("timeline-query-problem").padding(top = 4.dp), maxLines = 3,
        color = if (warning == null && search.issue == null) MaterialTheme.colorScheme.onSurfaceVariant
        else MaterialTheme.colorScheme.error)
}
