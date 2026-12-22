package io.hydrion.hub.ui.stickers

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.hydrion.hub.R
import io.hydrion.hub.stickers.Sticker

private val LocalPreviewWindow = staticCompositionLocalOf<PreviewWindow?> { null }
private val LocalPreviewHost = staticCompositionLocalOf<PreviewHost?> { null }
internal const val SLIDE_TICK_INTERVAL_MS = 80L

private class PreviewHost(
    val window: PreviewWindow, val vm: StickerViewModel, val colors: ColorScheme,
    val viewPack: State<(Sticker) -> Unit>, val remove: State<(Sticker) -> Unit>, val favorite: State<(Sticker) -> Unit>,
    val saveOriginal: State<(Sticker) -> Unit>, val stage: State<(Sticker) -> (() -> Unit)?>, val inChat: Boolean,
) {
    val targets = mutableSetOf<PreviewKey>()
    var panelHeightPx by mutableIntStateOf(0)
}

private class PreviewKey(val host: PreviewHost, val item: Sticker) {
    var position: LayoutCoordinates? = null
    val current get() = this in host.targets && host.vm.saved[item.key] == item
}

private class PreviewWindow {
    var selection: StickerDrag? = null
    var held: PreviewKey? = null
    var visible by mutableStateOf<PreviewKey?>(null)
    var menu by mutableStateOf(false)
    var editing by mutableStateOf(false)
    var multiple = false
    var blockGesture = false
    var overSticker by mutableStateOf(false)

    fun dismiss() {
        held = null
        visible = null
        menu = false
        editing = false
        overSticker = false
    }

    fun move(key: PreviewKey, offset: Offset): Boolean {
        if (menu || editing) return false
        // Keep the last image in a gap, but only a hold on a real tile opens its menu.
        val spot = key.position?.takeIf { it.isAttached }?.localToRoot(offset)
        val next = if (spot == null) null else key.host.targets.firstOrNull {
            val child = it.position
            child != null && child.isAttached && child.boundsInRoot().contains(spot)
        }?.takeIf { it.current }
        overSticker = next != null
        if (next == null) return false
        // Favorites and the original pack can both show the same asset.
        val changed = next.item.key != visible?.item?.key
        visible = next
        return changed
    }
}

// Register the gesture with the whole window. Another finger may land outside
// the grid, including on the button that would otherwise commit the batch.
@Composable
internal fun rememberStickerDrag(thread: String): StickerDrag {
    val window = LocalPreviewWindow.current
    val selection = remember(thread) { StickerDrag() }
    DisposableEffect(window, selection) {
        window?.selection = selection
        onDispose {
            selection.cancel()
            if (window?.selection === selection) window.selection = null
        }
    }
    return selection
}

/** A second finger or a paused window can cancel even before long press
 * recognition. Consume the remaining events so the old up cannot become a click. */
private suspend fun PointerInputScope.observePreview(window: PreviewWindow) = awaitEachGesture {
    awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
    window.blockGesture = false
    try {
        do {
            val touches = awaitPointerEvent(PointerEventPass.Initial).changes
            if (touches.size > 1 && !window.multiple) {
                window.multiple = true
                if (window.held != null || window.visible != null || window.selection?.held == true) {
                    window.blockGesture = true
                }
                window.selection?.cancel()
                if (window.held != null) window.dismiss()
            }
            if (window.blockGesture) touches.forEach { it.consume() }
        } while (touches.any { it.pressed })
    } finally {
        window.multiple = false
    }
}

/** Keep the preview and the keyboard in one pointer tree, outside of the clipped dock. */
@Composable
internal fun StickerPreviewWindow(content: @Composable () -> Unit) {
    val window = remember { PreviewWindow() }
    val active = window.visible
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) {
                if (window.selection?.held == true) window.blockGesture = true
                window.selection?.cancel()
                window.dismiss()
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    Box(Modifier.fillMaxSize().pointerInput(window) { observePreview(window) }) {
        val menu = window.menu
        val underlay = if (active == null) Modifier else Modifier.clearAndSetSemantics { }
        // Keep the grid sharp for sliding between stickers until the menu takes over.
        val blur by animateFloatAsState(if (menu) 22f else 0f, tween(120), label = "Sticker menu blur")
        Box(Modifier.fillMaxSize().then(if (menu) underlay.blur(blur.dp) else underlay)) {
            CompositionLocalProvider(LocalPreviewWindow provides window, content = content)
        }
        if (active != null) {
            val host = active.host
            // The menu must remove the row that was previewed, even after a shelf refresh.
            val remove = remember(active) { host.remove.value }
            val haptic by rememberUpdatedState(LocalHapticFeedback.current)
            LaunchedEffect(active, menu, window.overSticker) {
                if (!menu) {
                    if (!window.overSticker) return@LaunchedEffect
                    kotlinx.coroutines.delay(1300)
                    if (window.visible === active && window.overSticker && window.held != null && active.current) {
                        window.menu = true
                    }
                } else if (window.visible === active && window.overSticker && active.current &&
                    window.held?.current == true) {
                    // The timer can expire as the old conversation leaves composition.
                    // Acknowledge only a menu actually mounted under a live finger.
                    haptic.performHapticFeedback(HapticFeedbackType.ContextClick)
                }
            }
            fun select(action: () -> Unit) {
                if (window.visible !== active || !active.current) return
                window.dismiss()
                action()
            }
            BackHandler(onBack = window::dismiss)
            MaterialTheme(colorScheme = host.colors) {
                StickerPreviewOverlay(
                    host.vm, active.item, menu, window.editing, host.panelHeightPx,
                    edit = {
                        if (window.visible === active && active.current && window.menu) window.editing = true
                    },
                    dismiss = window::dismiss,
                    save = { select { host.vm.setCaption(active.item.key, it) } },
                    saveOriginal = { select { host.saveOriginal.value(active.item) } },
                    star = { select { host.favorite.value(active.item) } },
                    inChat = host.inChat,
                    stage = if (host.inChat) null else host.stage.value(active.item)?.let { stage ->
                        { select(stage) }
                    },
                    viewPack = { select { host.viewPack.value(active.item) } },
                    remove = { select { remove(active.item) } },
                )
            }
        }
    }
}

@Composable
internal fun StickerPreviewHost(
    vm: StickerViewModel, thread: String, inChat: Boolean, viewPack: (Sticker) -> Unit,
    remove: (Sticker) -> Unit, saveOriginal: (Sticker) -> Unit, favorite: (Sticker) -> Unit,
    stage: (Sticker) -> (() -> Unit)? = { null }, content: @Composable (Modifier) -> Unit,
) {
    val window = LocalPreviewWindow.current
    if (window == null) {
        content(Modifier)
        return
    }
    val colors = MaterialTheme.colorScheme
    val view = rememberUpdatedState(viewPack)
    val delete = rememberUpdatedState(remove)
    val star = rememberUpdatedState(favorite)
    val export = rememberUpdatedState(saveOriginal)
    val add = rememberUpdatedState(stage)
    val host = remember(window, vm, thread, inChat, colors) {
        PreviewHost(window, vm, colors, view, delete, star, export, add, inChat)
    }
    DisposableEffect(host) {
        onDispose {
            if (window.held?.host === host || window.visible?.host === host) window.dismiss()
        }
    }
    CompositionLocalProvider(LocalPreviewHost provides host) {
        content(Modifier.onSizeChanged { host.panelHeightPx = it.height })
    }
}

@Composable
internal fun Modifier.stickerPreviewKey(item: Sticker, onClick: () -> Unit, inspect: () -> Unit): Modifier {
    val host = LocalPreviewHost.current ?: return panelKey(onClick, onHold = inspect)
    val window = host.window
    val detail = rememberUpdatedState(inspect)
    val key = remember(host, item) { PreviewKey(host, item) }
    val click by rememberUpdatedState(onClick)
    val haptic by rememberUpdatedState(LocalHapticFeedback.current)
    var pressed by remember(key) { mutableStateOf(false) }
    val down by remember(key) {
        derivedStateOf { window.visible?.let { it === key && !window.menu } ?: pressed }
    }
    val scale by animateFloatAsState(if (down) .80f else 1f,
        if (down) tween(100) else spring(dampingRatio = .55f, stiffness = 540f), label = "Sticker press")
    DisposableEffect(key) {
        host.targets += key
        onDispose {
            host.targets -= key
            if (window.held === key || window.visible === key) window.dismiss()
        }
    }
    val menuLabel = stringResource(R.string.sticker_peek_menu)
    val infoLabel = stringResource(R.string.sticker_peek_details)
    return onGloballyPositioned { key.position = it }.semantics(mergeDescendants = true) {
        onClick { click(); true }
        onLongClick(label = menuLabel) {
            if (key.current) {
                window.visible = key
                window.menu = true
            }
            true
        }
        customActions = listOf(CustomAccessibilityAction(infoLabel) { detail.value(); true })
    }.onKeyEvent {
        if (it.key == Key.Enter || it.key == Key.DirectionCenter || it.key == Key.Spacebar) {
            if (it.type == KeyEventType.KeyUp) click()
            true
        } else false
    }.focusable().pointerInput(key) {
        awaitEachGesture {
            val first = awaitFirstDown()
            first.consume()
            if (window.multiple || window.held != null || window.visible != null || !key.current) return@awaitEachGesture
            window.held = key
            pressed = true
            var released = false
            try {
                val ended = withTimeoutOrNull(200) {
                    while (true) {
                        val touch = awaitPointerEvent().changes.singleOrNull() ?: break
                        if (touch.id != first.id || touch.isConsumed || window.held !== key ||
                            touch.isOutOfBounds(size, extendedTouchPadding) ||
                            (touch.position - first.position).getDistance() > viewConfiguration.touchSlop) break
                        if (!touch.pressed) {
                            touch.consume()
                            if (key.current) click()
                            break
                        }
                        if (awaitPointerEvent(PointerEventPass.Final).changes.any { it.isConsumed }) break
                    }
                }
                if (ended == null && window.held === key && key.current) {
                    window.visible = key
                    window.overSticker = true
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    var nextTick = 0L
                    while (window.held === key) {
                        val touch = awaitPointerEvent().changes.find { it.id == first.id } ?: break
                        if (touch.isConsumed || window.held !== key) break
                        touch.consume()
                        if (!touch.pressed) {
                            released = true
                            break
                        }
                        if (window.move(key, touch.position) && touch.uptimeMillis >= nextTick) {
                            // Rate-limit only the ticks. Artwork and menu timing follow every move.
                            haptic.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
                            nextTick = touch.uptimeMillis + SLIDE_TICK_INTERVAL_MS
                        }
                    }
                }
            } finally {
                pressed = false
                if (window.held === key) {
                    window.held = null
                    if (!released || !window.menu) window.dismiss()
                }
            }
        }
    }.graphicsLayer { scaleX = scale; scaleY = scale }
}
