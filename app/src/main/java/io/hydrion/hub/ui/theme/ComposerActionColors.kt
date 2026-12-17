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
