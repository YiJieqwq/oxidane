package io.hydrion.hub.ui.chrome

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.hydrion.hub.R
import io.hydrion.hub.model.Conversation
import io.hydrion.hub.ui.messages.messageTime
import io.hydrion.hub.ui.messages.rememberPlainTextCopier

@Composable
internal fun ThreadOverview(chat: Conversation, assistant: String, environment: String?, usage: ContextUsage,
    scroll: ScrollState, configureAgent: (() -> Unit)?, rename: (() -> Unit)?, manageEnvironment: (() -> Unit)?, manageContext: (() -> Unit)?) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().summaryScrollbar(scroll, colors.onSurfaceVariant).verticalScroll(scroll)
        .padding(horizontal = 16.dp, vertical = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(chat.title, Modifier.testTag("thread-rename").clickable(enabled = rename != null, role = Role.Button,
                    onClickLabel = stringResource(R.string.header_rename_chat)) { rename?.invoke() }, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(assistant, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            IconButton({ configureAgent?.invoke() }, Modifier.testTag("thread-agent-configuration"), enabled = configureAgent != null) {
                Icon(Icons.Outlined.Settings, stringResource(R.string.assistant_detail), Modifier.size(18.dp))
            }
        }
        Spacer(Modifier.height(6.dp))
        OverviewAction(R.string.panel_work, environment ?: stringResource(R.string.header_not_bound),
            manageEnvironment, "thread-environment", icon = {
                Icon(painterResource(R.drawable.ic_header_environment), null, Modifier.size(19.dp))
            })
        ThreadInformation(chat, usage, manageContext)
        val copy = rememberPlainTextCopier(R.string.turn_text_copied)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.thread_id), style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.width(8.dp))
            val id = chat.id
            Text(if (id.length > 20) id.take(8) + "…" + id.takeLast(8) else id, Modifier.weight(1f),
                maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            IconButton({ copy(id) }, Modifier.testTag("thread-copy")) {
                Icon(Icons.Outlined.ContentCopy, stringResource(R.string.thread_copy_id), Modifier.size(17.dp))
            }
        }
    }
}

@Composable
internal fun ThreadInformation(chat: Conversation, usage: ContextUsage, manageContext: (() -> Unit)?,
    detailed: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    val locale = LocalConfiguration.current.locales[0]
    val numbers = remember(locale) { ContextNumbers(locale) }
    val missing = stringResource(R.string.thread_not_recorded)
    Column(Modifier.fillMaxWidth()) {
        ContextInfoRow(stringResource(R.string.thread_created), missing, "thread-created")
        ContextInfoRow(stringResource(R.string.thread_active), messageTime(chat.updatedAt, includeDate = true), "thread-active")
        HorizontalDivider(Modifier.padding(top = 8.dp), color = colors.outlineVariant.copy(alpha = .35f))
        val used = usage.tokens?.let { (if (usage.usesEstimate) "≈" else "") + numbers.count(it) }
        val ratio = stringResource(R.string.context_used_of, used ?: "—",
            usage.window?.let { numbers.count(it.toLong()) } ?: stringResource(R.string.context_unknown_limit))
        val share = usage.share(usage.tokens)
        OverviewAction(R.string.thread_context, if (share == null) ratio else "$ratio · ${numbers.share(share)}",
            manageContext, "thread-context", icon = { Icon(painterResource(R.drawable.ic_context_management), null, Modifier.size(19.dp)) }) {
            // Keep the long-press summary compact. On the profile, show only measured
            // parts: a server total never inherits the local estimate's breakdown.
            val parts = if (detailed) ContextPart.entries.filter { usage.count(it) != null } else emptyList()
            if (detailed) {
                Box(Modifier.testTag("thread-context-bar")) { ContextSegments(usage, parts) }
            } else {
                Box(Modifier.fillMaxWidth().height(6.dp).clip(CircleShape).background(colors.surfaceVariant)
                    .testTag("thread-context-bar")) {
                    if (share != null) Spacer(Modifier.fillMaxWidth(usage.fraction).fillMaxHeight().background(colors.primary))
                }
            }
            Text(stringResource(usage.sourceLabel), Modifier.padding(top = 4.dp),
                style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
            if (parts.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                ContextPartRows(usage, parts, numbers)
            }
        }
    }
}

@Composable
private fun OverviewAction(label: Int, value: String, action: (() -> Unit)?, tag: String,
    icon: @Composable () -> Unit, footer: @Composable (() -> Unit)? = null) {
    Column(Modifier.fillMaxWidth().testTag(tag).clip(MaterialTheme.shapes.small)
        .clickable(enabled = action != null, role = Role.Button) { action?.invoke() }
        .padding(vertical = 6.dp)) {
        Row(Modifier.fillMaxWidth().heightIn(min = 36.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            icon()
            Text(stringResource(label), style = MaterialTheme.typography.labelLarge)
            Text(value, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis,
                textAlign = androidx.compose.ui.text.style.TextAlign.End, style = MaterialTheme.typography.bodySmall)
            if (action != null) Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null, Modifier.size(16.dp))
        }
        footer?.invoke()
    }
}
