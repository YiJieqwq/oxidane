package io.hydrion.hub.ui.stickers

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.hydrion.hub.R
import io.hydrion.hub.stickers.*

@Composable
internal fun StickerSheet(
    title: String, close: () -> Unit,
    actions: @Composable () -> Unit = {},
    content: @Composable ColumnScope.() -> Unit,
) {
    val limit = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.height.toDp() * .86f }
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.padding(10.dp).widthIn(max = 540.dp).fillMaxWidth()
            .heightIn(max = limit),
            shape = RoundedCornerShape(26.dp), color = MaterialTheme.colorScheme.surface) {
            Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp)) {
                Row(Modifier.fillMaxWidth().height(54.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(title, Modifier.weight(1f), fontWeight = FontWeight.SemiBold, fontSize = 18.sp,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    actions()
                    IconButton(onClick = close, modifier = Modifier.size(36.dp).testTag("sticker-sheet-close")) {
                        Icon(Icons.Outlined.Close, stringResource(R.string.sticker_close), Modifier.size(21.dp))
                    }
                }
                content()
            }
        }
    }
}

@Composable
internal fun StickerSettings(vm: StickerViewModel, add: () -> Unit, onImport: () -> Unit, close: () -> Unit) {
    var choice by remember { mutableIntStateOf(when (vm.provider) {
        "" -> 0
        DEFAULT_STICKER_PROVIDER -> 1
        else -> 2
    }) }
    var address by remember { mutableStateOf(if (choice == 2) vm.provider else "") }
    fun selectedOrigin() = when (choice) {
        0 -> ""
        1 -> DEFAULT_STICKER_PROVIDER
        else -> stickerOrigin(address)
    }
    val origin = selectedOrigin()
    StickerSheet(stringResource(R.string.sticker_options), close) {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.sticker_add)) },
                leadingIcon = { Icon(Icons.Outlined.Add, null) },
                enabled = !vm.adding, onClick = add,
                contentPadding = PaddingValues(0.dp), modifier = Modifier.fillMaxWidth().testTag("sticker-add"),
            )
            // Changing provider takes effect only after Done. Never look up a pack
            // via the old provider while the dialog shows a different one.
            if (choice != 0) DropdownMenuItem(
                text = { Text(stringResource(R.string.sticker_import)) },
                leadingIcon = { Icon(Icons.Outlined.AddLink, null) },
                enabled = origin == vm.provider,
                onClick = { if (selectedOrigin() == vm.provider) onImport() },
                contentPadding = PaddingValues(0.dp), modifier = Modifier.fillMaxWidth().testTag("sticker-import"),
            )
            HorizontalDivider(Modifier.padding(bottom = 12.dp), color = MaterialTheme.colorScheme.onSurface.copy(.1f))
            Text(stringResource(R.string.sticker_provider), color = MaterialTheme.colorScheme.primary,
                fontSize = 14.sp, fontWeight = FontWeight.Medium)
            listOf(stringResource(R.string.sticker_provider_off), DEFAULT_STICKER_PROVIDER.removePrefix("https://"),
                stringResource(R.string.sticker_provider_custom)).forEachIndexed { index, label ->
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("sticker-origin-$index")
                    .selectable(index == choice, role = Role.RadioButton) { choice = index },
                    verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(index == choice, onClick = null)
                    Text(label, Modifier.padding(start = 12.dp))
                }
            }
            if (choice == 2) OutlinedTextField(address, { address = it.take(256) }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                label = { Text(stringResource(R.string.sticker_provider_hint)) },
                isError = origin == null && address.isNotEmpty(),
                supportingText = if (origin == null && address.isNotEmpty()) ({
                    Text(stringResource(R.string.sticker_provider_invalid))
                }) else null,
                modifier = Modifier.fillMaxWidth().testTag("sticker-provider-input"))
            Text(stringResource(R.string.sticker_provider_help), Modifier.padding(vertical = 14.dp),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Button(onClick = { origin?.let(vm::chooseProvider); close() }, enabled = origin != null,
                modifier = Modifier.fillMaxWidth().testTag("sticker-apply")) {
                Text(stringResource(R.string.sticker_apply))
            }
        }
    }
}

@Composable
internal fun TelegramImport(vm: StickerViewModel, inspect: (Sticker) -> Unit, export: (List<Sticker>) -> Unit, close: () -> Unit) {
    var input by remember { mutableStateOf(vm.pack?.name.orEmpty()) }
    val pack = vm.pack
    val busy = vm.transfer != null
    val colors = MaterialTheme.colorScheme
    val ready = !busy && !vm.loading && input.isNotBlank()
    val matches = pack != null && telegramSetName(input).equals(pack.name, ignoreCase = true)
    StickerSheet(stringResource(R.string.sticker_import), close) {
        val focus = LocalFocusManager.current
        fun lookup() {
            if (!ready) return
            focus.clearFocus()
            val name = telegramSetName(input)
            if (name != null) input = name
            vm.lookup(input)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(input, { input = it.take(1024) },
                Modifier.weight(1f).testTag("sticker-link"),
                placeholder = { Text(stringResource(R.string.sticker_pack_hint), maxLines = 1, fontSize = 13.sp) },
                singleLine = true, enabled = !busy && !vm.loading, shape = RoundedCornerShape(17.dp),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { lookup() }))
            Spacer(Modifier.width(6.dp))
            FilledIconButton(onClick = ::lookup, enabled = ready, modifier = Modifier.testTag("sticker-fetch")) {
                Icon(Icons.Outlined.Search, stringResource(R.string.sticker_lookup))
            }
        }
        if (vm.loading) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 16.dp))
        val error = vm.lookupError
        if (error != null) Text(stringResource(error), Modifier.padding(top = 8.dp), color = colors.error,
            style = MaterialTheme.typography.bodySmall)
        if (!matches) {
            Text(vm.provider, Modifier.padding(top = 12.dp), style = MaterialTheme.typography.labelMedium, color = colors.primary)
            Text(stringResource(R.string.sticker_provider_help), Modifier.padding(top = 6.dp),
                style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        } else key(pack) {
            PackItems(vm, pack, inspect, export)
        }
        StickerNotice(vm)
    }
}

@Composable
private fun ColumnScope.PackItems(
    vm: StickerViewModel, pack: TelegramSet, inspect: (Sticker) -> Unit, export: (List<Sticker>) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val items = pack.items.map { it.item }
    val remaining = items.filter { it.key !in vm.saved }
    var select by remember { mutableStateOf(false) }
    var chosen by remember { mutableStateOf(emptySet<String>()) }
    val pending = remaining.filter { !select || it.key in chosen }
    val progress = vm.transfer
    Row(Modifier.padding(top = 10.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(pack.title, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val counts = remember(pack) { items.groupingBy { it.format }.eachCount() }
            val summary = listOfNotNull(
                stringResource(R.string.sticker_count, items.size),
                counts[StickerFormat.WebP]?.let { stringResource(R.string.sticker_static_count, it) },
                counts[StickerFormat.Video]?.let { stringResource(R.string.sticker_video_count, it) },
                counts[StickerFormat.Animated]?.let { stringResource(R.string.sticker_animated_count, it) },
            )
            Text(summary.joinToString("  ·  "), fontSize = 12.sp, lineHeight = 16.sp, color = colors.onSurfaceVariant)
        }
        if (remaining.isNotEmpty() && progress == null) IconButton(onClick = {
            select = !select
            chosen = emptySet()
        }, modifier = Modifier.testTag("sticker-multi")) {
            Icon(if (select) Icons.Outlined.Close else Icons.Outlined.Checklist,
                stringResource(if (select) R.string.sticker_cancel else R.string.sticker_select))
        }
    }
    LazyVerticalGrid(GridCells.Adaptive(70.dp), Modifier.weight(1f, fill = false).testTag("pack-preview-grid"),
        horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        items(items.size, key = { items[it].key }) { index ->
            val item = items[index]
            val downloaded = item.key in vm.saved
            val checked = item.key in chosen
            fun toggle() {
                if (!downloaded && vm.transfer == null) {
                    select = true
                    chosen = if (checked) chosen - item.key else chosen + item.key
                }
            }
            Box(Modifier.clip(RoundedCornerShape(14.dp)).background(if (checked) colors.primary.copy(.18f) else Color.Transparent)
                .semantics { selected = checked }.testTag("sticker-preview-$index")
                .combinedClickable(onClick = { if (select) toggle() else inspect(item) }, onLongClick = ::toggle)) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    StickerPicture(vm, item, Modifier.fillMaxWidth().aspectRatio(1f).padding(3.dp),
                        remote = pack.items[index], label = stringResource(R.string.sticker_preview, item.number, item.emoji))
                    Text("${item.number}  ${item.emoji}", fontSize = 12.sp, lineHeight = 16.sp, color = colors.onSurfaceVariant)
                }
                if (item.format.hasPlaybackPreview) Icon(Icons.Outlined.PlayCircle, null,
                    Modifier.align(Alignment.TopStart).size(17.dp).background(Color.Black.copy(.52f), CircleShape),
                    tint = Color.White)
                if (downloaded || select) {
                    Icon(if (downloaded || checked) Icons.Outlined.CheckCircle else Icons.Outlined.RadioButtonUnchecked,
                        if (downloaded) stringResource(R.string.sticker_downloaded) else null, Modifier.align(Alignment.TopEnd)
                            .size(19.dp).background(colors.surface, CircleShape), tint = colors.primary)
                }
            }
        }
    }
    if (progress != null) TransferProgress(vm, progress)
    else {
        if (vm.failed != 0 && remaining.isNotEmpty()) Text(pluralStringResource(R.plurals.sticker_interrupted, vm.failed, vm.failed),
            Modifier.padding(top = 8.dp), fontSize = 12.sp, color = colors.error)
        val label = when {
            remaining.isEmpty() -> stringResource(R.string.sticker_zip)
            select -> stringResource(R.string.sticker_download_selected, pending.size)
            items.size == pending.size -> stringResource(R.string.sticker_download_all, items.size)
            else -> stringResource(R.string.sticker_download_remaining, pending.size)
        }
        Button(onClick = {
            if (remaining.isEmpty()) export(items)
            else {
                vm.download(pending.map { it.key }.toSet())
                select = false
                chosen = emptySet()
            }
        }, Modifier.fillMaxWidth().padding(top = 8.dp).testTag("sticker-batch"),
            enabled = !vm.loadingLibrary && (pending.isNotEmpty() || remaining.isEmpty())) {
            Icon(if (remaining.isEmpty()) Icons.Outlined.FolderZip else Icons.Outlined.Download, null, Modifier.size(19.dp))
            Text(label, Modifier.padding(start = 8.dp))
        }
    }
}

@Composable
internal fun TransferProgress(vm: StickerViewModel, progress: Transfer) {
    Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.sticker_progress, progress.done, progress.total), fontSize = 13.sp)
            LinearProgressIndicator(progress = { progress.done.toFloat() / progress.total }, Modifier.fillMaxWidth())
        }
        IconButton(onClick = vm::cancelTransfer) { Icon(Icons.Outlined.Close, stringResource(R.string.sticker_stop)) }
    }
}
