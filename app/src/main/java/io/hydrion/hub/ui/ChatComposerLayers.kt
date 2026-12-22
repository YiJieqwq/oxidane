package io.hydrion.hub.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.util.lerp
import io.hydrion.hub.ui.chrome.ChatHeaderLayout
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.withTimeoutOrNull

private enum class WorkspaceLayer { Composer, Pages, AboveComposer, Picker, PanelDismiss }

/** Hold the list's bottom in workspace coordinates, including when an IME resizes the window. */
private class TimelineDockReturn(
    private val originalBottom: Int,
    private val originalIme: Int,
    private val fromProfile: Boolean,
) {
    private var liveBottom by mutableIntStateOf(-1)
    private val release = Animatable(0f)

    inline fun measure(editorTop: Int, imeHeight: () -> Int): Int {
        // A taller IME can pass the saved edge without landing on it. Follow only
        // the excess height and compare the editor in the original coordinates.
        val growth = if (fromProfile) (imeHeight() - originalIme).coerceAtLeast(0) else 0
        liveBottom = editorTop + growth
        return lerp(originalBottom - growth, editorTop, release.value)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun awaitEditor(ime: WindowInsets, target: WindowInsets, navigation: WindowInsets, density: Density) {
        // A show request or a nonzero inset can precede the final measured editor by many frames.
        // Let a moving IME finish. An idle, cancelled or differently sized IME must release the dock.
        withTimeoutOrNull(3_000) {
            snapshotFlow {
                val end = maxOf(originalIme + navigation.getBottom(density), target.getBottom(density))
                (end - ime.getBottom(density)) to liveBottom
            }.transformLatest { (remaining, bottom) ->
                if (remaining <= 0 && bottom == originalBottom) withFrameNanos { } else delay(1_000)
                emit(Unit)
            }.first()
        }
        if (liveBottom >= 0 && liveBottom != originalBottom) release.animateTo(1f, tween(150))
    }
}

/** Keep the reading edge a little behind a descending IME, using its actual animation
 * endpoints. A stationary inset, a completed close, and a keyboard with no animation add no lag. */
private fun readingEdgeLag(ime: Int, start: Int, end: Int): Int {
    if (ime <= end || ime >= start) return 0
    val remaining = (ime - end).toFloat() / (start - end)
    return ((start - ime) * remaining * .28f).toInt()
}

private class WorkspacePageSlot {
    var lastTimelineBottomPx: Int? = null
    var lastEditorImePx = 0
    var anchor: IntRect? = null
    var modelLabel: IntRect? = null
    var labelTravel = 0
    private var timelineDock = Dp.Unspecified
    private var body: (@Composable (Dp) -> Unit)? = null
    private var slot: @Composable () -> Unit = {}

    fun content(timeline: Dp, pages: @Composable (Dp) -> Unit): @Composable () -> Unit {
        if (timeline != timelineDock || pages !== body) {
            timelineDock = timeline
            body = pages
            slot = { Box { pages(timeline) } }
        }
        return slot
    }
}

/** Measure the one live editor first; both the pages and the selector can use this frame's geometry. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ChatComposerLayers(
    ime: WindowInsets,
    modifier: Modifier, composer: @Composable () -> Unit, picker: (@Composable () -> Unit)?,
    trackPickerAnchor: () -> Boolean,
    panelDismissLayer: (@Composable () -> Unit)? = null,
    aboveComposer: (@Composable () -> Unit)? = null,
    panelEntryImePx: Int? = null,
    sharePageIme: Boolean = false,
    replacingIme: Boolean = false,
    stickerHeaderBottom: Float? = null,
    viewingProfile: Boolean = false,
    pickerEntryImePx: Int? = null,
    dockKey: Any? = null,
    pages: @Composable (timelineDock: Dp) -> Unit,
) {
    val pageSlot = remember(dockKey) { WorkspacePageSlot() }
    val covered = panelEntryImePx != null
    var dockReturn by remember(pageSlot) { mutableStateOf<TimelineDockReturn?>(null) }
    val source = WindowInsets.imeAnimationSource
    val target = WindowInsets.imeAnimationTarget
    val navigation = WindowInsets.navigationBars
    val density = LocalDensity.current
    // Like the picker and panels, a profile temporarily hides the IME. Keep the
    // measured reading edge until it returns, even just above the last message.
    val panelImePx = pickerEntryImePx ?: panelEntryImePx
    val fromProfile = panelImePx == null && viewingProfile && sharePageIme
    val entryImePx = if (fromProfile) pageSlot.lastEditorImePx else panelImePx
    LaunchedEffect(pageSlot, entryImePx, fromProfile) {
        if (entryImePx != null) {
            val bottom = pageSlot.lastTimelineBottomPx
            dockReturn = if (entryImePx > 0 && bottom != null) TimelineDockReturn(bottom, entryImePx, fromProfile) else null
        } else {
            dockReturn?.awaitEditor(ime, target, navigation, density)
            dockReturn = null
        }
    }
    val safe = WindowInsets.safeDrawing
    var consumed by remember { mutableStateOf(WindowInsets(0, 0, 0, 0)) }
    SubcomposeLayout(modifier.onConsumedWindowInsetsChanged { consumed = it }) { limits ->
        // Opening the picker needs a measure pass before placement reads the capsule's alignment lines.
        val needsAnchor = picker != null && trackPickerAnchor()
        val width = minOf(limits.maxWidth, ChatHeaderLayout.MaxWidth.roundToPx())
        val contentLimits = limits.copy(minWidth = width, maxWidth = width)
        // The floating header is a sibling of the entire dock. Budget for it before
        // measuring either child, including the first frame before its anchor is placed.
        val reservedTop = stickerHeaderBottom?.let { bottom ->
            val gap = ChatHeaderLayout.TopPadding.roundToPx()
            val top = safe.exclude(consumed).getTop(this)
            maxOf(bottom.toInt(), top + gap + ChatHeaderLayout.ActionSize.roundToPx()) + gap
        } ?: 0
        val bar = subcompose(WorkspaceLayer.Composer, composer).single()
            .measure(contentLimits.copy(minWidth = 0, minHeight = 0,
                maxHeight = (limits.maxHeight - reservedTop).coerceAtLeast(0)))
        val editorTop = limits.maxHeight - bar.height
        // Keep the reading viewport stationary while handing off to the floating picker
        // and then to the full model browser.
        val timelineBottom = if (entryImePx != null) pageSlot.lastTimelineBottomPx ?: editorTop
            else dockReturn?.measure(editorTop) {
                ime.exclude(consumed).getBottom(this) - navigation.getBottom(this)
            } ?: editorTop
        val timelineDock = (limits.maxHeight - timelineBottom).coerceIn(0, limits.maxHeight)
        pageSlot.lastTimelineBottomPx = timelineBottom
        val keyboard = if (sharePageIme && entryImePx == null && dockReturn == null) {
            val height = ime.exclude(consumed).getBottom(this).coerceIn(0, timelineDock)
            pageSlot.lastEditorImePx = (height - navigation.getBottom(this)).coerceAtLeast(0)
            height
        } else 0
        // Keep painting through the settling margin. Only the reading edge trails the IME.
        // When stickers take over the same space the editor isn't descending.
        // A second, IME-only offset would lift the conversation and drop it back.
        val lag = if (keyboard == 0 || replacingIme) 0 else readingEdgeLag(keyboard,
            source.exclude(consumed).getBottom(this), target.exclude(consumed).getBottom(this))
        val pageHeight = limits.maxHeight - keyboard
        val page = subcompose(WorkspaceLayer.Pages, pageSlot.content((timelineDock - keyboard + lag).toDp(), pages))
            .single().measure(contentLimits.copy(minHeight = pageHeight, maxHeight = pageHeight))
        val left = Alignment.CenterHorizontally.align(width, limits.maxWidth, layoutDirection)
        val barLeft = left + if (layoutDirection == LayoutDirection.Rtl) width - bar.width else 0
        val barTop = editorTop
        // The timeline can hold its previous bottom during an IME handoff. A header popover
        // needs the space above the editor measured in this frame, including errors and attachments.
        val popover = aboveComposer?.let {
            subcompose(WorkspaceLayer.AboveComposer, it).singleOrNull()
                ?.measure(contentLimits.copy(minHeight = 0, maxHeight = barTop.coerceAtLeast(0)))
        }
        val pickerOffset = IntOffset(barLeft, barTop - safe.exclude(consumed).getTop(this))
        layout(limits.maxWidth, limits.maxHeight) {
            page.place(left, 0)
            popover?.place(left, 0)
            // Tuning leaves the model label usable above its scrim. A full panel also
            // covers any outgoing HUD, so its scrim belongs above the picker instead.
            val backdrop = panelDismissLayer?.let {
                subcompose(WorkspaceLayer.PanelDismiss, it).single().measure(limits)
            }
            if (!covered) {
                backdrop?.place(0, 0)
                bar.place(barLeft, barTop)
            }
            // Read alignment lines from the finally placed toolbar, including RTL siblings.
            // The picker is measured and placed in this same frame.
            if (picker != null) {
                // Freeze the HUD while the full list takes over. The list itself
                // is not a substitute for the model button as a layout anchor.
                if (!covered && needsAnchor) {
                    pageSlot.anchor = bar.capsuleBounds()?.translate(pickerOffset)
                    pageSlot.modelLabel = bar.pickerModelLabel()?.translate(pickerOffset)
                    pageSlot.labelTravel = bar.pickerModelTravelX()
                }
                val anchor = pageSlot.anchor.takeIf { needsAnchor }
                val label = pageSlot.modelLabel.takeIf { needsAnchor }
                val travel = pageSlot.labelTravel
                subcompose(WorkspaceLayer.Picker) {
                    CompositionLocalProvider(LocalPickerComposerBounds provides anchor, LocalPickerModelLabelBounds provides label,
                        LocalPickerModelTravelX provides travel, content = picker)
                }.singleOrNull()?.measure(limits)?.place(0, 0)
            }
            if (covered) {
                backdrop?.place(0, 0)
                bar.place(barLeft, barTop)
            }
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
internal fun Modifier.behindToolsPage(covered: Boolean) = if (!covered) this else
    clearAndSetSemantics { }.focusProperties { enter = { FocusRequester.Cancel } }.focusGroup()
