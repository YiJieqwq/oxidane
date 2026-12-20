package io.hydrion.hub.ui.stickers

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.hydrion.hub.model.Mode
import kotlinx.coroutines.delay

internal enum class StickerTab { Emoji, Stickers, Chat }

/** Re-register the same document launchers when Android recreates the host mid-pick. */
@Composable
internal fun rememberStickerDock(thread: String, mode: Mode): StickerDock {
    val saver = remember(thread, mode) {
        listSaver<StickerDock, String>(
            save = { if (it.visible) listOf(thread, mode.name, it.tab.name) else emptyList() },
            restore = { saved ->
                if (saved[0] != thread || saved[1] != mode.name) null
                else StickerDock().apply {
                    tab = StickerTab.entries.firstOrNull { it.name == saved[2] } ?: StickerTab.Emoji
                    open(0.dp)
                }
            },
        )
    }
    return rememberSaveable(thread, mode, saver = saver) { StickerDock() }
}

/** One dock per chat. The panel and IME occupy the same bottom inset, including during handoff. */
@Stable
internal class StickerDock {
    var visible by mutableStateOf(false)
        private set
    var tab by mutableStateOf(StickerTab.Emoji)
    private var entryIme by mutableStateOf(0.dp)
    var waitingForIme by mutableStateOf(false)
        private set

    fun open(ime: Dp) {
        entryIme = ime
        waitingForIme = false
        visible = true
    }

    fun close(keyboard: Boolean = false) {
        waitingForIme = visible && keyboard
        visible = false
    }

    @Composable
    fun space(ime: WindowInsets, navigation: WindowInsets): Dp {
        val density = LocalDensity.current
        val screen = with(density) { LocalWindowInfo.current.containerSize.height.toDp() }
        val maxHeight = minOf(430.dp, screen * .54f)
        val desired = entryIme.takeIf { it > 0.dp } ?: (screen * .395f)
        val full = desired.coerceIn(minOf(260.dp, maxHeight), maxHeight)
        if (waitingForIme) {
            // Hold the old edge through the rising IME. A shorter keyboard can settle at
            // a different height, and hardware keyboards need not produce any insets.
            val raised = (ime.getBottom(density) - navigation.getBottom(density)).coerceAtLeast(0)
            LaunchedEffect(raised, full) {
                if (raised < with(density) { full.roundToPx() }) delay(if (raised > 0) 96L else 320L)
                waitingForIme = false
            }
        }
        val replacingIme = visible && entryIme > 0.dp
        val animated by animateDpAsState(
            if (visible || waitingForIme) full else 0.dp,
            if (replacingIme) snap() else tween(180), label = "Sticker dock",
        )
        // Even snap() updates after composition. Reserve the captured keyboard
        // height in this measure pass when the IME disappears synchronously.
        val height = if (replacingIme) full else animated
        // The dock replaces the keyboard all the way to the window edge. Its animated
        // height (like entryIme) excludes the navigation bar, which stays stationary.
        return if (height > 0.dp) height + with(density) { navigation.getBottom(this).toDp() } else 0.dp
    }
}
