package io.hydrion.hub.provider

import io.hydrion.hub.R
import io.hydrion.hub.ui.theme.HubShapes

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun ModelGroup(title: String, content: @Composable ColumnScope.() -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (title.isNotBlank()) Text(title, Modifier.padding(start = 12.dp).semantics { heading() },
            fontSize = 13.sp, color = colors.onSurfaceVariant, fontWeight = FontWeight.SemiBold)
        Surface(Modifier.fillMaxWidth(), shape = HubShapes.Small, color = colors.surfaceContainerLow,
            border = BorderStroke(0.6.dp, colors.outlineVariant.copy(alpha = 0.45f))) {
            Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp), content = content)
        }
    }
}

@Composable
internal fun ModelFieldLabel(label: String) {
    Text(label, Modifier.padding(top = 4.dp), fontSize = 13.sp, fontWeight = FontWeight.Medium,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun <T> ModelSegments(
    options: List<Pair<T, String>>, selected: T, role: Role, onSelect: (T) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    BoxWithConstraints(Modifier.fillMaxWidth().clip(HubShapes.Small)
        .background(colors.surfaceContainerHigh).padding(3.dp)) {
        val segmentWidth = maxWidth / options.size
        val offset by animateDpAsState(segmentWidth * options.indexOfFirst { it.first == selected },
            label = "model-segment")
        Box(Modifier.matchParentSize()) {
            Box(Modifier.offset(x = offset).width(segmentWidth).fillMaxHeight()
                .background(colors.surface, HubShapes.Small))
        }
        Row(Modifier.fillMaxWidth().selectableGroup()) {
            options.forEach { (key, label) ->
                val active = key == selected
                Box(Modifier.weight(1f).selectable(active, role = role, onClick = { onSelect(key) })
                    .heightIn(min = 30.dp).padding(horizontal = 4.dp, vertical = 4.dp),
                    contentAlignment = Alignment.Center) {
                    Text(label, fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center,
                        color = if (active) colors.onSurface else colors.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
internal fun ModelField(
    label: String, value: String, onChange: (String) -> Unit, modifier: Modifier = Modifier,
    singleLine: Boolean = true, keyboard: KeyboardType = KeyboardType.Text, placeholder: String? = null,
    trailingIcon: (@Composable () -> Unit)? = null
) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(5.dp)) {
        ModelFieldLabel(label)
        TextField(value, onChange, Modifier.fillMaxWidth().semantics { contentDescription = label },
            singleLine = singleLine, maxLines = if (singleLine) 1 else 8, trailingIcon = trailingIcon,
            placeholder = placeholder?.let { hint -> { Text(hint) } },
            keyboardOptions = KeyboardOptions(keyboardType = keyboard), shape = HubShapes.Small,
            textStyle = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp),
            colors = TextFieldDefaults.colors(focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent))
    }
}

@Composable
internal fun ModelToggle(label: String, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onChange)
        .heightIn(min = 43.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Switch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}

@Composable
internal fun ModelActionRow(label: String, detail: String, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick).heightIn(min = 48.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null, Modifier.size(18.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ModelChoice(label: String, value: String, options: List<Pair<String, String>>, onChange: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    ModelActionRow(label, options.find { it.first == value }?.second ?: value) { expanded = true }
    if (expanded) {
        ModalBottomSheet(onDismissRequest = { expanded = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
            Text(label, Modifier.padding(horizontal = 16.dp).semantics { heading() },
                style = MaterialTheme.typography.titleMedium)
            LazyColumn(Modifier.fillMaxWidth().selectableGroup(), contentPadding = PaddingValues(16.dp)) {
                items(options) { (key, text) ->
                    Row(Modifier.fillMaxWidth().selectable(key == value, role = Role.RadioButton, onClick = {
                        expanded = false
                        onChange(key)
                    }).heightIn(min = 48.dp).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(text, Modifier.weight(1f))
                        if (key == value) ModelSelectionMark(true, Modifier.size(18.dp))
                    }
                }
            }
        }
    }
}

@Composable
internal fun ModelChecks(options: List<Pair<String, String>>, selected: Collection<String>, onClick: (String) -> Unit) {
    options.forEach { (key, label) ->
        val checked = key in selected
        Row(Modifier.fillMaxWidth().toggleable(checked, role = Role.Checkbox, onValueChange = { onClick(key) })
            .heightIn(min = 44.dp), horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically) {
            ModelSelectionMark(checked, Modifier.size(24.dp))
            Text(label, fontSize = 15.sp)
        }
    }
}

@Composable
internal fun ModelSelectionMark(selected: Boolean, modifier: Modifier) {
    Icon(if (selected) Icons.Filled.CheckCircle else Icons.Outlined.RadioButtonUnchecked, null, modifier,
        tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
}

internal val profileIcons = listOf("chat" to R.string.model_type_chat, "image" to R.string.model_io_image, "bolt" to R.string.model_bolt, "code" to R.string.model_code,
    "cube" to R.string.model_cube, "sparkle" to R.string.model_sparkle)

@Composable
internal fun ProfileIcon(key: String, type: ModelType, modifier: Modifier = Modifier) {
    val icon = when (key) {
        "chat" -> Icons.Outlined.ChatBubbleOutline
        "image" -> Icons.Outlined.Image
        "bolt" -> Icons.Outlined.Bolt
        "code" -> Icons.Outlined.Code
        "cube" -> Icons.Outlined.ViewInAr
        "sparkle" -> Icons.Outlined.AutoAwesome
        else -> when (type) {
            ModelType.Chat -> Icons.Outlined.ChatBubbleOutline
            ModelType.Image -> Icons.Outlined.Image
            ModelType.Embedding -> Icons.Outlined.ViewInAr
        }
    }
    Icon(icon, null, modifier)
}
