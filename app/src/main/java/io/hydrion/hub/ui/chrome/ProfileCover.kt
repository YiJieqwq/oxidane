package io.hydrion.hub.ui.chrome

import android.os.Build
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.layer.CompositingStrategy
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

internal val ProfileActionBand = 74.dp

/**
 * The cover is the only source. The title, shortcut icons and chat are never
 * recorded in the blur. Share one reduced sample between the fade and both
 * top buttons. Normal portraits and solid finishes allocate no blur layers.
 */
@Composable
internal fun Modifier.profileFrost(
    enabled: Boolean, top: Dp, overPhoto: Boolean, showMore: Boolean = true, progress: () -> Float,
): Modifier {
    if (!enabled || Build.VERSION.SDK_INT < 31 || !LocalView.current.isHardwareAccelerated) return this
    val buttonSize = ChatHeaderLayout.ActionSize.value
    val minimum = LocalMinimumInteractiveComponentSize.current.value
    val diameter = if (minimum.isFinite()) maxOf(buttonSize, minimum) else buttonSize
    val artwork = rememberGraphicsLayer()
    val soft = rememberGraphicsLayer()
    val mask = rememberGraphicsLayer()
    val effect = remember { BlurEffect(20f, 20f, TileMode.Clamp) }
    return drawWithCache {
        val small = IntSize((size.width / density).roundToInt().coerceAtLeast(1),
            (size.height / density).roundToInt().coerceAtLeast(1))
        val sx = size.width / small.width
        val sy = size.height / small.height
        // Resolve dp in the outer scope before recording the reduced layer.
        val frame = size
        val edge = frame.height - ProfileActionBand.toPx()
        // Feather through the bottom of the photo, before the name and actions.
        val fadeStart = small.height - ProfileActionBand.value - 104f
        val gradient = Brush.verticalGradient(listOf(Color.Transparent, Color.White), fadeStart, fadeStart + 56f)
        val buttons = Path().apply {
            // IconButton's minimum touch area may extend beyond its layout slot.
            val inset = (buttonSize - diameter) / 2f
            val start = ChatHeaderLayout.SidePadding.value + inset
            val y = top.value + ChatHeaderLayout.TopPadding.value + inset
            val end = small.width - start - diameter
            if (showMore || layoutDirection == LayoutDirection.Ltr) addOval(Rect(start, y, start + diameter, y + diameter))
            if (showMore || layoutDirection == LayoutDirection.Rtl) addOval(Rect(end, y, end + diameter, y + diameter))
        }
        soft.renderEffect = effect
        mask.compositingStrategy = CompositingStrategy.Offscreen
        onDrawWithContent {
            artwork.record { this@onDrawWithContent.drawContent() }
            drawLayer(artwork)
            soft.record(size = small) {
                scale(1f / sx, 1f / sy, pivot = Offset.Zero) {
                    drawLayer(artwork)
                    // Extend the last part of the same photo into the shortcut band.
                    clipRect(top = edge, right = frame.width, bottom = frame.height) {
                        scale(1f, -2f, pivot = Offset(0f, edge)) { drawLayer(artwork) }
                    }
                }
            }
            mask.record(size = small) {
                drawLayer(soft)
                drawRect(gradient, blendMode = BlendMode.DstIn)
                // Once the page scrolls, both buttons sit on their pinned surface.
                if (overPhoto) clipPath(buttons) { drawLayer(soft) }
            }
            mask.alpha = progress()
            scale(sx, sy, pivot = Offset.Zero) { drawLayer(mask) }
        }
    }
}
