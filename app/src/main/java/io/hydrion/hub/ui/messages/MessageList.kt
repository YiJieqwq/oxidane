package io.hydrion.hub.ui.messages

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextMotion
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.offset
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.round
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.hydrion.hub.ui.ChatReadingAnchor
import io.hydrion.hub.ui.LocalConversationReading
import io.hydrion.hub.ui.VerticalDisclosure
import io.hydrion.hub.ui.readingKey
import io.hydrion.hub.model.*
import io.hydrion.hub.R
import io.hydrion.hub.provider.DEEPSEEK_PROVIDER_ID
import io.hydrion.hub.ui.profile.LocalProfileStore
import io.hydrion.hub.ui.sidebar.AssistantAvatar
import io.hydrion.hub.ui.profile.ProfileAvatar
import io.hydrion.hub.ui.theme.HubShapes
import io.hydrion.hub.ui.theme.HubStyle
import io.hydrion.hub.ui.theme.IonMark
import io.hydrion.hub.ui.theme.ChatMessageWeight
import io.hydrion.hub.ui.theme.forChatText
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import java.text.DateFormat
import java.util.Date
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

fun matchingMessages(state: HubState, query: String): List<String> {
    val needle = query.trim()
    if (needle.isEmpty()) return emptyList()
    return state.current.messages.filter { message ->
        message.containsVisibleBody(needle) ||
            message.thought.contains(needle, ignoreCase = true) ||
            message.tool?.contains(needle, ignoreCase = true) == true ||
            message.toolCalls.any { it.name.contains(needle, ignoreCase = true) } ||
            message.translation?.text?.contains(needle, ignoreCase = true) == true ||
            message.error?.contains(needle, ignoreCase = true) == true ||
            (message.role == Role.User && message.attachments.any { it.name.contains(needle, ignoreCase = true) })
    }.map { it.id }
}

private data class RestingTop(
    val rowCount: Int, val index: Int, val offset: Int, val atEnd: Boolean,
    val viewport: IntSize, val before: Int, val after: Int,
) {
    fun precedes(other: RestingTop) = rowCount == other.rowCount &&
        (index < other.index || index == other.index && offset < other.offset)

    fun sameViewport(other: RestingTop) =
        viewport == other.viewport && before == other.before && after == other.after
}

@Composable
fun MessageList(
    vm: HubViewModel,
    state: HubState,
    searchQuery: String,
    match: String?,
    searchJump: Long,
    modifier: Modifier = Modifier,
    floatingBars: PaddingValues = PaddingValues(0.dp),
    composerBoundsInWindow: () -> IntRect? = { null },
    previewJumps: Flow<String> = emptyFlow(),
    headerBottomGap: Dp = 0.dp,
    stickerSource: Modifier? = null,
) {
    val messages = state.current.messages
    // The generation flag scans the transcript. Share it across rows for this list of messages.
    val busy = remember(messages) { state.isGenerating }
    val chat = state.current.mode == Mode.Chat
    val zone = if (chat) rememberChatZone() else null
    LaunchedEffect(state.current.id, messages) { vm.translations.retain(state.current.id, messages) }
    DisposableEffect(state.current.id) {
        onDispose { vm.translations.retain(state.current.id, emptyList()) }
    }
    val needle = searchQuery.trim()
    val finding by rememberUpdatedState(needle.isNotEmpty())
    val list = rememberLazyListState()
    var followBottom by rememberSaveable { mutableStateOf(true) }
    var lastRest by remember(list, chat) { mutableStateOf<RestingTop?>(null) }
    // A drag/fling away from the end takes ownership of the viewport until the user returns.
    LaunchedEffect(list, chat) {
        var wasMoving = false
        snapshotFlow {
            val moving = list.isScrollInProgress
            // An instant scroll can finish between observations. Read offsets only at rest.
            val top = if (chat && !moving) with(list.layoutInfo) {
                RestingTop(totalItemsCount, list.firstVisibleItemIndex, list.firstVisibleItemScrollOffset,
                    !list.canScrollForward, viewportSize, beforeContentPadding, afterContentPadding)
            } else null
            Triple(moving, list.canScrollForward, top)
        }.collect { (moving, hasMore, top) ->
            val previous = lastRest
            when {
                moving -> followBottom = !hasMore
                wasMoving && !hasMore && list.lastScrolledForward -> followBottom = true
                hasMore && previous?.atEnd == true && top != null && top.precedes(previous) -> followBottom = false
                previous?.atEnd == false && top != null && previous.sameViewport(top) -> {
                    // Only a forward move can rejoin the end. While a query suspends the
                    // automatic tail request, a jump elsewhere also owns the reading position.
                    if (top.atEnd && previous.precedes(top)) followBottom = true
                    else if (finding && hasMore && (top.precedes(previous) || previous.precedes(top)))
                        followBottom = false
                }
            }
            lastRest = top
            wasMoving = moving
        }
    }
    val latestMessages by rememberUpdatedState(messages)
    fun locate(id: String) {
        val index = latestMessages.indexOfFirst { it.id == id }
        if (index >= 0) {
            lastRest = null // An explicit target owns its position even when it happens to fit at the end.
            followBottom = false
            list.requestScrollToItem(index)
        }
    }
    val reading = LocalConversationReading.current
    DisposableEffect(reading, list, chat) {
        if (reading != null) {
            reading.captureChat = {
                val rows = latestMessages
                val first = list.firstVisibleItemIndex
                val visible = list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == first }
                rows.getOrNull(first)?.takeIf { it.id == visible?.key }?.let { msg ->
                    val head = (first downTo 0).first { it == 0 || rows[it].role == Role.User }
                    ChatReadingAnchor(msg.id, list.firstVisibleItemScrollOffset, rows[head].chatTurnId(), followBottom && !list.canScrollForward)
                }
            }
            reading.restoreChat = { anchor ->
                if (anchor.following) {
                    // The last reply may have grown while Timeline was visible.
                    if (list.canScrollForward) list.requestScrollToItem(latestMessages.size)
                } else {
                    val row = latestMessages.indexOfFirst { it.id == anchor.message }
                    if (row >= 0 && (row != list.firstVisibleItemIndex || anchor.offset != list.firstVisibleItemScrollOffset)) {
                        lastRest = null
                        list.requestScrollToItem(row, anchor.offset)
                    }
                }
                followBottom = anchor.following
            }
            reading.locateChat = { turn ->
                val messageId = turn.removePrefix("turn:")
                val row = latestMessages.indexOfFirst { it.id == messageId }
                if (row >= 0) {
                    lastRest = null
                    followBottom = false
                    list.scrollToItem(row)
                    // A jump can finish between scroll observations. Rejoin the bottom only
                    // if the last turn fits, keeping the start of a long reply in view.
                    followBottom = !list.canScrollForward &&
                        latestMessages.lastOrNull { it.role == Role.User }?.id == messageId
                }
            }
        }
        onDispose {
            reading?.captureChat = { null }
            reading?.restoreChat = {}
            reading?.locateChat = {}
        }
    }
    LaunchedEffect(match, needle, searchJump) { match?.let(::locate) }
    LaunchedEffect(previewJumps) { previewJumps.collect(::locate) }
    LaunchedEffect(messages.lastOrNull(), messages.size, needle, followBottom) {
        if (!followBottom || needle.isNotEmpty() || messages.isEmpty()) return@LaunchedEffect
        // Resizing the keyboard, attachments or error banner can move the visible bottom without adding a message.
        snapshotFlow { list.layoutInfo.viewportSize.height - list.layoutInfo.afterContentPadding }.collect {
            if (!list.isScrollInProgress) list.requestScrollToItem(messages.size)
        }
    }
    // Read Scaffold's measured bars during LazyColumn measurement, including every IME frame.
    val padding = remember(floatingBars) {
        object : PaddingValues {
            override fun calculateLeftPadding(layoutDirection: LayoutDirection) = HubStyle.PageMargin
            override fun calculateRightPadding(layoutDirection: LayoutDirection) = HubStyle.PageMargin
            override fun calculateTopPadding() = floatingBars.calculateTopPadding() + 12.dp
            override fun calculateBottomPadding() = floatingBars.calculateBottomPadding() + 12.dp
        }
    }
    var actionOwner by rememberSaveable(state.current.id) { mutableStateOf<String?>(null) }
    var actionSheet by rememberSaveable(state.current.id) { mutableStateOf<TurnSheet?>(null) }
    val open: (Message, TurnSheet) -> Unit = { target, sheet -> actionOwner = target.id; actionSheet = sheet }
    MessageCanvas(LocalMessageStyle.current, modifier.fillMaxSize(), chat = state.current.mode == Mode.Chat) {
        // Capture the list before the edge fades. Include the canvas colour in the gaps between messages.
        val transcript = stickerSource?.background(MaterialTheme.colorScheme.background) ?: Modifier
        val edges = if (state.current.mode == Mode.Chat) {
            Modifier.chatEdgeFades(floatingBars, list, MaterialTheme.colorScheme.background,
                EdgeFadeStyle.Chat, headerBottomGap, composerBoundsInWindow)
        } else Modifier
        LazyColumn(
            state = list, modifier = Modifier.fillMaxSize().testTag("message-timeline").then(edges).then(transcript),
            contentPadding = padding,
            verticalArrangement = Arrangement.spacedBy(if (state.current.mode == Mode.Chat) 24.dp else 14.dp)
        ) {
            itemsIndexed(messages, key = { _, msg -> msg.id }, contentType = { _, msg -> msg.role }) { index, msg ->
                val date = zone?.let { chatDateAt(messages, index, it) }
                val selected = msg.id == match
                val itemModifier = if (selected) Modifier
                    .clip(HubShapes.Small)
                    .border(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = .7f), HubShapes.Small)
                    .padding(6.dp) else Modifier
                Column(itemModifier.fillMaxWidth().testTag("message-turn-${msg.id}")) {
                    if (state.current.mode == Mode.Chat && msg.id == state.current.contextStart) {
                        Text(stringResource(R.string.turn_start), fontSize = 12.sp, letterSpacing = 0.sp,
                            color = MaterialTheme.colorScheme.primary)
                        HorizontalDivider(Modifier.padding(vertical = 4.dp))
                    }
                    if (msg.role == Role.User) {
                        UserTurn(msg, state.current, needle, vm, busy, date, index, open)
                    } else AssistantTurn(msg, state.current, needle, vm, busy,
                        state.assistants.find { it.id == state.current.assistantId }, date, index, open)
                }
            }
            item(key = "timeline-bottom") { Spacer(Modifier.height(1.dp)) }
        }
        actionSheet?.let { sheet ->
            messages.firstOrNull { it.id == actionOwner }?.let { target ->
                ChatTurnOverlay(target, state.current, vm, busy, sheet,
                    state.assistants.find { it.id == state.current.assistantId }) { actionSheet = it }
            }
        }
    }
}

@Composable
internal fun Modifier.chatEdgeFades(
    bars: PaddingValues, list: LazyListState, background: Color, style: EdgeFadeStyle,
    headerBottomGap: Dp = 0.dp, composerBoundsInWindow: () -> IntRect? = { null },
): Modifier {
    val origin = remember { mutableStateOf<IntOffset?>(null) }
    val brushes = remember(background) { ChatEdgeBrushes(background) }
    return this.onGloballyPositioned { origin.value = it.positionInWindow().round() }
        .chatEdgeFades(bars, brushes, list, origin, style, headerBottomGap, composerBoundsInWindow)
}

private fun Modifier.chatEdgeFades(
    bars: PaddingValues, brushes: ChatEdgeBrushes, list: LazyListState, origin: State<IntOffset?>,
    style: EdgeFadeStyle, headerBottomGap: Dp, composerBoundsInWindow: () -> IntRect?,
) = drawWithCache {
    val capsule = origin.value?.let { offset -> composerBoundsInWindow()?.translate(-offset) }
        ?.takeIf { it.right > 0 && it.left < size.width }
    // Scaffold includes the transparent padding below the last visible header control.
    val headerEdge = bars.calculateTopPadding().toPx() - headerBottomGap.roundToPx()
    val bands = chatFadeBands(
        size.height, headerEdge, bars.calculateBottomPadding().toPx(),
        capsule?.top?.toFloat(), capsule?.bottom?.toFloat(), density, style,
    )
    val bottomStart = size.height - bands.bottomLength
    val reveal = ChatEdgeFade.ScrollRevealDp.dp.toPx()
    onDrawWithContent {
        drawContent()
        // Ease the mask away as the first or last item reaches its resting padding.
        // Reading scroll position here reuses the cached brushes during a drag.
        if (bands.topLength > 0f && list.canScrollBackward) {
            val alpha = if (list.firstVisibleItemIndex > 0) 1f else (list.firstVisibleItemScrollOffset / reveal).coerceIn(0f, 1f)
            drawRect(brushes.top(bands), size = Size(size.width, bands.topLength), alpha = alpha)
        }
        if (bands.bottomLength > 0f && list.canScrollForward) {
            val info = list.layoutInfo
            val last = info.visibleItemsInfo.lastOrNull()
            val alpha = if (last != null && last.index == info.totalItemsCount - 1) {
                ((last.offset + last.size + info.afterContentPadding - info.viewportEndOffset) / reveal).coerceIn(0f, 1f)
            } else 1f
            drawRect(brushes.bottom(bands, size.height), Offset(0f, bottomStart),
                Size(size.width, bands.bottomLength), alpha = alpha)
        }
    }
}

@Composable
internal fun messageTime(time: Long, includeDate: Boolean = false): String {
    val locales = LocalConfiguration.current.locales
    return remember(time, includeDate, locales) {
        val locale = locales[0]
        val format = if (includeDate) DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT, locale)
        else DateFormat.getTimeInstance(DateFormat.SHORT, locale)
        format.format(Date(time))
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun UserTurn(msg: Message, chat: Conversation, query: String, vm: HubViewModel, busy: Boolean,
    date: ChatDate? = null, rowIndex: Int = -1, open: (Message, TurnSheet) -> Unit) {
    val mode = chat.mode
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End,
        verticalArrangement = Arrangement.spacedBy(if (mode == Mode.Chat) 8.dp else 0.dp)) {
        if (mode == Mode.Chat) {
            MessageHeader(msg, null)
            val more = { open(msg, TurnSheet.More) }
            if (msg.attachments.isNotEmpty()) {
                Column(Modifier.padding(start = 24.dp), horizontalAlignment = Alignment.End,
                    verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    msg.attachments.forEach { MessageAttachment(it, query, chat = true, onMore = more) }
                }
            }
            msg.stickers.forEach { sticker ->
                MessageStickerArt(sticker, Modifier.size(156.dp).combinedClickable(onClick = more, onLongClick = more))
            }
            if (msg.text.isNotEmpty()) {
                UserBubble(msg, query, mode, Modifier.combinedClickable(
                    onClickLabel = stringResource(if (busy) R.string.turn_more else R.string.turn_edit),
                    onClick = { open(msg, if (busy) TurnSheet.More else TurnSheet.Edit) },
                    onLongClickLabel = stringResource(R.string.turn_more), onLongClick = more
                ))
            }
            ChatTurnActions(msg, chat, vm, busy, date, rowIndex, open)
        } else {
            UserBubble(msg, query, mode)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(messageTime(msg.createdAt), style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                ImageMessageActions(msg, vm, busy)
            }
        }
    }
}

@Composable
internal fun UserBubble(msg: Message, query: String, mode: Mode, modifier: Modifier = Modifier) {
    val chat = mode == Mode.Chat
    val bubble = if (chat) chatUserShape else RoundedCornerShape(
        HubShapes.LargeRadius, HubShapes.LargeRadius, HubShapes.SmallRadius, HubShapes.LargeRadius)
    val bounds = if (chat) Modifier.padding(start = 24.dp).widthIn(max = (LocalConfiguration.current.screenWidthDp * .75f).dp)
        else Modifier.widthIn(max = (LocalConfiguration.current.screenWidthDp * .81f).dp)
    val surface = bounds.testTag("message-user-bubble").clip(bubble).then(modifier)
    if (chat) {
        ChatTintedSurface(ChatSurface.UserBubble, surface) { ChatUserText(highlighted(msg.text, query)) }
    } else MessageCard(LocalMessageStyle.current.renderPalette.user, surface, bubble) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            msg.attachments.forEach { MessageAttachment(it, query) }
            if (msg.text.isNotEmpty()) SelectionContainer { Text(highlighted(msg.text, query), style = MaterialTheme.typography.bodyLarge) }
        }
    }
}

@Composable
private fun ChatUserText(text: AnnotatedString) {
    // Preserve fractional advances across a row of full-width glyphs.
    val type = MaterialTheme.typography.bodyLarge.forChatText(ChatMessageWeight).copy(
        lineHeight = 21.7.sp, textMotion = TextMotion.Animated,
        letterSpacing = if (LocalConfiguration.current.locales[0].language == "zh") 0.sp else .05.sp
    )
    var paragraph by remember { mutableStateOf<TextLayoutResult?>(null) }
    Layout(content = { Text(text, style = type, onTextLayout = { paragraph = it }) }) { children, constraints ->
        val horizontal = 16.dp.roundToPx()
        val vertical = 12.dp.roundToPx()
        val child = children.single().measure(constraints.offset(-2 * horizontal, -2 * vertical))
        val lines = paragraph
        var left = 0
        var width = child.width
        var height = child.height
        if (lines != null) {
            // Reuse Text's shaped lines. Their union handles right-aligned and mixed-direction text.
            if (lines.lineCount > 1) {
                val indices = 0 until lines.lineCount
                left = floor(indices.minOf(lines::getLineLeft)).toInt().coerceIn(0, child.width)
                val right = ceil(indices.maxOf(lines::getLineRight)).toInt().coerceIn(left, child.width)
                width = right - left
            }
            // Apply the inset to the nominal first/last line box. Android can reserve extra font
            // leading outside it for fallback scripts. The full native text always fits inside.
            height = (lines.lastBaseline - lines.firstBaseline).roundToInt() + ceil(type.lineHeight.toPx()).toInt()
        }
        val outerWidth = constraints.constrainWidth(width + 2 * horizontal)
        val outerHeight = constraints.constrainHeight(maxOf(child.height, height + 2 * vertical))
        layout(outerWidth, outerHeight) { child.place(horizontal - left, (outerHeight - child.height) / 2) }
    }
}

internal val assistantTextInset = 4.dp

private fun LocalAssistant?.personalized() = this?.takeIf {
    it.id != LocalAssistant.Default.id || it.name != LocalAssistant.Default.name || it.avatarText.isNotBlank()
}

@Composable
internal fun ReplyAvatar(msg: Message, assistant: LocalAssistant?, size: Dp, modifier: Modifier = Modifier) {
    val named = assistant.personalized()
    Box(modifier.size(size), contentAlignment = Alignment.Center) {
        if (named != null) AssistantAvatar(named, size)
        else if (msg.remoteModel?.providerId == DEEPSEEK_PROVIDER_ID) {
            Box(Modifier.fillMaxSize().clip(CircleShape).background(MaterialTheme.colorScheme.surfaceContainerHigh),
                contentAlignment = Alignment.Center) {
                Image(painterResource(R.drawable.deepseek_whale), "DeepSeek", Modifier.size(size * (21f / 32f)))
            }
        } else AssistantAvatar(LocalAssistant.Default, size)
    }
}

@Composable
private fun MessageHeader(msg: Message, assistant: LocalAssistant?) {
    val user = msg.role == Role.User
    val align = if (user) Alignment.End else Alignment.Start
    // Align both authors with the top bar, leaving the bubble and prose columns untouched.
    val outset = HubStyle.PageMargin - HubStyle.ExpandedChatComposerInset
    val shift = if (user) outset else -outset - assistantTextInset
    Row(Modifier.fillMaxWidth().offset(x = shift).testTag("turn-header-" + msg.id),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp, align)) {
        TurnAuthor(msg, assistant, inChat = true)
    }
}

@Composable
internal fun RowScope.TurnAuthor(msg: Message, assistant: LocalAssistant?, inChat: Boolean = false) {
    // In the transcript the names hug their avatars. The sheet reserves space for its clock.
    val byline = Modifier.weight(1f, fill = !inChat)
    if (msg.role == Role.User) {
        val context = LocalContext.current
        val profile by remember(context) { LocalProfileStore.shared(context).profile }.collectAsState()
        val primary = MaterialTheme.colorScheme.primary
        @Composable fun avatar() {
            ProfileAvatar(profile, Modifier.size(24.dp).testTag("turn-user-avatar"), primary.copy(alpha = .1f)) {
                Icon(painterResource(R.drawable.lucide_user), null, Modifier.size(14.dp), tint = primary)
            }
        }
        if (!inChat) avatar()
        TurnByline(profile.name.ifBlank { stringResource(R.string.drawer_you) }, byline)
        if (inChat) avatar()
    } else {
        ReplyAvatar(msg, assistant, 24.dp, Modifier.testTag("turn-assistant-avatar"))
        TurnByline(assistant.personalized()?.name ?: msg.model.ifBlank { "HydrionHub" }, byline)
    }
    if (!inChat) TurnTimestamp(msg, inSheet = true)
}

@Composable
internal fun AssistantTurn(msg: Message, chat: Conversation, query: String, vm: HubViewModel, busy: Boolean,
    assistant: LocalAssistant? = null, date: ChatDate? = null, rowIndex: Int = -1, open: (Message, TurnSheet) -> Unit) {
    val mode = chat.mode
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().padding(horizontal = if (mode == Mode.Chat) assistantTextInset else 0.dp),
        verticalArrangement = Arrangement.spacedBy(if (mode == Mode.Chat) 8.dp else 7.dp)) {
        if (mode == Mode.Image) Row(verticalAlignment = Alignment.CenterVertically) {
            IonMark(26.dp)
            Spacer(Modifier.width(8.dp))
            Text(msg.model.ifBlank { "HydrionHub" }, Modifier.weight(1f),
                style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
            Text(messageTime(msg.createdAt), style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
            ImageMessageActions(msg, vm, busy)
        } else MessageHeader(msg, assistant)
        if (mode == Mode.Image && msg.thought.isNotBlank()) {
            val thinking = msg.remoteModel != null && msg.status.isActive && msg.text.isEmpty()
            var chosenExpansion by rememberSaveable(msg.id, query) { mutableStateOf<Boolean?>(null) }
            val thoughtExpanded = chosenExpansion ?: (thinking || (query.isNotEmpty() && msg.thought.contains(query, ignoreCase = true)))
            Thought(msg, query, thoughtExpanded, onToggle = { chosenExpansion = !thoughtExpanded })
        }
        if (mode == Mode.Image) msg.tool?.let { tool ->
            MessageCard(LocalMessageStyle.current.renderPalette.assistant, Modifier.fillMaxWidth()) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(Icons.Outlined.Build, null, Modifier.size(16.dp))
                    Text(highlighted(tool, query), style = MaterialTheme.typography.labelMedium)
                }
            }
        }
        if (mode == Mode.Chat) {
            ReplyTimeline(msg, query, chat.id, vm.questions)
            ReplyTranslationBody(chat.id, msg, query, vm.translations)
        } else if (msg.text.isNotBlank()) AssistantBody(msg.text, query, mode)
        if (msg.imageKeys.isNotEmpty()) ImageResult(msg, query, vm, busy, showRegenerate = mode == Mode.Image)
        when (msg.status) {
            Generation.Sending, Generation.Generating -> Row(
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 1.5.dp)
                val label = when {
                    msg.toolCalls.any { it.name == ASK_USER && it.state == ToolCallState.Running } -> stringResource(R.string.ask_waiting)
                    msg.status == Generation.Sending -> "正在发送…"
                    mode == Mode.Image -> "正在生成图片…"
                    else -> "正在生成…"
                }
                Text(label, style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
            }
            Generation.Error -> Row(verticalAlignment = Alignment.CenterVertically) {
                Text(highlighted(msg.error ?: "生成失败", query), Modifier.weight(1f), color = colors.error,
                    style = MaterialTheme.typography.bodySmall)
                if (mode == Mode.Image) TextButton(onClick = { vm.regenerate(msg.id) }, enabled = !busy) { Text("重试") }
            }
            Generation.Stopped -> {
                val label = if (mode == Mode.Chat && msg.sourceId in chat.recoveredInterruptedSources)
                    R.string.recorded_interrupted else R.string.turn_stopped
                Text(stringResource(label), color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
            }
            Generation.Completed -> Unit
        }
        if (mode == Mode.Chat) {
            if (msg.status.isActive) TurnTimestamp(msg, date = date) else ChatTurnActions(msg, chat, vm, busy, date, rowIndex, open)
        }
    }
}

@Composable
internal fun Thought(msg: Message, query: String, expanded: Boolean, onToggle: () -> Unit) {
    MessageCard(LocalMessageStyle.current.renderPalette.assistant, Modifier.fillMaxWidth().testTag("message-thought"), HubShapes.Small) {
        Column {
            Row(
                Modifier.fillMaxWidth().semantics { stateDescription = if (expanded) "已展开" else "已收起" }
                    .clickable(onClickLabel = if (expanded) "收起" else "展开", onClick = onToggle)
                    .heightIn(min = 44.dp).padding(horizontal = 13.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(9.dp)
            ) {
                Icon(Icons.Outlined.Lightbulb, null, Modifier.size(17.dp))
                Text("思考过程", Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
                Icon(if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, null, Modifier.size(18.dp))
            }
            VerticalDisclosure(expanded) {
                SelectionContainer {
                    Text(highlighted(msg.thought, query), Modifier.padding(start = 13.dp, end = 13.dp, bottom = 12.dp),
                        style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

@Composable
private fun MessageIcon(icon: ImageVector, label: String, enabled: Boolean = true, action: () -> Unit) {
    IconButton(onClick = action, enabled = enabled, modifier = Modifier.size(40.dp),
        colors = IconButtonDefaults.iconButtonColors(contentColor = MaterialTheme.colorScheme.onSurfaceVariant)) {
        Icon(icon, label, Modifier.size(18.dp))
    }
}

@Composable
private fun ImageMessageActions(msg: Message, vm: HubViewModel, busy: Boolean) {
    val user = msg.role == Role.User
    var menu by remember { mutableStateOf(false) }
    var dialog by rememberSaveable { mutableStateOf<String?>(null) }
    var edit by rememberSaveable { mutableStateOf("") }
    val copyText = rememberPlainTextCopier()
    val colors = MaterialTheme.colorScheme
    val copy = msg.text.ifEmpty { msg.prompt }
    val copyMessage = { copyText(copy) }
    val openEditor = { edit = msg.text; dialog = "edit" }

    Box {
        MessageIcon(Icons.Outlined.MoreHoriz, "消息操作") { menu = true }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            if (copy.isNotBlank()) DropdownMenuItem(text = { Text(if (user) "复制文本" else "复制提示词") },
                onClick = { copyMessage(); menu = false })
            if (user) {
                DropdownMenuItem(text = { Text("编辑消息") }, enabled = !busy, onClick = { openEditor(); menu = false })
            }
            DropdownMenuItem(text = { Text("重新生成") }, enabled = !busy,
                onClick = { vm.regenerate(msg.id); menu = false })
            if (!user) DropdownMenuItem(
                text = { Text("修改提示词后再生成") }, onClick = { vm.preparePrompt(msg.id); menu = false })
            DropdownMenuItem(text = { Text("删除消息", color = colors.error) }, onClick = { dialog = "delete"; menu = false })
        }
    }
    when (dialog) {
        "delete" -> AlertDialog(onDismissRequest = { dialog = null },
            title = { Text(if (msg.role == Role.User) "删除这条消息及其回复？" else "删除这条回复？") },
            confirmButton = { TextButton(onClick = { vm.deleteMessage(msg.id); dialog = null }) { Text("删除", color = colors.error) } },
            dismissButton = { TextButton(onClick = { dialog = null }) { Text("取消") } })
        "edit" -> AlertDialog(onDismissRequest = { dialog = null }, title = { Text("编辑消息") },
            text = { OutlinedTextField(value = edit, onValueChange = { edit = it }, minLines = 2, maxLines = 6, label = { Text("消息内容") }) },
            confirmButton = { TextButton(enabled = !busy && (edit.isNotBlank() || msg.attachments.isNotEmpty() || msg.stickers.isNotEmpty()), onClick = {
                vm.editMessage(msg.id, edit); dialog = null
            }) { Text("保存") } },
            dismissButton = { TextButton(onClick = { dialog = null }) { Text("取消") } })
    }
}

internal fun isMessageAttachmentTarget(scheme: String?, authority: String?): Boolean =
    scheme == "content" && !authority.isNullOrEmpty() && !authority.endsWith('@') &&
        authority.none { it.isWhitespace() || it.isISOControl() }

internal fun openMessageAttachment(launch: () -> Unit, onFailure: (Int) -> Unit) {
    try {
        launch()
    } catch (_: ActivityNotFoundException) {
        onFailure(R.string.turn_attachment_no_viewer)
    } catch (_: SecurityException) {
        onFailure(R.string.turn_attachment_access_denied)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun MessageAttachment(attachment: Attachment, query: String, chat: Boolean = false, onMore: (() -> Unit)? = null) {
    val context = LocalContext.current
    val uri = remember(attachment.uri) {
        attachment.uri?.let(Uri::parse)?.takeIf { isMessageAttachmentTarget(it.scheme, it.authority) }
    }
    // An attachment can be the only visible part of a user turn. Keep the original
    // file tap, but give both the preview and its filename the message's long press.
    val moreLabel = if (onMore == null) null else stringResource(R.string.turn_more)
    val details = if (onMore == null) Modifier else Modifier.combinedClickable(
        onClickLabel = moreLabel, onClick = onMore, onLongClickLabel = moreLabel, onLongClick = onMore)
    val imageKey = attachment.imageKey
    if (imageKey != null) {
        val width = attachment.width?.coerceAtLeast(1) ?: 1024
        val height = attachment.height?.coerceAtLeast(1) ?: 1024
        val size = pictureSize(imageKey, Extent(width, height))
        val aspect = size?.let { it.width.toFloat() / it.height } ?: 1f
        GeneratedPicture(imageKey, width, height, attachment.name,
            Modifier.width(100.dp).aspectRatio(aspect.coerceIn(.67f, 1.75f)).clip(HubShapes.Small).then(details))
    } else if (attachment.mimeType?.startsWith("image/") == true) {
        val preview = if (uri == null) PicturePreview.Failed else rememberAttachmentPreview(uri.toString())
        BitmapPreview(
            preview, attachment.name, Modifier.width(128.dp).height(90.dp).clip(HubShapes.Small).then(details),
            fit = false, failureLabel = stringResource(R.string.turn_image_preview_failed),
        )
    }
    Row(
        modifier = if (uri == null) details else Modifier.clip(HubShapes.Small).combinedClickable(
            onLongClickLabel = moreLabel, onLongClick = onMore,
        ) {
            openMessageAttachment(
                launch = {
                    context.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, attachment.mimeType ?: "*/*")
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                },
                onFailure = { message -> Toast.makeText(context, message, Toast.LENGTH_SHORT).show() },
            )
        },
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Icon(Icons.Outlined.AttachFile, null, Modifier.size(16.dp))
        Text(highlighted(attachment.name, query), style = if (chat) MaterialTheme.typography.bodyMedium.copy(
            fontSize = 13.sp, letterSpacing = 0.sp) else MaterialTheme.typography.labelMedium,
            maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}
