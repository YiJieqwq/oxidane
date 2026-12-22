package io.hydrion.hub.ui.composer

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance

internal val ColorScheme.isDarkComposer: Boolean
    get() = onSurface.luminance() > surfaceContainerHigh.luminance()

// Share control ink across the dock. Placeholder text and disabled actions keep their own contrast.
internal val ColorScheme.composerControlInk: Color
    get() = if (isDarkComposer) Color.White else onSurface

internal fun chatTerminalInk(smartTerminalEnabled: Boolean): Color =
    if (smartTerminalEnabled) Color(0xFFC27B13) else Color(0xFFB6C4FF)
