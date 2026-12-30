package io.hydrion.hub.ui.settings

import android.content.ActivityNotFoundException
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.hydrion.hub.R
import io.hydrion.hub.model.HubViewModel
import io.hydrion.hub.stickers.*
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun StickerBackupButton(vm: HubViewModel, enabled: Boolean) {
    var show by rememberSaveable { mutableStateOf(false) }
    OutlinedButton(enabled = enabled, onClick = { show = true }) { Text(stringResource(R.string.sticker_backup)) }
    if (!show) return

    val backup = remember(vm) { StickerBackup(vm.getApplication(), vm.chatStickers) }
    val scope = rememberCoroutineScope()
    var exporting by rememberSaveable { mutableStateOf<String?>(null) }
    var opening by rememberSaveable { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var info by remember { mutableIntStateOf(0) }
    var preview by remember { mutableStateOf<StickerBackupPreview?>(null) }
    val available = !busy && opening == null && exporting == null

    // Only the export snapshot and picker tokens survive recreation. An abandoned
    // import must always come back through preview and explicit confirmation.
    DisposableEffect(backup) {
        onDispose { preview?.let { backup.discard(it.token) } }
    }
    fun task(token: String, error: Int, block: suspend () -> Unit) {
        if (busy) return
        busy = true
        info = 0
        scope.launch {
            try {
                block()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: ActivityNotFoundException) {
                info = R.string.sticker_export_failed
            } catch (_: EmptyStickerShelf) {
                info = R.string.sticker_backup_empty
            } catch (_: StickerBackupConflict) {
                info = R.string.sticker_backup_conflict
            } catch (_: Exception) {
                info = error
            } finally {
                if (exporting != token && preview?.token != token) {
                    withContext(NonCancellable + Dispatchers.IO) { backup.discard(token) }
                }
                busy = false
            }
        }
    }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        val token = exporting
        exporting = null
        if (token != null) task(token, R.string.backup_failed) {
            if (uri != null) {
                withContext(Dispatchers.IO) { backup.export(token, uri) }
                info = R.string.backup_saved
            }
        }
    }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val token = opening
        opening = null
        if (token != null && uri != null) task(token, R.string.sticker_backup_invalid) {
            preview = withContext(Dispatchers.IO) { backup.preview(token, uri) }
        }
    }

    val selected = preview
    AlertDialog(
        onDismissRequest = { if (available) show = false },
        title = { Text(stringResource(R.string.sticker_backup)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (selected == null) {
                    Text(stringResource(R.string.sticker_backup_scope))
                    Button(enabled = available && enabled, onClick = {
                        val token = UUID.randomUUID().toString()
                        task(token, R.string.backup_failed) {
                            withContext(Dispatchers.IO) { backup.prepareExport(token) }
                            exporting = token
                            try { save.launch("Oxidane-stickers-v1.zip") }
                            catch (failure: Exception) { exporting = null; throw failure }
                        }
                    }) { Text(stringResource(R.string.sticker_backup_export)) }
                    OutlinedButton(enabled = available && enabled, onClick = {
                        opening = UUID.randomUUID().toString()
                        info = 0
                        try { open.launch(arrayOf("application/zip", "application/octet-stream")) }
                        catch (_: ActivityNotFoundException) { opening = null; info = R.string.sticker_export_failed }
                    }) { Text(stringResource(R.string.sticker_backup_preview)) }
                } else {
                    Text(stringResource(R.string.sticker_backup_counts, selected.packs.size, selected.manifest.entries.size,
                        selected.favorites, selected.captions), style = MaterialTheme.typography.titleMedium)
                    if (selected.editions) Text(stringResource(R.string.sticker_backup_editions))
                    selected.packs.take(3).forEach { (item, shortId) ->
                        Text(if (item.pack == LOCAL_STICKER_PACK) stringResource(R.string.sticker_local) else item.title,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (shortId != null) Text(stringResource(R.string.sticker_backup_pack_id, shortId),
                            style = MaterialTheme.typography.bodySmall)
                    }
                    if (selected.packs.size > 3) Text(stringResource(R.string.sticker_backup_more, selected.packs.size - 3))
                    Text(stringResource(if (selected.conflict) R.string.sticker_backup_conflict else R.string.sticker_backup_impact))
                }
                if (busy) LinearProgressIndicator()
                if (info != 0) Text(stringResource(info))
            }
        },
        confirmButton = {
            if (selected != null && !selected.conflict) TextButton(enabled = available && enabled, onClick = {
                if (preview !== selected) return@TextButton
                preview = null
                task(selected.token, R.string.backup_failed) {
                    withContext(Dispatchers.IO) { backup.restore(selected) }
                    info = R.string.sticker_backup_done
                }
            }) { Text(stringResource(R.string.sticker_backup_confirm)) }
        },
        dismissButton = {
            TextButton(enabled = available, onClick = { show = false }) {
                Text(stringResource(if (selected == null) R.string.sticker_close else android.R.string.cancel))
            }
        },
    )
}
