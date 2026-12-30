package io.hydrion.hub.ui.messages

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.CallSplit
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.unit.sp
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.hydrion.hub.R
import io.hydrion.hub.model.*
import io.hydrion.hub.provider.ModelCatalog
import io.hydrion.hub.provider.Provider
import io.hydrion.hub.provider.ProviderModel
import io.hydrion.hub.provider.chatProtocol
import io.hydrion.hub.ui.TurnTimeFormatter
import io.hydrion.hub.ui.continueEditedReply
import io.hydrion.hub.ui.sendEditedBranch
import io.hydrion.hub.ui.theme.HubShapes
import io.hydrion.hub.ui.theme.forChatText
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch

internal enum class TurnSheet { More, Edit, Retry, SelectText, WebPreview, Translate, Selection, Delete, DeleteOthers, DeleteAll }

@Composable
private fun TurnIcon(@DrawableRes icon: Int, label: Int, enabled: Boolean = true, action: () -> Unit) {
    val ink = MaterialTheme.colorScheme.onSurface.copy(alpha = if (enabled) .9f else .35f)
    IconButton(onClick = action, enabled = enabled, modifier = Modifier.size(28.dp)) {
        Icon(painterResource(icon), stringResource(label), Modifier.size(16.dp), tint = ink)
    }
}

@Composable
internal fun ReplyVersionSwitcher(
    selected: Int, total: Int, modifier: Modifier = Modifier, enabled: Boolean = true, onSelect: (Int) -> Unit,
) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        TurnIcon(R.drawable.lucide_chevron_left, R.string.turn_previous, enabled && selected > 0) {
            onSelect(selected - 1)
        }
        Text("${selected + 1}/$total", Modifier.widthIn(min = 28.dp),
            textAlign = TextAlign.Center, fontSize = 12.sp, letterSpacing = 0.sp,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = .8f))
        TurnIcon(R.drawable.lucide_chevron_right, R.string.turn_next, enabled && selected < total - 1) {
            onSelect(selected + 1)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TurnActionSheet(close: () -> Unit, containerColor: Color = MaterialTheme.colorScheme.surface,
    dragHandle: @Composable () -> Unit = { TurnDragHandle() }, content: @Composable ColumnScope.() -> Unit) {
    ModalBottomSheet(onDismissRequest = close, modifier = Modifier.testTag("turn-action-sheet"),
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        shape = HubShapes.Sheet,
        containerColor = containerColor,
        dragHandle = dragHandle, content = content)
}

@Composable
internal fun TurnDragHandle(modifier: Modifier = Modifier) {
    Box(modifier.padding(vertical = 6.dp).size(40.dp, 4.dp)
        .background(MaterialTheme.colorScheme.onSurface.copy(alpha = .20f), RoundedCornerShape(2.dp)))
}

@Composable
private fun SheetGroup(content: @Composable ColumnScope.() -> Unit) {
    Surface(shape = HubShapes.Small, color = Color.Transparent) {
        Column(content = content)
    }
}

@Composable
private fun SheetDivider() {
    HorizontalDivider(Modifier.padding(start = 44.dp, end = 12.dp), thickness = .5.dp,
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (LocalMessageStyle.current.tone == MessageTone.Dark) .08f else .06f))
}

@Composable
private fun SheetAction(id: Int, @DrawableRes icon: Int, enabled: Boolean = true, destructive: Boolean = false, action: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().clickable(enabled = enabled, onClick = action)
        .heightIn(min = 44.dp).padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        val color = (if (destructive) colors.error else colors.onSurface).copy(alpha = if (enabled) 1f else .38f)
        Icon(painterResource(icon), null, Modifier.size(20.dp), tint = color)
        Text(stringResource(id), color = color, fontSize = 15.sp, lineHeight = 18.75.sp,
            letterSpacing = 0.sp, fontWeight = MaterialTheme.typography.labelLarge.fontWeight)
    }
}

// A row supplied by itemsIndexed is already in this transcript. Only the two unambiguous
// cases need no history search. Keep context limits and non-adjacent replies on the full check.
internal fun Conversation.canRetryVisibleMessage(msg: Message, rowIndex: Int): Boolean {
    if (contextStart == null && messages.getOrNull(rowIndex) === msg) {
        if (msg.role == Role.User) return true
        val previous = messages.getOrNull(rowIndex - 1)
        if (previous?.role == Role.User && previous.id == msg.replyTo) return true
    }
    return canRetryChatMessage(msg)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ChatTurnActions(msg: Message, chat: Conversation, vm: HubViewModel, busy: Boolean,
    date: ChatDate?, rowIndex: Int, open: (Message, TurnSheet) -> Unit) {
    val user = msg.role == Role.User
    val copyText = rememberPlainTextCopier(R.string.turn_text_copied)
    val group = chat.versions[msg.id]
    Column(Modifier.fillMaxWidth()) {
        FlowRow(Modifier.fillMaxWidth().testTag("turn-actions-${msg.id}"),
            horizontalArrangement = Arrangement.spacedBy(6.dp, if (user) Alignment.End else Alignment.Start),
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(Modifier.alpha(.72f), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (user || msg.text.isNotBlank()) {
                    TurnIcon(R.drawable.lucide_copy, if (user) R.string.turn_copy else R.string.turn_copy_reply,
                        enabled = msg.text.isNotBlank() || (user && msg.stickers.isNotEmpty())) {
                        copyText(msg.stickerInputText())
                    }
                }
                if (user) TurnIcon(R.drawable.lucide_pencil, R.string.turn_edit, !busy) { open(msg, TurnSheet.Edit) }
                TurnIcon(R.drawable.lucide_refresh_cw, if (user) R.string.turn_resend else R.string.turn_retry,
                    !busy && chat.canRetryVisibleMessage(msg, rowIndex)) { open(msg, TurnSheet.Retry) }
                TurnIcon(R.drawable.lucide_ellipsis, if (user) R.string.turn_more else R.string.turn_more_reply) {
                    open(msg, TurnSheet.More)
                }
            }
            if (group != null) ReplyVersionSwitcher(group.selected, group.others.size + 1,
                modifier = Modifier.alpha(.72f), enabled = !busy) { index ->
                vm.chooseMessageVersion(msg.id, index)
            }
            TurnTimestamp(msg, Modifier.align(Alignment.CenterVertically), date = date)
        }
        if (!user) ReplyUsageButton(msg, Modifier.testTag("turn-usage-row-${msg.id}"))
    }
}

@Composable
internal fun TurnTimestamp(msg: Message, modifier: Modifier = Modifier, inSheet: Boolean = false, date: ChatDate? = null) {
    val tag = Modifier.testTag("turn-time-${msg.id}")
    val text: String
    val label: Modifier
    if (inSheet) {
        text = messageTime(msg.createdAt)
        val fullDate = messageTime(msg.createdAt, includeDate = true)
        label = tag.semantics { contentDescription = fullDate }
    } else {
        val timestamps = if (date == null) TurnTimeFormatter.current() else TurnTimeFormatter.current(date.zone)
        text = remember(msg.createdAt, timestamps) { timestamps.format(msg.createdAt) }
        label = tag
    }
    @Composable fun Clock(outer: Modifier) {
        Text(text, outer.then(label), style = MaterialTheme.typography.labelSmall, fontSize = 11.sp, letterSpacing = 0.sp,
            maxLines = if (inSheet) 1 else 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = .62f))
    }
    val occasion = date?.occasion
    if (inSheet || occasion == null) Clock(modifier) else {
        Column(modifier, horizontalAlignment = if (msg.role == Role.User) Alignment.End else Alignment.Start) {
            Clock(Modifier)
            Text(stringResource(occasion), Modifier.testTag("turn-occasion-${msg.id}"),
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

private val Pair<ProviderModel, Provider>.routeLabel: String
    get() = "${second.name} · ${first.name}"

private fun Conversation.retryModelLabel(target: Message, catalog: ModelCatalog): String? {
    val user = if (target.role == Role.User) target else messages.find { it.id == target.replyTo }
    val reply = if (target.role == Role.Assistant) target else messages.find { it.replyTo == target.id }
    val image = reply?.imageInvocation ?: user?.imageInvocation
    val imageRetry = reply?.continuesAssistant != true && user?.retriesImage(mode, reply) == true
    if (imageRetry && image?.remoteModel == null) return catalog.selectedEntry(Mode.Image)?.routeLabel
    val route = when {
        imageRetry -> image?.remoteModel
        reply?.continuesAssistant == true -> reply.remoteModel
        else -> reply?.remoteModel ?: user?.remoteModel
    }
    if (route == null) return (reply?.model ?: user?.model)?.takeIf(String::isNotBlank)
    val provider = catalog.providers.find { it.id == route.providerId }
    val model = provider?.models?.find { it.id == route.modelId }
    return "${provider?.name ?: route.providerId} · ${model?.name ?: route.modelId}"
}

/** Owned by the timeline, not a lazy item that can be disposed when the edit keyboard resizes it. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ChatTurnOverlay(msg: Message, chat: Conversation, vm: HubViewModel, busy: Boolean,
    sheet: TurnSheet, assistant: LocalAssistant? = null, show: (TurnSheet?) -> Unit) {
    val user = msg.role == Role.User
    val group = chat.versions[msg.id]
    val retryAllowed = chat.canRetryChatMessage(msg)
    val fixed = chat.contextStart == msg.id
    val protected = fixed || (user && chat.contextStart != null && chat.messages.any { it.replyTo == msg.id && it.id == chat.contextStart })
    val copySource = rememberPlainTextCopier(R.string.turn_markdown_copied)
    val close = { show(null) }
    val ordinal = group?.selected ?: 0
    val openedOrdinal = rememberSaveable(chat.id, msg.id, sheet) { ordinal }
    if ((sheet == TurnSheet.Edit || sheet == TurnSheet.Retry || sheet == TurnSheet.More) && openedOrdinal != ordinal) {
        LaunchedEffect(Unit) { close() }
        return
    }
    when (sheet) {
        TurnSheet.More -> TurnActionSheet(close, containerColor = if (LocalMessageStyle.current.tone == MessageTone.Dark)
            MaterialTheme.colorScheme.background else MaterialTheme.colorScheme.surface) {
            Column(Modifier.heightIn(max = (LocalConfiguration.current.screenHeightDp.dp * .8f - 16.dp).coerceAtLeast(1.dp))
                .verticalScroll(rememberScrollState()).padding(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TurnAuthor(msg, assistant)
                }
                if (user) SheetGroup {
                    if (msg.text.isNotBlank() || msg.stickers.isNotEmpty()) {
                        val copyText = rememberPlainTextCopier(R.string.turn_text_copied)
                        SheetAction(R.string.turn_copy, R.drawable.lucide_copy) { copyText(msg.stickerInputText()); close() }
                        SheetDivider()
                    }
                    SheetAction(R.string.turn_edit, R.drawable.lucide_pencil, !busy) { show(TurnSheet.Edit) }
                    SheetDivider()
                    SheetAction(R.string.turn_resend, R.drawable.lucide_refresh_cw, !busy && retryAllowed) { show(TurnSheet.Retry) }
                }
                if (msg.text.isNotBlank()) SheetGroup {
                    SheetAction(R.string.turn_select_copy, R.drawable.lucide_text_cursor_input) { show(TurnSheet.SelectText) }
                    SheetDivider()
                    SheetAction(R.string.turn_copy_markdown_source, R.drawable.lucide_code) { copySource(msg.text); close() }
                    SheetDivider()
                    SheetAction(R.string.turn_web_preview, R.drawable.lucide_book_open_text) { show(TurnSheet.WebPreview) }
                    if (!user) {
                        SheetDivider()
                        SheetAction(R.string.turn_translate, R.drawable.lucide_languages) { show(TurnSheet.Translate) }
                    }
                }
                SheetGroup {
                    if (!user) {
                        SheetAction(R.string.turn_edit, R.drawable.lucide_pencil, !busy) { show(TurnSheet.Edit) }
                        SheetDivider()
                    }
                    if (!user && msg.imageKeys.isNotEmpty()) {
                        SheetAction(R.string.turn_prompt, R.drawable.lucide_image, !busy) { vm.preparePrompt(msg.id); close() }
                        SheetDivider()
                    }
                    SheetAction(R.string.turn_selection, R.drawable.lucide_square_check, !busy) { show(TurnSheet.Selection) }
                }
                SheetGroup {
                    SheetAction(if (fixed) R.string.turn_clear_start else R.string.turn_set_start, R.drawable.lucide_flag, !busy) {
                        vm.setContextStart(if (fixed) null else msg.id); close()
                    }
                    SheetDivider()
                    SheetAction(R.string.turn_fork, R.drawable.lucide_git_fork, !busy) {
                        if (vm.state.value.current == chat) vm.forkMessage(msg.id)
                        close()
                    }
                }
                SheetGroup {
                    val deleteLabel = when {
                        group != null -> R.string.turn_delete_version
                        user -> R.string.turn_delete
                        else -> R.string.turn_delete_this_reply
                    }
                    SheetAction(deleteLabel, R.drawable.lucide_trash2, !busy && (group != null || !protected), destructive = true) {
                        show(TurnSheet.Delete)
                    }
                    if (group != null) {
                        SheetDivider()
                        SheetAction(R.string.turn_delete_others, R.drawable.lucide_list_minus, !busy, destructive = true) {
                            show(TurnSheet.DeleteOthers)
                        }
                        SheetDivider()
                        SheetAction(R.string.turn_delete_all, R.drawable.lucide_trash2, !busy && !protected, destructive = true) {
                            show(TurnSheet.DeleteAll)
                        }
                    }
                }
            }
        }
        TurnSheet.WebPreview -> ReplyWebPreview(msg.text, close)
        TurnSheet.Translate -> TranslationDialog(chat.id, msg, vm, close)
        TurnSheet.Selection -> ChatMessageSelection(chat, msg, close) { ids, all ->
            vm.deleteSelectedVersions(chat.id, ids, all)
        }
        TurnSheet.SelectText -> TurnActionSheet(close) {
            val copyAll = rememberPlainTextCopier(R.string.turn_text_copied)
            Column(Modifier.fillMaxWidth().height((LocalConfiguration.current.screenHeightDp.dp * .8f - 16.dp).coerceAtLeast(1.dp))
                .padding(horizontal = 16.dp, vertical = 8.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween) {
                    IconButton(onClick = { copySource(msg.text) }) {
                        Icon(painterResource(R.drawable.lucide_code), stringResource(R.string.turn_copy_markdown_source), Modifier.size(20.dp))
                    }
                    Text(stringResource(R.string.turn_select_copy), fontSize = 18.sp, fontWeight = LocalChatStrongWeight.current ?: FontWeight.Medium)
                    TextButton(onClick = { copyAll(msg.text) }) { Text(stringResource(R.string.turn_copy_all)) }
                }
                Box(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(top = 8.dp)) {
                    SelectionContainer { Text(msg.text, fontSize = 15.sp, lineHeight = 22.5.sp, letterSpacing = 0.sp) }
                }
                TextButton(onClick = close, modifier = Modifier.align(Alignment.End)) { Text(stringResource(android.R.string.ok)) }
            }
        }
        TurnSheet.Edit -> if (!user) AssistantReplyEditor(msg, chat, vm, busy, close) else {
            var editing by rememberSaveable(chat.id, msg.id, stateSaver = TextFieldValue.Saver) {
                mutableStateOf(TextFieldValue(msg.text, TextRange(msg.text.length)))
            }
            val input = editing.text
            val before = vm.state.collectAsState().value
            val catalog = vm.providers.catalog.collectAsState().value
            val canResend = retryAllowed
            val original = if (canResend) chat.messages.find { it.replyTo == msg.id } else null
            val routeIssue = if (canResend && chat.mode == Mode.Chat) catalog.retryChatRouteIssue(msg, original) else null
            val scope = key(chat.id, msg.id, sheet) { rememberCoroutineScope() }
            var preparing by remember(chat.id, msg.id, sheet) { mutableStateOf(false) }
            var issue by remember(chat.id, msg.id, sheet) { mutableStateOf<String?>(null) }
            val change: (TextFieldValue) -> Unit = {
                if (it.text != editing.text) issue = null
                editing = it
            }
            val dismiss = { scope.coroutineContext.cancelChildren(); close() }
            fun canSubmit(text: String) = !busy && !preparing &&
                (text.isNotBlank() || msg.attachments.isNotEmpty() || msg.stickers.isNotEmpty())
            val valid = canSubmit(input)
            // The IME can deliver its last edit and the button click in the same frame.
            // Read the live field at the action, not the previous frame's label.
            val save = {
                val text = editing.text
                if (canSubmit(text) && vm.state.value.current == chat && vm.editMessage(msg.id, text)) close()
            }
            val resend = {
                val text = editing.text
                val liveCatalog = vm.providers.catalog.value
                if (canResend && canSubmit(text) && vm.state.value.current == chat &&
                    (chat.mode != Mode.Chat || liveCatalog.retryChatRouteIssue(msg, original) == null) &&
                    vm.editMessage(msg.id, text)) {
                    vm.regenerate(msg.id)
                    close()
                }
            }
            val model = if (canResend) chat.retryModelLabel(msg, catalog) else null
            if (chat.mode == Mode.Chat) {
                val allowBranch = chat.messages.lastOrNull()?.id != msg.id
                val searchSettings by vm.webSearch.settings.collectAsState()
                val chatModel = catalog.selectedEntry(Mode.Chat).takeIf { allowBranch }
                val editedDraft = before.draft.copy(text = input, attachments = msg.attachments, stickers = msg.stickers)
                val usesImage = chatModel != null && chatModel.second.chatProtocol() == null &&
                    selectedTool(Mode.Chat, editedDraft, searchSettings.localEnabled)?.startsWith("图片生成") == true
                val imageModel = if (usesImage) catalog.selectedEntry(Mode.Image) else null
                val problem = when {
                    !allowBranch -> null
                    chatModel == null -> stringResource(R.string.model_settings_unavailable)
                    usesImage && imageModel == null -> stringResource(R.string.turn_branch_image_unavailable)
                    else -> issue
                }
                val changed = stringResource(R.string.turn_branch_model_changed)
                UserMessageEditor(
                    original = msg, input = editing, change = change, valid = valid, preparing = preparing,
                    dismiss = dismiss, save = save, resend = resend.takeIf { canResend }, resendModel = model,
                    routeProblem = routeIssue?.let { stringResource(if (it == UNKNOWN_CHAT_RETRY_ROUTE)
                        R.string.turn_retry_route_unknown else R.string.turn_resend_unavailable) },
                    allowBranch = allowBranch, branchModel = chatModel?.routeLabel, imageModel = imageModel?.routeLabel,
                    branchProblem = problem, branchAvailable = chatModel != null && (!usesImage || imageModel != null)
                ) {
                    val text = editing.text
                    // A last-moment edit can change which model the branch needs.
                    val liveImage = chatModel != null && chatModel.second.chatProtocol() == null &&
                        selectedTool(Mode.Chat, editedDraft.copy(text = text),
                            vm.webSearch.settings.value.localEnabled)?.startsWith("图片生成") == true
                    if (before.current != chat || vm.state.value.current != chat ||
                        catalog != vm.providers.catalog.value || liveImage != usesImage) {
                        issue = changed
                    } else if (allowBranch && chatModel != null && (!usesImage || imageModel != null) && canSubmit(text)) {
                        issue = null
                        preparing = true
                        scope.launch {
                            try {
                                val error = sendEditedBranch(vm, before, catalog, msg.id, text)
                                if (error == null) close() else issue = error
                            } finally {
                                preparing = false
                            }
                        }
                    }
                }
            } else {
                AlertDialog(onDismissRequest = dismiss, properties = DialogProperties(usePlatformDefaultWidth = false),
                    modifier = Modifier.padding(horizontal = 16.dp), title = { Text(stringResource(R.string.turn_edit)) },
                    text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(value = editing, onValueChange = change, minLines = 2, maxLines = 8,
                            textStyle = LocalTextStyle.current.copy(fontSize = MaterialTheme.typography.bodyLarge.fontSize))
                        model?.let { Text(stringResource(R.string.turn_save_send_model, it), style = MaterialTheme.typography.labelMedium) }
                    } }, confirmButton = { Column(horizontalAlignment = Alignment.End) {
                        TextButton(enabled = valid, onClick = save) { Text(stringResource(R.string.settings_save)) }
                        if (canResend) TextButton(enabled = valid, onClick = resend) { Text(stringResource(R.string.turn_save_send)) }
                    } }, dismissButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.settings_cancel)) } })
            }
        }
        TurnSheet.Retry, TurnSheet.Delete, TurnSheet.DeleteOthers, TurnSheet.DeleteAll -> {
            val action = sheet
            val retry = action == TurnSheet.Retry
            val catalog = vm.providers.catalog.collectAsState().value
            val routeIssue = if (retry && chat.mode == Mode.Chat) {
                val prompt = if (user) msg else chat.messages.find { it.id == msg.replyTo }
                val reply = if (!user) msg else chat.messages.find { it.replyTo == msg.id }
                prompt?.let { catalog.retryChatRouteIssue(it, reply) }
            } else null
            val message = when {
                routeIssue == UNKNOWN_CHAT_RETRY_ROUTE -> stringResource(R.string.turn_retry_route_unknown)
                routeIssue != null -> stringResource(R.string.turn_resend_unavailable)
                retry -> {
                    val explanation = stringResource(R.string.turn_retry_explanation)
                    chat.retryModelLabel(msg, catalog)?.let { label ->
                        explanation + "\n\n" + stringResource(R.string.turn_retry_model, label)
                    } ?: explanation
                }
                action == TurnSheet.DeleteOthers -> {
                    if (group == null) {
                        LaunchedEffect(msg.id) { close() }
                        return
                    }
                    val count = group.others.size
                    pluralStringResource(R.plurals.turn_confirm_others, count, count)
                }
                action == TurnSheet.Delete && group != null -> stringResource(R.string.turn_confirm_one)
                user -> stringResource(R.string.turn_delete_pair)
                group != null -> stringResource(R.string.turn_delete_reply_all)
                else -> stringResource(R.string.turn_delete_reply)
            }
            AlertDialog(onDismissRequest = close, text = { Text(message) }, confirmButton = {
                TextButton(enabled = !busy && routeIssue == null, onClick = {
                    when (action) {
                        TurnSheet.Retry -> if (vm.state.value.current == chat && retryAllowed) vm.regenerate(msg.id)
                        TurnSheet.Delete -> vm.deleteChatVersion(msg.id)
                        TurnSheet.DeleteOthers -> vm.deleteChatVersion(msg.id, otherVersions = true, expectedGroup = group)
                        TurnSheet.DeleteAll -> vm.deleteChatMessage(msg.id)
                        else -> Unit
                    }
                    close()
                }) { Text(stringResource(if (retry) (if (user) R.string.turn_resend else R.string.turn_retry) else R.string.drawer_delete)) }
            }, dismissButton = { TextButton(onClick = close) { Text(stringResource(R.string.settings_cancel)) } })
        }
    }
}
