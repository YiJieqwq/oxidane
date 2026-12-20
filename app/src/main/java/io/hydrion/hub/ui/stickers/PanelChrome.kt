package io.hydrion.hub.ui.stickers

import androidx.compose.animation.core.AnimationState
import androidx.compose.animation.core.EaseOutQuint
import androidx.compose.animation.core.animateTo
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.snapping.SnapPosition
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Backspace
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.isOutOfBounds
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.hydrion.hub.R
import io.hydrion.hub.ui.chrome.ChatBackdrop
import io.hydrion.hub.ui.chrome.glassOutline
import io.hydrion.hub.ui.messages.LocalMessageStyle
import io.hydrion.hub.ui.messages.MessageTone
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

/** Count only vertical drag distance actually consumed by the grid. Never take over the scroll. */
internal class PanelScroll {
    var hidden by mutableStateOf(false)
        private set
    private var distance = 0f
    private var tucked by mutableFloatStateOf(0f)
    var multiTouch = false
        private set

    // Siblings do not see each other's pointers. Cancel a hold even if the second
    // finger lands on the grid and lifts before the original one.
    val observeTouches = Modifier.pointerInput(this) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            multiTouch = false
            do {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                if (event.changes.size > 1) multiTouch = true
            } while (event.changes.any { it.pressed })
        }
    }

    fun reveal() {
        distance = 0f
        hidden = false
        tucked = 0f
    }

    @Composable
    fun categoryOffset(grid: LazyGridState): State<Float> {
        val moving = grid.isScrollInProgress
        val resting = if (tucked > .5f) 1f else 0f
        LaunchedEffect(moving) { if (!moving) tucked = resting }
        return animateFloatAsState(if (moving) tucked else resting,
            animationSpec = if (moving) snap() else tween(200), label = "Emoji categories")
    }

    @Composable
    fun gridConnection(tab: StickerTab, state: LazyGridState): NestedScrollConnection {
        val threshold = with(LocalDensity.current) { (if (tab == StickerTab.Emoji) 38.dp else 48.dp).toPx() }
        val stripHeight = with(LocalDensity.current) { 36.dp.toPx() }
        return remember(this, tab, state, threshold, stripHeight) {
            object : NestedScrollConnection {
                override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                    if (consumed.y > 0f && !state.canScrollBackward) {
                        reveal()
                    } else if (source == NestedScrollSource.UserInput) {
                        if (tab == StickerTab.Emoji && (state.firstVisibleItemIndex > 0 || consumed.y > 0f)) {
                            tucked = (tucked - consumed.y / stripHeight).coerceIn(0f, 1f)
                        }
                        distance = (distance + if (hidden) consumed.y else -consumed.y).coerceAtLeast(0f)
                        if (distance >= threshold) {
                            distance = 0f
                            hidden = !hidden
                        }
                    }
                    return Offset.Zero
                }
            }
        }
    }
}

@Composable
internal fun Modifier.emojiCategoryStrip(scroll: PanelScroll, grid: LazyGridState): Modifier {
    val offset by scroll.categoryOffset(grid)
    val surface = stickerPanelSurface
    return fillMaxWidth().graphicsLayer { translationY = -size.height * offset }
        .drawBehind {
            val opacity = if (grid.firstVisibleItemIndex > 0) 1f
                else (grid.firstVisibleItemScrollOffset / 6.dp.toPx()).coerceIn(0f, 1f)
            drawRect(surface, alpha = opacity)
        }
}

/** Once a horizontal drag starts on a scrolling category strip, do not hand its
 * unspent distance or fling to the page underneath at either end of the strip. */
private object CategoryBoundary : NestedScrollConnection {
    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource) =
        Offset(available.x, 0f)

    override suspend fun onPostFling(consumed: Velocity, available: Velocity) = Velocity(available.x, 0f)
}

// LazyRow treats the first press during animateScrollBy as a request to stop a
// fling. Reveal the neighbour by positioning whole pixels per frame instead,
// keeping the strip tappable. A held finger pauses it and a drag takes over.
private suspend fun LazyListState.revealPack(start: Int, slot: Int, slots: Int, held: State<Boolean>) {
    val end = start * slot
    do {
        if (held.value) snapshotFlow { !held.value || isScrollInProgress }.first { it }
        if (isScrollInProgress) return
        val from = firstVisibleItemIndex * slot + firstVisibleItemScrollOffset
        if (from == end) return
        if (abs(end - from) > 2 * slots * slot) {
            requestScrollToItem(start)
            return
        }
        AnimationState(from.toFloat()).animateTo(end.toFloat(), tween(180)) {
            if (held.value || isScrollInProgress) cancelAnimation()
            else {
                val x = value.roundToInt()
                requestScrollToItem(x / slot, x % slot)
            }
        }
    } while (held.value && !isScrollInProgress)
}

/** Fit whole category buttons even on narrow phones. Only the strip scrolls horizontally. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun PanelCategories(
    count: Int,
    current: Int,
    prefix: String,
    select: (Int) -> Unit,
    actions: @Composable RowScope.() -> Unit,
    keepNeighbor: Boolean = false,
    icon: @Composable (index: Int, tint: Color) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val motion = MaterialTheme.motionScheme.fastSpatialSpec<Float>()
    val haptics = LocalHapticFeedback.current
    val row = rememberLazyListState()
    val held = remember(row) { mutableStateOf(false) }
    var previousSlots by remember(row) { mutableIntStateOf(0) }
    Row(Modifier.fillMaxWidth().height(36.dp).padding(end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        BoxWithConstraints(Modifier.weight(1f).padding(start = 9.dp, end = if (keepNeighbor) 6.dp else 9.dp)) {
            // Pack controls change width as the action changes. Only the number
            // of whole tabs should change, never the distance between centres.
            val density = LocalDensity.current
            val width = constraints.maxWidth.coerceAtLeast(1)
            val fixed = with(density) { 35.dp.roundToPx().coerceIn(1, width) }
            val slots = if (keepNeighbor) width / fixed else (maxWidth / 32.dp).toInt().coerceAtLeast(1)
            val step = with(density) {
                if (keepNeighbor) fixed.toDp() else minOf(35.dp, (width / slots).coerceAtLeast(1).toDp())
            }
            LaunchedEffect(current, slots, count) {
                val resized = previousSlots != 0 && previousSlots != slots
                previousSlots = slots
                val layout = row.layoutInfo
                val visible = layout.visibleItemsInfo.filter {
                    it.offset >= layout.viewportStartOffset && it.offset + it.size <= layout.viewportEndOffset
                }
                val first = when {
                    // On a resize, move only if the active tab is being clipped.
                    keepNeighbor && resized -> row.firstVisibleItemIndex.coerceIn(current - slots + 1, current)
                    current == 0 -> 0
                    visible.none { it.index == current } -> (current - slots / 2).coerceAtLeast(0)
                    !keepNeighbor -> return@LaunchedEffect
                    slots >= 3 && visible.first().index == current -> current - 1
                    slots >= 3 && visible.last().index == current && current + 1 < count -> (current - slots + 2).coerceAtLeast(0)
                    row.firstVisibleItemScrollOffset != 0 ->
                        row.firstVisibleItemIndex + (row.firstVisibleItemScrollOffset.toFloat() / fixed).roundToInt()
                    else -> return@LaunchedEffect
                }
                if (!keepNeighbor) row.animateScrollToItem(first)
                else row.revealPack(first.coerceIn(0, (count - slots).coerceAtLeast(0)), fixed, slots, held)
            }
            val boundary = if (count > slots) Modifier.nestedScroll(CategoryBoundary) else Modifier
            val touches = if (!keepNeighbor) Modifier else Modifier.pointerInput(row) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    held.value = true
                    try {
                        do {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                        } while (event.changes.any { it.pressed })
                    } finally {
                        held.value = false
                    }
                }
            }
            LazyRow(Modifier.width(step * slots).then(boundary).then(touches).selectableGroup().testTag("$prefix-strip"),
                state = row, flingBehavior = rememberSnapFlingBehavior(row, SnapPosition.Start),
                verticalAlignment = Alignment.CenterVertically) {
                items(count) { pos ->
                    val selected = current == pos
                    val progress by animateFloatAsState(if (selected) 1f else 0f, motion, label = "Category")
                    Box(Modifier.width(step).fillMaxHeight().clip(CircleShape).drawBehind {
                        val radius = 15.dp.toPx()
                        val corner = radius - 5.dp.toPx() * progress
                        drawRoundRect(colors.primaryContainer, center - Offset(radius, radius),
                            Size(radius * 2, radius * 2), CornerRadius(corner), alpha = progress.coerceIn(0f, 1f))
                    }.testTag("$prefix-$pos").selectable(selected, role = Role.Tab) {
                        select(pos)
                        if (!selected) haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
                    },
                        contentAlignment = Alignment.Center) {
                        icon(pos, lerp(colors.onSurfaceVariant, colors.onPrimaryContainer, progress.coerceIn(0f, 1f)))
                    }
                }
            }
        }
        actions()
    }
}

/** The panel's own grid supplies the glass under the controls. Keep the labels out of that capture. */
@Composable
private fun FooterPill(modifier: Modifier, backdrop: ChatBackdrop?, surface: Color) {
    val frame = if (backdrop != null) Modifier.glassOutline(CircleShape) else Modifier
    Box(modifier.clip(CircleShape).then(frame)) {
        backdrop?.Sample(Modifier.matchParentSize(), editor = true)
        Spacer(Modifier.matchParentSize().background(surface.copy(alpha = if (backdrop == null) 1f else .85f)))
    }
}

// Scroll behind the gesture handle, but keep the footer and the last row above it.
internal val panelNavigationInset
    @Composable get() = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

@Composable
internal fun PanelFooter(
    pager: PagerState,
    backdrop: ChatBackdrop?,
    scroll: PanelScroll,
    multiSelect: Boolean,
    erase: () -> Unit,
    settings: () -> Unit,
    modifier: Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val surface = if (LocalMessageStyle.current.tone == MessageTone.Dark) colors.surfaceContainerHigh else colors.surface
    val ink = colors.onSurface
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    var swipeFrom by remember(pager) { mutableStateOf<Int?>(null) }
    // Automatic jumps (for example, opening staging after an import) have no drag.
    // Wait for the fling to settle so a reversal or an aborted swipe stays silent.
    LaunchedEffect(pager, haptics) {
        pager.interactionSource.interactions.collectLatest { interaction ->
            when (interaction) {
                is DragInteraction.Start -> swipeFrom = pager.settledPage
                is DragInteraction.Cancel -> swipeFrom = null
                is DragInteraction.Stop -> {
                    withFrameNanos { }
                    snapshotFlow { pager.isScrollInProgress }.first { !it }
                    if (swipeFrom != null && swipeFrom != pager.settledPage && !scroll.multiTouch) {
                        haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
                    }
                    swipeFrom = null
                }
            }
        }
    }
    // Don't let an upward scroll, a pack jump or a lifted finger re-open
    // the footer between selections. Block actions even during the exit.
    val hidden = multiSelect || scroll.hidden
    val displacement by animateFloatAsState(if (hidden) 1f else 0f, tween(380, easing = EaseOutQuint),
        label = "Float over grid")
    if (displacement >= 1f) return
    BoxWithConstraints(modifier.fillMaxWidth().graphicsLayer { translationY = size.height * displacement }
        .padding(bottom = panelNavigationInset).height(48.dp)) {
        val density = LocalDensity.current
        val labels = listOf(stringResource(R.string.sticker_emoji), stringResource(R.string.chat_stickers),
            stringResource(R.string.sticker_chat_tab))
        val measurer = rememberTextMeasurer()
        val cap = ((maxWidth - 108.dp) / labels.size).coerceAtLeast(1.dp)
        val style = TextStyle(fontSize = 13.sp, fontWeight = FontWeight.Medium, lineHeight = 18.sp)
        val longest = with(density) {
            labels.maxOf { measurer.measure(it, style, maxLines = 1).size.width }.toDp()
        }
        val cell = minOf(cap, maxOf(48.dp, longest + 16.dp))
        val inset = if (cell < longest + 14.dp) 2.dp else 3.dp
        Box(Modifier.align(Alignment.Center)) {
            FooterPill(Modifier.matchParentSize().padding(vertical = 8.dp), backdrop, surface)
            Row(Modifier.selectableGroup().drawBehind {
                val last = pager.pageCount - 1f
                val progress = (pager.currentPage + pager.currentPageOffsetFraction).coerceIn(0f, last)
                val w = size.width / pager.pageCount
                val x = (if (layoutDirection == LayoutDirection.Ltr) progress else last - progress) * w
                val pad = inset.toPx()
                val h = 25.dp.toPx()
                drawRoundRect(ink.copy(alpha = .09f), Offset(x + pad, (size.height - h) / 2),
                    Size((w - pad * 2).coerceAtLeast(0f), h), CornerRadius(h / 2))
            }, verticalAlignment = Alignment.CenterVertically) {
                StickerTab.entries.forEach { tab ->
                    val active = pager.currentPage == tab.ordinal
                    Box(Modifier.width(cell).height(48.dp).testTag("sticker-tab-$tab").clip(CircleShape)
                        .selectable(active, enabled = !hidden, role = Role.Tab) {
                            swipeFrom = null
                            // A tap has already picked a destination. Do not wait for the animation.
                            if (pager.targetPage != tab.ordinal) {
                                haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
                            }
                            scope.launch { pager.animateScrollToPage(tab.ordinal, animationSpec = tween(240)) }
                        }, contentAlignment = Alignment.Center) {
                        val limit = with(density) { (cell - inset * 2 - 3.dp).toPx().coerceAtLeast(1f) }
                        val fit = (limit / with(density) { longest.toPx() }).coerceIn(.65f, 1f)
                        val labelColor = ink.copy(alpha = if (active) .96f else .65f)
                        Text(labels[tab.ordinal], style = style, fontSize = style.fontSize * fit,
                            color = labelColor, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
        val emoji = pager.currentPage == StickerTab.Emoji.ordinal
        val idle = !pager.isScrollInProgress && !hidden
        val action = when {
            !idle -> Modifier.clickable(enabled = false) {}
            emoji -> Modifier.repeatErase(scroll, erase)
            else -> Modifier.clickable(role = Role.Button, onClick = settings)
        }
        Box(Modifier.align(Alignment.CenterEnd).padding(end = 2.dp).size(48.dp)
            .testTag("sticker-corner").clip(CircleShape).then(action), contentAlignment = Alignment.Center) {
            FooterPill(Modifier.matchParentSize().padding(6.dp), backdrop, surface)
            // The pointed end leaves the 22 dp backspace glyph's ink 1.5 dp toward End.
            val glyph = if (emoji) Modifier.offset(x = (-1.5).dp) else Modifier
            Icon(if (emoji) Icons.AutoMirrored.Outlined.Backspace else Icons.Outlined.Settings,
                stringResource(if (emoji) R.string.sticker_erase else R.string.sticker_options),
                glyph.size(22.dp), tint = ink.copy(.68f))
        }
    }
}

/** Scale the artwork without changing the size of the cell's touch target. */
@Composable
internal fun Modifier.panelKey(onClick: () -> Unit, holdLabel: String? = null, onHold: (() -> Unit)? = null): Modifier {
    val interactions = remember { MutableInteractionSource() }
    val held by interactions.collectIsPressedAsState()
    val scale by animateFloatAsState(if (held) .8f else 1f,
        if (held) tween(100) else spring(dampingRatio = .55f, stiffness = 540f), label = "Key press")
    return combinedClickable(interactionSource = interactions, indication = null, onClick = onClick,
        onLongClickLabel = holdLabel, onLongClick = onHold)
        .graphicsLayer { scaleX = scale; scaleY = scale }
}

/** A tap deletes on release. A hold repeats until up or cancellation with no extra final deletion. */
@Composable
private fun Modifier.repeatErase(scroll: PanelScroll, erase: () -> Unit): Modifier {
    val latest by rememberUpdatedState(erase)
    var pressed by remember { mutableStateOf(false) }
    return graphicsLayer {
        scaleX = if (pressed) .9f else 1f
        scaleY = scaleX
    }.semantics {
        role = Role.Button
        onClick { latest(); true }
    }.pointerInput(Unit) {
        awaitEachGesture {
            val first = awaitFirstDown()
            first.consume()
            pressed = true
            try {
                var interval = 350L
                while (true) {
                    val ended = withTimeoutOrNull(interval) {
                        while (true) {
                            val change = awaitPointerEvent().changes.singleOrNull() ?: break
                            if (scroll.multiTouch || change.id != first.id || change.isConsumed ||
                                change.isOutOfBounds(size, extendedTouchPadding)) break
                            if (!change.pressed) {
                                change.consume()
                                if (interval == 350L) latest()
                                break
                            }
                            if (awaitPointerEvent(PointerEventPass.Final).changes.any { it.isConsumed }) break
                        }
                    }
                    if (ended != null || scroll.multiTouch) break
                    latest()
                    interval = (interval - 100L).coerceAtLeast(50L)
                }
            } finally {
                pressed = false
            }
        }
    }
}
