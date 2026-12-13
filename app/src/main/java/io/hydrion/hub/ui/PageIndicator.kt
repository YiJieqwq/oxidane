package io.hydrion.hub.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import io.hydrion.hub.ui.composer.keepToolEditorFocus
import kotlin.math.abs

/** Two pages and one shortcut to the other page. The dots track the finger, not the snap target. */
@Composable
internal fun PageIndicator(tag: String, destination: String, fraction: Float, modifier: Modifier,
    onToggle: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val ink = colors.onSurface
    val dark = ink.luminance() > colors.surface.luminance()
    Box(modifier.testTag(tag).keepToolEditorFocus().clip(CircleShape)
        .clickable(role = Role.Button, onClick = onToggle)
        .semantics { contentDescription = destination }, contentAlignment = Alignment.Center) {
        val track = Modifier
            .background(ink.copy(alpha = if (dark) .095f else .07f), CircleShape)
            .border(.5.dp, ink.copy(alpha = .10f), CircleShape)
        Canvas(Modifier.size(32.dp, 16.dp).then(track)) {
            val progress = if (layoutDirection == LayoutDirection.Ltr) fraction else 1f - fraction
            for (page in 0..1) {
                val active = (1f - abs(progress - page)).coerceIn(0f, 1f)
                drawCircle(ink.copy(alpha = .34f + .61f * active), (2f + .35f * active).dp.toPx(),
                    Offset(center.x + (page - .5f) * 9.dp.toPx(), center.y))
            }
        }
    }
}
