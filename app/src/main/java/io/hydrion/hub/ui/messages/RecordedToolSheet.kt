package io.hydrion.hub.ui.messages

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import io.hydrion.hub.R
import io.hydrion.hub.model.ReplyToolCall
import io.hydrion.hub.ui.VerticalDisclosure
import io.hydrion.hub.ui.theme.HubShapes
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

@Composable
internal fun ShellExitLabel(code: Int) {
    val dark = LocalMessageStyle.current.tone == MessageTone.Dark
    val tint = if (code != 0) MaterialTheme.colorScheme.error else if (dark) Color(0xFF73C878) else Color(0xFF23652D)
    Text(stringResource(R.string.turn_shell_exit, code.toString()), style = MaterialTheme.typography.labelSmall, color = tint)
}

@Composable
internal fun RecordedToolSheet(name: String, status: String, position: String?, call: ReplyToolCall, chatCommand: Boolean, close: () -> Unit) {
    val display = remember(chatCommand, call) { if (chatCommand) call.displayCopy() else call }
    val detail = remember(chatCommand, display.name, display.arguments, display.result) { display.recordedDetail(chatCommand) }
    if (chatCommand && detail is RecordedToolDetail.Shell) {
        CommandRecordSheet(detail, display, status, position, close)
        return
    }
    var showRecord by rememberSaveable(name, call.slot) { mutableStateOf(false) }
    val insets = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp)
    TurnActionSheet(close) {
        if (detail == null) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(insets),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                RecordHeader(name, null, close)
                SelectionContainer {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        RecordField(stringResource(R.string.turn_tool_status), status)
                        RawRecord(display)
                        position?.let { RecordField(stringResource(R.string.turn_tool_offset_label), it) }
                    }
                }
            }
        } else LazyColumn(Modifier.fillMaxWidth(), contentPadding = insets, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            when (detail) {
                is RecordedToolDetail.Shell -> {
                    item { RecordHeader(stringResource(R.string.turn_shell_name), detail.exit, close) }
                    detail.command?.let { command -> item {
                        SelectionContainer { CodeBlock(MarkdownBlock.Code("bash", command), "", chat = true, code = bashText(command)) }
                    } }
                    detail.directory?.let { item { RecordField(stringResource(R.string.turn_shell_directory), it) } }
                    detail.stdout?.takeIf { it.isNotEmpty() }?.let { item { SelectionContainer { CodeBlock(MarkdownBlock.Code("stdout", it), "", chat = true) } } }
                    detail.stderr?.takeIf { it.isNotEmpty() }?.let { item {
                        SelectionContainer { CodeBlock(MarkdownBlock.Code("stderr", it), "", chat = true, labelColor = MaterialTheme.colorScheme.error) }
                    } }
                }
                is RecordedToolDetail.Search -> {
                    item { RecordHeader(stringResource(R.string.chat_tools_web), null, close) }
                    if (detail.queries.isNotEmpty()) item {
                        SelectionContainer { RecordField(stringResource(R.string.turn_search_query), detail.queries.joinToString("\n")) }
                    }
                    if (detail.parameters.isNotEmpty()) item {
                        Text(detail.parameters.entries.joinToString("  ·  ") { (key, value) -> "$key: $value" },
                            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    detail.summary?.let { summary -> item {
                        Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.primaryContainer) {
                            SelectionContainer {
                                Box(Modifier.fillMaxWidth().padding(12.dp)) { RecordField(stringResource(R.string.turn_search_summary), summary) }
                            }
                        }
                    } }
                    if (detail.sources.isNotEmpty()) {
                        item { Text(stringResource(R.string.turn_search_sources), style = MaterialTheme.typography.titleSmall) }
                        items(detail.sources) { source -> SourceRow(source) }
                    } else if (detail.recordedEmpty) item { Text(stringResource(R.string.turn_search_no_sources)) }
                }
            }
            item { RecordField(stringResource(R.string.turn_tool_status), status) }
            position?.let { item { RecordField(stringResource(R.string.turn_tool_offset_label), it) } }
            item { RawRecordSection(display, showRecord, 8.dp) { showRecord = !showRecord } }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CommandRecordSheet(record: RecordedToolDetail.Shell, display: ReplyToolCall, status: String,
    position: String?, close: () -> Unit) {
    val sheet = rememberBottomSheetState(initialValue = SheetValue.Hidden)
    val scope = rememberCoroutineScope()
    var showStderr by rememberSaveable(display.name, display.slot) { mutableStateOf(false) }
    var showRecord by rememberSaveable(display.name, display.slot) { mutableStateOf(false) }
    val handleHeight = 30.dp
    ModalBottomSheet(onDismissRequest = close, sheetState = sheet, modifier = Modifier.testTag("turn-action-sheet"),
        shape = HubShapes.Sheet, containerColor = MaterialTheme.colorScheme.surface,
        dragHandle = {
            Box(Modifier.height(handleHeight).width(48.dp).testTag("command-sheet-handle"), contentAlignment = Alignment.Center) {
                Spacer(Modifier.size(32.dp, 4.dp)
                    .background(MaterialTheme.colorScheme.onSurface.copy(alpha = .12f), CircleShape))
            }
        }) {
        // Bound the content, leaving the platform sheet its full window for drag anchors and insets.
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val limit = ((maxHeight + handleHeight) * .9f - handleHeight).coerceAtLeast(0.dp)
            val density = LocalDensity.current
            var largestHeight by remember(constraints.maxWidth, constraints.maxHeight, density) { mutableIntStateOf(0) }
            // When a shorter output tab is selected, keep the already measured upper drag anchor.
            val minimum = with(density) { largestHeight.toDp() }.coerceAtMost(limit)
            Column(Modifier.fillMaxWidth().heightIn(min = minimum, max = limit)
                .onSizeChanged { if (it.height > largestHeight) largestHeight = it.height }) {
                RecordHeader(stringResource(R.string.turn_shell_detail_title), record.exit,
                    close = { scope.launch {
                        sheet.hide()
                        if (!sheet.isVisible) close()
                    } },
                    modifier = Modifier.fillMaxWidth().testTag("command-sheet-header").padding(start = 20.dp, end = 12.dp),
                    maxLines = 1)
                LazyColumn(Modifier.weight(1f, fill = false).fillMaxWidth().testTag("command-sheet-list"),
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 20.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    item { CommandInput(record, display.arguments) }
                    item { CommandOutput(record, showStderr) { showStderr = it } }
                    item { RecordField(stringResource(R.string.turn_tool_status), status) }
                    position?.let { item { RecordField(stringResource(R.string.turn_tool_offset_label), it) } }
                    item { RawRecordSection(display, showRecord, 12.dp) { showRecord = !showRecord } }
                }
            }
        }
    }
}

@Composable
private fun RawRecordSection(display: ReplyToolCall, expanded: Boolean, gap: Dp, toggle: () -> Unit) {
    Column {
        TextButton(onClick = toggle) {
            Text(stringResource(if (expanded) R.string.turn_hide_record else R.string.turn_show_record))
        }
        VerticalDisclosure(expanded) {
            SelectionContainer {
                Column(Modifier.padding(top = gap), verticalArrangement = Arrangement.spacedBy(12.dp)) { RawRecord(display) }
            }
        }
    }
}

@Composable
private fun RecordHeader(title: String, exit: Int?, close: () -> Unit, modifier: Modifier = Modifier, maxLines: Int = Int.MAX_VALUE) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        SelectionContainer(Modifier.weight(1f)) {
            Text(title, Modifier.semantics { heading() }, fontSize = 15.sp, lineHeight = 18.sp,
                letterSpacing = 0.sp, fontWeight = LocalChatStrongWeight.current ?: FontWeight.Medium,
                maxLines = maxLines, overflow = if (maxLines == 1) TextOverflow.Ellipsis else TextOverflow.Clip)
        }
        exit?.let { ShellExitLabel(it) }
        IconButton(onClick = close) { Icon(Icons.Outlined.Close, stringResource(R.string.turn_close_details)) }
    }
}

@Composable
private fun RecordField(label: String, value: String) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, fontSize = 12.sp, lineHeight = 1.43.em, letterSpacing = 0.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, fontSize = 12.sp, lineHeight = 1.43.em, letterSpacing = 0.sp)
    }
}

@Composable
private fun RawRecord(call: ReplyToolCall) {
    call.arguments?.let { RecordField(stringResource(R.string.turn_tool_arguments), it) }
    call.result?.let { RecordField(stringResource(R.string.turn_tool_result), it) }
}

@Composable
private fun SourceRow(source: RecordedSource) {
    Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainer) {
        SelectionContainer {
            Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                source.title?.let { Text(it, style = MaterialTheme.typography.titleSmall) }
                source.url?.let { address ->
                    val primary = MaterialTheme.colorScheme.primary
                    val text = remember(address, primary) {
                        // As in the search providers, only bounded HTTP(S) addresses without user info become links.
                        val url = address.takeIf { it.length <= 2048 }?.toHttpUrlOrNull()
                        buildAnnotatedString {
                            if (url != null && url.username.isEmpty() && url.password.isEmpty()) appendChatLink(address, url.toString(), primary)
                            else append(address)
                        }
                    }
                    Text(text, style = MaterialTheme.typography.bodySmall)
                }
                source.snippet?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                source.date?.let { Text(it, style = MaterialTheme.typography.labelSmall) }
                source.score?.let { Text(stringResource(R.string.turn_search_score, it.toString()), style = MaterialTheme.typography.labelSmall) }
            }
        }
    }
}

// Style literal text in the recorded command. The code block selects and copies the original string.
private val bashTokens = Regex("""(?m)(?:^|(?<=[;&|]))[ \t]*([\w./-]+)|(?<!\S)(#[^\r\n]*)|('[^']*+'|"(?:[^"\\]++|\\.)*+")|(\$(?:[A-Za-z_]\w*|\{[A-Za-z_]\w*\}))""")

@Composable
internal fun bashText(command: String): AnnotatedString {
    val colors = MaterialTheme.colorScheme
    return remember(command, colors) {
        buildAnnotatedString {
            append(command)
            for (match in bashTokens.findAll(command)) {
                val color = when {
                    match.groups[1] != null -> colors.primary
                    match.groups[2] != null -> colors.onSurfaceVariant
                    match.groups[3] != null -> colors.tertiary
                    else -> colors.secondary
                }
                addStyle(SpanStyle(color = color), match.range.first, match.range.last + 1)
            }
        }
    }
}
