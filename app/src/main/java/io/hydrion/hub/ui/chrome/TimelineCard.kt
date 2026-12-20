package io.hydrion.hub.ui.chrome

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

private val turnMotion = MotionScheme.expressive()

@Composable
internal fun TimelineCard(modifier: Modifier, content: @Composable ColumnScope.() -> Unit) {
    val fill = MaterialTheme.colorScheme.surfaceContainer
    // Use a non-overshooting size change for the rail and search anchors. Only the chevron springs.
    Column(modifier.clip(MaterialTheme.shapes.largeIncreased).background(fill)
        .animateContentSize(animationSpec = turnMotion.defaultEffectsSpec()), content = content)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TimelineHeading(
    title: String, stamp: String, expanded: Boolean, modifier: Modifier = Modifier,
    prompt: Boolean = false, expandable: Boolean = true,
) {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    Row(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        // Move the date as one unit when a long date or a large font needs another line.
        FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)) {
            val badge = if (prompt) Modifier else Modifier.background(colors.primaryContainer, CircleShape)
                .padding(horizontal = 7.dp, vertical = 2.dp)
            Text(title, Modifier.align(Alignment.CenterVertically).semantics { heading() }.then(badge),
                color = if (prompt) colors.onSurface else colors.onPrimaryContainer,
                style = if (prompt) type.titleSmallEmphasized else type.labelMediumEmphasized,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(stamp, Modifier.align(Alignment.CenterVertically), color = colors.onSurfaceVariant,
                style = type.labelSmall.copy(fontFeatureSettings = "tnum"))
        }
        if (expandable) TurnChevron(expanded)
    }
}

@Composable
private fun TurnChevron(expanded: Boolean) {
    val colors = MaterialTheme.colorScheme
    val angle = animateFloatAsState(if (expanded) 180f else 0f,
        animationSpec = turnMotion.fastSpatialSpec(), label = "Turn disclosure")
    val tint by animateColorAsState(if (expanded) colors.onPrimaryContainer else colors.onSurfaceVariant,
        animationSpec = turnMotion.fastEffectsSpec(), label = "Turn disclosure ink")
    val fill by animateColorAsState(if (expanded) colors.primaryContainer else colors.onSurface.copy(alpha = .07f),
        animationSpec = turnMotion.fastEffectsSpec(), label = "Turn disclosure fill")
    Box(Modifier.size(20.dp).background(fill, CircleShape), contentAlignment = Alignment.Center) {
        Icon(Icons.Outlined.ExpandMore, null, Modifier.size(16.dp).graphicsLayer { rotationZ = angle.value }, tint = tint)
    }
}

@Composable
internal fun TimelineDetails(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().padding(start = 6.dp, end = 6.dp, bottom = 6.dp)
        .background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(14.dp))
        .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp), content = content)
}
