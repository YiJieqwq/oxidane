package io.hydrion.hub.ui.settings

import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.hydrion.hub.R
import io.hydrion.hub.runtime.ArchiveMatch
import io.hydrion.hub.runtime.UbuntuBaseDownload
import io.hydrion.hub.runtime.defaultUbuntuBase
import io.hydrion.hub.runtime.inspectUbuntuBase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private object PickLocalArchive : ActivityResultContracts.OpenDocument() {
    override fun createIntent(context: Context, input: Array<String>): Intent =
        super.createIntent(context, input).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
}

@Composable
internal fun UbuntuArchivePicker(enabled: Boolean, fingerprint: String?, onUseFingerprint: (String) -> Unit) {
    val context = LocalContext.current
    val resolver = context.contentResolver
    val scope = rememberCoroutineScope()
    val abis = remember { Build.SUPPORTED_ABIS.toList() }
    val image = remember(abis) { defaultUbuntuBase(abis) }
    var showDownload by remember { mutableStateOf(false) }
    var downloaded by remember { mutableStateOf(false) }
    var reading by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<ArchiveMatch?>(null) }
    val picker = rememberLauncherForActivityResult(PickLocalArchive) { uri ->
        if (uri != null && !reading) scope.launch {
            reading = true
            downloaded = false
            failed = false
            result = null
            try {
                require(uri.scheme == "content")
                result = inspectUbuntuBase({ requireNotNull(resolver.openInputStream(uri)) }, abis)
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { failed = true }
            finally { reading = false }
        }
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton({ showDownload = true }, enabled = enabled && !reading && image != null) {
            Text(stringResource(R.string.ubuntu_download))
        }
        TextButton({ picker.launch(arrayOf("*/*")) }, enabled = enabled && !reading) {
            Text(stringResource(R.string.ubuntu_archive_local))
        }
    }
    if (image == null) Text(stringResource(R.string.ubuntu_download_unsupported))
    if (showDownload && image != null) {
        val downloads = remember(context) { UbuntuBaseDownload(context.noBackupFilesDir) }
        UbuntuDownloadDialog(image, abis, downloads, onDismiss = { showDownload = false }) { archive ->
            result = ArchiveMatch.Published(archive, true)
            downloaded = true
            failed = false
            showDownload = false
            if (fingerprint == null) onUseFingerprint(archive.digest)
        }
    }
    if (reading) LinearProgressIndicator()
    if (failed) Text(stringResource(R.string.ubuntu_archive_error))
    when (val checked = result) {
        is ArchiveMatch.Published -> {
            val message = when {
                downloaded -> R.string.ubuntu_download_verified
                checked.matchesDeviceAbi -> R.string.ubuntu_archive_ok
                else -> R.string.ubuntu_archive_abi
            }
            Text(stringResource(message, checked.image.filename))
            if (checked.matchesDeviceAbi && fingerprint != checked.image.digest) TextButton({ onUseFingerprint(checked.image.digest) }, enabled = enabled) {
                Text(stringResource(R.string.ubuntu_archive_use))
            }
        }
        ArchiveMatch.Unknown -> Text(stringResource(R.string.ubuntu_archive_other))
        ArchiveMatch.TooLarge -> Text(stringResource(R.string.ubuntu_archive_large))
        null -> Unit
    }
}
