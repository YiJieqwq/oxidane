package io.hydrion.hub.ui.messages

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.CallSplit
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.hydrion.hub.R
import io.hydrion.hub.model.Message
import io.hydrion.hub.ui.theme.forChatText

/** A separate text buffer keeps both the pending draft and the original message assets intact. */
@Composable
internal fun UserMessageEditor(
    original: Message, input: TextFieldValue, change: (TextFieldValue) -> Unit,
    valid: Boolean, preparing: Boolean, dismiss: () -> Unit, save: () -> Unit,
    resend: (() -> Unit)?, resendModel: String?, routeProblem: String?,
    allowBranch: Boolean, branchModel: String?, imageModel: String?, branchProblem: String?,
    branchAvailable: Boolean, branch: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val focus = remember { FocusRequester() }
    val parentScale = LocalDensity.current.fontScale
    val actions = IconButtonDefaults.filledTonalIconButtonColors(containerColor = colors.surfaceContainerHighest,
        contentColor = colors.onSurface)
    val keyboard = LocalSoftwareKeyboardController.current
    var routes by remember(original.id) { mutableStateOf(false) }
    Dialog(onDismissRequest = dismiss, properties = DialogProperties(
        usePlatformDefaultWidth = false, decorFitsSystemWindows = false
    )) {
        val dismissNow by rememberUpdatedState(dismiss)
        Box(Modifier.fillMaxSize().testTag("user-edit-overlay"), contentAlignment = Alignment.BottomCenter) {
            Box(Modifier.matchParentSize().background(Brush.verticalGradient(listOf(
                colors.background.copy(alpha = .97f), colors.background.copy(alpha = .96f), colors.background
            ))))
            EditWindow(parentScale) { compact ->
                LaunchedEffect(original.id) { focus.requestFocus() }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.turn_edit), Modifier.weight(1f).padding(start = 8.dp),
                        maxLines = 1, overflow = TextOverflow.Ellipsis, style = type.titleMedium, color = colors.onSurface)
                    FilledTonalButton(enabled = valid, onClick = save, colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = colors.primaryContainer, contentColor = colors.onPrimaryContainer)) {
                        Icon(painterResource(R.drawable.lucide_check), null, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.settings_save))
                    }
                    Spacer(Modifier.width(4.dp))
                    FilledTonalIconButton(onClick = dismiss, colors = actions) {
                        Icon(Icons.Outlined.Close, stringResource(R.string.settings_cancel), Modifier.size(20.dp))
                    }
                }
                // The edit area stays anchored to the IME. On short displays the original
                // and the action row remain reachable without growing the window.
                Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState(Int.MAX_VALUE)),
                    horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.Bottom) {
                    // Only the empty backdrop cancels. A tap on the model label or the
                    // padding inside the editor must not silently discard an edit.
                    Spacer(Modifier.fillMaxWidth().weight(1f).testTag("user-edit-backdrop").pointerInput(Unit) {
                        detectTapGestures { dismissNow() }
                    })
                    Surface(Modifier.padding(start = 50.dp, end = 8.dp, top = 8.dp, bottom = 14.dp)
                        .testTag("user-edit-original").clickable { focus.requestFocus(); keyboard?.show() },
                        shape = RoundedCornerShape(20.dp, 6.dp, 20.dp, 20.dp),
                        color = colors.primaryContainer, contentColor = colors.onPrimaryContainer) {
                        Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            if (original.text.isNotBlank()) Text(original.text, style = type.bodyLarge.forChatText(),
                                maxLines = 6, overflow = TextOverflow.Ellipsis)
                            if (original.attachments.isNotEmpty() || original.stickers.isNotEmpty()) {
                                val media = remember(original) {
                                    (original.attachments.map { it.name } + original.stickers.map { it.emoji + " " + it.code })
                                        .joinToString(" · ")
                                }
                                Text(media, style = type.labelMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                    Surface(Modifier.fillMaxWidth().testTag("user-edit-composer"), shape = RoundedCornerShape(26.dp),
                        color = colors.surfaceContainerHigh, contentColor = colors.onSurface) {
                        Column(Modifier.padding(start = 8.dp, top = 6.dp, end = 8.dp, bottom = 6.dp)) {
                            BasicTextField(input, change, modifier = Modifier.fillMaxWidth()
                                .testTag("user-edit-field").focusRequester(focus).padding(horizontal = 10.dp, vertical = 10.dp),
                                readOnly = preparing, maxLines = 6, cursorBrush = SolidColor(colors.primary),
                                textStyle = type.bodyLarge.forChatText().copy(color = colors.onSurface),
                                decorationBox = { field ->
                                    Box {
                                        if (input.text.isEmpty()) Text(stringResource(R.string.turn_edit),
                                            color = colors.onSurfaceVariant, style = type.bodyLarge.forChatText())
                                        field()
                                    }
                                })
                            if (routeProblem != null) EditFeedback(routeProblem)
                            if (branchAvailable && branchProblem != null) EditFeedback(branchProblem)
                            if (compact && resendModel != null) Text(
                                stringResource(R.string.turn_save_send_model, resendModel),
                                Modifier.padding(horizontal = 10.dp, vertical = 2.dp),
                                style = type.labelMedium, maxLines = 2, overflow = TextOverflow.Ellipsis,
                                color = colors.onSurfaceVariant)
                            if (allowBranch || resend != null) Row(Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically) {
                                if (allowBranch) Box {
                                    IconButton(onClick = { routes = true }, enabled = !preparing,
                                        modifier = Modifier.testTag("user-edit-branch")) {
                                        Icon(Icons.AutoMirrored.Outlined.CallSplit, stringResource(R.string.turn_send_in_branch),
                                            Modifier.size(20.dp), tint = colors.primary)
                                    }
                                    DropdownMenu(expanded = routes, onDismissRequest = { routes = false },
                                        modifier = Modifier.widthIn(max = 292.dp)) {
                                        branchModel?.let { EditRoute(stringResource(R.string.turn_branch_model, it)) }
                                        imageModel?.let { EditRoute(stringResource(R.string.turn_branch_image_model, it)) }
                                        branchProblem?.let { EditFeedback(it) }
                                        DropdownMenuItem(
                                            text = { Text(stringResource(R.string.turn_send_in_branch)) },
                                            leadingIcon = { Icon(Icons.AutoMirrored.Outlined.CallSplit, null) },
                                            enabled = valid && branchAvailable,
                                            onClick = { routes = false; branch() })
                                    }
                                }
                                if (preparing) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                                if (compact || resendModel == null) Spacer(Modifier.weight(1f)) else Text(
                                    stringResource(R.string.turn_save_send_model, resendModel),
                                    Modifier.weight(1f).padding(horizontal = 4.dp), style = type.labelMedium,
                                    maxLines = 2, overflow = TextOverflow.Ellipsis, color = colors.onSurfaceVariant)
                                if (resend != null) Button(onClick = resend, enabled = valid && routeProblem == null,
                                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)) {
                                    Text(stringResource(R.string.turn_save_send))
                                    Spacer(Modifier.width(6.dp))
                                    Icon(painterResource(R.drawable.lucide_arrow_up), null, Modifier.size(18.dp))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

// The dialog can have less horizontal space than the activity, especially beside
// a navigation bar. Measure inside the insets before allocating the resend label.
@Composable
private fun EditWindow(parentScale: Float, content: @Composable ColumnScope.(compact: Boolean) -> Unit) {
    BoxWithConstraints(Modifier.windowInsetsPadding(WindowInsets.safeDrawing).widthIn(max = 660.dp).fillMaxSize()) {
        val compact = maxWidth < 370.dp || maxOf(parentScale, LocalDensity.current.fontScale) > 1.15f
        Column(Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 8.dp)) { content(compact) }
    }
}

@Composable
private fun EditFeedback(message: String) {
    Text(message, Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
}

@Composable
private fun EditRoute(label: String) {
    Text(label, Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
        style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}
