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
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.gestures.stopScroll
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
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
import io.hydrion.hub.ui.messages.LocalMessageStyleStore
import io.hydrion.hub.ui.messages.MessageTone
import io.hydrion.hub.ui.messages.rememberPlainTextCopier
import io.hydrion.hub.ui.messages.timelineScheme
import io.hydrion.hub.ui.settings.AssistantTab
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

internal enum class ProfileEntry { Avatar, Title, Environment, Connection }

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
    configureAgent: ((AssistantTab) -> Unit)?, manageContext: (() -> Unit)?,
    permissions: (@Composable () -> Unit)?,
) {
    val entry = profile.entry ?: return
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
    val destination = remember { BringIntoViewRequester() }
    var seeking by remember { mutableStateOf(entry == ProfileEntry.Environment || entry == ProfileEntry.Connection) }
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
    // Only direct status taps should scroll on entry. Restore ordinary focus
    // scrolling as soon as the one request finishes or a gesture interrupts it.
    LaunchedEffect(entry, interactive) {
        if (interactive && seeking) {
            try { destination.bringIntoView() } finally { seeking = false }
        }
    }
    BackHandler { profile.close() }
    val style = LocalMessageStyle.current
    val glass = style.blueGlassHeader
    val colors = timelineScheme(style.tone)
    val scheme = when {
        !glass -> colors.copy(background = if (style.tone == MessageTone.Dark) Color(0xFF101010) else Color(0xFFF2F2F5),
            surfaceContainerHigh = if (style.tone == MessageTone.Dark) Color(0xFF242424) else Color.White)
        style.tone == MessageTone.Dark -> colors.copy(
            background = Color(0xFF14181D), surfaceContainerHigh = Color(0xFF1F252C),
            surfaceContainerHighest = Color(0xFF2B333C),
            surfaceVariant = Color(0xFF333D47), onSurface = Color(0xFFF1F4F7),
            onSurfaceVariant = Color(0xFF9CAAB8), outlineVariant = Color(0xFF495764), primary = Color(0xFF99C9ED))
        else -> colors.copy(background = Color(0xFFEAF2FA), surfaceContainerHigh = Color.White)
    }
    val top = WindowInsets.safeDrawing.only(WindowInsetsSides.Top).asPaddingValues().calculateTopPadding()
    val density = LocalDensity.current
    val barHeight = with(density) { (top + maxOf(56.dp, 36.sp.toDp() + 10.dp)).roundToPx() }
    val collapse = remember(scroll, barHeight) { ProfileCollapse(scroll, barHeight) }
    val normal = LocalBringIntoViewSpec.current
    val focusScroll = if (seeking) remember(collapse, normal) { collapse.statusEntry(normal) } else normal
    MaterialTheme(colorScheme = scheme) {
        CompositionLocalProvider(LocalContentColor provides scheme.onSurface, LocalBringIntoViewSpec provides focusScroll) {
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
                            expansion, photo, navigationOnCover = gutter == 0.dp, frostedBar = backdrop != null, onExpand = {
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
                                        ThreadInformation(chat, usage, manageContext, detailed = true)
                                    }
                                }
                            }
                            fun target(page: ProfileEntry) = if (entry == page)
                                Modifier.bringIntoViewRequester(destination) else Modifier
                            ProfileEnvironment(environment, ready, actions, target(ProfileEntry.Environment))
                            ProfileConnection(connection, target(ProfileEntry.Connection))
                            if (permissions != null) {
                                ProfileGroup(R.string.panel_agent_context, "profile-agent-context") {
                                    AgentContextRows(configureAgent)
                                }
                                ProfileGroup(R.string.panel_agent_permissions, "profile-permissions") { permissions() }
                            }
                        }
                    }
                }
                Box(contentWidth.graphicsLayer { alpha = reveal.value.interval(0f, .5f) }
                    .padding(top = top + ChatHeaderLayout.TopPadding, bottom = ChatHeaderLayout.TopPadding)
                    .behindToolsPage(!interactive)) {
                    ProfileNavigation(if (pinned || gutter > 0.dp) 0f else photo.value, profile::close, onRename,
                        configureAgent?.let { configure -> { configure(AssistantTab.Basic) } })
                }
                if (subagents && configureAgent != null) {
                    SubagentStatus { subagents = false }
                }
                if (!interactive) BlockPanelTouches(Modifier.matchParentSize())
            }
        }
    }
}

@Composable
internal fun profileButtonSurface(photo: Float, glass: Boolean): Color {
    // Buttons sit along the outer edges. Keep their solid surface until the
    // expanding portrait reaches them, so the page never shows through.
    val coverage = ((photo - .72f) / .28f).coerceIn(0f, 1f)
    return if (glass) lerp(MaterialTheme.colorScheme.surfaceContainerHighest, Color(0x7506090D), coverage)
    else lerp(MaterialTheme.colorScheme.surfaceContainerHigh, Color(0xFF303030), coverage)
}

@Composable
private fun ProfileNavigation(photo: Float, back: () -> Unit, rename: (() -> Unit)?, configure: (() -> Unit)?) {
    val colors = MaterialTheme.colorScheme
    val style = LocalMessageStyle.current
    val store = LocalMessageStyleStore.current
    val ink = lerp(colors.onSurface, Color.White, photo)
    val fill = profileButtonSurface(photo, style.blueGlassHeader)
    var menu by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(horizontal = ChatHeaderLayout.SidePadding),
        horizontalArrangement = Arrangement.SpaceBetween) {
        val slot = Modifier.size(ChatHeaderLayout.ActionSize).clip(CircleShape).background(fill)
        IconButton(back, slot.testTag("profile-back")) {
            Icon(Icons.AutoMirrored.Outlined.ArrowBack, stringResource(R.string.status_back), Modifier.size(21.dp), tint = ink)
        }
        Box {
            IconButton({ menu = true }, slot.testTag("profile-more")) {
                Icon(Icons.Outlined.MoreVert, stringResource(R.string.header_actions), Modifier.size(22.dp), tint = ink)
            }
            DropdownMenu(menu, { menu = false }, shape = RoundedCornerShape(20.dp), containerColor = colors.surfaceContainerHigh) {
                if (rename != null) DropdownMenuItem(text = { Text(stringResource(R.string.header_rename_chat)) },
                    onClick = { menu = false; rename() })
                if (configure != null) DropdownMenuItem(text = { Text(stringResource(R.string.assistant_detail)) },
                    onClick = { menu = false; configure() })
                if (rename != null || configure != null) HorizontalDivider()
                Text(stringResource(R.string.profile_appearance), Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                    style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                listOf(true, false).forEach { glass ->
                    DropdownMenuItem(text = { Text(stringResource(if (glass) R.string.header_glass else R.string.header_gray)) },
                        trailingIcon = { if (style.blueGlassHeader == glass) Icon(Icons.Outlined.Check, null, Modifier.size(18.dp)) },
                        modifier = Modifier.testTag(if (glass) "profile-glass" else "profile-solid"),
                        onClick = { store.update { it.copy(blueGlassHeader = glass) }; menu = false })
                }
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
private fun ProfileThreadId(id: String) {
    val copy = rememberPlainTextCopier(R.string.turn_text_copied)
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().testTag("thread-copy").clip(RoundedCornerShape(16.dp))
        .background(colors.surfaceContainerHigh)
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
        Icon(Icons.Outlined.ContentCopy, null, Modifier.size(20.dp))
    }
}

@Composable
private fun ProfileGroup(label: Int, tag: String, modifier: Modifier = Modifier, trailing: @Composable () -> Unit = {},
    body: @Composable ColumnScope.() -> Unit) {
    val colors = MaterialTheme.colorScheme
    val style = LocalMessageStyle.current
    val accent = if (!style.blueGlassHeader && style.tone == MessageTone.Dark) Color(0xFFB2C5DE) else colors.primary
    Column(modifier.fillMaxWidth().testTag(tag).clip(RoundedCornerShape(16.dp))
        .background(colors.surfaceContainerHigh).padding(horizontal = 4.dp, vertical = 6.dp)) {
        Row(Modifier.fillMaxWidth().heightIn(min = 32.dp).padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(label), Modifier.weight(1f).semantics { heading() }, fontSize = 12.sp,
                fontWeight = FontWeight.Medium, color = accent, letterSpacing = 0.sp)
            trailing()
        }
        body()
    }
}

@Composable
private fun ProfileEnvironment(name: String?, ready: Boolean?, actions: WorkspaceActions, modifier: Modifier) {
    val status = when (ready) {
        true -> R.string.workspace_ready
        false -> R.string.workspace_error
        null -> if (name == null) R.string.panel_unbound else R.string.profile_checking
    }
    val change = stringResource(if (actions.selected) R.string.status_switch else R.string.panel_choose)
    val description = stringResource(status)
    ProfileGroup(R.string.panel_work, "profile-environment", modifier, trailing = {
        Row {
            @Composable fun action(page: HostToolPage, icon: Int) {
                IconButton({ actions.show(page) }, Modifier.size(44.dp).testTag("profile-action:${page.name}"),
                    enabled = actions.enabled(page),
                    colors = IconButtonDefaults.iconButtonColors(contentColor = MaterialTheme.colorScheme.onSurfaceVariant)) {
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
            }.heightIn(min = 46.dp).padding(horizontal = 12.dp).semantics { stateDescription = description },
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
private fun ProfileConnection(connection: ConnectionInfo, modifier: Modifier) {
    ProfileGroup(R.string.status_connection, "profile-connection", modifier, trailing = {
        CompositionLocalProvider(LocalTextStyle provides MaterialTheme.typography.labelMedium,
            LocalContentColor provides MaterialTheme.colorScheme.onSurfaceVariant) {
            ConnectionLabel(connection, connection.mode, Modifier)
        }
    }) { ConnectionDetails(connection) }
}
