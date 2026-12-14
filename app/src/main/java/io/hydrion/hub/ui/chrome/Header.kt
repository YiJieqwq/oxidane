package io.hydrion.hub.ui.chrome

import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.ui.zIndex
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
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
import io.hydrion.hub.ui.messages.LocalMessageStyle
import io.hydrion.hub.ui.messages.MessageTone
import io.hydrion.hub.ui.messages.timelineScheme
import io.hydrion.hub.ui.theme.capsuleEdge
import io.hydrion.hub.ui.theme.chatControlEdge
import io.hydrion.hub.ui.theme.ChatLabelWeight
import io.hydrion.hub.ui.theme.ChatStrongWeight
import io.hydrion.hub.ui.theme.HubStyle
import io.hydrion.hub.ui.theme.HubShapes
import io.hydrion.hub.model.Mode
import io.hydrion.hub.model.LocalAssistant
import io.hydrion.hub.ui.sidebar.AssistantAvatar

internal object ChatHeaderLayout {
    val MaxWidth = 900.dp
    val SidePadding = 14.dp
    val TopPadding = 12.dp
    val ActionSize = 44.dp
}

private val DarkCapsuleFill = Color(0xFF303030)
private val DarkCapsuleBorder = Color(0xFF4F4F4F)
private const val BorderWidthPx = 2f

private val ColorScheme.darkHeader get() = surface.luminance() < onSurface.luminance()
private fun ColorScheme.capsuleFill(light: Color, chatPalette: Boolean, selected: Boolean = false) = when {
    !darkHeader -> light
    !chatPalette -> DarkCapsuleFill
    selected -> HubStyle.DarkSelectedChatControl
    else -> HubStyle.DarkChatControl
}

private fun ColorScheme.headerInk(chatPalette: Boolean) = when {
    !darkHeader -> onSurface
    chatPalette -> HubStyle.DarkChatInk
    else -> Color.White
}

private fun Modifier.headerEdge(colors: ColorScheme, chatPalette: Boolean): Modifier {
    if (!colors.darkHeader) return capsuleEdge()
    if (chatPalette) return chatControlEdge()
    val rim = DarkCapsuleBorder
    return drawWithContent {
        drawContent()
        // Align both edges of the stroke to the pixel grid at every display density.
        val diameter = size.minDimension - BorderWidthPx
        if (diameter > 0f) drawRoundRect(
            color = rim, topLeft = Offset(BorderWidthPx / 2, BorderWidthPx / 2),
            size = Size(size.width - BorderWidthPx, size.height - BorderWidthPx),
            cornerRadius = CornerRadius(diameter / 2f), style = Stroke(BorderWidthPx),
        )
    }
}

@Composable
private fun HeaderButton(modifier: Modifier, chat: Boolean, chatPalette: Boolean, content: @Composable () -> Unit) {
    val colors = if (chat) timelineScheme(LocalMessageStyle.current.tone) else MaterialTheme.colorScheme
    Surface(if (chat) modifier else modifier.headerEdge(colors, chatPalette),
        shape = CircleShape, color = if (chat) Color.Transparent else colors.capsuleFill(colors.surfaceContainerHigh, chatPalette),
        contentColor = colors.headerInk(chatPalette), content = content)
}

@Composable
internal fun Header(
    mode: Mode, locked: Boolean, title: String, pinned: Boolean, contextUsage: ContextUsage, assistant: LocalAssistant? = null,
    onMode: (Mode) -> Unit, onDrawer: () -> Unit, onNew: () -> Unit,
    onRename: () -> Unit, onPin: () -> Unit, onFind: () -> Unit, onDelete: () -> Unit,
    contextWindow: ContextWindowState, page: Int = 0, fraction: Float = page.toFloat(), onPage: (Int) -> Unit = {},
    onExportThread: (() -> Unit)? = null,
) {
    val chatPalette = LocalMessageStyle.current.tone == MessageTone.Dark
    val chat = mode == Mode.Chat
    Box(
        Modifier.fillMaxWidth().testTag("floating-header")
            .padding(start = ChatHeaderLayout.SidePadding, top = ChatHeaderLayout.TopPadding,
                end = ChatHeaderLayout.SidePadding, bottom = 6.dp),
    ) {
        SwipeHeaderStart(lerp(44.dp, 56.dp, fraction), fraction, chat, chatPalette, page, onDrawer) { onPage(0) }
        // Symmetric gutters keep the title fixed while the left button morphs on a page change.
        Box(Modifier.fillMaxWidth().padding(horizontal = 62.dp), contentAlignment = Alignment.TopCenter) {
            ConversationIdentity(assistant ?: LocalAssistant.Default,
                if (locked) title else stringResource(if (chat) R.string.header_new_chat else R.string.header_image_mode),
                chat, chatPalette, contextUsage, contextWindow, onRename, locked)
        }
        Box(Modifier.align(Alignment.TopEnd)) {
            var more by remember(contextWindow, page) { mutableStateOf(false) }
            val colors = MaterialTheme.colorScheme
            HeaderButton(Modifier.size(ChatHeaderLayout.ActionSize).testTag("header-actions-capsule"), chat, chatPalette) {
                IconButton(onClick = { contextWindow.open = false; more = true }) {
                    val icon = if (chat) painterResource(R.drawable.lucide_ellipsis) else rememberVectorPainter(Icons.Outlined.MoreVert)
                    Icon(icon, stringResource(R.string.header_actions),
                        Modifier.size(if (chat) 21.dp else 23.dp).testTag("header-more-icon"))
                }
            }
            DropdownMenu(expanded = more, onDismissRequest = { more = false },
                shape = HubShapes.Large, containerColor = colors.capsuleFill(colors.surfaceContainerHigh, chatPalette)) {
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
private fun SwipeHeaderStart(width: Dp, f: Float, chat: Boolean, chatPalette: Boolean, page: Int, onDrawer: () -> Unit, onHome: () -> Unit) {
    val home = stringResource(R.string.thread_home)
    val label = if (page == 0) "打开侧栏" else home
    val tag = if (page == 0) "header-drawer-capsule" else "header-previous-page"
    HeaderButton(Modifier.size(width, ChatHeaderLayout.ActionSize).testTag(tag), chat, chatPalette) {
        Box(Modifier.fillMaxSize().clickable(role = Role.Button, onClick = if (page == 0) onDrawer else onHome)
            .semantics { contentDescription = label }, contentAlignment = Alignment.CenterStart) {
            if (f > 0f) Box(Modifier.offset(x = lerp((-12).dp, 8.dp, f)).alpha(f)) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, null, Modifier.size(18.dp)) }
            Box(Modifier.offset(x = lerp(10.dp, 26.dp, f)).size(lerp(24.dp, 20.dp, f))) {
                if (f < 1f) Icon(painterResource(R.drawable.ic_sidebar_menu), null, Modifier.fillMaxSize().alpha(1f - f))
                if (f > 0f) Icon(painterResource(R.drawable.lucide_message_circle_more), null, Modifier.fillMaxSize().alpha(f))
            }
        }
    }
}

@Composable
private fun ConversationIdentity(assistant: LocalAssistant, title: String, chat: Boolean, chatPalette: Boolean,
    usage: ContextUsage, window: ContextWindowState, onRename: () -> Unit, locked: Boolean) {
    val colors = if (chat) timelineScheme(LocalMessageStyle.current.tone) else MaterialTheme.colorScheme
    val action = stringResource(if (!chat) R.string.header_rename_chat else if (window.open)
        R.string.context_close else R.string.context_open)
    val ratio = stringResource(R.string.context_used_of, usage.tokens?.toString() ?: stringResource(R.string.context_unmeasured),
        usage.window?.toString() ?: stringResource(R.string.context_unknown_limit))
    val reading = stringResource(usage.sourceLabel) + " · " + ratio
    // On short screens this also leaves space for the summary above an open IME.
    val compact = LocalConfiguration.current.screenHeightDp <= 680
    val diameter = if (compact) 36.dp else if (chat) 48.dp else 64.dp
    val overlap = if (chat) 0.dp else if (compact) 4.dp else 6.dp
    val canOpen = chat || locked
    val open = { if (chat) window.open = !window.open else onRename() }
    Column(Modifier.widthIn(max = 290.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(-overlap)) {
        Box(Modifier.zIndex(1f).testTag("header-assistant-avatar").clip(CircleShape).background(colors.surface)
            .clickable(enabled = canOpen, role = Role.Button, onClickLabel = action, onClick = open)
            .semantics {
                contentDescription = assistant.name
                if (chat) stateDescription = reading
            }) { AssistantAvatar(assistant, diameter) }
        val base = colors.capsuleFill(colors.surfaceContainerHigh, chatPalette)
        Box(Modifier.testTag("conversation-chip")
            .then(if (chat) Modifier.onGloballyPositioned { window.anchor = it.boundsInRoot() } else Modifier)
            .clip(CircleShape)
            .then(if (chat) Modifier else Modifier
                .background(base.copy(alpha = if (colors.darkHeader) .86f else .91f))
                .border(.65.dp, colors.onSurface.copy(alpha = if (colors.darkHeader) .16f else .13f), CircleShape))
            .clickable(enabled = canOpen, role = Role.Button, onClickLabel = action, onClick = open)
            .heightIn(min = if (compact) 26.dp else if (chat) 32.dp else 38.dp)
            .padding(horizontal = 12.dp, vertical = 2.dp), contentAlignment = Alignment.Center) {
            Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = if (compact || chat) 14.sp else 16.sp,
                lineHeight = if (compact) 18.sp else if (chat) 20.sp else 21.sp,
                letterSpacing = 0.sp, fontWeight = if (chat) ChatLabelWeight else ChatStrongWeight, color = colors.headerInk(chatPalette))
        }
    }
}
