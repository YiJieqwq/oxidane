package io.hydrion.hub.ui.stickers

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.os.Build
import android.widget.ImageView
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.hydrion.hub.R
import io.hydrion.hub.stickers.Sticker
import io.hydrion.hub.stickers.StickerFormat
import io.hydrion.hub.stickers.TelegramSticker
import io.hydrion.hub.stickers.playStickerWebm
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val mutedArtwork = ColorFilter.colorMatrix(ColorMatrix().apply { setToSaturation(0f) })

@Composable
internal fun StickerPicture(
    vm: StickerViewModel, item: Sticker, modifier: Modifier, label: String,
    remote: TelegramSticker? = null, edge: Int = 224, muted: Boolean = false,
    placeholder: Bitmap? = null,
) {
    val saved = vm.saved.containsKey(item.key)
    if (!saved && remote != null && remote.thumbnailId == null) {
        Box(modifier, contentAlignment = Alignment.Center) {
            Icon(Icons.Outlined.ImageNotSupported, stringResource(R.string.sticker_no_preview),
                Modifier.size(24.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        return
    }
    var image by remember(item.key) { mutableStateOf<Bitmap?>(null) }
    var error by remember(item.key) { mutableStateOf(false) }
    var retry by remember(item.key) { mutableIntStateOf(0) }
    LaunchedEffect(item.key, saved, retry, remote) {
        error = false
        try {
            image = vm.thumbnail(item, remote, edge)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            error = true
        }
    }
    Box(modifier, contentAlignment = Alignment.Center) {
        val bitmap = image ?: if (error) null else placeholder
        when {
            bitmap != null -> Image(bitmap.asImageBitmap(), label, Modifier.fillMaxSize().testTag("sticker-image"),
                colorFilter = if (muted) mutedArtwork else null, alpha = if (muted) .53f else 1f,
                contentScale = ContentScale.Fit)
            error -> IconButton(onClick = { retry++ }) {
                Icon(Icons.Outlined.Refresh, stringResource(R.string.sticker_preview_failed))
            }
            else -> CircularProgressIndicator(Modifier.size(17.dp), strokeWidth = 1.5.dp)
        }
    }
}

/** The grid shows posters. Only the foreground preview owns a decoder. */
@Composable
internal fun StickerPreviewMedia(
    vm: StickerViewModel, item: Sticker, name: String, remote: TelegramSticker? = null,
    placeholder: Bitmap? = null, failed: () -> Unit,
) {
    var frame by remember(item.key) { mutableStateOf<Bitmap?>(null) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    if (item.format == StickerFormat.Video) LaunchedEffect(item.key, lifecycle) {
        try {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                try {
                    playStickerWebm(vm.previewClip(item, remote)) { frame = it }
                } finally {
                    frame = null
                }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            failed()
        }
    }
    // Never leave the opaque poster behind a transparent video frame.
    val current = frame
    if (current == null) {
        StickerPicture(vm, item, Modifier.fillMaxSize(), label = name, remote = remote, edge = 512,
            placeholder = placeholder)
    } else {
        Image(current.asImageBitmap(), name, Modifier.fillMaxSize().testTag("sticker-motion"),
            contentScale = ContentScale.Fit)
    }
    if (item.key in vm.saved && item.format == StickerFormat.Gif && Build.VERSION.SDK_INT >= 28) {
        GifPreview(vm.store.original(item))
    }
}

@Composable
internal fun StickerDetails(
    vm: StickerViewModel, item: Sticker, queued: Boolean, queue: () -> Unit, export: () -> Unit,
    removeFromChat: ((Sticker) -> Unit)? = null, close: () -> Unit,
) {
    val remote = vm.pack?.items?.find { it.item.key == item.key }
    val saved = vm.saved[item.key]
    var confirm by remember { mutableStateOf(false) }
    var playbackFailed by remember(item.key) { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val name = if (item.number > 0) stringResource(R.string.sticker_preview, item.number, item.emoji)
        else stringResource(R.string.sticker_local)
    StickerSheet(name, close) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.widthIn(max = 256.dp).fillMaxWidth().aspectRatio(1f).testTag("sticker-detail"),
                contentAlignment = Alignment.Center) {
                StickerPreviewMedia(vm, item, name, remote) { playbackFailed = true }
            }
            val kind = when (item.format) {
                StickerFormat.Video -> R.string.sticker_video
                StickerFormat.Animated, StickerFormat.Gif -> R.string.sticker_animated
                else -> R.string.sticker_static
            }
            val size = (saved ?: item).size
            Text(listOfNotNull(stringResource(kind), item.format.extension.uppercase(), "${item.width} × ${item.height}",
                if (size > 0) "${(size + 1023) / 1024} KB" else null).joinToString("  ·  "),
                Modifier.padding(top = 12.dp, bottom = 6.dp), textAlign = TextAlign.Center,
                color = colors.onSurfaceVariant, fontSize = 13.sp)
            if (item.format.usePoster) Text(stringResource(
                when {
                    item.format == StickerFormat.Animated -> R.string.sticker_tgs_hint
                    playbackFailed -> R.string.sticker_clip
                    else -> R.string.sticker_poster_hint
                }
            ), textAlign = TextAlign.Center,
                fontSize = 12.sp, lineHeight = 16.sp, color = colors.onSurfaceVariant)
            val transfer = vm.transfer
            if (saved != null) {
                Button(onClick = queue, enabled = !queued, modifier = Modifier.fillMaxWidth().testTag("sticker-queue")) {
                    Text(stringResource(if (queued) R.string.sticker_queued else R.string.sticker_queue))
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = export, modifier = Modifier.weight(1f).testTag("sticker-export")) {
                        Icon(Icons.Outlined.Download, null, Modifier.size(19.dp))
                        Text(stringResource(R.string.sticker_export), Modifier.padding(start = 7.dp))
                    }
                    IconButton(onClick = {
                        if (removeFromChat == null) confirm = true else {
                            removeFromChat(item)
                            close()
                        }
                    }, enabled = transfer == null, modifier = Modifier.testTag("sticker-detail-remove")) {
                        if (removeFromChat == null) {
                            Icon(Icons.Outlined.DeleteOutline, stringResource(R.string.sticker_remove), tint = colors.error)
                        } else {
                            Icon(Icons.Outlined.RemoveCircleOutline, stringResource(R.string.sticker_peek_unstage), tint = colors.error)
                        }
                    }
                }
            } else if (transfer != null) TransferProgress(vm, transfer)
            else {
                if (vm.failed > 0) Text(stringResource(R.string.sticker_failed), color = colors.error, fontSize = 13.sp)
                Button(onClick = { vm.download(setOf(item.key)) }, enabled = remote != null && !vm.loadingLibrary,
                    modifier = Modifier.fillMaxWidth().testTag("sticker-download")) {
                    Text(stringResource(R.string.sticker_download))
                }
            }
            StickerNotice(vm)
        }
    }
    if (confirm) ConfirmRemove(stringResource(R.string.sticker_remove_hint), onRemove = {
        vm.remove(listOf(item))
        close()
    }, close = { confirm = false })
}

@androidx.annotation.RequiresApi(28)
@Composable
private fun GifPreview(file: File) {
    val drawable by produceState<AnimatedImageDrawable?>(null, file) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                ImageDecoder.decodeDrawable(ImageDecoder.createSource(file)) { decoder, info, _ ->
                    val scale = minOf(1f, 512f / maxOf(info.size.width, info.size.height))
                    decoder.setTargetSize((info.size.width * scale).toInt().coerceAtLeast(1),
                        (info.size.height * scale).toInt().coerceAtLeast(1))
                } as? AnimatedImageDrawable
            }.getOrNull()
        }
    }
    drawable?.let { gif ->
        AndroidView(factory = { ImageView(it).apply { setImageDrawable(gif); gif.start() } },
            modifier = Modifier.fillMaxSize(), onRelease = { gif.stop() })
    }
}
