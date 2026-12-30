package io.hydrion.hub.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.hydrion.hub.R
import io.hydrion.hub.model.*
import io.hydrion.hub.provider.ModelSettingsFrame
import io.hydrion.hub.ui.composer.PanelWindow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private fun TimelineTarget.isCurrent(vm: HubViewModel, chat: Conversation) =
    vm.workspaceLoad.value == WorkspaceLoad.Ready && matches(chat, vm.threadStore?.editorInstance(thread))

@Composable
internal fun TimelineContextPanel(vm: HubViewModel, chat: Conversation, close: () -> Unit) {
    var selected by remember { mutableStateOf<TimelineTarget?>(null) }
    var undo by remember { mutableStateOf<TimelineUndo?>(null) }
    var stale by remember { mutableStateOf(false) }
    val target = selected
    fun back() {
        if (target != null) selected = null else close()
    }
    fun invalidate() {
        selected = null
        stale = true
    }
    PanelWindow(::back) {
        ModelSettingsFrame(stringResource(R.string.timeline_edit_context), ::back) {
            val selectionChanged = target?.selectionChanged?.collectAsStateWithLifecycle()?.value == true
            if (stale || selectionChanged || (target != null && !target.isCurrent(vm, chat))) {
                // Keep a discarded proposal closed even if the user switches back.
                if (target != null) SideEffect { invalidate() }
                Text(stringResource(R.string.timeline_edit_changed), Modifier.padding(16.dp),
                    color = MaterialTheme.colorScheme.error)
                return@ModelSettingsFrame
            }
            if (target != null) {
                TimelineReplacement(vm, chat, target, ::invalidate) { range, summary ->
                    undo = vm.applyTimelineEdit(target, range.min, range.max, summary)
                    stale = undo == null
                    selected = null
                }
                return@ModelSettingsFrame
            }
            val rows = remember(chat.messages) {
                chat.messages.indices.reversed().filter { chat.messages[it].canEditTimeline() }
            }
            LazyColumn(Modifier.fillMaxWidth().testTag("timeline-edit-list"),
                contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                undo?.let { receipt ->
                    item {
                        Text(stringResource(R.string.timeline_edit_done))
                        TextButton({
                            stale = !receipt.restore(vm)
                            undo = null
                        }, Modifier.testTag("timeline-undo")) { Text(stringResource(R.string.timeline_edit_undo)) }
                    }
                }
                item {
                    Text(stringResource(if (rows.isEmpty()) R.string.timeline_edit_empty else R.string.timeline_edit_explain),
                        style = MaterialTheme.typography.bodyMedium)
                }
                items(rows, key = { chat.messages[it].id }) { index ->
                    val row = chat.messages[index]
                    OutlinedCard(onClick = {
                        selected = vm.timelineTarget(row)
                        stale = selected == null
                    }, modifier = Modifier.fillMaxWidth().testTag("timeline-select-" + index)) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(stringResource(R.string.timeline_edit_reply, index + 1, row.text.codePointCount(0, row.text.length)),
                                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                            Text(row.text, maxLines = 3, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TimelineReplacement(
    vm: HubViewModel, chat: Conversation, target: TimelineTarget, invalidate: () -> Unit,
    save: (TextRange, String) -> Unit,
) {
    val body = target.reply.text
    var source by remember(target) { mutableStateOf(TextFieldValue(body)) }
    // Explicitly pin the range before switching focus to the replacement field. Selection
    // handles may collapse when the original loses focus.
    var selected by remember(target) { mutableStateOf<TextRange?>(null) }
    val range = selected
    // Revising a preview keeps its text. Returning to selection discards it.
    var replacement by remember(target, range) { mutableStateOf("") }
    var reviewing by remember(target, range) { mutableStateOf(false) }
    val preview = remember(target, range, replacement) {
        range?.let { target.preview(it.min, it.max, replacement) }
    }
    val full = Modifier.fillMaxWidth()
    key(range, reviewing) {
        Column(full.verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (range == null) {
                val paired = target.reply.toolCalls.isNotEmpty()
                Text(stringResource(if (paired) R.string.timeline_edit_pairs else R.string.timeline_edit_selection))
                OutlinedTextField(source, { if (it.text == body) source = it }, full.testTag("timeline-original"),
                    readOnly = true, maxLines = 10, label = { Text(stringResource(R.string.timeline_edit_original)) })
                if (!paired) {
                    Button({ selected = source.selection }, full.testTag("timeline-use-selection"),
                        enabled = !source.selection.collapsed && body.substring(source.selection.min, source.selection.max).isNotBlank()) {
                        Text(stringResource(R.string.timeline_edit_use_selection))
                    }
                }
                OutlinedButton({ selected = TextRange(0, body.length) }, full.testTag("timeline-use-whole")) {
                    Text(stringResource(R.string.timeline_edit_entire))
                }
            } else if (reviewing && preview != null) {
                Text(stringResource(R.string.timeline_edit_preview), style = MaterialTheme.typography.titleMedium)
                TimelineImpact(vm, chat, target, preview)
                Text(preview, full.testTag("timeline-preview-text"))
                HorizontalDivider()
                Text(stringResource(R.string.timeline_edit_confirm), style = MaterialTheme.typography.bodyMedium)
                Button({ save(range, replacement) }, full.testTag("timeline-save")) {
                    Text(stringResource(R.string.timeline_edit_save))
                }
                TextButton({ reviewing = false }, full) { Text(stringResource(R.string.timeline_edit_revise)) }
            } else {
                Text(body.substring(range.min, range.max), maxLines = 4, overflow = TextOverflow.Ellipsis)
                OutlinedTextField(replacement, { replacement = it }, full.testTag("timeline-replacement"),
                    minLines = 3, maxLines = 7, label = { Text(stringResource(R.string.timeline_edit_summary)) })
                if (replacement.isNotBlank() && preview == null) {
                    Text(stringResource(R.string.timeline_edit_invalid), color = MaterialTheme.colorScheme.error)
                }
                Button({
                    // The version can change between drawing the button and receiving the click.
                    if (target.isCurrent(vm, vm.state.value.current)) reviewing = true else invalidate()
                }, full.testTag("timeline-preview"), enabled = preview != null) {
                    Text(stringResource(R.string.timeline_edit_preview))
                }
                TextButton({ selected = null }, full) { Text(stringResource(R.string.timeline_edit_reselect)) }
            }
        }
    }
}

/** Predict local transcript inclusion without reading a draft, materialising attachments
 * or contacting a provider. Never infer a token charge or a server-side cache hit. */
@Composable
private fun TimelineImpact(vm: HubViewModel, chat: Conversation, target: TimelineTarget, body: String) {
    val catalog by vm.providers.catalog.collectAsStateWithLifecycle()
    val screen by vm.state.collectAsStateWithLifecycle()
    val model = catalog.selectedEntry(Mode.Chat)
    val limit = screen.assistants.find { it.id == chat.assistantId }?.contextLimit
    val busy = screen.isGenerating
    val verdict = remember(chat, target, body, model, limit, busy) { mutableStateOf<Int?>(null) }
    LaunchedEffect(verdict) {
        verdict.value = withContext(Dispatchers.Default) {
            val item = chat.appendEdit(target.reply, body, target.reply.createdAt)
            val preview = nextContextPreview(item.messages, item.versions, chat.contextStart, limit, model, busy)
            when (preview.scope) {
                PreviewScope.LocalHistory -> when (preview.rows.singleOrNull { it.id == target.reply.id }?.disposition) {
                    PreviewDisposition.Included -> if (preview.candidatesOnly) R.string.context_preview_candidate else R.string.context_preview_included
                    PreviewDisposition.BeforeStart -> R.string.context_preview_before_start
                    PreviewDisposition.OutsideLimit -> R.string.context_preview_outside_limit
                    PreviewDisposition.FilteredExchange -> R.string.context_preview_filtered
                    PreviewDisposition.ChatOnly -> R.string.context_preview_chat_only
                    null -> R.string.timeline_edit_changed
                }
                PreviewScope.NoModel -> R.string.context_preview_no_model
                PreviewScope.Busy -> R.string.context_preview_busy
                PreviewScope.Hosted -> R.string.context_preview_hosted
                PreviewScope.InvalidConfig -> R.string.context_preview_invalid_config
                PreviewScope.InvalidHistory -> R.string.context_preview_invalid_history
                PreviewScope.CurrentMessageOnly -> R.string.context_preview_current_only
            }
        }
    }
    val original = target.reply.text
    val size = stringResource(R.string.timeline_edit_length, original.codePointCount(0, original.length),
        body.codePointCount(0, body.length))
    Text(size, style = MaterialTheme.typography.labelLarge)
    Text(stringResource(verdict.value ?: R.string.context_preview_loading), Modifier.testTag("timeline-impact"),
        color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodyMedium)
}
