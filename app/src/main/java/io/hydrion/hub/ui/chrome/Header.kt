package io.hydrion.hub.ui.chrome

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.hydrion.hub.R
import io.hydrion.hub.ui.theme.ChatStrongWeight
import io.hydrion.hub.ui.theme.HubShapes
import io.hydrion.hub.model.Mode
import io.hydrion.hub.model.LocalAssistant
import io.hydrion.hub.ui.sidebar.AssistantAvatar

internal object ChatHeaderLayout {
    val MaxWidth = 900.dp
    val SidePadding = 6.dp
    val TopPadding = 5.dp
    val ActionSize = 46.dp
    val CompactTextWidth = 154.dp
}

@Composable
internal fun Header(
    mode: Mode, locked: Boolean, title: String, pinned: Boolean, contextUsage: ContextUsage, assistant: LocalAssistant? = null,
    onMode: (Mode) -> Unit, onDrawer: () -> Unit, onNew: () -> Unit,
    onRename: () -> Unit, onPin: () -> Unit, onFind: () -> Unit, onDelete: () -> Unit,
    contextWindow: ContextWindowState, page: Int = 0, fraction: Float = page.toFloat(), onPage: (Int) -> Unit = {},
    onExportThread: (() -> Unit)? = null, backdrop: HeaderBackdrop? = null, status: @Composable (Dp) -> Unit = {},
) {
    val chat = mode == Mode.Chat
    Box(
        Modifier.fillMaxWidth().then(backdrop?.bounds ?: Modifier).testTag("floating-header")
            .padding(start = ChatHeaderLayout.SidePadding, top = ChatHeaderLayout.TopPadding,
                end = ChatHeaderLayout.SidePadding, bottom = ChatHeaderLayout.TopPadding), contentAlignment = Alignment.CenterStart,
    ) {
        SwipeHeaderStart(lerp(ChatHeaderLayout.ActionSize, 50.dp, fraction), fraction, backdrop, page, onDrawer) { onPage(0) }
        // Symmetric gutters keep the title fixed while the left button morphs on a page change.
        BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 52.dp), contentAlignment = Alignment.Center) {
            ConversationIdentity(assistant ?: LocalAssistant.Default,
                if (locked) title else stringResource(if (chat) R.string.header_new_chat else R.string.header_image_mode),
                chat, backdrop, contextUsage, contextWindow, onRename, locked, maxWidth, status)
        }
        Box(Modifier.align(Alignment.CenterEnd)) {
            var more by remember(contextWindow, page) { mutableStateOf(false) }
            val colors = MaterialTheme.colorScheme
            HeaderSurface(Modifier.size(ChatHeaderLayout.ActionSize).testTag("header-actions-capsule"), backdrop) {
                Box(Modifier.fillMaxSize().clickable(role = Role.Button) {
                    contextWindow.open = false
                    more = true
                }, contentAlignment = Alignment.Center) {
                    Icon(Icons.Outlined.MoreVert, stringResource(R.string.header_actions),
                        Modifier.size(22.dp).testTag("header-more-icon"))
                }
            }
            DropdownMenu(expanded = more, onDismissRequest = { more = false },
                shape = HubShapes.Large, containerColor = if (colors.surface.luminance() < .5f) Color(0xFF303030) else colors.surfaceContainerHigh) {
                @Composable fun action(text: Int, glyph: Painter, enabled: Boolean = true, click: () -> Unit) {
                    DropdownMenuItem(text = { Text(stringResource(text)) }, enabled = enabled,
                        leadingIcon = { Icon(glyph, null, Modifier.size(19.dp)) },
                        onClick = { more = false; click() })
                }
                action(R.string.drawer_new, painterResource(R.drawable.ic_compose), click = onNew)
                if (chat) {
                    if (page == 0) action(R.string.conversation_timeline, painterResource(R.drawable.ic_turn_timeline)) { onPage(1) }
                    else action(R.string.thread_home, painterResource(R.drawable.lucide_message_circle_more)) { onPage(0) }
                }
                if (!locked) {
                    action(if (chat) R.string.header_image_mode else R.string.drawer_chat,
                        painterResource(if (chat) R.drawable.lucide_image else R.drawable.lucide_message_circle_more)) {
                        onMode(if (chat) Mode.Image else Mode.Chat)
                    }
                } else {
                    if (page == 0) action(R.string.header_find, painterResource(R.drawable.lucide_search), click = onFind)
                    action(if (pinned) R.string.drawer_unpin else R.string.drawer_pin,
                        rememberVectorPainter(Icons.Outlined.PushPin), click = onPin)
                    if (chat) action(R.string.thread_export_current, painterResource(R.drawable.lucide_hard_drive),
                        enabled = onExportThread != null) { onExportThread?.invoke() }
                    HorizontalDivider()
                    action(R.string.drawer_delete, painterResource(R.drawable.lucide_trash2), click = onDelete)
                }
            }
        }
    }
}

@Composable
private fun SwipeHeaderStart(width: Dp, f: Float, backdrop: HeaderBackdrop?, page: Int, onDrawer: () -> Unit, onHome: () -> Unit) {
    val label = stringResource(if (page == 0) R.string.header_sidebar else R.string.thread_home)
    val tag = if (page == 0) "header-drawer-capsule" else "header-previous-page"
    HeaderSurface(Modifier.size(width, ChatHeaderLayout.ActionSize).testTag(tag), backdrop) {
        Box(Modifier.fillMaxSize().clickable(role = Role.Button, onClick = if (page == 0) onDrawer else onHome)
            .semantics { contentDescription = label }, contentAlignment = Alignment.CenterStart) {
            if (f > 0f) Box(Modifier.offset(x = lerp((-12).dp, 5.dp, f)).alpha(f)) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, null, Modifier.size(18.dp)) }
            Box(Modifier.offset(x = lerp(11.dp, 23.dp, f)).size(lerp(24.dp, 20.dp, f))) {
                if (f < 1f) Icon(painterResource(R.drawable.ic_sidebar_menu), null, Modifier.fillMaxSize().alpha(1f - f))
                if (f > 0f) Icon(painterResource(R.drawable.lucide_message_circle_more), null, Modifier.fillMaxSize().alpha(f))
            }
        }
    }
}

@Composable
private fun ConversationIdentity(assistant: LocalAssistant, title: String, chat: Boolean, backdrop: HeaderBackdrop?,
    usage: ContextUsage, window: ContextWindowState, onRename: () -> Unit, locked: Boolean, available: Dp,
    status: @Composable (Dp) -> Unit) {
    val action = stringResource(if (!chat) R.string.header_rename_chat else if (window.open)
        R.string.context_close else R.string.context_open)
    val ratio = stringResource(R.string.context_used_of, usage.tokens?.toString() ?: stringResource(R.string.context_unmeasured),
        usage.window?.toString() ?: stringResource(R.string.context_unknown_limit))
    val reading = stringResource(usage.sourceLabel) + " · " + ratio
    val canOpen = chat || locked
    val open = { if (chat) window.open = !window.open else onRename() }
    // Keep the identity centered. Short names use the longer line's natural width.
    // 3 + 42 + 7.66 + 17.34 dp is the fixed space around the text.
    val width = minOf(available, 460.dp)
    val room = (width - 70.dp).coerceAtLeast(0.dp)
    val compact = room < ChatHeaderLayout.CompactTextWidth
    val avatarSize = 42.dp - with(LocalDensity.current) { 2.toDp() }
    HeaderSurface(Modifier.widthIn(max = width).testTag("header-identity")
        .onGloballyPositioned { window.anchor = it.boundsInRoot() }, backdrop) {
        Row(Modifier.heightIn(min = ChatHeaderLayout.ActionSize).padding(start = 3.dp, end = 17.34.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(42.dp).testTag("header-assistant-avatar").clip(CircleShape)
                .clickable(enabled = canOpen, role = Role.Button, onClickLabel = action, onClick = open)
                .semantics {
                    contentDescription = assistant.name
                    if (chat) stateDescription = reading
                }, contentAlignment = Alignment.Center) { AssistantAvatar(assistant, avatarSize) }
            Spacer(Modifier.width(7.66.dp))
            Column(Modifier.width(IntrinsicSize.Max)) {
                Box(Modifier.fillMaxWidth().testTag("conversation-chip")
                    .clickable(enabled = canOpen, role = Role.Button, onClickLabel = action, onClick = open)
                    .height(with(LocalDensity.current) { 22.sp.toDp() })) {
                    Text(title, Modifier.wrapContentHeight(unbounded = true), maxLines = 1, overflow = TextOverflow.Ellipsis,
                        fontSize = if (compact) 16.sp else 17.5.sp, lineHeight = if (compact) 20.sp else 22.sp,
                        letterSpacing = 0.sp, fontWeight = ChatStrongWeight)
                }
                status(room)
            }
        }
    }
}
