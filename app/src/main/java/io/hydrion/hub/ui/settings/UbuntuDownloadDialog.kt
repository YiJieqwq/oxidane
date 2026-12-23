package io.hydrion.hub.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import io.hydrion.hub.R
import io.hydrion.hub.runtime.ArchiveMatch
import io.hydrion.hub.runtime.UbuntuBaseArchive
import io.hydrion.hub.runtime.UbuntuBaseDownload
import io.hydrion.hub.runtime.ubuntuArchiveUrl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

@Composable
internal fun UbuntuDownloadDialog(image: UbuntuBaseArchive, abis: List<String>, downloads: UbuntuBaseDownload,
                                  onDismiss: () -> Unit, onUse: (UbuntuBaseArchive) -> Unit) {
    // A mirror URL can contain a temporary token. Never store it in saved state or the catalog.
    var address by remember(image) { mutableStateOf(image.downloadUrl) }
    var cached by remember(image) { mutableStateOf<Boolean?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<Int?>(null) }
    val progress = remember { MutableStateFlow<Int?>(null) }
    val percent by progress.collectAsState()
    val scope = rememberCoroutineScope()
    val actionColors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onPrimaryContainer)
    val valid = remember(address) { ubuntuArchiveUrl(address) != null }
    val useDefault = address.trim() == image.downloadUrl
    val reuse = useDefault && cached == true
    LaunchedEffect(image, downloads) {
        cached = try { downloads.cached(image) }
        catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { false }
    }
    fun dismiss() {
        // Cancel the in-flight call immediately, before the dialog leaves the composition.
        scope.cancel()
        onDismiss()
    }
    fun confirm() {
        if (!valid || busy || cached == null) return
        if (reuse) return onUse(image)
        busy = true
        error = null
        progress.value = null
        scope.launch {
            try {
                val result = downloads.fetch(address, abis) { bytes, size ->
                    progress.value = size?.takeIf { it > 0 }?.let { (bytes * 100 / it).toInt().coerceAtMost(100) }
                }
                when (result) {
                    is ArchiveMatch.Published -> if (result.matchesDeviceAbi) onUse(result.image)
                        else error = R.string.env_bad_abi
                    ArchiveMatch.Unknown -> error = R.string.ubuntu_archive_other
                    ArchiveMatch.TooLarge -> error = R.string.ubuntu_archive_large
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { error = R.string.ubuntu_download_error }
            finally { busy = false }
        }
    }
    // Keep a single sizing pass for the wrapping link, as in the message editor.
    AlertDialog(
        onDismissRequest = ::dismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
        modifier = Modifier.padding(horizontal = 16.dp),
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        title = { Text(stringResource(R.string.ubuntu_download)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.ubuntu_download_release, image.arch))
                OutlinedTextField(address, { address = it; error = null },
                    Modifier.fillMaxWidth(), enabled = !busy, isError = !valid, maxLines = 6,
                    label = { Text(stringResource(R.string.ubuntu_download_url)) },
                    textStyle = MaterialTheme.typography.bodyMedium,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
                if (!useDefault && !busy) {
                    TextButton({ address = image.downloadUrl; error = null }, colors = actionColors) {
                        Text(stringResource(R.string.ubuntu_download_reset))
                    }
                }
                val failure = error
                val value = percent
                when {
                    busy -> {
                        if (value == null) {
                            LinearProgressIndicator(Modifier.fillMaxWidth())
                            Text(stringResource(R.string.ubuntu_download_working))
                        } else {
                            LinearProgressIndicator(progress = { value / 100f }, modifier = Modifier.fillMaxWidth())
                            Text(stringResource(R.string.ubuntu_download_percent, value))
                        }
                    }
                    !valid -> Text(stringResource(R.string.ubuntu_download_invalid), color = MaterialTheme.colorScheme.error)
                    failure != null -> Text(stringResource(failure), color = MaterialTheme.colorScheme.error)
                    cached == null -> Text(stringResource(R.string.ubuntu_download_verifying))
                    reuse -> Text(stringResource(R.string.ubuntu_download_cached))
                    !useDefault -> Text(stringResource(R.string.ubuntu_download_mirror))
                }
            }
        },
        confirmButton = {
            TextButton(::confirm, enabled = valid && !busy && cached != null, colors = actionColors) {
                Text(stringResource(if (reuse) R.string.ubuntu_download_use else R.string.ubuntu_download_confirm))
            }
        },
        dismissButton = { TextButton(::dismiss, colors = actionColors) { Text(stringResource(R.string.settings_cancel)) } },
    )
}
