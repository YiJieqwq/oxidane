package io.hydrion.hub.ui

import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.material3.*
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import io.hydrion.hub.R
import io.hydrion.hub.ui.messages.LocalMessageStyle
import io.hydrion.hub.ui.messages.MessageTone
import io.hydrion.hub.ui.messages.timelineScheme
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.math.abs

internal val LocalTimelineBars = staticCompositionLocalOf<PaddingValues> { PaddingValues(0.dp) }

/** Page zero is Home even when PagerState's nearest page changes in the middle of a drag. */
internal val PagerState.chromeFraction get() = (-getOffsetDistanceInPages(0) * 2f - 1f).coerceIn(0f, 1f)
internal val PagerState.changingPage get() = isScrollInProgress || currentPageOffsetFraction != 0f

/** Intercept new hit tests over controls without consuming drags from the enclosing pager. */
@Composable
internal fun BoxScope.PageTouchShield(moving: Boolean) {
    if (moving) Spacer(Modifier.matchParentSize().pointerInput(Unit) {
        awaitPointerEventScope { while (true) awaitPointerEvent() }
    })
}

/** A pointer stream can open the drawer only if it began on the stationary chat page. */
internal class ChatSwipeOwner(private val pager: PagerState) {
    private var startedOnChat by mutableStateOf<Boolean?>(null)
    private val chatAtRest get() = !pager.isScrollInProgress && pager.settledPage == 0 && pager.currentPage == 0
    val isChat by derivedStateOf(structuralEqualityPolicy()) { startedOnChat ?: chatAtRest }

    // Observe before either recognizer, without consuming moves from the pager, rail or message content.
    val observe = Modifier.pointerInput(pager) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            startedOnChat = chatAtRest
            try {
                do {
                    val event = awaitPointerEvent(PointerEventPass.Final)
                } while (event.changes.any { it.pressed })
            } finally {
                startedOnChat = null
            }
        }
    }
}

/** On the chat page, let children take horizontal scrolls first and leave startward drags to the drawer.
 * On the detail pages the pager owns the ordinary bidirectional drag. */
@Composable
internal fun Modifier.chatPageSwipe(pager: PagerState, enabled: Boolean): Modifier {
    if (!enabled) return this
    val scope = rememberCoroutineScope()
    val label = stringResource(R.string.conversation_timeline)
    return semantics {
        if (pager.currentPage == 0) customActions = listOf(CustomAccessibilityAction(label) { scope.launch { pager.animateScrollToPage(1) }; true })
    }.chatPageDrag(pager)
}

// The narrow environment strip covers part of the page. Keep the release threshold relative
// to the page, and leave the page's accessibility action on the scaffold only.
@Composable
internal fun Modifier.chatPageDrag(pager: PagerState, enabled: Boolean = true): Modifier {
    // Removing this parent node mid-drag would also cancel the strip's vertical gesture.
    val canStart by rememberUpdatedState(enabled)
    val sign = if (LocalLayoutDirection.current == LayoutDirection.Ltr) -1f else 1f
    return pointerInput(pager, sign) {
        coroutineScope {
            val motion = this
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                if (!canStart) {
                    // A horizontal stroke on a covered strip should not turn into a click.
                    awaitHorizontalTouchSlopOrCancellation(down.id) { pointer, _ -> pointer.consume() }
                    return@awaitEachGesture
                }
                if (pager.currentPage != 0 || pager.isScrollInProgress) return@awaitEachGesture
                var travel = Offset.Zero
                val tracker = VelocityTracker().apply { addPosition(down.uptimeMillis, down.position) }
                var drag: Channel<Float>? = null
                var destination = 0
                try {
                    while (true) {
                        val event = awaitPointerEvent()
                        val touch = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (touch.isConsumed || (drag == null && event.changes.count { it.pressed } > 1)) break
                        val delta = touch.positionChange()
                        tracker.addPosition(touch.uptimeMillis, touch.position)
                        if (!touch.pressed) {
                            if (drag != null && (travel.x * sign > pager.layoutInfo.viewportSize.width * .30f ||
                                    tracker.calculateVelocity().x * sign > 400.dp.toPx())) destination = 1
                            break
                        }
                        travel += delta
                        if (drag == null) {
                            val slop = viewConfiguration.touchSlop
                            if (abs(travel.y) > slop && abs(travel.y) >= abs(travel.x)) break
                            if (abs(travel.x) <= slop) continue
                            if (travel.x * sign <= 0f) break
                            val deltas = Channel<Float>(Channel.UNLIMITED)
                            drag = deltas
                            motion.launch {
                                pager.scroll(MutatePriority.UserInput) { for (dx in deltas) scrollBy(dx) }
                                pager.animateScrollToPage(destination)
                            }
                            deltas.trySend(travel.x * sign - slop)
                        } else drag.trySend(delta.x * sign)
                        touch.consume()
                    }
                } finally {
                    drag?.close()
                }
            }
        }
    }
}

@Composable
internal fun ConversationPages(pager: PagerState, pagerSwipeEnabled: Boolean, bars: PaddingValues,
    timeline: @Composable () -> Unit, chat: @Composable () -> Unit) {
    val reading = remember(pager) {
        ConversationReadingPosition { pager.settledPage == 1 && !pager.isScrollInProgress }
    }
    LaunchedEffect(pager) {
        var previous = pager.settledPage
        snapshotFlow { pager.settledPage }.collect { page ->
            if (previous == 1 && page == 0) reading.returnToChat()
            previous = page
        }
    }
    CompositionLocalProvider(LocalConversationReading provides reading) {
        PageContents(pager, pagerSwipeEnabled, bars, timeline, chat)
    }
}

@Composable
private fun PageContents(pager: PagerState, pagerSwipeEnabled: Boolean, bars: PaddingValues,
    timeline: @Composable () -> Unit, chat: @Composable () -> Unit) {
    HorizontalPager(state = pager, modifier = Modifier.fillMaxSize().testTag("conversation-pages"),
        beyondViewportPageCount = pager.pageCount - 1,
        userScrollEnabled = pagerSwipeEnabled) { index ->
        Box(Modifier.fillMaxSize()) {
            if (index == 0) chat() else {
                val visible by remember(pager, index) { derivedStateOf { abs(pager.getOffsetDistanceInPages(index)) < 1f } }
                val holder = rememberSaveableStateHolder()
                if (visible) holder.SaveableStateProvider(index) {
                    val tone = LocalMessageStyle.current.tone
                    val colors = timelineScheme(tone)
                    MaterialTheme(colorScheme = colors) {
                        Surface(Modifier.fillMaxSize().testTag("thread-timeline"),
                            color = if (tone == MessageTone.Dark) colors.background else colors.surface) {
                            CompositionLocalProvider(LocalTimelineBars provides bars) {
                                timeline()
                            }
                        }
                    }
                }
            }
            PageTouchShield(pager.changingPage)
        }
    }
}
