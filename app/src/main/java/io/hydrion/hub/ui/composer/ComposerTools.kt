package io.hydrion.hub.ui.composer

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material3.IconButton
import androidx.compose.material.icons.outlined.AddPhotoAlternate
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material.icons.outlined.AttachFile
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.hydrion.hub.R
import io.hydrion.hub.ui.theme.HubStyle
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import io.hydrion.hub.ui.messages.LocalMessageStyle
import io.hydrion.hub.ui.messages.timelineScheme
import io.hydrion.hub.model.CUSTOM_IMAGE_TOOL
import io.hydrion.hub.model.Draft
import io.hydrion.hub.ui.settings.AssistantTab
import io.hydrion.hub.provider.DiscreteChoiceTrack
import io.hydrion.hub.model.HubViewModel
import io.hydrion.hub.ui.theme.HubShapes
import kotlinx.coroutines.delay

// Some keyboards never acknowledge a hide request. Keep the tools reachable in that case.
private const val ToolsImeFallbackMillis = 1_000L

@Composable
internal fun AwaitToolsImeDismissal(imeActive: Boolean, eligible: Boolean, onFinish: (present: Boolean) -> Unit) {
    val finish by rememberUpdatedState(onFinish)
    val view = LocalView.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { finish(false) }
    LaunchedEffect(imeActive, eligible) {
        if (eligible && imeActive) delay(ToolsImeFallbackMillis)
        finish(eligible && view.hasWindowFocus() && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
    }
}

private const val Disabled = "禁用"
private data class ToolChoice(val value: String, val label: String)

@Composable
internal fun toolPanelScheme(): androidx.compose.material3.ColorScheme {
    val palette = MaterialTheme.colorScheme
    if (palette.onSurface.luminance() <= palette.surfaceContainerHigh.luminance()) return palette
    val darkChat = palette.darkChatPanel
    return remember(palette, darkChat) {
        palette.copy(surface = if (darkChat) HubStyle.DarkChatTools else Color(0xFF1D1D1D),
            onSurface = if (darkChat) HubStyle.DarkChatInk else palette.onSurface,
            primary = Color(0xFFB8C2FF), onPrimary = Color(0xFF232A42),
            surfaceContainerLowest = Color(0xFF111111), onSurfaceVariant = if (darkChat) HubStyle.ComposerHint else Color(0xFFADADAD))
    }
}

// Tracks and detail dialogs paint their own surfaces; keep their original paired colors.
@Composable
internal fun toolControlScheme() = timelineScheme(LocalMessageStyle.current.tone)

@Composable
internal fun ChatToolsPage(
    search: String, imageTool: String, onSearch: (String) -> Unit, onImageTool: (String) -> Unit,
    vm: HubViewModel, modelToolsEnabled: Boolean, configureAgent: ((AssistantTab) -> Unit)?,
    modifier: Modifier = Modifier, standalone: Boolean = false, onBack: () -> Unit,
) {
    val browsing = rememberScrollState()
    val count = if (modelToolsEnabled) listOf(search, imageTool).count { it != Disabled } else 0
    val countLabel = stringResource(R.string.chat_tools_enabled_count, count)
    val composerSurface = when {
        standalone -> MaterialTheme.colorScheme.background
        MaterialTheme.colorScheme.darkChatPanel -> HubStyle.DarkChatTools
        else -> MaterialTheme.colorScheme.chatPanelSurface
    }
    val scheme = if (standalone) MaterialTheme.colorScheme else toolPanelScheme()
    MaterialTheme(colorScheme = scheme, typography = MaterialTheme.typography, shapes = MaterialTheme.shapes) {
        CompositionLocalProvider(LocalContentColor provides scheme.onSurface) {
            Column(modifier.fillMaxWidth()) {
                if (standalone) {
                    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 6.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onBack, Modifier.testTag("profile-controls-back")) {
                            Icon(Icons.AutoMirrored.Outlined.ArrowBack, stringResource(R.string.settings_back))
                        }
                        Text(stringResource(R.string.chat_tools_title), Modifier.weight(1f).semantics { heading() },
                            textAlign = TextAlign.Center, style = MaterialTheme.typography.titleMedium)
                        Spacer(Modifier.size(48.dp))
                    }
                } else ToolPanelHeading(onBack, countLabel)
                Spacer(Modifier.height(4.dp))
                PanelViewport(Modifier.weight(1f, fill = false).fillMaxWidth().padding(horizontal = 16.dp), composerSurface, { browsing.value }) {
                    BoxWithConstraints {
                        val rowWidth = maxWidth
                        Column(Modifier.fillMaxWidth().testTag("chat-tools-page").verticalScroll(browsing).padding(bottom = 16.dp),
                            verticalArrangement = Arrangement.spacedBy(14.dp)) {
                            AgentPanelSection(stringResource(R.string.panel_agent_context)) {
                                AgentContextRows(configureAgent)
                            }
                            AgentPanelSection(stringResource(R.string.panel_agent_permissions)) {
                                HostAgentTools(vm) {
                                    ChatToolModes(search, imageTool, onSearch, onImageTool, modelToolsEnabled, rowWidth)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AgentPanelSection(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().semantics { isTraversalGroup = true }) {
        PanelStep {
            Text(title, Modifier.padding(horizontal = GroupHeadingInset, vertical = 6.dp).semantics { heading() },
                style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
        }
        Column(verticalArrangement = Arrangement.spacedBy(14.dp), content = content)
    }
}

@Composable
private fun AgentContextRows(configureAgent: ((AssistantTab) -> Unit)?) {
    Column {
        PanelToolRow(stringResource(R.string.panel_interaction_context), R.drawable.ic_context_management,
            stringResource(R.string.panel_interaction_context_detail), enabled = configureAgent != null,
            id = "InteractionContext") { configureAgent?.invoke(AssistantTab.Basic) }
        PanelToolRow(stringResource(R.string.panel_persistent_memory), R.drawable.lucide_brain,
            stringResource(R.string.panel_persistent_memory_detail), enabled = configureAgent != null,
            id = "PersistentMemory") { configureAgent?.invoke(AssistantTab.Memory) }
    }
}

@Composable
internal fun AttachmentActionsPanel(
    enabled: Boolean, onBack: () -> Unit, onCamera: () -> Unit, onImages: () -> Unit,
    onUpload: () -> Unit, onFind: () -> Unit,
) {
    val scroll = rememberScrollState()
    Column(Modifier.fillMaxWidth().testTag("chat-attachments-page")) {
        PanelGrip("attachments", onBack)
        Column(Modifier.weight(1f, fill = false).verticalScroll(scroll).padding(horizontal = 16.dp, vertical = 4.dp)) {
            PanelStep {
                Row(Modifier.fillMaxWidth()) {
                    AttachmentTile(stringResource(R.string.chat_attach_camera), Icons.Outlined.PhotoCamera, enabled, onCamera, Modifier.weight(1f))
                    AttachmentTile(stringResource(R.string.chat_attach_images), Icons.Outlined.AddPhotoAlternate, enabled, onImages, Modifier.weight(1f))
                    AttachmentTile(stringResource(R.string.chat_upload_file), Icons.Outlined.AttachFile, enabled, onUpload, Modifier.weight(1f))
                }
            }
            AttachmentAction(stringResource(R.string.chat_find_in_page), Icons.Outlined.Search, enabled, onFind)
        }
    }
}

@Composable
private fun AttachmentTile(label: String, icon: ImageVector, enabled: Boolean, onClick: () -> Unit, modifier: Modifier) {
    Column(modifier.clickable(enabled = enabled, role = Role.Button, onClick = onClick)
        .heightIn(min = 64.dp).padding(vertical = 6.dp), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically)) {
        Icon(icon, null, Modifier.size(22.dp))
        Text(label, style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
private fun AttachmentAction(label: String, icon: ImageVector, enabled: Boolean, onClick: () -> Unit) {
    PanelStep {
        Row(Modifier.fillMaxWidth().clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .heightIn(min = 48.dp).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(icon, null, Modifier.size(20.dp))
            Text(label, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun ChatToolModes(
    search: String, imageTool: String, onSearch: (String) -> Unit, onImageTool: (String) -> Unit,
    modelToolsEnabled: Boolean, rowWidth: Dp,
) {
    val off = ToolChoice(Disabled, stringResource(R.string.chat_mode_off))
    val web = listOf(off, ToolChoice("自定义搜索", stringResource(R.string.chat_mode_local_search)),
        ToolChoice("模型内置搜索", stringResource(R.string.chat_mode_model_search)))
    val image = listOf(off, ToolChoice(CUSTOM_IMAGE_TOOL, stringResource(R.string.chat_mode_custom_image)))
    val webTitle = stringResource(R.string.chat_panel_web_search)
    val imageTitle = stringResource(R.string.chat_tools_image)
    val measurer = rememberTextMeasurer()
    val style = MaterialTheme.typography.labelLarge
    val density = LocalDensity.current
    val height = remember(web, image, rowWidth, style, density, measurer) {
        with(density) {
            val width = (rowWidth - GroupHeadingInset * 2).roundToPx()
            val tallest = listOf(web, image).maxOf { options ->
                val slot = (width / options.size - 8.dp.roundToPx()).coerceAtLeast(1)
                options.maxOf { measurer.measure(it.label, style, constraints = Constraints(maxWidth = slot)).size.height }
            }
            (tallest.toDp() + 8.dp).coerceAtLeast(32.dp)
        }
    }
    ToolModeSection("web", webTitle, web, search, modelToolsEnabled, height, onSearch)
    ToolModeSection("image", imageTitle, image, imageTool, modelToolsEnabled, height, onImageTool)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ImageComposerTools(
    draft: Draft,
    modelLabel: String,
    onPickReference: () -> Unit,
    onConfigure: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = if (colors.darkChatPanel) HubStyle.DarkChatTools else colors.surfaceContainer,
        contentColor = if (colors.darkChatPanel) HubStyle.DarkChatInk else colors.onSurface,
        shape = HubShapes.Sheet,
    ) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, bottom = 20.dp),
        ) {
            Box(Modifier.fillMaxWidth().padding(bottom = 12.dp), contentAlignment = Alignment.Center) {
                Text("Tools", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            }
            val references = draft.attachments.count { it.imageKey != null || it.mimeType?.startsWith("image/") == true }
            ImageAction(Icons.Outlined.AddPhotoAlternate, "添加参考图", "已选 $references 张", onPickReference)
            HorizontalDivider(Modifier.padding(horizontal = 8.dp), color = colors.outlineVariant)
            ImageAction(Icons.Outlined.Tune, "生成参数", modelLabel, onConfigure)
        }
    }
}

@Composable
private fun ToolModeSection(id: String, title: String, choices: List<ToolChoice>, value: String,
    enabled: Boolean, height: Dp, onSelect: (String) -> Unit) {
    val detail = when {
        !enabled -> stringResource(R.string.panel_model_unavailable)
        choices.none { it.value == value } -> value
        else -> null
    }
    PanelSection(id, title, detail) {
        PanelStep { ToolModeTrack(id, title, choices, value, enabled, height, onSelect) }
    }
}

@Composable
private fun ToolModeTrack(id: String, title: String, choices: List<ToolChoice>, value: String, enabled: Boolean, height: Dp, onSelect: (String) -> Unit) {
    val colors = toolControlScheme()
    val values = choices.map { it.value }
    val track = colors.surfaceContainerHighest
    val thumb = colors.primary.copy(alpha = if (enabled) .36f else .12f).compositeOver(track)
    val ink = if (enabled) colors.onSurface else colors.onSurface.copy(alpha = .8f).compositeOver(track)
    DiscreteChoiceTrack(values, value, title, { selected -> choices.first { it.value == selected }.label }, onSelect,
        modifier = Modifier.padding(horizontal = GroupHeadingInset).testTag("chat-tools-track:$id"), enabled = enabled) { position ->
        Row(Modifier.fillMaxWidth().height(height).testTag("chat-tools-track-fill:$id")
            .clip(HubShapes.Large).drawBehind {
                drawRect(track)
                position()?.let { thumbPosition ->
                    val fraction = if (layoutDirection == LayoutDirection.Rtl) 1f - thumbPosition else thumbPosition
                    val width = size.width / choices.size
                    val radius = minOf(HubShapes.LargeRadius.toPx(), size.height / 2f, width / 2f)
                    drawRoundRect(thumb, Offset(fraction * (size.width - width), 0f), Size(width, size.height), CornerRadius(radius))
                }
            }.selectableGroup()) {
            for (choice in choices) {
                Box(Modifier.weight(1f).fillMaxHeight().keepToolEditorFocus().testTag("chat-tools-option:$id:${choice.value}")
                    .selectable(choice.value == value, enabled = enabled, role = Role.RadioButton) { onSelect(choice.value) }
                    .padding(horizontal = 4.dp), contentAlignment = Alignment.Center) {
                    Text(choice.label, Modifier.fillMaxWidth(), color = ink, textAlign = TextAlign.Center,
                        style = MaterialTheme.typography.labelLarge)
                }
            }
        }
    }
}

private val GroupHeadingInset = 12.dp

@Composable
internal fun PanelSection(id: String, title: String, detail: String? = null, content: @Composable () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().testTag("chat-tools-section:$id")) {
        PanelStep {
            Row(Modifier.fillMaxWidth().padding(horizontal = GroupHeadingInset).testTag("chat-tools-group:$id")
                .semantics(mergeDescendants = true) { heading() }.heightIn(min = 32.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(title, Modifier.weight(1f), style = MaterialTheme.typography.labelLarge,
                    fontSize = 13.sp, fontWeight = FontWeight.Medium, color = colors.onSurfaceVariant)
                if (detail != null) Text(detail, Modifier.weight(1f),
                    style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.End, color = colors.onSurfaceVariant)
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { content() }
    }
}

@Composable
internal fun UnavailablePermission(label: Int, compact: Boolean = false) {
    PanelStep {
        Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}.heightIn(min = if (compact) 36.dp else 40.dp)
            .padding(horizontal = GroupHeadingInset, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val style = MaterialTheme.typography
            Text(stringResource(label), Modifier.weight(1f),
                style = if (compact) style.bodyMedium.copy(fontSize = 13.sp) else style.bodyMedium)
            Text(stringResource(R.string.panel_not_available), style = style.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun ImageAction(icon: ImageVector, title: String, value: String, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().clip(MaterialTheme.shapes.small).clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = 54.dp).padding(horizontal = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, Modifier.size(21.dp), tint = colors.onSurfaceVariant)
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(value, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Icon(Icons.Outlined.ChevronRight, null, Modifier.size(19.dp), tint = colors.onSurfaceVariant)
    }
}
