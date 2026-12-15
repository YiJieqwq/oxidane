package io.hydrion.hub.ui.theme

import androidx.compose.foundation.border
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.unit.dp

private val capsuleRim = Brush.verticalGradient(
    0f to HubStyle.ComposerBorder,
    .50f to Color(0xFF424242),
    1f to Color(0xFF4A4A4A)
)

/** A fine rim with a softer inner edge, independent of the size of the control. */
internal fun Modifier.capsuleEdge(shape: Shape = CircleShape): Modifier =
    border(1.dp, capsuleRim, shape).border(2.dp, Color.White.copy(alpha = .025f), shape)

// Concentric strokes share the same centerline. Their widths are physical pixels at any density.
private val halo = Stroke(6f)
private val shoulder = Stroke(4f)
private val core = Stroke(2f)

internal fun DrawScope.drawChatControlEdge(outline: Outline, alpha: Float = 1f) {
    val rim = HubStyle.DarkChatControlRim
    drawOutline(outline, rim, alpha = .2f * alpha, style = halo)
    drawOutline(outline, rim, alpha = .375f * alpha, style = shoulder)
    drawOutline(outline, rim, alpha = alpha, style = core)
}

internal fun Modifier.chatControlEdge(shape: Shape = CircleShape, alpha: Float = 1f): Modifier = drawWithCache {
    if (alpha == 0f || size.minDimension <= 2f) return@drawWithCache onDrawWithContent { drawContent() }
    val outline = shape.createOutline(Size(size.width - 2f, size.height - 2f), layoutDirection, this)
    onDrawWithContent {
        drawContent()
        translate(1f, 1f) { drawChatControlEdge(outline, alpha) }
    }
}
