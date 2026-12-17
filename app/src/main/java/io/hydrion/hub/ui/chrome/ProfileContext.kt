package io.hydrion.hub.ui.chrome

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.hydrion.hub.R
import io.hydrion.hub.ui.messages.ContextBar
import io.hydrion.hub.ui.messages.UsageBand

@Composable
internal fun ProfileContext(
    threadId: String, usage: ContextUsage, numbers: ContextNumbers, ratio: String, historyTokens: Long?,
) {
    val colors = MaterialTheme.colorScheme
    val parts = usage.profileParts
    val share = usage.share(usage.tokens)
    Row(Modifier.fillMaxWidth().testTag("thread-context").padding(top = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Icon(painterResource(R.drawable.ic_context_management), null, Modifier.size(19.dp))
        Text(stringResource(R.string.thread_context), style = MaterialTheme.typography.labelLarge)
        Text(if (share == null) ratio else stringResource(R.string.context_used_share, ratio, numbers.share(share)),
            Modifier.weight(1f), textAlign = TextAlign.End, style = MaterialTheme.typography.bodySmall)
    }
    Text(stringResource(usage.sourceLabel), Modifier.fillMaxWidth().padding(top = 2.dp),
        textAlign = TextAlign.End, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
    Box(Modifier.fillMaxWidth().padding(vertical = 8.dp).testTag("thread-context-bar")) {
        if (share == null) {
            Spacer(Modifier.fillMaxWidth().height(8.dp).testTag("context-segments")
                .background(colors.outlineVariant.copy(alpha = .4f), CircleShape))
        } else {
            val dark = colors.surface.luminance() < colors.onSurface.luminance()
            // The labels keep the real overage. Normalize only the drawing once the window is full.
            val bands = parts.mapNotNull { part ->
                val amount = usage.count(part) ?: return@mapNotNull null
                if (amount == 0L) return@mapNotNull null
                val fraction = (usage.share(amount) ?: return@mapNotNull null) / maxOf(1.0, share)
                UsageBand(part.name, if (part == ContextPart.Free) null else part.label,
                    amount, fraction, part.color(dark))
            }
            ContextBar(bands, "context-segments")
        }
    }
    ContextPartRows(usage, parts, numbers, compact = true)
    // A count of readable local text isn't a model receipt or part of the input stack.
    if (usage.tokens == null) {
        ContextInfoRow(stringResource(R.string.context_visible_history),
            historyTokens?.let { "≈" + numbers.count(it) } ?: "—", "profile-history-estimate")
    }
    HorizontalDivider(Modifier.padding(top = 8.dp), color = colors.outlineVariant.copy(alpha = .35f))
    var expanded by remember(threadId) { mutableStateOf(false) }
    val state = stringResource(if (expanded) R.string.turn_expanded else R.string.turn_collapsed)
    Row(Modifier.fillMaxWidth().testTag("profile-manage-context").clip(MaterialTheme.shapes.small)
        .clickable(role = Role.Button) { expanded = !expanded }.semantics { stateDescription = state }
        .heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.profile_manage), Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
        Icon(if (expanded) Icons.Outlined.KeyboardArrowUp else Icons.Outlined.KeyboardArrowDown, null,
            Modifier.size(19.dp), tint = colors.onSurfaceVariant)
    }
    AnimatedVisibility(expanded) {
        Column {
            ContextOption("auto", R.string.profile_auto_compress, R.drawable.ic_context_sparkle) {
                Switch(checked = false, enabled = false, onCheckedChange = null)
            }
            ContextOption("compress", R.string.profile_compress_now, R.drawable.ic_context_compress) {
                Icon(painterResource(R.drawable.lucide_ellipsis), null, Modifier.size(18.dp))
            }
            ContextOption("history", R.string.profile_compression_history, R.drawable.ic_context_history)
            ContextOption("images", R.string.profile_image_context, R.drawable.lucide_image)
            ContextOption("clear", R.string.profile_clear, R.drawable.ic_context_eraser) {}
        }
    }
}

@Composable
private fun ContextOption(
    name: String, @StringRes title: Int, @DrawableRes icon: Int,
    end: @Composable () -> Unit = { Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null, Modifier.size(18.dp)) },
) {
    CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface.copy(alpha = .45f)) {
        Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).testTag("profile-context-" + name)
            .semantics(mergeDescendants = true) { disabled() }, verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(painterResource(icon), null, Modifier.size(19.dp))
            Text(stringResource(title), Modifier.weight(1f), fontSize = 14.sp, lineHeight = 19.sp)
            end()
        }
    }
}
