package io.hydrion.hub.ui.messages

import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.LayoutDirection
import kotlin.math.ceil

/** Fractions refer to the full track. Material paints the segment; the caller describes the data. */
@Composable
internal fun MeasuredBarSegment(color: Color, modifier: Modifier, startFraction: Float = 0f,
    lengthFraction: Float = 1f, running: Boolean = false) {
    if (lengthFraction <= 0f) return
    val bounds = if (lengthFraction == 1f && startFraction == 0f) modifier else modifier.layout { measurable, constraints ->
        val track = constraints.maxWidth
        val width = lengthFraction * track
        val measured = ceil(width).toInt()
        val child = measurable.measure(Constraints.fixed(measured, constraints.maxHeight))
        val left = if (layoutDirection == LayoutDirection.Ltr) startFraction else 1f - startFraction - lengthFraction
        layout(track, child.height) {
            // Layout uses whole pixels. Scale its last fractional pixel back to the recorded share.
            if (measured > 0) child.placeWithLayer(0, 0) {
                transformOrigin = TransformOrigin(0f, .5f)
                translationX = track * left
                scaleX = width / measured
            }
        }
    }
    if (running) {
        // The slot is the observed interval. Keep the full-slot wave from flattening at 100%.
        LinearWavyProgressIndicator(progress = { 1f }, amplitude = { 1f },
            modifier = bounds.clearAndSetSemantics { testTag = "step-running-wave" },
            color = color, trackColor = Color.Transparent)
    } else {
        LinearProgressIndicator(progress = { 1f }, modifier = bounds.clip(CircleShape).clearAndSetSemantics {},
            color = color, trackColor = Color.Transparent, drawStopIndicator = {})
    }
}
