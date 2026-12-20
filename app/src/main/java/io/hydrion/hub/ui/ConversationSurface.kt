package io.hydrion.hub.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import io.hydrion.hub.ui.messages.LocalMessageStyle
import io.hydrion.hub.ui.messages.MessageTone

// Neutral cool surfaces are shared by both finishes. Blue is reserved for actions and selection.
private val night = darkColorScheme(
    primary = Color(0xFF9FCDF4), onPrimary = Color(0xFF08283F),
    primaryContainer = Color(0xFF253644), onPrimaryContainer = Color(0xFFB4DBFC),
    secondary = Color(0xFFC4CAD1), onSecondary = Color(0xFF252A30),
    secondaryContainer = Color(0xFF2B3037), onSecondaryContainer = Color(0xFFE6EBF2),
    tertiary = Color(0xFFC7C4D9), onTertiary = Color(0xFF2F2B42),
    tertiaryContainer = Color(0xFF373745), onTertiaryContainer = Color(0xFFE6E4F3),
    background = Color.Black, onBackground = Color(0xFFF4F5F7),
    surface = Color(0xFF121519), surfaceDim = Color(0xFF121519), surfaceBright = Color(0xFF393E45),
    surfaceContainerLowest = Color(0xFF0E1115), surfaceContainerLow = Color(0xFF191D22),
    surfaceContainer = Color(0xFF1C2025), surfaceContainerHigh = Color(0xFF282C31),
    surfaceContainerHighest = Color(0xFF333840), surfaceVariant = Color(0xFF3F444A),
    onSurface = Color(0xFFF0F2F5), onSurfaceVariant = Color(0xFFC1C6CC),
    outline = Color(0xFF90969E), outlineVariant = Color(0xFF393E44),
    inverseSurface = Color(0xFFE6E9ED), inverseOnSurface = Color(0xFF292E34),
)
private val day = lightColorScheme(
    primary = Color(0xFF245E93), onPrimary = Color.White,
    primaryContainer = Color(0xFFE1EDF8), onPrimaryContainer = Color(0xFF174670),
    secondary = Color(0xFF495B6B), onSecondary = Color.White,
    secondaryContainer = Color(0xFFE8EBEE), onSecondaryContainer = Color(0xFF252A31),
    tertiary = Color(0xFF5B5676), onTertiary = Color.White,
    tertiaryContainer = Color(0xFFEBE9F4), onTertiaryContainer = Color(0xFF403C57),
    background = Color(0xFFF6F7F9), onBackground = Color(0xFF181C21),
    surface = Color(0xFFF7F8FA), surfaceDim = Color(0xFFD8DBE1), surfaceBright = Color(0xFFFAFBFD),
    surfaceContainerLowest = Color.White, surfaceContainerLow = Color(0xFFEFF2F5),
    surfaceContainer = Color.White, surfaceContainerHigh = Color(0xFFE9ECEF),
    surfaceContainerHighest = Color(0xFFE2E5E9), surfaceVariant = Color(0xFFE1E5EA),
    onSurface = Color(0xFF171D28), onSurfaceVariant = Color(0xFF444E5F),
    outline = Color(0xFF727981), outlineVariant = Color(0xFFC5CAD1),
    inverseSurface = Color(0xFF292E34), inverseOnSurface = Color(0xFFEEF0F3),
)

internal fun conversationColors(tone: MessageTone) = if (tone == MessageTone.Dark) night else day

private val expressiveMotion = MotionScheme.expressive()
private val expressiveShapes = Shapes()

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun TimelineTheme(colors: ColorScheme, content: @Composable () -> Unit) {
    MaterialExpressiveTheme(colorScheme = colors, motionScheme = expressiveMotion, shapes = expressiveShapes,
        typography = MaterialTheme.typography, content = content)
}

/** Preserve the same editor, focus owner and pager when appearance changes in another window. */
@Composable
internal fun ConversationSurface(modifier: Modifier, contentAlignment: Alignment, content: @Composable BoxScope.() -> Unit) {
    val scheme = conversationColors(LocalMessageStyle.current.tone)
    MaterialTheme(
        colorScheme = scheme,
        motionScheme = expressiveMotion,
        shapes = expressiveShapes,
    ) {
        CompositionLocalProvider(LocalContentColor provides scheme.onBackground) {
            Box(modifier, contentAlignment, content = content)
        }
    }
}
