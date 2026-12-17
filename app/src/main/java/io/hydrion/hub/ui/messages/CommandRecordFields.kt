package io.hydrion.hub.ui.messages

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.hydrion.hub.R

@Composable
internal fun CommandInput(record: RecordedToolDetail.Shell, arguments: String?) {
    Column(Modifier.fillMaxWidth().testTag("shell-input"), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        val command = record.command
        CommandSectionHeader(R.string.turn_shell_command, command, R.string.turn_shell_copy_command)
        SelectionContainer {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                val shown = if (command != null) bashText(command) else AnnotatedString(stringResource(R.string.thread_not_recorded))
                CommandTextBlock(shown, input = true)
                if (command == null && record.directory == null && record.timeout == null && arguments != null)
                    Text("${stringResource(R.string.turn_tool_arguments)}: $arguments", style = MaterialTheme.typography.bodySmall)
                record.directory?.let { Text("${stringResource(R.string.turn_shell_directory)}: $it", style = MaterialTheme.typography.bodySmall) }
                record.timeout?.let { (key, value) -> Text("$key: $value", style = MaterialTheme.typography.bodySmall) }
            }
        }
    }
}

@Composable
internal fun CommandOutput(record: RecordedToolDetail.Shell, showStderr: Boolean, selectStderr: (Boolean) -> Unit) {
    val text = when {
        record.hasChannelText -> if (showStderr) record.stderr else record.stdout
        record.plainOutput != null -> record.plainOutput
        else -> record.stdout ?: record.stderr
    }
    Column(Modifier.fillMaxWidth().testTag("shell-output"), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        CommandSectionHeader(R.string.turn_output, text, R.string.turn_shell_copy_output)
        if (record.hasChannelText) Row(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (stderr in listOf(false, true)) {
                val label = if (stderr) "stderr" else "stdout"
                val selected = showStderr == stderr
                val tint = if (stderr) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                Box(Modifier.testTag("shell-channel:$label")
                    .selectable(selected, role = Role.Tab, onClick = { selectStderr(stderr) })
                    .minimumInteractiveComponentSize(), contentAlignment = Alignment.Center) {
                    Text(label, Modifier.background(if (selected) tint.copy(alpha = .16f) else Color.Transparent,
                        RoundedCornerShape(8.dp)).padding(horizontal = 10.dp, vertical = 6.dp),
                        color = if (selected) tint else MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.labelMedium)
                }
            }
        }
        SelectionContainer {
            val value = if (text.isNullOrEmpty())
                stringResource(if (text == null) R.string.thread_not_recorded else R.string.turn_shell_no_output) else text
            CommandTextBlock(AnnotatedString(value), input = false)
        }
    }
}

@Composable
private fun CommandSectionHeader(label: Int, copyValue: String?, copyLabel: Int) {
    val copy = rememberPlainTextCopier(R.string.turn_text_copied)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(label), Modifier.weight(1f).semantics { heading() },
            color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        if (!copyValue.isNullOrEmpty()) IconButton(onClick = { copy(copyValue) }) {
            Icon(Icons.Outlined.ContentCopy, stringResource(copyLabel), Modifier.size(16.dp))
        }
    }
}

@Composable
private fun CommandTextBlock(value: AnnotatedString, input: Boolean) {
    val shape = RoundedCornerShape(10.dp)
    val colors = MaterialTheme.colorScheme
    Text(value, Modifier.fillMaxWidth().background(colors.surfaceContainer, shape)
        .border(1.dp, colors.outlineVariant.copy(alpha = .20f), shape).padding(10.dp),
        color = colors.onSurface.copy(alpha = .9f), fontFamily = FontFamily.Monospace,
        style = MaterialTheme.typography.bodySmall, fontSize = if (input) 13.sp else 12.sp,
        lineHeight = if (input) 18.2.sp else 16.8.sp)
}
