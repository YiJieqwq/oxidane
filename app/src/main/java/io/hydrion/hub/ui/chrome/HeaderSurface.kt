package io.hydrion.hub.ui.chrome

import android.os.Build
import androidx.compose.animation.core.EaseInOut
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
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.CompositingStrategy
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.lerp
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
import kotlin.math.floor

/** Record only the transcript. The header shares a reduced strip across its three
 * capsules. The editor samples a separate narrow band at its current IME position. */
internal class ChatBackdrop(private val page: GraphicsLayer, private val strip: GraphicsLayer, private val dark: Boolean) {
    private var origin by mutableStateOf(Offset.Zero)
    private var bottom by mutableFloatStateOf(0f)
    private val reduction = 4f
    private val glassRadius = 6.dp
    private val sampleFilter = ColorFilter.colorMatrix(ColorMatrix().apply {
        setToSaturation(2f)
        if (dark) {
            // Subtract half the Rec. 709 luma from the blurred sample's alpha.
            // This limits glare from photos while retaining dim chat bubbles.
            this[3, 0] = -.1063f
            this[3, 1] = -.3576f
            this[3, 2] = -.0361f
        }
    })

    private fun configure(layer: GraphicsLayer, radius: Float) {
        val blur = radius / reduction
        layer.renderEffect = BlurEffect(blur, blur, TileMode.Clamp)
        layer.colorFilter = sampleFilter
    }

    private fun DrawScope.capture(layer: GraphicsLayer, start: Float, end: Float) {
        val sampleSize = IntSize(ceil(page.size.width / reduction).toInt().coerceAtLeast(1),
            ceil((end - start) / reduction).toInt().coerceAtLeast(1))
        layer.record(size = sampleSize) {
            scale(1f / reduction, pivot = Offset.Zero) {
                translate(top = -start) { drawLayer(page) }
            }
        }
    }

    // Both brushes end at zero in strip coordinates. Moving the origin keeps
    // the fade pinned to the screen while the captured rows move underneath.
    private fun fade(color: Color, length: Float) = Brush.verticalGradient(
        List(8) { color.copy(alpha = color.alpha * EaseInOut.transform(1f - it / 7f)) },
        startY = -length / reduction, endY = 0f,
    )

    // The title and controls are siblings of the sampled rows. Only the
    // reduced strip needs an isolated mask, never the full scrolling column.
    fun Modifier.behindPinnedBar(height: Int, background: Color, overlap: () -> Int) = drawWithCache {
        val radius = glassRadius.toPx()
        val blur = radius / reduction
        strip.renderEffect = BlurEffect(blur, blur, TileMode.Clamp)
        strip.alpha = if (dark) 1f else .48f
        val feather = if (dark) obtainGraphicsLayer().apply {
            compositingStrategy = CompositingStrategy.Offscreen
        } else null
        // Centre the transition on the lower edge to protect the second line.
        val tail = if (dark) 16.dp.toPx() else 0f
        val mask = fade(Color.White, 32.dp.toPx())
        val tint = fade(background.copy(alpha = .52f), 56.dp.toPx())
        onDrawWithContent {
            val end = overlap().toFloat().coerceAtMost(size.height)
            val bottom = (end + tail).coerceAtMost(size.height)
            if (bottom <= 0f) {
                drawContent()
                return@onDrawWithContent
            }
            val top = (end - height).coerceAtLeast(0f)
            val start = floor((top - 2 * radius).coerceAtLeast(0f) / reduction) * reduction
            page.record { this@onDrawWithContent.drawContent() }
            drawLayer(page)
            capture(strip, start, (bottom + 2 * radius).coerceAtMost(size.height))
            feather?.record(size = strip.size) {
                drawRect(background)
                drawLayer(strip)
                val edge = (end + tail - start) / reduction
                translate(top = edge) {
                    val origin = Offset(0f, -edge)
                    drawRect(mask, origin, size, blendMode = BlendMode.DstIn)
                    drawRect(tint, origin, size)
                }
            }
            clipRect(top = top, bottom = bottom) {
                if (feather == null) drawRect(background)
                translate(top = start) { scale(reduction, pivot = Offset.Zero) { drawLayer(feather ?: strip) } }
            }
        }
    }

    val source = Modifier.onGloballyPositioned { origin = it.positionInRoot() }.drawWithCache {
        val radius = glassRadius.toPx()
        val height = (bottom - origin.y + radius * 2).coerceIn(0f, size.height)
        configure(strip, radius)
        onDrawWithContent {
            page.record { this@onDrawWithContent.drawContent() }
            drawLayer(page)
            capture(strip, 0f, height)
        }
    }

    val bounds = Modifier.onGloballyPositioned { bottom = it.positionInRoot().y + it.size.height }

    @Composable
    fun Sample(modifier: Modifier, editor: Boolean) {
        var at by remember { mutableStateOf(Offset.Zero) }
        val band = if (editor) rememberGraphicsLayer() else strip
        Spacer(modifier.onGloballyPositioned { at = it.positionInRoot() }.drawWithCache {
            val radius = glassRadius.toPx()
            if (editor) configure(band, radius)
            onDrawBehind {
                // Composite the filtered band over black, never over sharp text.
                if (dark) drawRect(Color.Black)
                val delta = origin - at
                // Align the sample grid with the page during keyboard and draft motion.
                val start = if (editor) floor((-delta.y - 2 * radius).coerceAtLeast(0f) / reduction) * reduction else 0f
                if (editor) capture(band, start, (size.height - delta.y + 2 * radius).coerceAtMost(page.size.height.toFloat()))
                translate(delta.x, delta.y + start) { scale(reduction, pivot = Offset.Zero) { drawLayer(band) } }
            }
        })
    }
}

@Composable
internal fun rememberChatBackdrop(): ChatBackdrop? {
    val style = LocalMessageStyle.current
    if (!style.blueGlassHeader || Build.VERSION.SDK_INT < 31 ||
        !LocalView.current.isHardwareAccelerated) return null
    val page = rememberGraphicsLayer()
    val strip = rememberGraphicsLayer()
    val dark = style.tone == MessageTone.Dark
    return remember(page, strip, dark) { ChatBackdrop(page, strip, dark) }
}

internal fun Modifier.glassHalo(shape: Shape, strength: Float = 1f): Modifier =
    dropShadow(shape, Shadow(radius = 9.dp, color = Color(0x1765809A), alpha = strength))

// Reduce the green/magenta signal behind the two lines of type. Keep the
// sampled luma and red-blue difference so light and warm/cool edges still pass.
private val titleGlassFilter = ColorFilter.colorMatrix(ColorMatrix().apply {
    val strength = .38f
    for (row in 0..2) {
        // Move G towards (R + B) / 2, sharing the correction by Rec. 709 weight.
        val shift = strength * (if (row == 1) .7152f - 1f else .7152f)
        this[row, 0] -= shift / 2
        this[row, 1] += shift
        this[row, 2] -= shift / 2
    }
})

@Composable
internal fun BoxScope.ChatFinish(backdrop: ChatBackdrop?, shape: Shape, editor: Boolean = false, textGlass: Boolean = false) {
    // The header already clips its contents. The editor has an independent foreground surface.
    val backing = Modifier.matchParentSize()
    Box(if (editor) backing.clip(shape) else backing) {
        if (LocalMessageStyle.current.blueGlassHeader && backdrop != null) {
            val sample = Modifier.matchParentSize()
            backdrop.Sample(if (textGlass) sample.graphicsLayer { colorFilter = titleGlassFilter } else sample, editor)
        }
        Spacer(Modifier.matchParentSize().chromeCoating(shape, frosted = backdrop != null))
    }
}

// Profile buttons already sit over the frosted photo or pinned rows. Only
// apply the shared tint and fine rim there, without sampling the page twice.
@Composable
internal fun Modifier.chromeCoating(shape: Shape, frosted: Boolean, cover: Float = 0f): Modifier {
    val style = LocalMessageStyle.current
    val dark = style.tone == MessageTone.Dark
    val blue = style.blueGlassHeader
    val tint = when {
        !blue -> if (dark) Color(0xFF2B2B2B) else Color(0xFFF1F1F3)
        // A solid tint prevents ghost type on software canvases and pre-Android 12.
        !frosted -> if (dark) Color(0xFF252D35) else Color(0xFFE3F1FE)
        dark -> Color(0x99333A3D)
        else -> Color(0xC2E3F1FE)
    }
    val fill = if (cover > 0f) {
        // Keep white icons readable over the full photo, even without live blur.
        lerp(tint, if (frosted) Color(0x9406090D) else Color(0xFF303030), cover)
    } else tint
    return background(fill).drawWithCache {
        val rim = when {
            // Keep the glints near opposite corners as the editor stretches.
            dark && blue && frosted -> Brush.linearGradient(
                0f to Color(0x5BE8F1F8), .35f to Color(0x1FCCDDEB),
                .62f to Color(0x0FC3D2DE), 1f to Color(0x42BDD5E7),
                end = Offset(size.height * .6f * size.height / size.width.coerceAtLeast(1f), size.height * 1.5f)
            )
            dark -> Brush.verticalGradient(listOf(Color(0x20FFFFFF), Color(0x14FFFFFF)))
            else -> Brush.verticalGradient(listOf(Color.White, Color(0x3378899C)))
        }
        val sheen = Brush.verticalGradient(listOf(Color.White.copy(alpha = if (dark) .026f else .21f),
            Color.Transparent), endY = size.height * .8f)
        val stroke = .55.dp.toPx().coerceAtMost(size.minDimension)
        val outline = shape.createOutline(Size(size.width - stroke, size.height - stroke), layoutDirection, this)
        onDrawBehind {
            if (blue) drawRect(sheen)
            translate(stroke / 2, stroke / 2) { drawOutline(outline, rim, style = Stroke(stroke)) }
        }
    }
}

@Composable
internal fun HeaderSurface(
    modifier: Modifier, backdrop: ChatBackdrop?, textGlass: Boolean = false, content: @Composable BoxScope.() -> Unit,
) {
    val style = LocalMessageStyle.current
    val dark = style.tone == MessageTone.Dark
    val blue = style.blueGlassHeader
    val ink = if (dark) Color.White else if (blue) Color(0xFF162B46) else Color(0xFF202124)
    val halo = if (blue && dark) Modifier.glassHalo(CircleShape) else Modifier
    CompositionLocalProvider(LocalContentColor provides ink) {
        Box(modifier.then(halo).clip(CircleShape), contentAlignment = Alignment.Center) {
            ChatFinish(backdrop, CircleShape, textGlass = textGlass)
            content()
        }
    }
}
