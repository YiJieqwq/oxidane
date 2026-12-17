package io.hydrion.hub.ui.settings

import android.content.ActivityNotFoundException
import android.content.ContentResolver
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import io.hydrion.hub.R
import io.hydrion.hub.model.*
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private fun checkExternalDocument(uri: Uri, packageName: String) {
    val authority = uri.authority?.substringAfterLast('@')
    require(uri.scheme == ContentResolver.SCHEME_CONTENT && !authority.isNullOrBlank() && authority != "$packageName.images")
}

@Composable
private fun rememberThreadDocumentTask(importing: Boolean): (suspend () -> Int) -> Unit {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var message by rememberSaveable { mutableStateOf(0) }
    if (busy || message != 0) {
        AlertDialog(onDismissRequest = { if (!busy) message = 0 },
            title = { Text(stringResource(if (importing) R.string.thread_import else R.string.thread_export_current)) },
            text = {
                if (busy) CircularProgressIndicator()
                else if (message != 0) Text(stringResource(message))
            },
            confirmButton = { if (!busy) TextButton(onClick = { message = 0 }) { Text(stringResource(android.R.string.ok)) } })
    }
    return { task ->
        if (!busy) {
            busy = true
            scope.launch {
                try {
                    message = task()
                } catch (_: ActivityNotFoundException) {
                    message = R.string.thread_transfer_no_picker
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: ThreadCommitUncertain) {
                    message = R.string.thread_commit_uncertain
                } catch (_: ThreadExportActive) {
                    message = R.string.thread_export_active
                } catch (_: ThreadIdConflict) {
                    message = R.string.thread_import_conflict
                } catch (_: MissingThreadAssistant) {
                    message = R.string.thread_import_missing_agent
                } catch (error: ThreadAttachmentUnavailable) {
                    message = when (error.reason) {
                        ThreadAttachmentUnavailable.Reason.MissingPermission -> R.string.thread_transfer_asset_permission
                        ThreadAttachmentUnavailable.Reason.UnsupportedSource -> R.string.thread_transfer_asset_source
                        ThreadAttachmentUnavailable.Reason.MissingOriginal -> R.string.thread_transfer_missing_asset
                    }
                } catch (_: Exception) {
                    message = if (importing) R.string.thread_import_failed else R.string.thread_export_failed
                } finally { busy = false }
            }
        }
    }
}

@Composable
internal fun rememberThreadExport(vm: HubViewModel): (String) -> Unit {
    val context = LocalContext.current
    var prepared by rememberSaveable { mutableStateOf<String?>(null) }
    val run = rememberThreadDocumentTask(importing = false)
    fun snapshot(token: String) = File(context.cacheDir, "thread-choice-" + UUID.fromString(token) + ".zip")
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        val token = prepared
        prepared = null
        if (token != null) {
            val file = snapshot(token)
            if (uri == null) file.delete() else run {
                try {
                    withContext(Dispatchers.IO) {
                        checkExternalDocument(uri, context.packageName)
                        check(Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) && file.length() in 1..ThreadPackage.MAX_FILE_BYTES)
                        file.inputStream().use { input ->
                            requireNotNull(context.contentResolver.openOutputStream(uri, "wt")).use { output ->
                                input.copyLimited(output, ThreadPackage.MAX_FILE_BYTES)
                            }
                        }
                    }
                    R.string.thread_export_done
                } finally { file.delete() }
            }
        } else if (uri != null) run { R.string.thread_export_failed }
    }
    return { requested ->
        if (prepared == null) run {
            val token = UUID.randomUUID().toString()
            val file = snapshot(token)
            var launched = false
            try {
                vm.exportThread(requested, file)
                prepared = token
                picker.launch("HydrionHub-thread.zip")
                launched = true
                0
            } finally {
                if (!launched) { prepared = null; file.delete() }
            }
        }
    }
}

@Composable
internal fun ThreadImportButton(vm: HubViewModel, enabled: Boolean) {
    if (vm.threadStore == null) return
    val context = LocalContext.current
    val run = rememberThreadDocumentTask(importing = true)
    var choosing by rememberSaveable { mutableStateOf(false) }
    var pickerMissing by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        choosing = false
        if (uri != null) run {
            withContext(Dispatchers.IO) {
                checkExternalDocument(uri, context.packageName)
                val dir = Files.createTempDirectory(context.cacheDir.toPath(), "thread-document-").toFile()
                try {
                    val file = File(dir, "thread.zip")
                    requireNotNull(context.contentResolver.openInputStream(uri)).use { input ->
                        file.outputStream().use { input.copyLimited(it, ThreadPackage.MAX_FILE_BYTES) }
                    }
                    vm.importThread(file)
                } finally { dir.deleteRecursively() }
            }
            R.string.thread_import_done
        }
    }
    if (pickerMissing) PickerUnavailable { pickerMissing = false }
    OutlinedButton(enabled = enabled && !choosing, onClick = {
        choosing = true
        try { picker.launch(arrayOf("application/zip", "application/octet-stream")) }
        catch (_: ActivityNotFoundException) { choosing = false; pickerMissing = true }
    }) { Text(stringResource(R.string.thread_import)) }
}

@Composable
private fun PickerUnavailable(close: () -> Unit) {
    AlertDialog(onDismissRequest = close, text = { Text(stringResource(R.string.thread_transfer_no_picker)) },
        confirmButton = { TextButton(onClick = close) { Text(stringResource(android.R.string.ok)) } })
}
