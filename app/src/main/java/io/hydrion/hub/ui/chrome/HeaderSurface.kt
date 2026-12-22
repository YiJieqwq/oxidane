package io.hydrion.hub.ui.chrome

import android.os.Build
import androidx.compose.animation.core.EaseInOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.CompositingStrategy
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Dp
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
    private var sourceSize by mutableStateOf(IntSize.Zero)
    private var bottom by mutableFloatStateOf(0f)
    private val reduction = 4f
    private val glassRadius = 6.dp
    // Radii are in screen space. Only the recorded layer is downscaled.
    private val chatRadius = if (dark) 12.dp else glassRadius
    private val chatFilter = backdropFilter(chat = true)
    private val inputFilter = if (dark) backdropFilter(chat = false) else chatFilter

    private fun backdropFilter(chat: Boolean) = ColorFilter.colorMatrix(ColorMatrix().apply {
        setToSaturation(2f)
        if (dark) {
            // Subtract half the Rec. 709 luma from the blurred sample's alpha.
            // Pass more red through the blue tint. For chat, offset the extra
            // light on yellow highlights behind the small status labels.
            // Both channel differences vanish on neutral backgrounds.
            val warmth = .15f
            val balance = if (chat) .18f else 0f
            this[3, 0] = -.1063f + warmth
            this[3, 1] = -.3576f - balance
            this[3, 2] = -.0361f - warmth + balance
        }
    })

    private fun configure(layer: GraphicsLayer, radius: Float, filter: ColorFilter) {
        val blur = radius / reduction
        layer.renderEffect = BlurEffect(blur, blur, TileMode.Clamp)
        layer.colorFilter = filter
    }

    private fun DrawScope.capture(layer: GraphicsLayer, start: Float, end: Float, width: Int = page.size.width) {
        val sampleSize = IntSize(ceil(width / reduction).toInt().coerceAtLeast(1),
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

    val source = Modifier.onGloballyPositioned {
        origin = it.positionInRoot()
        sourceSize = it.size
    }.drawWithCache {
        val radius = chatRadius.toPx()
        // The sticker and footer sources only feed local samples, with no header strip.
        val height = if (bottom > 0f) (bottom - origin.y + radius * 2).coerceIn(0f, size.height) else 0f
        if (height > 0f) configure(strip, radius, chatFilter)
        onDrawWithContent {
            page.record { this@onDrawWithContent.drawContent() }
            drawLayer(page)
            if (height > 0f) capture(strip, 0f, height)
        }
    }

    val bounds = Modifier.onGloballyPositioned { bottom = it.positionInRoot().y + it.size.height }

    @Composable
    fun Sample(modifier: Modifier, editor: Boolean, blurRadius: Dp = glassRadius, chat: Boolean = false) {
        var at by remember { mutableStateOf(Offset.Zero) }
        val band = if (editor) rememberGraphicsLayer() else strip
        Spacer(modifier.onGloballyPositioned { at = it.positionInRoot() }.drawWithCache {
            val radius = if (chat) chatRadius.toPx() else blurRadius.toPx()
            if (editor) configure(band, radius, if (chat) chatFilter else inputFilter)
            onDrawBehind {
                // Composite the filtered band over black, never over sharp text.
                if (dark) drawRect(Color.Black)
                val delta = origin - at
                // Align the sample grid with the page during keyboard and draft motion.
                val start = if (editor) floor((-delta.y - 2 * radius).coerceAtLeast(0f) / reduction) * reduction else 0f
                if (editor) {
                    // The panel can draw before a new layer's first recording, or stay still
                    // as the IME uncovers more rows. Observe the measured size in both cases.
                    val bounds = sourceSize
                    val end = (size.height - delta.y + 2 * radius).coerceAtMost(bounds.height.toFloat())
                    capture(band, start, end, bounds.width)
                }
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

// All three capsules use the title's contrast correction, so a flat colour
// passing behind them keeps the same hue. Preserve luma and red-blue contrast.
private val headerGlassFilter = ColorFilter.colorMatrix(ColorMatrix().apply {
    val strength = .58f
    for (row in 0..2) {
        // Move G towards (R + B) / 2, sharing the correction by Rec. 709 weight.
        val shift = strength * (if (row == 1) .7152f - 1f else .7152f)
        this[row, 0] -= shift / 2
        this[row, 1] += shift
        this[row, 2] -= shift / 2
    }
})

@Composable
internal fun BoxScope.ChatFinish(
    backdrop: ChatBackdrop, shape: Shape, tint: Color, editor: Boolean = false,
) {
    // The header already clips its contents. The editor has an independent foreground surface.
    val backing = Modifier.matchParentSize()
    Box(if (editor) backing.clip(shape) else backing) {
        val sample = if (!editor && LocalMessageStyle.current.tone == MessageTone.Dark)
            backing.graphicsLayer { colorFilter = headerGlassFilter } else backing
        backdrop.Sample(sample, editor, chat = true)
        Spacer(Modifier.matchParentSize().chromeCoating(shape, frosted = true, tint = tint))
    }
}

// Keep the M3 container role on the chat canvas. White highlights have already
// been limited by ChatBackdrop, leaving room for the foreground and status line.
internal fun Color.glassTint(dark: Boolean): Color {
    val opacity = if (dark) .6f else .86f
    val canvas = if (dark) 0f else 1f
    fun channel(c: Float) = (canvas + (c - canvas) / opacity).coerceIn(0f, 1f)
    return copy(red = channel(red), green = channel(green), blue = channel(blue), alpha = opacity)
}

// A single opaque stroke keeps the same colour on all sides, even as text
// moves under the sampled layer. A border does not change the hit region.
@Composable
internal fun Modifier.glassOutline(shape: Shape): Modifier =
    border(.5.dp, MaterialTheme.colorScheme.outlineVariant, shape)

// The profile header is already frosted. Give it the same coating without
// recapturing the portrait or blurring its foreground a second time.
@Composable
internal fun Modifier.chromeCoating(
    shape: Shape, frosted: Boolean, tint: Color, cover: Float = 0f,
): Modifier {
    val dark = LocalMessageStyle.current.tone == MessageTone.Dark
    val base = if (frosted) tint.glassTint(dark) else tint
    val fill = if (cover > 0f) {
        // Keep white icons readable over the full photo, even without live blur.
        lerp(base, if (frosted) Color(0x9406090D) else Color(0xFF303030), cover)
    } else base
    val coating = background(fill)
    return if (frosted) coating.glassOutline(shape) else coating
}

@Composable
internal fun HeaderSurface(
    modifier: Modifier, backdrop: ChatBackdrop?,
    identity: Boolean = false, content: @Composable BoxScope.() -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val shape = if (identity) RoundedCornerShape(20.dp) else CircleShape
    val tint = colors.surfaceContainerHigh
    val glass = backdrop.takeIf { LocalMessageStyle.current.blueGlassHeader }
    val surface = if (glass == null) Modifier.background(tint, shape) else Modifier
    CompositionLocalProvider(LocalContentColor provides colors.onSurface) {
        Box(modifier.then(surface).clip(shape), contentAlignment = Alignment.Center) {
            if (glass != null) ChatFinish(glass, shape, tint)
            content()
        }
    }
}
