package io.hydrion.hub.ui.chrome

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role as ClickRole
import androidx.compose.ui.unit.dp
import io.hydrion.hub.R
import io.hydrion.hub.model.*
import io.hydrion.hub.provider.Provider
import io.hydrion.hub.provider.ProviderModel
import io.hydrion.hub.ui.messages.messageTime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun ContextPreviewPanel(
    messages: List<Message>, versions: Map<String, MessageVersions>, anchor: String?, limit: Int?,
    model: Pair<ProviderModel, Provider>?, busy: Boolean, onBack: () -> Unit, onLocate: (String) -> Unit,
) {
    // A new selection starts empty immediately, even if the previous calculation is still finishing.
    val result = remember(messages, versions, anchor, limit, model, busy) { mutableStateOf<ContextPreview?>(null) }
    LaunchedEffect(result) {
        result.value = withContext(Dispatchers.Default) { nextContextPreview(messages, versions, anchor, limit, model, busy) }
    }
    val preview = result.value
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().testTag("context-preview")) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, stringResource(R.string.settings_back), tint = colors.onSurface) }
            Text(stringResource(R.string.context_preview), style = MaterialTheme.typography.titleMedium, color = colors.onSurface)
        }
        LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 12.dp)) {
            item {
                val label = when (preview?.scope) {
                    null -> R.string.context_preview_loading
                    PreviewScope.NoModel -> R.string.context_preview_no_model
                    PreviewScope.Busy -> R.string.context_preview_busy
                    PreviewScope.Hosted -> R.string.context_preview_hosted
                    PreviewScope.InvalidConfig -> R.string.context_preview_invalid_config
                    PreviewScope.InvalidHistory -> R.string.context_preview_invalid_history
                    PreviewScope.CurrentMessageOnly -> R.string.context_preview_current_only
                    PreviewScope.LocalHistory -> R.string.context_preview_scope
                }
                Text(stringResource(label), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                if (preview?.uncheckedAttachments == true) PreviewNote(R.string.context_preview_attachments)
                if (preview?.customInput == true) PreviewNote(R.string.context_preview_custom)
                if (preview != null && (preview.scope == PreviewScope.LocalHistory || preview.scope == PreviewScope.CurrentMessageOnly)) {
                    Spacer(Modifier.height(8.dp))
                    Text(if (preview.rows.isEmpty()) stringResource(R.string.context_preview_empty)
                        else stringResource(if (preview.candidatesOnly) R.string.context_preview_candidate_counts else R.string.context_preview_counts,
                            preview.included, preview.rows.size - preview.included),
                        style = MaterialTheme.typography.labelLarge, color = colors.onSurface)
                }
            }
            if (preview != null) itemsIndexed(preview.rows, key = { _, row -> row.id }) { index, row ->
                val label = when (row.disposition) {
                    PreviewDisposition.Included -> if (preview.candidatesOnly) R.string.context_preview_candidate else R.string.context_preview_included
                    PreviewDisposition.BeforeStart -> R.string.context_preview_before_start
                    PreviewDisposition.OutsideLimit -> R.string.context_preview_outside_limit
                    PreviewDisposition.FilteredExchange -> R.string.context_preview_filtered
                    PreviewDisposition.ChatOnly -> R.string.context_preview_chat_only
                }
                Row(Modifier.fillMaxWidth().testTag("preview-message-" + (index + 1)).clickable(role = ClickRole.Button,
                    onClickLabel = stringResource(R.string.context_preview_locate)) { onLocate(row.id) }
                    .heightIn(min = 56.dp).padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        val role = stringResource(if (row.role == Role.User) R.string.drawer_you else R.string.turn_assistant)
                        val heading = stringResource(R.string.context_preview_message, index + 1, role)
                        Text(if (row.version == null) heading else stringResource(R.string.context_preview_version, heading, row.version, row.versionCount),
                            style = MaterialTheme.typography.bodyMedium, color = colors.onSurface)
                        Text(messageTime(row.createdAt, includeDate = true), style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                        Text(stringResource(label), style = MaterialTheme.typography.labelMedium,
                            color = if (row.disposition == PreviewDisposition.Included) colors.primary else colors.onSurfaceVariant)
                    }
                    Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null, Modifier.size(18.dp), tint = colors.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun PreviewNote(label: Int) {
    Text(stringResource(label), Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}
