package io.hydrion.hub.ui.composer

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.unit.sp
import io.hydrion.hub.R
import io.hydrion.hub.provider.ChatModelPickerState
import io.hydrion.hub.provider.ChatTriggerLabel
import io.hydrion.hub.provider.ChatTriggerText
import io.hydrion.hub.ui.pickerModelLabelBounds
import io.hydrion.hub.ui.theme.ChatLabelWeight

/** The dock's actual column width can differ from the display width in split screen and on tablets. */
@Composable
internal fun ComposerDockColumn(
    modifier: Modifier, side: Dp, bottom: Dp, label: ChatTriggerLabel, compact: Float,
    stickerSpace: Dp, minimumEditorHeight: Dp,
    content: @Composable (inset: Dp, editorWidth: Dp, editorHeight: Dp) -> Unit,
) {
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val density = LocalDensity.current
        val wanted = if (compact > 0f) {
            val style = MaterialTheme.typography.labelLarge.copy(fontSize = 15.sp, fontWeight = ChatLabelWeight)
            val measurer = rememberTextMeasurer()
            val width = remember(measurer, label.text, style, density) {
                val text = measurer.measure(label.text, style, maxLines = 1, softWrap = false)
                (with(density) { text.size.width.toDp() } + 48.dp).coerceAtLeast(104.dp)
            }
            val animated by animateDpAsState(width, tween(140), label = "Model name width")
            // Snap both edges to the same physical pixel before layout, including odd text widths.
            with(density) { ((constraints.maxWidth - animated.roundToPx()) / 2).toDp() }.coerceAtLeast(20.dp)
        } else side
        val inset = lerp(side, wanted, compact)
        fun widthInside(margin: Dp) = with(density) {
            (constraints.maxWidth - 2 * margin.roundToPx()).coerceAtLeast(0).toDp()
        }
        val editorWidth = widthInside(side)
        val dockWidth = widthInside(inset)
        // Reserve the requested panel height, yielding only enough for the editor and
        // its actions when the dock is tight. The panel gets the remainder of the column.
        val available = (maxHeight - bottom).coerceAtLeast(0.dp)
        val editorHeight = (available - stickerSpace).coerceAtLeast(minimumEditorHeight).coerceAtMost(available)
        val cap = if (stickerSpace > 0.dp) Modifier.heightIn(max = editorHeight) else Modifier
        Box(Modifier.fillMaxWidth().padding(bottom = bottom).then(cap), contentAlignment = Alignment.BottomCenter) {
            Column(Modifier.width(dockWidth)) {
                content(inset, editorWidth, editorHeight)
            }
        }
    }
}

/** Park the same text field and attachment tray at their own width. Never lay them out
 * inside the tiny label, and never leave a hidden send/attachment target under it. */
@Composable
internal fun EffortDockBody(
    picker: ChatModelPickerState?, label: ChatTriggerLabel, dark: Boolean, editorWidth: Dp,
    progress: Float, browserProgress: Float, draft: @Composable ColumnScope.() -> Unit,
) {
    val tuning = picker?.hasControls == true
    Layout(content = {
        Box(if (tuning) Modifier.clearAndSetSemantics { } else Modifier, propagateMinConstraints = true) {
            Column(content = draft)
            // Opacity and semantics alone do not shield the outgoing attachment/remove buttons.
            if (tuning && progress < 1f) {
                Spacer(Modifier.matchParentSize().clickable(interactionSource = null, indication = null,
                    onClick = picker::dismiss))
            } else if (!tuning && progress > 0f) {
                BlockPanelTouches(Modifier.matchParentSize())
            }
        }
        if (progress > 0f && picker != null) {
            val select = stringResource(R.string.chat_controls_select_model)
            val style = MaterialTheme.typography.labelLarge.copy(fontSize = 15.sp, fontWeight = ChatLabelWeight)
            val measurer = rememberTextMeasurer()
            val gap = remember(measurer, style) { measurer.measure(" ", style, maxLines = 1).size.width }
            val hit = if (picker.page == ChatModelPickerState.Page.Controls && browserProgress == 0f && progress > .5f) {
                Modifier.testTag("chat-model-select")
                    .semantics { contentDescription = select; stateDescription = label.text }
                    .clickable(role = Role.Button, onClick = picker::models)
            } else Modifier.clearAndSetSemantics { }
            Box(Modifier.fillMaxWidth().heightIn(min = 48.dp).then(hit).padding(horizontal = 18.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center) {
                ChatTriggerText(label, dark, style, gap, Modifier.testTag("chat-model-source-label").pickerModelLabelBounds())
            }
        }
    }) { children, limits ->
        val width = if (progress > 0f) maxOf(limits.maxWidth, editorWidth.roundToPx()) else limits.maxWidth
        val editor = children.first().measure(limits.copy(minWidth = width, maxWidth = width, minHeight = 0))
        val chip = children.getOrNull(1)?.measure(limits.copy(minHeight = 0))
        val height = androidx.compose.ui.util.lerp(editor.height, chip?.height ?: editor.height, progress)
        layout(limits.maxWidth, height) {
            if (!tuning || progress < 1f) editor.placeWithLayer((limits.maxWidth - width) / 2, height - editor.height) {
                alpha = (1f - progress * 2.5f).coerceIn(0f, 1f)
            }
            chip?.placeWithLayer(0, (height - chip.height) / 2) {
                alpha = ((progress - .38f) / .62f).coerceIn(0f, 1f) * (1f - browserProgress * 3f).coerceIn(0f, 1f)
            }
        }
    }
}
