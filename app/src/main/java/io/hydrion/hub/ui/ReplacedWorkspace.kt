package io.hydrion.hub.ui

import android.content.ClipData
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.hydrion.hub.R
import io.hydrion.hub.model.Draft
import io.hydrion.hub.model.Conversation
import io.hydrion.hub.ui.messages.MessageStickerArt
import kotlinx.coroutines.launch

@Composable
internal fun ReplacedWorkspace(drafts: List<Pair<Conversation, Draft>>) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    LazyColumn(Modifier.fillMaxSize().safeDrawingPadding().testTag("replaced-workspace"),
        contentPadding = PaddingValues(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Text(stringResource(R.string.workspace_replaced_title), style = MaterialTheme.typography.headlineSmall)
        }
        item { Text(stringResource(R.string.workspace_replaced_recovery)) }
        items(drafts, key = { (thread, _) -> thread.id }) { (thread, draft) ->
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(thread.title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    if (draft.text.isNotEmpty()) {
                        TextButton(onClick = {
                            scope.launch { clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("", draft.text))) }
                        },
                            modifier = Modifier.testTag("recovery-copy-draft:${thread.id}")) {
                            Text(stringResource(R.string.workspace_replaced_copy_draft))
                        }
                    }
                }
                if (draft.text.isNotEmpty()) SelectionContainer {
                    Text(draft.text, Modifier.testTag("recovery-draft-text:${thread.id}"))
                }
                if (draft.stickers.isNotEmpty()) {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(draft.stickers) { MessageStickerArt(it, Modifier.size(64.dp)) }
                    }
                }
                if (draft.attachments.isNotEmpty()) {
                    Text(stringResource(R.string.workspace_replaced_attachments), style = MaterialTheme.typography.labelLarge)
                    draft.attachments.forEach { Text(it.name) }
                }
            }
        }
    }
}
