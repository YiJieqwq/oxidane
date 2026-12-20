package io.hydrion.hub.provider

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.dp
import io.hydrion.hub.ui.composer.darkChatPanel
import io.hydrion.hub.ui.messages.LocalMessageStyle
import io.hydrion.hub.ui.theme.HubStyle

internal val PeakEffortLabelColor = Color(0xFF924FF7)

internal data class ChatTriggerLabel(
    val name: String,
    val effort: String? = null,
    val peak: Boolean = false,
    val effortLabels: List<String> = listOfNotNull(effort),
) {
    val text = if (effort == null) name else "$name $effort"

    fun width(measurer: TextMeasurer, style: TextStyle, spaceWidth: Int): Int {
        fun widthOf(text: String) = measurer.measure(text, style, maxLines = 1, softWrap = false).size.width
        val nameWidth = widthOf(name)
        if (effort == null) return nameWidth
        return nameWidth + spaceWidth + effortWidth(::widthOf)
    }

    fun effortWidth(measure: (String) -> Int): Int = effortLabels.maxOfOrNull(measure) ?: 0
}

internal data class SelectedChatEffort(val capability: Capability, val value: String, val peak: Boolean)

internal fun ModelCatalog.selectedChatEffort(entry: Pair<ProviderModel, Provider>?, preview: String? = null): SelectedChatEffort? {
    val (model, provider) = entry ?: return null
    val cap = model.configureCapabilities().firstOrNull { it.key == "effort" } ?: return null
    val value = preview?.takeIf { model.hasAdjustableEffort(cap) && it in cap.choices }
        ?: parameters(model, provider)[cap.key] ?: return null
    val levels = orderedEffortLevels(cap.choices, model.profile.levels)
    return SelectedChatEffort(cap, value, levels.getOrNull(peakEffortIndex(levels)) == value)
}

@Composable
internal fun ModelCatalog.chatTriggerLabel(entry: Pair<ProviderModel, Provider>?, name: String, preview: String?): ChatTriggerLabel {
    val chosen = remember(this, entry, preview) { selectedChatEffort(entry, preview) }
    if (chosen == null || entry == null) return ChatTriggerLabel(name)
    val currentLabel = chatOptionLabel(chosen.capability, chosen.value)
    val labels = if (entry.first.hasAdjustableEffort(chosen.capability)) {
        chosen.capability.choices.map { chatOptionLabel(chosen.capability, it) }
    } else listOf(currentLabel)
    return ChatTriggerLabel(name, currentLabel, chosen.peak, labels)
}

/** Keep the configured effort legible alongside an ellipsized model name, in either layout direction. */
@Composable
internal fun ChatTriggerText(label: ChatTriggerLabel, dark: Boolean, style: TextStyle, gapPx: Int, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    Layout(modifier = modifier, content = {
        val nameInk = when {
            !dark -> colors.onSurface
            colors.darkChatPanel -> HubStyle.DarkChatInk
            else -> Color.White
        }
        Text(label.name, style = style, color = nameInk,
            textAlign = TextAlign.End, maxLines = 1, overflow = TextOverflow.Ellipsis)
        label.effort?.let { effort ->
            val appearance = LocalMessageStyle.current
            val ink = when {
                !appearance.colorCodeReasoningEffort -> if (!dark) nameInk else Color.White
                label.peak -> colors.tertiary
                dark -> HubStyle.ComposerHint
                else -> colors.onSurfaceVariant
            }
            Text(effort, style = style, color = ink,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }) { children, limits ->
        val name = children.first()
        // Under severe truncation even a user-defined effort may be long. Keep room for both labels.
        val nameWidth = name.maxIntrinsicWidth(Constraints.Infinity)
        val nameReserve = minOf(nameWidth, limits.maxWidth / 3)
        val normalGap = if (children.size > 1) gapPx.coerceAtMost(limits.maxWidth - nameReserve) else 0
        // The button reserves the widest choice for a stable hit area. End-align only the visible pair.
        val effort = children.getOrNull(1)?.measure(limits.copy(minWidth = 0, maxWidth = limits.maxWidth - nameReserve - normalGap))
        // If only a fraction of the word space would clip the name, borrow at most 1dp from that space.
        val roomForGap = limits.maxWidth - (effort?.width ?: 0) - nameWidth
        val gap = if (roomForGap in maxOf(1, normalGap - 1.dp.roundToPx()) until normalGap) roomForGap else normalGap
        val used = (effort?.width ?: 0) + gap
        val nameBox = name.measure(limits.copy(minWidth = 0, maxWidth = limits.maxWidth - used))
        val width = limits.constrainWidth(nameBox.width + used)
        val height = limits.constrainHeight(maxOf(nameBox.height, effort?.height ?: 0))
        layout(width, height) {
            val end = width - (effort?.width ?: 0)
            nameBox.placeRelative(end - gap - nameBox.width, (height - nameBox.height) / 2)
            effort?.placeRelative(end, (height - effort.height) / 2)
        }
    }
}
