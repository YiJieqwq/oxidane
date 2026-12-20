package io.hydrion.hub.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color

internal fun ColorScheme.composerActionFill(accented: Boolean, darkChat: Boolean): Color = when {
    darkChat -> if (accented) Color(0xFF2B67C5) else Color(0xFF234170)
    accented -> primary
    else -> surfaceContainerHighest
}

internal fun ColorScheme.composerActionInk(accented: Boolean, darkChat: Boolean): Color = when {
    darkChat -> if (accented) Color(0xFFF8FAFC) else Color(0xFF8D8D8D)
    accented -> onPrimary
    else -> onSurfaceVariant
}

// The accent used as text is too bright to put a white arrow on.
internal fun sendButtonFill(darkChat: Boolean): Color =
    if (darkChat) Color(0xFF367EBE) else Color(0xFF246CA8)
