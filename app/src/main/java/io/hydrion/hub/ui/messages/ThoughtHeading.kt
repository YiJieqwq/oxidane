package io.hydrion.hub.ui.messages

import android.os.Build
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.RenderEffect
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

private const val summaryMillis = 420

@Composable
private fun thoughtSweep(running: Boolean, motion: Boolean): State<Float>? {
    if (!running || !motion) return null
    return rememberInfiniteTransition(label = "Thought text").animateFloat(
        initialValue = 0f, targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(1_200, easing = LinearEasing)), label = "Sweep"
    )
}

/** Modulate glyph opacity. The surface behind the text stays outside this layer. */
private fun Modifier.thoughtInk(running: Boolean, sweep: State<Float>?): Modifier {
    if (!running) return this
    return graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }.drawWithCache {
        val diagonal = hypot(size.width, size.height)
        val width = (diagonal * .5f).coerceAtLeast(1f)
        val angle = Math.toRadians(20.0)
        val direction = Offset(cos(angle).toFloat(), sin(angle).toFloat())
        val edge = Color.Black.copy(alpha = .9f)
        val mask = Brush.linearGradient(listOf(edge, Color.Black.copy(alpha = .3f), edge),
            start = Offset.Zero, end = direction * width)
        onDrawWithContent {
            drawContent()
            val origin = direction * ((sweep?.value ?: .5f) * (diagonal + width) - width)
            translate(origin.x, origin.y) {
                drawRect(mask, topLeft = -origin, size = size, blendMode = BlendMode.DstIn)
            }
        }
    }
}

@Composable
internal fun ThoughtHeading(prefix: String, summary: String?, query: String, running: Boolean,
    motion: Boolean, ink: Color, modifier: Modifier = Modifier) {
    val sweep = thoughtSweep(running, motion)
    val titleStyle = MaterialTheme.typography.titleSmall
    val tag = if (sweep == null) Modifier else Modifier.testTag("step-running-title")
    val glyphs = Modifier.thoughtInk(running, sweep)
    Row(modifier.wrapContentWidth(Alignment.Start).then(tag), verticalAlignment = Alignment.CenterVertically) {
        Text(highlighted(prefix, query), glyphs, color = ink, style = titleStyle,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (summary != null) {
            Text(" · ", glyphs.clearAndSetSemantics {}, color = ink, style = titleStyle, maxLines = 1)
            val available = Modifier.weight(1f, fill = false).clipToBounds()
            if (!motion) {
                Text(highlighted(summary, query), available.then(glyphs), color = ink, style = titleStyle,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            } else {
                val travel = with(LocalDensity.current) { 10.dp.roundToPx() }
                val blurLimit = with(LocalDensity.current) { 3.dp.toPx() }
                val blurs = remember(blurLimit) { arrayOfNulls<RenderEffect>(9) }
                AnimatedContent(summary, available, contentAlignment = Alignment.CenterStart, transitionSpec = {
                    val enter = fadeIn(tween(summaryMillis)) + slideInVertically(tween(summaryMillis)) { travel }
                    val exit = fadeOut(tween(summaryMillis)) + slideOutVertically(tween(summaryMillis)) { -travel }
                    (enter togetherWith exit).using(SizeTransform { _, _ -> tween(summaryMillis) })
                }, label = "Thought summary") { line ->
                    val softness = transition.animateFloat(transitionSpec = { tween(summaryMillis) },
                        label = "Summary softness") { if (it == EnterExitState.Visible) 0f else 1f }
                    val current = if (line == summary) glyphs else Modifier.clearAndSetSemantics {}
                    Text(highlighted(line, query), current.graphicsLayer {
                        val level = (softness.value * blurs.lastIndex).roundToInt()
                        renderEffect = if (level == 0 || Build.VERSION.SDK_INT < 31) null else {
                            val radius = blurLimit * level / blurs.lastIndex
                            blurs[level] ?: BlurEffect(radius, radius, TileMode.Decal).also { blurs[level] = it }
                        }
                    }, color = ink, style = titleStyle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@Composable
internal fun ThoughtElapsedText(value: String, running: Boolean, motion: Boolean, ink: Color,
    modifier: Modifier = Modifier) {
    val sweep = thoughtSweep(running, motion)
    val tag = if (sweep == null) Modifier else Modifier.testTag("step-running-duration")
    Text(value, modifier.then(tag).thoughtInk(running, sweep), color = ink,
        style = MaterialTheme.typography.labelSmall, maxLines = 1, softWrap = false)
}
