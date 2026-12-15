package io.hydrion.hub.ui.chrome

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import io.hydrion.hub.ui.messages.LocalMessageStyle
import io.hydrion.hub.ui.messages.MessageTone
import kotlin.math.ceil

/** Reuse one reduced top strip for all three glass surfaces. The label, avatar and
 * controls are drawn separately and never recorded in the page's display list. */
internal class HeaderBackdrop(private val page: GraphicsLayer, private val strip: GraphicsLayer) {
    private var origin by mutableStateOf(Offset.Zero)
    private var bottom by mutableFloatStateOf(0f)
    private val reduction = 8f

    val source = Modifier.onGloballyPositioned { origin = it.positionInRoot() }.drawWithCache {
        val radius = 40.dp.toPx()
        val blur = radius / reduction
        val height = (bottom - origin.y + radius * 2).coerceIn(0f, size.height)
        val sampleSize = IntSize(ceil(size.width / reduction).toInt().coerceAtLeast(1),
            ceil(height / reduction).toInt().coerceAtLeast(1))
        strip.renderEffect = BlurEffect(blur, blur, TileMode.Clamp)
        strip.colorFilter = ColorFilter.colorMatrix(ColorMatrix().apply { setToSaturation(2f) })
        onDrawWithContent {
            page.record { this@onDrawWithContent.drawContent() }
            drawLayer(page)
            strip.record(size = sampleSize) {
                scale(1f / reduction, pivot = Offset.Zero) { drawLayer(page) }
            }
        }
    }

    val bounds = Modifier.onGloballyPositioned { bottom = it.positionInRoot().y + it.size.height }

    @Composable
    fun Sample(modifier: Modifier) {
        var at by remember { mutableStateOf(Offset.Zero) }
        Spacer(modifier.onGloballyPositioned { at = it.positionInRoot() }.drawBehind {
            val delta = origin - at
            translate(delta.x, delta.y) { scale(reduction, pivot = Offset.Zero) { drawLayer(strip) } }
        })
    }
}

@Composable
internal fun rememberHeaderBackdrop(): HeaderBackdrop? {
    if (!LocalMessageStyle.current.blueGlassHeader || Build.VERSION.SDK_INT < 31 ||
        !LocalView.current.isHardwareAccelerated) return null
    val page = rememberGraphicsLayer()
    val strip = rememberGraphicsLayer()
    return remember(page, strip) { HeaderBackdrop(page, strip) }
}

@Composable
internal fun HeaderSurface(modifier: Modifier, backdrop: HeaderBackdrop?, content: @Composable BoxScope.() -> Unit) {
    val style = LocalMessageStyle.current
    val dark = style.tone == MessageTone.Dark
    val blue = style.blueGlassHeader
    val ink = if (dark) Color.White else if (blue) Color(0xFF162B46) else Color(0xFF202124)
    val fill = if (blue) {
        val color = if (dark) Color(0xFF212D3B) else Color(0xFFE3F1FE)
        // A solid tint prevents ghost type on software canvases and pre-Android 12.
        if (backdrop == null) color else color.copy(alpha = .76f)
    } else if (dark) Color(0xFF2B2B2B) else Color(0xFFF1F1F3)
    val halo = if (blue && dark) Modifier.dropShadow(CircleShape,
        Shadow(radius = 9.dp, color = Color(0x174682CB))) else Modifier
    CompositionLocalProvider(LocalContentColor provides ink) {
        Box(modifier.then(halo).clip(CircleShape), contentAlignment = Alignment.Center) {
            if (blue && backdrop != null) {
                backdrop.Sample(Modifier.matchParentSize())
                if (dark) Spacer(Modifier.matchParentSize().background(Color(0x441F3959)))
            }
            Spacer(Modifier.matchParentSize().background(fill).drawWithCache {
                val edge = if (dark) listOf(Color(0x20FFFFFF), Color(0x14FFFFFF))
                    else listOf(Color.White, Color(0x3378899C))
                val rim = Brush.verticalGradient(edge)
                val sheen = Brush.verticalGradient(listOf(Color.White.copy(alpha = if (dark) .026f else .21f),
                    Color.Transparent), endY = size.height * .8f)
                val stroke = .55.dp.toPx()
                val radius = CornerRadius((size.minDimension - stroke) / 2f)
                onDrawBehind {
                    if (blue) drawRect(sheen)
                    drawRoundRect(rim, Offset(stroke / 2, stroke / 2), Size(size.width - stroke, size.height - stroke),
                        cornerRadius = radius, style = Stroke(stroke))
                }
            })
            content()
        }
    }
}
