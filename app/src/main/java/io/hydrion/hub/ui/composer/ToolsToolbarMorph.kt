package io.hydrion.hub.ui.composer

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import io.hydrion.hub.R
import io.hydrion.hub.provider.exactPickerHitBounds
import io.hydrion.hub.ui.pickerModelTravel
import io.hydrion.hub.ui.measureOnlyPickerToolbar
import io.hydrion.hub.ui.theme.HubStyle
import io.hydrion.hub.ui.theme.composerActionFill
import io.hydrion.hub.ui.theme.composerActionInk
import kotlin.math.roundToInt

internal val ToolbarActionSlot = 42.dp
// Compose extends a 42dp action to its 48dp touch target on both sides.
internal val ToolbarTouchOutset = (48.dp - ToolbarActionSlot) / 2
internal val SendFaceInset = 1.75.dp

@Composable
internal fun ToolsToolbarMorph(
    progress: Float,
    toolsOpen: Boolean,
    modelSearch: Boolean = false,
    trackModel: Boolean,
    hasClearableTools: Boolean,
    generating: Boolean,
    canSend: Boolean,
    chat: Boolean,
    hasControlPanelButton: Boolean,
    onAttach: () -> Unit,
    onSend: () -> Unit,
    onClear: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    middle: @Composable RowScope.(leading: Modifier, trailing: Modifier) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val darkChat = colors.darkChatPanel
    val density = LocalDensity.current
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    BoxWithConstraints(modifier) {
        val pose = ToolsToolbarPose(constraints.maxWidth.toFloat(), with(density) { ToolbarActionSlot.roundToPx().toFloat() }, progress, rtl)
        val p = pose.fraction
        val actions = pose.actions(toolsOpen)
        val ordinary = actions == ToolsToolbarActions.Composer
        val tools = actions == ToolsToolbarActions.Tools
        val slot = with(density) { pose.slotWidth.toDp() }
        if (p < 1f || modelSearch) {
            fun motion(leading: Boolean): Modifier {
                if (trackModel && !leading) {
                    // Place the model group at its actual travelling position so the parent
                    // can use its bounds and displacement in the very same measure pass.
                    return Modifier.pickerModelTravel { width -> pose.moveToCenter(width.toFloat(), false).roundToInt() }
                        .graphicsLayer { alpha = pose.middleAlpha }
                }
                return Modifier.graphicsLayer {
                    translationX = pose.moveToCenter(size.width, leading)
                    alpha = pose.middleAlpha
                }
            }
            val semantics = if (ordinary) Modifier else Modifier.clearAndSetSemantics {}
            Row(Modifier.align(Alignment.Center).fillMaxWidth()
                .then(if (p == 1f) Modifier.measureOnlyPickerToolbar() else Modifier)
                .padding(horizontal = slot).then(semantics),
                verticalAlignment = Alignment.CenterVertically) {
                middle(motion(true), motion(false))
            }
        }
        if (actions == ToolsToolbarActions.Moving) {
            // Below the two endpoints and above the old controls. A gesture begun mid-flight
            // cannot fall through to a fading control or complete on a newly arrived action.
            // Once parked, leave the search field between the two buttons directly tappable.
            Spacer(Modifier.matchParentSize().pointerInput(Unit) {
                awaitPointerEventScope { while (true) awaitPointerEvent().changes.forEach { it.consume() } }
            })
        }
        val clear = stringResource(R.string.chat_tools_clear)
        val back = stringResource(if (modelSearch) R.string.chat_picker_back_to_controls else R.string.chat_tools_back)
        val newInk = if (darkChat) HubStyle.DarkChatInk else colors.onSurface
        val endpoint = Modifier.align(AbsoluteAlignment.CenterLeft)
        Box(endpoint.absoluteOffset { IntOffset(pose.attachmentX.roundToInt(), 0) }
            .width(slot).height(48.dp).testTag("chat-toolbar-attach-glyph-slot"), contentAlignment = Alignment.Center) {
            ToolbarAction(
                tag = if (!tools) "chat-composer-attach" else if (modelSearch) "chat-model-search-clear" else "chat-tools-clear",
                label = if (tools) clear else "添加附件", interactive = actions != ToolsToolbarActions.Moving, keepEditorFocus = tools,
                enabled = ordinary || hasClearableTools, onClick = if (tools) onClear else onAttach,
            ) {
                val base = if (darkChat) HubStyle.DarkChatInk else Color.White
                val ink = if (p == 0f) base else lerp(base, if (hasClearableTools) newInk else colors.onSurfaceVariant, p)
                Canvas(Modifier.size(18.dp).graphicsLayer { rotationZ = pose.plusDegrees }) {
                    val stroke = 2.dp.toPx()
                    val r = size.minDimension / 2 - stroke / 2
                    drawLine(ink, center - Offset(r, 0f), center + Offset(r, 0f), stroke, StrokeCap.Round)
                    drawLine(ink, center - Offset(0f, r), center + Offset(0f, r), stroke, StrokeCap.Round)
                }
            }
        }
        Box(endpoint.absoluteOffset { IntOffset(pose.sendX.roundToInt(), 0) }
            .width(slot).height(48.dp).testTag("chat-toolbar-send-glyph-slot"), contentAlignment = Alignment.Center) {
            ToolbarAction(
                tag = if (!tools) "chat-composer-send" else if (modelSearch) "chat-model-list-back" else "chat-tools-back",
                label = if (tools) back else if (generating) "停止生成" else "发送消息",
                interactive = actions != ToolsToolbarActions.Moving, keepEditorFocus = tools, enabled = tools || generating || canSend,
                // A disabled clickable does not receive Compose's automatic minimum-touch expansion.
                // Keep the action's actual bounds centered on the same slot in both send states.
                modifier = if (chat && ordinary) Modifier.requiredWidth(slot + ToolbarTouchOutset * 2) else Modifier,
                onClick = if (tools) onBack else onSend,
            ) {
                // Only ease the enabled tint. Hit testing and the Stop face change immediately.
                val fill = if (generating) Color.White else sendTint(colors.composerActionFill(canSend, darkChat), darkChat)
                val startInk = if (generating) Color.Black else sendTint(colors.composerActionInk(canSend, darkChat), darkChat)
                val ink = if (p == 0f) startInk else lerp(startInk, newInk, p)
                val inset = if (generating || chat) 0.dp else -SendFaceInset * (1f - p)
                val diameter = if (darkChat && !generating) HubStyle.ChatSendDiameter else HubStyle.ComposerActionDiameter
                Box(Modifier.size(diameter).offset(x = inset)
                    .testTag("chat-composer-action-face")
                    .background(fill.copy(alpha = fill.alpha * (1f - p)), CircleShape),
                    contentAlignment = Alignment.Center) {
                    if (generating && p == 0f) {
                        Box(Modifier.size(11.dp).background(Color.Black, RoundedCornerShape(1.25.dp)))
                    } else {
                        ComposerSendGlyph(ink, Modifier.graphicsLayer { rotationZ = pose.arrowDegrees },
                            shape = if (generating) p else 1f, slim = darkChat && !generating)
                    }
                }
            }
        }
        if (ordinary && hasControlPanelButton) {
            // The slots meet, but the attachment's expanded touch target extends 3dp into
            // the Control Panel slot. Give just that strip its own non-clickable hit region.
            CompositionLocalProvider(LocalViewConfiguration provides exactPickerHitBounds()) {
                Spacer(Modifier.align(Alignment.CenterStart).offset(x = slot)
                    .width(ToolbarTouchOutset).height(48.dp).pointerInput(Unit) {
                        // Leave events unconsumed so ancestor drag handlers can take over.
                        awaitPointerEventScope { while (true) awaitPointerEvent() }
                    })
            }
        }
    }
}

@Composable
private fun sendTint(target: Color, animate: Boolean): Color =
    if (animate) animateColorAsState(target, tween(140), label = "Composer send tint").value else target

@Composable
internal fun ComposerSendGlyph(ink: Color, modifier: Modifier = Modifier, shape: Float = 1f, slim: Boolean = false) {
    Canvas(modifier.size(20.dp)) {
        val stroke = if (slim) 1.65.dp.toPx() else 2.dp.toPx()
        val r = 6.67.dp.toPx()
        val wing = 5.67.dp.toPx()
        val tipY: Float
        if (shape == 1f) {
            tipY = center.y - r
            drawLine(ink, Offset(center.x, center.y + r), Offset(center.x, tipY), stroke, StrokeCap.Round)
        } else {
            // Narrow the original 11dp stop square into the arrow's rounded stem.
            val halfWidth = 5.5.dp.toPx() * (1f - shape) + stroke / 2 * shape
            val halfHeight = 5.5.dp.toPx() * (1f - shape) + (r + stroke / 2) * shape
            val corner = 1.25.dp.toPx() * (1f - shape) + stroke / 2 * shape
            drawRoundRect(ink, center - Offset(halfWidth, halfHeight),
                Size(2 * halfWidth, 2 * halfHeight), CornerRadius(corner))
            tipY = center.y - halfHeight + stroke / 2
        }
        val tip = Offset(center.x, tipY)
        drawLine(ink, tip, tip + Offset(-wing, wing) * shape, stroke, StrokeCap.Round)
        drawLine(ink, tip, tip + Offset(wing, wing) * shape, stroke, StrokeCap.Round)
    }
}

@Composable
private fun ToolbarAction(tag: String, label: String, interactive: Boolean, keepEditorFocus: Boolean, enabled: Boolean,
    onClick: () -> Unit, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val inputMode = LocalInputModeManager.current
    val action = if (interactive) Modifier.testTag(tag)
        .then(if (keepEditorFocus) Modifier.focusProperties { canFocus = inputMode.inputMode != InputMode.Touch } else Modifier)
        .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
        .semantics { contentDescription = label } else Modifier.clearAndSetSemantics {}
    Box(modifier.fillMaxSize().clip(CircleShape).then(action), contentAlignment = Alignment.Center) { content() }
}
