package io.hydrion.hub.ui.messages

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.hydrion.hub.R
import io.hydrion.hub.model.ReplyToolCall
import io.hydrion.hub.model.ToolRecordText
import io.hydrion.hub.ui.theme.HubShapes

internal fun ReplyToolCall.displayCopy(): ReplyToolCall {
    val privacy = ToolRecordText()
    return copy(arguments = arguments?.let(privacy::arguments), result = result?.let(privacy::display))
}

private fun String.previewLines(lines: Int): String {
    val sample = lineSequence().take(lines + 1).toList()
    val text = sample.take(lines).joinToString("\n")
    // Even a single unbroken line can be the whole record. Keep that out of inline semantics too.
    val end = text.offsetByCodePoints(0, text.codePointCount(0, text.length).coerceAtMost(lines * 256))
    return if (end < text.length || sample.size > lines) text.substring(0, end) + "…" else text
}

/** Only the bounded display record is available here. Partial wire arguments are not display fields. */
internal class InlineToolRecord private constructor(val arguments: String?, val result: String?,
    val structured: RecordedToolDetail?) {
    companion object {
        fun from(call: ReplyToolCall): InlineToolRecord? {
            val safe = call.displayCopy()
            if (safe.arguments == null && safe.result == null) return null
            return InlineToolRecord(safe.arguments, safe.result, safe.recordedDetail(chatCommand = call.name in shellToolNames))
        }
    }
}

@Composable
internal fun InlineToolFields(record: InlineToolRecord, query: String, openRecord: () -> Unit) {
    SelectionContainer {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            when (val item = record.structured) {
                is RecordedToolDetail.Shell -> {
                    item.command?.let { InlineField(R.string.turn_tool_arguments, bashText(it.previewLines(3)),
                        monospace = true, openRecord = openRecord, maxLines = 3) }
                    item.directory?.let { InlineField(R.string.turn_shell_directory, highlighted(it.previewLines(1), query),
                        monospace = true, openRecord = openRecord, maxLines = 1) }
                    item.timeout?.let { (name, value) -> InlineField(null, highlighted(value.previewLines(1), query),
                        monospace = true, literalLabel = name, openRecord = openRecord, maxLines = 1) }
                    item.exit?.let { ShellExitLabel(it) }
                    val streams = listOfNotNull(item.stdout, item.stderr).filter(String::isNotEmpty)
                    val output = if (streams.isEmpty()) item.plainOutput else streams.joinToString("\n")
                    val label = when {
                        streams.size == 1 && !item.stdout.isNullOrEmpty() -> R.string.turn_shell_stdout
                        streams.size == 1 && !item.stderr.isNullOrEmpty() -> R.string.turn_shell_stderr
                        else -> R.string.turn_output
                    }
                    output?.takeIf { it.isNotEmpty() }?.let { InlineField(label, highlighted(it.previewLines(8), query),
                        monospace = true, openRecord = openRecord) }
                    if (item.command == null && item.directory == null && item.timeout == null && record.arguments != null)
                        InlineField(R.string.turn_tool_arguments, highlighted(record.arguments.previewLines(3), query),
                            monospace = true, openRecord = openRecord, maxLines = 3)
                }
                is RecordedToolDetail.Search -> {
                    if (item.queries.isNotEmpty()) InlineField(R.string.turn_search_query, highlighted(item.queries.joinToString("\n"), query))
                    if (item.parameters.isNotEmpty()) InlineField(R.string.turn_tool_arguments,
                        highlighted(item.parameters.entries.joinToString("\n") { "${it.key}: ${it.value}" }, query))
                    item.summary?.let { InlineField(R.string.turn_search_summary, highlighted(it, query), openRecord = openRecord) }
                    if (item.sources.isNotEmpty()) {
                        val sources = item.sources.take(8).joinToString("\n") { it.title ?: it.snippet ?: it.url.orEmpty() }
                        InlineField(R.string.turn_search_sources, highlighted(sources, query), openRecord = openRecord)
                    } else if (item.recordedEmpty) Text(stringResource(R.string.turn_search_no_sources),
                        style = MaterialTheme.typography.bodySmall)
                }
                null -> {
                    record.arguments?.let { InlineField(R.string.turn_tool_arguments, highlighted(it, query), monospace = true) }
                    record.result?.let { InlineField(R.string.turn_tool_result, highlighted(it, query), openRecord = openRecord) }
                }
            }
        }
    }
}

@Composable
private fun InlineField(label: Int?, value: AnnotatedString, monospace: Boolean = false,
    literalLabel: String? = null, openRecord: (() -> Unit)? = null, maxLines: Int = 8) {
    val colors = chatStepColors(LocalMessageStyle.current.tone == MessageTone.Dark)
    val caption = label?.let { stringResource(it) } ?: literalLabel.orEmpty()
    val action = if (openRecord == null) Modifier else Modifier.clickable(interactionSource = null, indication = StepIndication,
        role = Role.Button, onClickLabel = stringResource(R.string.turn_tool_details), onClick = openRecord)
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(caption, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
        if (monospace) {
            Box(action.background(Color(0xFF1B2023), HubShapes.Small)
                .semantics { stateDescription = caption }.padding(horizontal = 8.dp, vertical = 6.dp)) {
                Text(value, color = Color(0xFFDCE2E5), fontFamily = FontFamily.Monospace, fontSize = 11.sp,
                    lineHeight = 14.sp, maxLines = maxLines, overflow = TextOverflow.Ellipsis)
            }
        } else Text(value, Modifier.fillMaxWidth().then(action), style = MaterialTheme.typography.bodySmall,
            maxLines = 4, overflow = TextOverflow.Ellipsis)
    }
}
