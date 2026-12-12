package io.hydrion.hub.ui.chrome

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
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
import io.hydrion.hub.ui.messages.LocalMessageStyle
import io.hydrion.hub.ui.messages.MessageTone
import io.hydrion.hub.ui.messages.timelineScheme
import io.hydrion.hub.ui.theme.capsuleEdge
import io.hydrion.hub.ui.theme.chatControlEdge
import io.hydrion.hub.ui.theme.ChatLabelWeight
import io.hydrion.hub.ui.theme.ChatStrongWeight
import io.hydrion.hub.ui.theme.HubStyle
import io.hydrion.hub.model.Mode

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
internal fun Header(
    mode: Mode, locked: Boolean, title: String, pinned: Boolean, contextUsage: ContextUsage, environmentName: String? = null,
    onMode: (Mode) -> Unit, onDrawer: () -> Unit, onNew: () -> Unit,
    onRename: () -> Unit, onPin: () -> Unit, onFind: () -> Unit, onDelete: () -> Unit,
    contextWindow: ContextWindowState, page: Int = 0, fraction: Float = page.toFloat(), onPage: (Int) -> Unit = {},
    onExportThread: (() -> Unit)? = null,
) {
    BoxWithConstraints(
        Modifier.fillMaxWidth().testTag("floating-header")
            .padding(start = ChatHeaderLayout.SidePadding, top = ChatHeaderLayout.TopPadding,
                end = ChatHeaderLayout.SidePadding, bottom = 6.dp),
        contentAlignment = Alignment.CenterStart
    ) {
        val chatPalette = LocalMessageStyle.current.tone == MessageTone.Dark
        if (mode == Mode.Chat) {
            val left = lerp(44.dp, 56.dp, fraction)
            val right = lerp(if (locked) 101.dp else 0.dp, 44.dp, fraction)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                SwipeHeaderStart(left, fraction, chatPalette, page, onDrawer) { onPage(0) }
                Spacer(Modifier.width(8.dp))
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    if (locked || fraction > 0f) Box(Modifier.alpha(if (locked) 1f else fraction)) {
                        ConversationChip(title, mode, environmentName, contextUsage, contextWindow, onRename, chatPalette)
                    }
                }
                Spacer(Modifier.width(6.dp))
                if (right > 0.dp) SwipeHeaderEnd(right, fraction, chatPalette, page, locked, onNew, onExportThread) { onPage(1) }
            }
            if (!locked && fraction < 1f) ModePicker(mode, onMode, Modifier.align(Alignment.Center).alpha(1f - fraction), chatPalette)
        } else if (locked) {
            // Keep the same minimum text space before showing both actions.
            val compactActions = maxWidth < 262.dp + 125.dp * (LocalDensity.current.fontScale - 1f)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                DrawerButton(onDrawer, chatPalette)
                Spacer(Modifier.width(8.dp))
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    ConversationChip(title, mode, environmentName, contextUsage, contextWindow, onRename, chatPalette)
                }
                Spacer(Modifier.width(6.dp))
                ConversationActions(pinned, compactActions, onNew, onPin, onFind, onDelete, chatPalette,
                    beforeMenu = { contextWindow.open = false })
            }
        } else {
            DrawerButton(onDrawer, chatPalette)
            ModePicker(mode, onMode, Modifier.align(Alignment.Center), chatPalette)
        }
    }
}

@Composable
private fun SwipeHeaderStart(width: Dp, f: Float, chatPalette: Boolean, page: Int, onDrawer: () -> Unit, onHome: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val home = stringResource(R.string.thread_home)
    val label = if (page == 0) "打开侧栏" else home
    val tag = if (page == 0) "header-drawer-capsule" else "header-previous-page"
    Surface(Modifier.size(width, ChatHeaderLayout.ActionSize).testTag(tag).headerEdge(colors, chatPalette),
        shape = CircleShape, color = colors.capsuleFill(colors.surfaceContainerHigh, chatPalette),
        contentColor = colors.headerInk(chatPalette)) {
        Box(Modifier.fillMaxSize().clickable(role = Role.Button, onClick = if (page == 0) onDrawer else onHome)
            .semantics { contentDescription = label }, contentAlignment = Alignment.CenterStart) {
            if (f > 0f) Box(Modifier.offset(x = lerp((-12).dp, 9.dp, f)).alpha(f)) { PageArrow(false) }
            Box(Modifier.offset(x = lerp(10.dp, 27.dp, f)).size(lerp(24.dp, 20.dp, f))) {
                if (f < 1f) Icon(painterResource(R.drawable.ic_sidebar_menu), null, Modifier.fillMaxSize().alpha(1f - f))
                if (f > 0f) Icon(painterResource(R.drawable.lucide_message_circle_more), null, Modifier.fillMaxSize().alpha(f))
            }
        }
    }
}

@Composable
private fun SwipeHeaderEnd(width: Dp, f: Float, chatPalette: Boolean, page: Int, locked: Boolean,
    onNew: () -> Unit, onExportThread: (() -> Unit)?, onTimeline: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val dataLabel = stringResource(R.string.thread_data_manage)
    val unavailable = stringResource(R.string.thread_export_unavailable)
    var menu by remember(page) { mutableStateOf(false) }
    val tag = if (page == 0) "header-actions-capsule" else "header-thread-data"
    Surface(Modifier.size(width, ChatHeaderLayout.ActionSize).testTag(tag).headerEdge(colors, chatPalette),
        shape = CircleShape, color = colors.capsuleFill(colors.surfaceContainerHigh, chatPalette),
        contentColor = colors.headerInk(chatPalette)) {
        // When Home has no actions the capsule grows from zero width, with no new icon to track.
        Row(if (locked) Modifier.wrapContentWidth(Alignment.Start, unbounded = true) else Modifier,
            verticalAlignment = Alignment.CenterVertically) {
            // The capsule's leading edge moves as it narrows. Both glyphs ride that same slot.
            Box(Modifier.size(ChatHeaderLayout.ActionSize), contentAlignment = Alignment.Center) {
                if (locked && f < 1f) IconButton(onClick = onNew, modifier = Modifier.matchParentSize()) {
                    Icon(painterResource(R.drawable.ic_compose), stringResource(R.string.drawer_new),
                        Modifier.size(22.dp).alpha(1f - f).testTag("header-new-icon"))
                }
                val diskAlpha = if (locked) f else ((f - .48f) / .52f).coerceIn(0f, 1f)
                if (diskAlpha > 0f) Box(Modifier.matchParentSize().alpha(diskAlpha).then(if (page == 1 && f == 1f)
                    Modifier.clickable(enabled = onExportThread != null, role = Role.Button) { menu = true }
                        .semantics { contentDescription = dataLabel; if (onExportThread == null) stateDescription = unavailable }
                    else Modifier), contentAlignment = Alignment.Center) {
                    Icon(painterResource(R.drawable.lucide_hard_drive), null, Modifier.size(21.dp).testTag("header-data-icon"))
                    if (page == 1 && f == 1f && onExportThread != null) {
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            DropdownMenuItem(text = { Text(stringResource(R.string.thread_export_current)) },
                                onClick = { menu = false; onExportThread() })
                        }
                    }
                }
            }
            if (locked && f < 1f) Row(Modifier.alpha((1f - f / .8f).coerceAtLeast(0f)),
                verticalAlignment = Alignment.CenterVertically) {
                Spacer(Modifier.size(1.dp, 16.dp).background(LocalContentColor.current.copy(alpha = .36f)).testTag("header-action-divider"))
                TimelineAction(onTimeline)
            }
        }
    }
}

@Composable
private fun TimelineAction(onClick: () -> Unit) {
    val label = stringResource(R.string.conversation_timeline)
    Row(Modifier.height(ChatHeaderLayout.ActionSize).clickable(role = Role.Button, onClick = onClick)
        .semantics { contentDescription = label }.padding(horizontal = 9.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally), verticalAlignment = Alignment.CenterVertically) {
        Icon(painterResource(R.drawable.ic_turn_timeline), null, Modifier.size(20.dp))
        PageArrow(forward = true)
    }
}

@Composable
private fun PageArrow(forward: Boolean) {
    // Leave the same optical inset beside the arrowhead as beside the label.
    Icon(if (forward) Icons.AutoMirrored.Outlined.ArrowForward else Icons.AutoMirrored.Outlined.ArrowBack, null,
        Modifier.width(14.dp).wrapContentWidth(unbounded = true).size(18.dp))
}

@Composable
private fun DrawerButton(onClick: () -> Unit, chatPalette: Boolean) {
    val colors = MaterialTheme.colorScheme
    Surface(modifier = Modifier.testTag("header-drawer-capsule").headerEdge(colors, chatPalette), shape = CircleShape,
        color = colors.capsuleFill(colors.surfaceContainerHigh, chatPalette), contentColor = colors.onSurface) {
        IconButton(onClick = onClick, modifier = Modifier.size(ChatHeaderLayout.ActionSize)) {
            Icon(
                painterResource(R.drawable.ic_sidebar_menu),
                contentDescription = "打开侧栏", modifier = Modifier.size(24.dp), tint = colors.headerInk(chatPalette)
            )
        }
    }
}

@Composable
private fun ModePicker(mode: Mode, onMode: (Mode) -> Unit, modifier: Modifier, chatPalette: Boolean) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier.headerEdge(colors, chatPalette).clip(CircleShape).background(colors.capsuleFill(colors.surfaceContainerHighest, chatPalette))
            .selectableGroup().padding(3.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Mode.entries.forEach { option ->
            val selected = mode == option
            Box(
                Modifier.then(if (selected) Modifier.headerEdge(colors, chatPalette) else Modifier).clip(CircleShape)
                    .background(colors.capsuleFill(if (selected) colors.surface else colors.surfaceContainerHighest, chatPalette, selected))
                    .selectable(selected = selected, role = Role.Tab, onClick = { onMode(option) })
                    .defaultMinSize(minWidth = 74.dp, minHeight = 36.dp).padding(horizontal = 10.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(option.name, maxLines = 1, style = MaterialTheme.typography.bodyMedium,
                    color = if (chatPalette && colors.darkHeader) {
                        if (selected) HubStyle.DarkChatInk else HubStyle.ComposerHint
                    } else colors.onSurface, fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal)
            }
        }
    }
}

@Composable
private fun ConversationChip(
    title: String, mode: Mode, environmentName: String?, usage: ContextUsage, window: ContextWindowState, onRename: () -> Unit,
    chatPalette: Boolean,
) {
    val colors = MaterialTheme.colorScheme
    val chat = mode == Mode.Chat
    val titleColors = if (chat) timelineScheme(LocalMessageStyle.current.tone) else colors
    val detailColor = when {
        chatPalette && titleColors.darkHeader -> HubStyle.ComposerHint
        !chat -> Color(0xFFCDCDCD)
        titleColors.darkHeader -> Color(0xFFD6D6D6)
        else -> titleColors.onSurfaceVariant
    }
    val actionLabel = stringResource(if (!chat) R.string.header_rename_chat else if (window.open) R.string.context_close else R.string.context_open)
    val locked = stringResource(R.string.header_locked_mode)
    Column(
        Modifier.widthIn(max = 290.dp).testTag("conversation-chip")
            .then(if (chat) Modifier.onGloballyPositioned { window.anchor = it.boundsInRoot() } else Modifier)
            .headerEdge(titleColors, chatPalette).clip(CircleShape).background(titleColors.capsuleFill(titleColors.surfaceContainerHigh, chatPalette))
            .clickable(role = Role.Button, onClickLabel = actionLabel) { if (chat) window.open = !window.open else onRename() }
            .semantics { stateDescription = locked }
            .heightIn(min = 44.dp).padding(start = 20.dp, top = 4.dp, end = 16.dp, bottom = 4.dp),
        verticalArrangement = Arrangement.Center
    ) {
        Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 13.sp,
            lineHeight = 16.sp, fontWeight = if (chat) ChatStrongWeight else FontWeight.SemiBold, color = titleColors.headerInk(chatPalette))
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            if (mode == Mode.Chat) {
                Icon(painterResource(R.drawable.ic_header_environment), null, Modifier.size(14.dp), tint = detailColor)
                Text(environmentName ?: stringResource(R.string.header_not_bound), Modifier.weight(1f, fill = false),
                    maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 12.sp, lineHeight = 16.sp,
                    fontWeight = ChatLabelWeight, color = detailColor)
            } else {
                Icon(Icons.Outlined.Lock, "已锁定", Modifier.size(11.dp), tint = detailColor)
                Text(mode.name, fontSize = 12.sp, lineHeight = 16.sp, maxLines = 1, color = detailColor)
            }
            val ratio = stringResource(R.string.context_used_of, usage.tokens?.toString() ?: stringResource(R.string.context_unmeasured),
                usage.window?.toString() ?: stringResource(R.string.context_unknown_limit))
            val reading = stringResource(usage.sourceLabel) + " · " + ratio
            val indicator = Modifier.size(if (chat) 14.dp else 11.dp).testTag(if (chat) "context-usage-icon" else "context-usage-ring")
                .semantics { stateDescription = reading }
            if (chat) Icon(painterResource(R.drawable.ic_context_management), null, indicator, tint = detailColor)
            else if (usage.share(usage.tokens) == null) Spacer(indicator.border(1.6.dp, detailColor, CircleShape))
            else CircularProgressIndicator(
                progress = { usage.fraction }, modifier = indicator,
                strokeWidth = 1.6.dp,
                color = if (usage.high) Color(0xFFEF4444) else Color(0xFF3B82F6), trackColor = Color.White, strokeCap = StrokeCap.Butt,
                gapSize = 0.dp
            )
            usage.label?.let { Text(it, fontSize = 12.sp, lineHeight = 16.sp, maxLines = 1,
                fontWeight = if (chat) ChatLabelWeight else null, color = detailColor) }
        }
    }
}

@Composable
private fun ConversationActions(
    pinned: Boolean, compact: Boolean, onNew: () -> Unit, onPin: () -> Unit, onFind: () -> Unit, onDelete: () -> Unit,
    chatPalette: Boolean, beforeMenu: () -> Unit
) {
    var more by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    Surface(modifier = Modifier.testTag("header-actions-capsule").headerEdge(colors, chatPalette), shape = CircleShape,
        color = colors.capsuleFill(colors.surfaceContainerHigh, chatPalette), contentColor = colors.onSurface) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (!compact) IconButton(onClick = onNew, modifier = Modifier.size(ChatHeaderLayout.ActionSize)) {
                Icon(painterResource(R.drawable.ic_compose), stringResource(R.string.drawer_new), Modifier.size(22.dp), tint = colors.headerInk(chatPalette))
            }
            Box {
                val moreWidth = if (compact) 40.dp else ChatHeaderLayout.ActionSize
                IconButton(onClick = { beforeMenu(); more = true }, modifier = Modifier.size(moreWidth, ChatHeaderLayout.ActionSize)) {
                    Icon(Icons.Outlined.MoreVert, "更多会话操作", Modifier.size(23.dp), tint = colors.headerInk(chatPalette))
                }
                DropdownMenu(expanded = more, onDismissRequest = { more = false }) {
                    if (compact) DropdownMenuItem(text = { Text("新建会话") },
                        onClick = { more = false; onNew() })
                    DropdownMenuItem(text = { Text(if (pinned) "取消置顶" else "置顶") },
                        onClick = { more = false; onPin() })
                    DropdownMenuItem(text = { Text("查找聊天内容") },
                        onClick = { more = false; onFind() })
                    DropdownMenuItem(text = { Text("删除会话") },
                        onClick = { more = false; onDelete() })
                }
            }
        }
    }
}
