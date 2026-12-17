package io.hydrion.hub.ui.composer

import android.content.ActivityNotFoundException
import android.app.Application
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import io.hydrion.hub.model.Attachment
import io.hydrion.hub.model.HubViewModel
import androidx.core.content.FileProvider
import io.hydrion.hub.R
import java.io.File
import java.io.IOException
import io.hydrion.hub.model.importPickedAttachment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun rememberAttachmentPicker(
    vm: HubViewModel,
    onError: (String) -> Unit,
): (String) -> Unit {
    val app = vm.getApplication<Application>()
    val scope = rememberCoroutineScope()
    var targetId by rememberSaveable { mutableStateOf<String?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        val conversationId = targetId
        targetId = null
        if (uris.isNotEmpty() && conversationId == vm.state.value.current.id) {
            val lastMessage = vm.state.value.current.messages.lastOrNull()?.id
            scope.launch {
                var unreadable = false
                for (uri in uris.distinct()) {
                    if (vm.state.value.current.id != conversationId) break
                    try {
                        importPickedAttachment(app, uri) { file ->
                            val state = vm.state.value
                            if (state.current.id != conversationId || state.current.messages.lastOrNull()?.id != lastMessage ||
                                state.draft.attachments.any { it.id == file.id || it.id == uri.toString() }) false
                            else { vm.addAttachment(file); true }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: IOException) {
                        unreadable = true
                    } catch (_: RuntimeException) {
                        unreadable = true
                    }
                }
                if (unreadable && vm.state.value.current.id == conversationId)
                    onError(app.getString(R.string.chat_pick_unreadable))
            }
        }
    }
    return { mime ->
        val current = vm.state.value.current
        targetId = current.id
        try {
            picker.launch(arrayOf(mime))
        } catch (_: ActivityNotFoundException) {
            targetId = null
            onError("未找到可用的系统文件选择器。")
        }
    }
}

/** The camera receives write access to one app-owned photo for this capture. */
@Composable
internal fun rememberAttachmentCamera(vm: HubViewModel, onError: (String) -> Unit): () -> Unit {
    val context = LocalContext.current
    val cameraUnavailable = stringResource(R.string.chat_camera_unavailable)
    val directory = File(context.filesDir, "camera-attachments")
    var pendingName by rememberSaveable { mutableStateOf<String?>(null) }
    var targetId by rememberSaveable { mutableStateOf<String?>(null) }
    fun uri(file: File) = FileProvider.getUriForFile(context, context.packageName + ".images", file)
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { saved ->
        val photo = pendingName?.let { File(directory, it) }
        val sameDraft = vm.state.value.current.id == targetId
        pendingName = null
        targetId = null
        if (photo != null) {
            if (saved && sameDraft && photo.length() > 0) {
                val source = uri(photo).toString()
                vm.addAttachment(Attachment(source, photo.name, uri = source, mimeType = "image/jpeg"))
            } else {
                photo.delete()
                if (saved && sameDraft) onError(cameraUnavailable)
            }
        }
    }
    return capture@{
        if (pendingName != null) return@capture
        try {
            if (!directory.isDirectory && !directory.mkdirs()) throw IOException()
            val photo = File.createTempFile("Photo-", ".jpg", directory)
            pendingName = photo.name
            targetId = vm.state.value.current.id
            camera.launch(uri(photo))
        } catch (failure: Exception) {
            if (failure !is IOException && failure !is ActivityNotFoundException && failure !is SecurityException) throw failure
            pendingName?.let { File(directory, it).delete() }
            pendingName = null
            targetId = null
            onError(cameraUnavailable)
        }
    }
}
