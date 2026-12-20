package io.hydrion.hub.ui.messages

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.DraggableState
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.hydrion.hub.R
import io.hydrion.hub.model.ChangedChatContext
import io.hydrion.hub.model.Conversation
import io.hydrion.hub.model.HubViewModel
import io.hydrion.hub.model.Message
import io.hydrion.hub.model.Mode
import io.hydrion.hub.model.canContinueAfter
import io.hydrion.hub.ui.continueEditedReply
import io.hydrion.hub.ui.theme.forChatText
import kotlinx.coroutines.launch

@Composable
internal fun AssistantReplyEditor(msg: Message, chat: Conversation, vm: HubViewModel, busy: Boolean, close: () -> Unit) {
    var draft by rememberSaveable(chat.id, msg.id, stateSaver = TextFieldValue.Saver) {
        mutableStateOf(TextFieldValue(msg.text))
    }
    var saveBeforeReopen by rememberSaveable(chat.id, msg.sourceId) { mutableStateOf(false) }
    val saveFirst = stringResource(R.string.reply_edit_save_before_reopen)
    val saveFailed = stringResource(R.string.reply_edit_save_failed)
    var submitting by remember { mutableStateOf(false) }
    // The save coroutine and the visible sheet must share the same feedback slot,
    // including when two non-empty revisions keep the header buttons enabled.
    var issue by remember(chat.id, msg.sourceId) { mutableStateOf<String?>(null) }
    val catalog by vm.providers.catalog.collectAsState()
    val scope = rememberCoroutineScope()
    val valid = !busy && !submitting && draft.text.isNotBlank()
    val canContinue = chat.canContinueAfter(msg)

    fun submit(send: Boolean) {
        val before = vm.state.value
        val text = draft.text
        if (busy || submitting || text.isBlank() || before.current != chat || (send && !canContinue)) return
        if (!send && !saveBeforeReopen) {
            if (vm.editMessage(msg.id, text)) close()
            return
        }
        val selectedCatalog = catalog
        submitting = true
        scope.launch {
            try {
                if (send) {
                    val problem = try {
                        continueEditedReply(vm, before, selectedCatalog, msg, text)
                    } catch (_: ChangedChatContext) {
                        saveBeforeReopen = true
                        saveFirst
                    }
                    if (problem == null) close() else issue = problem
                } else if (vm.saveRecoveredReply(chat, msg, text)) close() else issue = saveFailed
            } finally {
                submitting = false
            }
        }
    }

    // Resize only from the grip or title. The editor keeps its own scrolling,
    // and Material still owns sheet dismissal and Android Back.
    var fraction by rememberSaveable(chat.id, msg.id) { mutableFloatStateOf(.8f) }
    var availablePx by remember { mutableIntStateOf(0) }
    val minimumPx = with(LocalDensity.current) { 176.dp.toPx() }
    val resize = rememberDraggableState { delta ->
        if (availablePx > 0) {
            val lower = (minimumPx / availablePx).coerceIn(.4f, .9f)
            fraction = (maxOf(fraction, lower) - delta / availablePx).coerceIn(lower, .9f)
        }
    }
    TurnActionSheet(close, dragHandle = {
        TurnDragHandle(Modifier.draggable(resize, Orientation.Vertical)
            .testTag("assistant-edit-handle").padding(horizontal = 48.dp))
    }) {
        // Read the remaining height after the sheet's consumed system insets.
        BoxWithConstraints(Modifier.fillMaxWidth().imePadding()) {
            SideEffect { availablePx = constraints.maxHeight }
            val height = maxOf(maxHeight * fraction, 176.dp).coerceAtMost(maxHeight)
            val inset = if (height < 240.dp) 8.dp else 16.dp
            val colors = MaterialTheme.colorScheme
            val accent = if (LocalMessageStyle.current.tone == MessageTone.Dark) Color(0xFF9DD2FF) else colors.primary
            Column(Modifier.fillMaxWidth().height(height).padding(bottom = inset).testTag("assistant-edit-panel"),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ReplyEditorHeader(resize, accent, valid, canContinue) { send -> submit(send) }
                (issue ?: saveFirst.takeIf { saveBeforeReopen })?.let { warning ->
                    Text(warning, Modifier.fillMaxWidth().padding(horizontal = 16.dp)
                        .heightIn(max = height * .25f).verticalScroll(rememberScrollState()),
                        style = MaterialTheme.typography.bodySmall, color = colors.error)
                }
                val hint = stringResource(R.string.turn_usage_reply_text)
                val style = if (chat.mode == Mode.Chat) LocalTextStyle.current.forChatText() else LocalTextStyle.current
                BasicTextField(
                    value = draft, onValueChange = { next ->
                        if (draft.text != next.text) issue = null
                        draft = next
                    }, enabled = !submitting,
                    modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp)
                        .clip(RoundedCornerShape(20.dp)).background(colors.onSurface.copy(alpha = .06f))
                        .testTag("assistant-edit-field").semantics { contentDescription = hint },
                    textStyle = style.copy(color = colors.onSurface), cursorBrush = SolidColor(accent),
                    decorationBox = { field ->
                        Box(Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = inset)) {
                            if (draft.text.isEmpty()) Text(hint, style = style, color = colors.onSurfaceVariant)
                            field()
                        }
                    },
                )
            }
        }
    }
}

@Composable
private fun ReplyEditorHeader(
    resize: DraggableState, accent: Color, valid: Boolean, canContinue: Boolean, submit: (Boolean) -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
        val compact = maxWidth < 344.dp
        val titleLimit = maxWidth * .4f
        val actionStyle = MaterialTheme.typography.labelLarge.copy(
            fontSize = if (compact) 13.sp else 14.sp, letterSpacing = 0.sp)
        val padding = PaddingValues(horizontal = if (compact) 4.dp else 8.dp, vertical = 6.dp)
        val ink = ButtonDefaults.textButtonColors(contentColor = accent)
        // Equal side slots keep the title on the screen centre even when labels
        // wrap at large font scales or the left action is substantially longer.
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                TextButton(onClick = { submit(true) }, enabled = valid && canContinue,
                    contentPadding = padding, colors = ink) {
                    Text(stringResource(R.string.turn_save_continue), style = actionStyle, textAlign = TextAlign.Center)
                }
            }
            Text(stringResource(R.string.turn_edit),
                Modifier.draggable(resize, Orientation.Vertical).widthIn(max = titleLimit)
                    .padding(vertical = 10.dp).semantics { heading() },
                textAlign = TextAlign.Center, fontSize = if (compact) 17.sp else 18.sp,
                letterSpacing = 0.sp, fontWeight = LocalChatStrongWeight.current ?: FontWeight.Medium)
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                TextButton(onClick = { submit(false) }, enabled = valid, contentPadding = padding, colors = ink) {
                    Text(stringResource(R.string.settings_save), style = actionStyle, textAlign = TextAlign.Center)
                }
            }
        }
    }
}
