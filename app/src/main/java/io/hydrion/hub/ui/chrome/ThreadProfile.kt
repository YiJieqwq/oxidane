package io.hydrion.hub.ui.chrome

import android.animation.ValueAnimator
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.stopScroll
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.hydrion.hub.R
import io.hydrion.hub.model.Conversation
import io.hydrion.hub.model.HubViewModel
import io.hydrion.hub.model.LocalAssistant
import io.hydrion.hub.model.Mode
import io.hydrion.hub.ui.behindToolsPage
import io.hydrion.hub.ui.composer.*
import io.hydrion.hub.ui.messages.LocalMessageStyle
import io.hydrion.hub.ui.messages.rememberPlainTextCopier
import io.hydrion.hub.ui.settings.AssistantTab
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

internal enum class ProfileEntry { Avatar, Title }

@Stable
internal class ThreadProfileState {
    var portrait by mutableStateOf(Rect.Zero)
    var title by mutableStateOf(Rect.Zero)
    var entry by mutableStateOf<ProfileEntry?>(null)
        private set
    var closing by mutableStateOf(false)
        private set
    var fadingBack by mutableStateOf(false)
        private set
    val active get() = entry != null

    fun show(from: ProfileEntry) {
        if (active) return
        entry = from
        closing = false
        fadingBack = false
    }

    fun close() { closing = true }
    fun fadeBack() { fadingBack = true }
    fun returned() { entry = null }
}

private val ProfileEasing = CubicBezierEasing(.25f, .06f, .18f, 1f)

@Composable
internal fun ThreadProfile(
    vm: HubViewModel, profile: ThreadProfileState, panel: WorkspacePanelState,
    chat: Conversation, assistant: LocalAssistant, title: String, environment: String?, ready: Boolean?,
    connection: ConnectionInfo, usage: ContextUsage, onRename: (() -> Unit)?,
    configureAgent: ((AssistantTab) -> Unit)?, historyTokens: Long?,
    permissions: (@Composable () -> Unit)?,
    onPin: (() -> Unit)? = null, onExportThread: (() -> Unit)? = null,
) {
    val entry = profile.entry ?: return
    val showMore = onRename != null || onPin != null
    // The visit itself isn't restored. A saved offset from a dismissed profile
    // must not be claimed by the next tap on the title.
    val scroll = remember { ScrollState(0) }
    val scope = rememberCoroutineScope()
    val expansion = remember { ProfileExpansion(entry == ProfileEntry.Avatar, scope) }
    val photo = animateFloatAsState(if (expansion.expanded) 1f else 0f, ProfileMorph, label = "Profile photo")
    LaunchedEffect(scroll) {
        scroll.interactionSource.interactions.collect { if (it is DragInteraction.Cancel) expansion.release() }
    }
    val reveal = remember { Animatable(0f) }
    val exit = remember { Animatable(0f) }
    var subagents by remember(assistant.id) { mutableStateOf(false) }
    val closing = profile.closing
    val interactive by remember { derivedStateOf { !profile.closing && reveal.value == 1f } }
    // Reverse the flight only for the resting circle. A cover or a scrolled
    // profile dissolves in place, without first jumping to the top.
    LaunchedEffect(closing) {
        if (closing) scroll.stopScroll(MutatePriority.PreventUserInput)
        when {
            !ValueAnimator.areAnimatorsEnabled() -> reveal.snapTo(if (closing) 0f else 1f)
            !closing -> reveal.animateTo(1f, tween(240, easing = ProfileEasing))
            photo.value > 0f || expansion.fraction > 0f || scroll.value != 0 -> {
                profile.fadeBack()
                exit.animateTo(1f, tween(170, easing = ProfileEasing))
            }
            else -> reveal.animateTo(0f, tween((180 * reveal.value).roundToInt(), easing = ProfileEasing))
        }
        if (closing) profile.returned()
    }
    BackHandler { profile.close() }
    val glass = LocalMessageStyle.current.blueGlassHeader
    val scheme = MaterialTheme.colorScheme
    val top = WindowInsets.safeDrawing.only(WindowInsetsSides.Top).asPaddingValues().calculateTopPadding()
    val density = LocalDensity.current
    val barHeight = with(density) { (top + maxOf(56.dp, 36.sp.toDp() + 10.dp)).roundToPx() }
    val collapse = remember(scroll, barHeight) { ProfileCollapse(scroll, barHeight) }
    CompositionLocalProvider(LocalContentColor provides scheme.onSurface) {
        val label = stringResource(R.string.thread_overview)
        BoxWithConstraints(Modifier.fillMaxSize().testTag("thread-profile").semantics { paneTitle = label }
            .pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent() } }
            .graphicsLayer { alpha = 1f - exit.value }) {
            val side = minOf(640.dp, maxWidth, (maxHeight - ProfileActionBand).coerceAtLeast(220.dp))
            val backdrop = rememberChatBackdrop()
            val frost = remember(backdrop, collapse, scheme.background) {
                backdrop?.run {
                    Modifier.behindPinnedBar(barHeight, scheme.background) { collapse.rowsBehindBar }
                } ?: Modifier
            }
            SideEffect {
                with(density) {
                    expansion.distancePx = (side - top - CompactProfileHeight).toPx()
                    expansion.stretchLimitPx = 64.dp.toPx()
                }
            }
            val pinned by remember { derivedStateOf { scroll.value > 0 } }
            val viewportHeight = constraints.maxHeight
            val columnWidth = minOf(maxWidth, ChatHeaderLayout.MaxWidth)
            val gutter = ((columnWidth - 640.dp) / 2).coerceAtLeast(0.dp)
            val contentWidth = Modifier.align(Alignment.TopCenter).width(columnWidth)
            Spacer(Modifier.matchParentSize().graphicsLayer { alpha = reveal.value.interval(0f, .39f) }
                .background(scheme.background))
            WorkspaceDestinations(vm, panel, interactive) { actions ->
                Column(contentWidth
                    .behindToolsPage(!interactive).testTag("profile-scroll")
                    .nestedScroll(expansion)
                    .verticalScroll(scroll, enabled = interactive, flingBehavior = collapse.flingBehavior(),
                        overscrollEffect = null)
                    .layout { measurable, limits ->
                        val content = measurable.measure(limits)
                        layout(content.width, collapse.scrollHeight(content.height, viewportHeight)) {
                            content.placeRelative(0, 0)
                        }
                    }
                    .padding(horizontal = gutter)
                    .windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom))) {
                    ProfileHero(profile, { reveal.value }, assistant, title, top, side, glass, collapse,
                        expansion, photo, navigationOnCover = gutter == 0.dp, frostedBar = backdrop != null,
                        showMore = showMore, onRename = onRename, onExpand = {
                            scope.launch {
                                if (scroll.value > 0) scroll.animateScrollTo(0)
                                expansion.expand()
                            }
                        }, configureAgent = configureAgent, onSubagents = { subagents = true })
                    Column(Modifier.fillMaxWidth().graphicsLayer {
                        val p = reveal.value
                        alpha = p.interval(.36f, 1f)
                        translationY = 20.dp.toPx() * (1f - p)
                    }.then(frost).padding(start = 12.dp, end = 12.dp, top = 6.dp, bottom = 24.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        ProfileThreadId(chat.id)
                        if (chat.mode == Mode.Chat) {
                            ProfileGroup(R.string.thread_overview, "profile-thread") {
                                Box(Modifier.padding(horizontal = 12.dp)) {
                                    ThreadInformation(chat, usage, manageContext = null, detailed = true, historyTokens = historyTokens)
                                }
                            }
                        }
                        Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
                            ProfileEnvironment(environment, ready, actions)
                            ProfileConnection(connection)
                        }
                        if (permissions != null) {
                            ProfileGroup(R.string.panel_agent_permissions, "profile-permissions") { permissions() }
                        }
                    }
                }
            }
            Box(contentWidth.graphicsLayer { alpha = reveal.value.interval(0f, .5f) }
                .padding(top = top + ChatHeaderLayout.TopPadding, bottom = ChatHeaderLayout.TopPadding)
                .behindToolsPage(!interactive)) {
                ProfileNavigation(if (pinned || gutter > 0.dp) 0f else photo.value, backdrop != null,
                    profile::close, chat, onRename, onPin, onExportThread)
            }
            if (subagents && configureAgent != null) {
                SubagentStatus { subagents = false }
            }
            if (!interactive) BlockPanelTouches(Modifier.matchParentSize())
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ProfileNavigation(
    photo: Float, frosted: Boolean, back: () -> Unit, chat: Conversation,
    rename: (() -> Unit)?, pin: (() -> Unit)?, export: (() -> Unit)?,
) {
    val colors = MaterialTheme.colorScheme
    val glass = LocalMessageStyle.current.blueGlassHeader
    val shape = profileNavigationShape
    val ink = if (glass) lerp(colors.onSurface, Color.White, photo) else colors.onSurface
    val surface = if (glass) Modifier.clip(shape)
        .chromeCoating(shape, frosted, tint = colors.surfaceContainerHigh, cover = photo) else Modifier
    var menu by remember { mutableStateOf(false) }
    @Composable fun control(tag: String, click: () -> Unit, icon: @Composable () -> Unit) {
        // The glass follows the visible circle and its photo mask. The button
        // still supplies the larger minimum touch target inside this modifier.
        FilledTonalIconButton(click, modifier = surface.size(ChatHeaderLayout.ActionSize).testTag(tag),
            shape = shape,
            colors = IconButtonDefaults.filledTonalIconButtonColors(
                containerColor = if (glass) Color.Transparent else colors.surfaceContainerHigh),
            content = icon)
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = ChatHeaderLayout.SidePadding),
        horizontalArrangement = Arrangement.SpaceBetween) {
        control("profile-back", back) {
            Icon(Icons.AutoMirrored.Outlined.ArrowBack, stringResource(R.string.status_back), Modifier.size(21.dp), tint = ink)
        }
        if (rename != null || pin != null) Box {
            control("profile-more", { menu = true }) {
                Icon(Icons.Outlined.MoreVert, stringResource(R.string.header_actions), Modifier.size(22.dp), tint = ink)
            }
            DropdownMenu(menu, { menu = false }, shape = MaterialTheme.shapes.largeIncreased,
                containerColor = colors.surfaceContainerHigh) {
                if (rename != null) ThreadMenuItem(R.string.header_rename_chat, painterResource(R.drawable.ic_compose)) {
                    menu = false
                    rename()
                }
                if (pin != null) ThreadPinAndExport(chat.pinned, chat.mode == Mode.Chat, pin, export) { menu = false }
            }
        }
    }
}

@Composable
private fun SubagentStatus(close: () -> Unit) {
    AlertDialog(
        onDismissRequest = close, modifier = Modifier.testTag("profile-subagents"),
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        icon = { Icon(painterResource(R.drawable.lucide_bot), null, Modifier.size(28.dp)) },
        title = { Text(stringResource(R.string.profile_subagents)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) { AgentCollaborationPermissions(compact = true) }
        },
        confirmButton = { TextButton(close) { Text(stringResource(R.string.settings_back)) } },
    )
}

@Composable
private fun profileGroupShape(index: Int = 0, count: Int = 1): Shape =
    ListItemDefaults.segmentedShapes(index, count).shape

@Composable
private fun ProfileThreadId(id: String) {
    val copy = rememberPlainTextCopier(R.string.turn_text_copied)
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().testTag("thread-copy").clip(profileGroupShape())
        .background(colors.surfaceContainer)
        .clickable(role = Role.Button, onClickLabel = stringResource(R.string.thread_copy_id)) { copy(id) }
        .heightIn(min = 60.dp).padding(horizontal = 18.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        BoxWithConstraints(Modifier.weight(1f)) {
            val measure = rememberTextMeasurer()
            val style = LocalTextStyle.current.copy(textDirection = TextDirection.Ltr,
                textAlign = if (LocalLayoutDirection.current == LayoutDirection.Rtl) TextAlign.Right else TextAlign.Left,
                lineHeight = 20.sp, letterSpacing = 0.sp)
            // Prefer the username-sized single line. Keep wrapping available for
            // large system fonts and longer imported IDs, never shorten the value.
            val size = (16 downTo 13).firstOrNull { points ->
                measure.measure(id, style.copy(fontSize = points.sp), maxLines = 1).size.width <= constraints.maxWidth
            } ?: 12
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(id, Modifier.fillMaxWidth().testTag("profile-thread-id"), style = style, fontSize = size.sp)
                Text(stringResource(R.string.profile_thread_id), color = colors.onSurfaceVariant,
                    fontSize = minOf(13, size - 1).sp, lineHeight = 17.sp, letterSpacing = 0.sp)
            }
        }
        Icon(Icons.Outlined.ContentCopy, null, Modifier.size(20.dp), tint = colors.onSurface)
    }
}

@Composable
private fun ProfileGroup(label: Int, tag: String, shape: Shape = profileGroupShape(), trailing: @Composable () -> Unit = {},
    body: @Composable ColumnScope.() -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().testTag(tag).clip(shape)
        .background(colors.surfaceContainer)
        .padding(horizontal = 4.dp, vertical = 10.dp)) {
        Row(Modifier.fillMaxWidth().heightIn(min = 32.dp).padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(label), Modifier.weight(1f).semantics { heading() },
                style = MaterialTheme.typography.titleSmallEmphasized,
                fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                color = colors.primary, letterSpacing = 0.sp)
            trailing()
        }
        body()
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ProfileEnvironment(name: String?, ready: Boolean?, actions: WorkspaceActions) {
    val status = when (ready) {
        true -> R.string.workspace_ready
        false -> R.string.workspace_error
        null -> when {
            actions.fileOnly -> R.string.project_files_only
            name == null -> R.string.panel_unbound
            else -> R.string.profile_checking
        }
    }
    val change = stringResource(if (actions.selected) R.string.status_switch else R.string.panel_choose)
    val description = stringResource(status)
    val colors = MaterialTheme.colorScheme
    ProfileGroup(R.string.panel_work, "profile-environment", shape = profileGroupShape(0, 2), trailing = {
        Row {
            @Composable fun action(page: HostToolPage, icon: Int) {
                val slot = Modifier.size(44.dp).testTag("profile-action:${page.name}")
                FilledTonalIconButton({ actions.show(page) }, modifier = slot.padding(4.dp),
                    enabled = actions.enabled(page),
                    shapes = IconButtonDefaults.shapes(CircleShape, IconButtonDefaults.smallPressedShape),
                    colors = IconButtonDefaults.filledTonalIconButtonColors(containerColor = colors.surfaceContainerHighest,
                        contentColor = colors.onSurface, disabledContainerColor = colors.surfaceContainerHighest)) {
                    Icon(painterResource(icon), stringResource(page.label), Modifier.size(18.dp))
                }
            }
            action(HostToolPage.Settings, R.drawable.lucide_settings2)
            action(HostToolPage.Files, R.drawable.lucide_folder_open)
            action(HostToolPage.Terminal, R.drawable.lucide_terminal)
        }
    }) {
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).testTag("profile-bind")
            .clickable(enabled = actions.enabled(HostToolPage.Environment), role = Role.Button, onClickLabel = change) {
                actions.show(HostToolPage.Environment)
            }.heightIn(min = 46.dp).padding(horizontal = 12.dp).semantics {
                // The clickable row already includes the visible files-only label.
                if (status != R.string.project_files_only || name != description) stateDescription = description
            },
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            WorkspaceLabel(name ?: change, ready, Modifier.weight(1f))
            if (name != null) Text(change, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null, Modifier.size(16.dp))
        }
        HorizontalDivider(Modifier.padding(horizontal = 12.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .3f))
        UnavailablePermission(R.string.panel_network_access, compact = true)
        UnavailablePermission(R.string.panel_http_secrets, compact = true)
    }
}

@Composable
private fun ProfileConnection(connection: ConnectionInfo) {
    ProfileGroup(R.string.status_connection, "profile-connection", shape = profileGroupShape(1, 2), trailing = {
        CompositionLocalProvider(LocalTextStyle provides MaterialTheme.typography.labelMedium,
            LocalContentColor provides MaterialTheme.colorScheme.onSurfaceVariant) {
            ConnectionLabel(connection, connection.mode, Modifier)
        }
    }) { ConnectionDetails(connection) }
}
