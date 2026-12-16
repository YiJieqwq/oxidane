package io.hydrion.hub.ui.chrome

import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.hydrion.hub.R
import io.hydrion.hub.ui.theme.HubShapes
import io.hydrion.hub.ui.theme.HubStyle
import io.hydrion.hub.model.Mode
import io.hydrion.hub.model.LocalAssistant
import io.hydrion.hub.ui.messages.LocalMessageStyle
import io.hydrion.hub.ui.messages.MessageTone
import io.hydrion.hub.ui.sidebar.AssistantAvatar

internal object ChatHeaderLayout {
    val MaxWidth = 900.dp
    val SidePadding = HubStyle.ExpandedChatComposerInset
    val Gap = 6.dp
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
    onExportThread: (() -> Unit)? = null, backdrop: ChatBackdrop? = null,
    profile: ThreadProfileState? = null, onControls: (() -> Unit)? = null, status: @Composable (Dp) -> Unit = {},
) {
    val chat = mode == Mode.Chat
    Box(
        Modifier.fillMaxWidth().then(backdrop?.bounds ?: Modifier).testTag("floating-header")
            .padding(start = ChatHeaderLayout.SidePadding, top = ChatHeaderLayout.TopPadding,
                end = ChatHeaderLayout.SidePadding, bottom = ChatHeaderLayout.TopPadding), contentAlignment = Alignment.CenterStart,
    ) {
        SwipeHeaderStart(lerp(ChatHeaderLayout.ActionSize, 50.dp, fraction), fraction, backdrop, page, onDrawer) { onPage(0) }
        // Symmetric gutters keep the title fixed while the left button morphs on a page change.
        val sideSlot = ChatHeaderLayout.ActionSize + ChatHeaderLayout.Gap
        BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = sideSlot), contentAlignment = Alignment.CenterStart) {
            ConversationIdentity(assistant ?: LocalAssistant.Default,
                if (locked) title else stringResource(if (chat) R.string.header_new_chat else R.string.header_image_mode),
                chat, backdrop, contextUsage, contextWindow, onRename, locked, maxWidth, profile, status)
        }
        Box(Modifier.align(Alignment.CenterEnd)) {
            var more by remember(contextWindow, page) { mutableStateOf(false) }
            val colors = MaterialTheme.colorScheme
            HeaderSurface(Modifier.size(ChatHeaderLayout.ActionSize).testTag("header-actions-capsule"), backdrop) {
                Box(Modifier.fillMaxSize().testTag("header-more").combinedClickable(role = Role.Button,
                    onLongClickLabel = if (onControls != null) stringResource(R.string.panel_open_toolbox) else null,
                    onLongClick = onControls) {
                    contextWindow.open = false
                    more = true
                }, contentAlignment = Alignment.Center) {
                    Icon(Icons.Outlined.MoreVert, stringResource(R.string.header_actions),
                        Modifier.size(22.dp).testTag("header-more-icon"))
                }
            }
            DropdownMenu(expanded = more, onDismissRequest = { more = false },
                shape = HubShapes.Large, containerColor = if (colors.surface.luminance() < .5f) Color(0xFF303030) else colors.surfaceContainerHigh) {
                @Composable fun action(text: Int, glyph: Painter, click: () -> Unit) {
                    ThreadMenuItem(text, glyph) { more = false; click() }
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
                    ThreadPinAndExport(pinned, chat, onPin, onExportThread) { more = false }
                    HorizontalDivider()
                    ThreadMenuItem(R.string.history_archive, painterResource(R.drawable.ic_thread_archive), enabled = false) {}
                    ThreadMenuItem(R.string.drawer_delete, painterResource(R.drawable.lucide_trash2), tint = Color(0xFFFF6A63)) {
                        more = false
                        onDelete()
                    }
                }
            }
        }
    }
}

@Composable
internal fun ThreadMenuItem(text: Int, glyph: Painter, enabled: Boolean = true, tint: Color? = null, click: () -> Unit) {
    DropdownMenuItem(text = { Text(stringResource(text)) }, enabled = enabled,
        leadingIcon = { Icon(glyph, null, Modifier.size(19.dp), tint = tint ?: LocalContentColor.current) },
        onClick = click)
}

@Composable
internal fun ThreadPinAndExport(
    pinned: Boolean, chat: Boolean, pin: () -> Unit, export: (() -> Unit)?, dismiss: () -> Unit,
) {
    ThreadMenuItem(if (pinned) R.string.drawer_unpin else R.string.drawer_pin,
        rememberVectorPainter(Icons.Outlined.PushPin)) { dismiss(); pin() }
    if (chat) ThreadMenuItem(R.string.thread_export_current, painterResource(R.drawable.lucide_hard_drive),
        enabled = export != null) { dismiss(); export?.invoke() }
}

@Composable
private fun SwipeHeaderStart(width: Dp, f: Float, backdrop: ChatBackdrop?, page: Int, onDrawer: () -> Unit, onHome: () -> Unit) {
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
private fun ConversationIdentity(assistant: LocalAssistant, title: String, chat: Boolean, backdrop: ChatBackdrop?,
    usage: ContextUsage, window: ContextWindowState, onRename: () -> Unit, locked: Boolean, available: Dp,
    profile: ThreadProfileState?, status: @Composable (Dp) -> Unit) {
    val action = stringResource(if (!chat) R.string.header_rename_chat else if (window.open)
        R.string.context_close else R.string.context_open)
    val ratio = stringResource(R.string.context_used_of, usage.tokens?.toString() ?: stringResource(R.string.context_unmeasured),
        usage.window?.toString() ?: stringResource(R.string.context_unknown_limit))
    val reading = stringResource(usage.sourceLabel) + " · " + ratio
    val canOpen = chat || locked
    val open = { if (chat) window.open = !window.open else onRename() }
    val profileAction = stringResource(R.string.thread_overview)
    fun Modifier.enter(cover: Boolean): Modifier {
        if (profile == null) return clickable(enabled = canOpen, role = Role.Button, onClickLabel = action, onClick = open)
        return combinedClickable(role = Role.Button, onClickLabel = profileAction,
            onLongClickLabel = action.takeIf { canOpen }, onLongClick = open.takeIf { canOpen }) {
            window.open = false
            profile.show(if (cover) ProfileEntry.Avatar else ProfileEntry.Title)
        }
    }
    // Inset the visible image without shrinking the avatar's independent tap target.
    val avatarTarget = 42.dp
    val start = 2.dp
    val gap = 6.dp
    val end = 16.dp
    val room = (available - start - avatarTarget - gap - end).coerceAtLeast(0.dp)
    val style = LocalMessageStyle.current
    val liveGlass = backdrop != null && style.tone == MessageTone.Dark && style.blueGlassHeader
    val statusInk = when {
        style.tone != MessageTone.Dark -> if (style.blueGlassHeader) Color(0xFF405F7B) else Color(0xFF555B63)
        liveGlass -> Color(0xFFD2DFEC)
        style.blueGlassHeader -> Color(0xFFA6B6C7)
        else -> Color(0xFFB1B2B6)
    }
    HeaderSurface(Modifier.widthIn(max = available).testTag("header-identity")
        .onGloballyPositioned { window.anchor = it.boundsInRoot() }, backdrop, textGlass = liveGlass) {
        // Inset, avatar gutter and trailing padding belong to the same capsule.
        if (profile != null) Spacer(Modifier.matchParentSize().clearAndSetSemantics {}.enter(false))
        Row(Modifier.heightIn(min = ChatHeaderLayout.ActionSize).padding(start = start, end = end)
            .then(if (profile?.active == true && !profile.fadingBack) Modifier.alpha(0f) else Modifier),
            verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(avatarTarget).testTag("header-assistant-avatar").clip(CircleShape)
                .enter(true)
                .semantics {
                    contentDescription = assistant.name
                    if (chat) stateDescription = reading
                }, contentAlignment = Alignment.Center) {
                Box(Modifier.onGloballyPositioned { profile?.portrait = it.boundsInRoot() }) {
                    AssistantAvatar(assistant, 36.dp)
                }
            }
            Spacer(Modifier.width(gap))
            // Size to the wider line. Both rows keep the full resulting touch width,
            // including the space after a short title above a longer status.
            Column(Modifier.weight(1f, fill = false).width(IntrinsicSize.Max)) {
                Box(Modifier.fillMaxWidth().testTag("conversation-chip")
                    .enter(false)
                    .height(with(LocalDensity.current) { 22.sp.toDp().coerceAtLeast(22.dp) }),
                    contentAlignment = Alignment.BottomStart) {
                    Text(title, Modifier.wrapContentHeight(unbounded = true)
                        .onGloballyPositioned { profile?.title = it.boundsInRoot() }, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        fontSize = 15.sp, lineHeight = 18.sp, letterSpacing = 0.sp, fontWeight = FontWeight.Medium)
                }
                CompositionLocalProvider(LocalContentColor provides statusInk) { status(room) }
            }
        }
    }
}
