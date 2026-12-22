package io.hydrion.hub.ui.stickers

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.hydrion.hub.R
import io.hydrion.hub.stickers.*
import kotlinx.coroutines.isActive

private const val RECENT = "recent"
private const val FAVORITES = "favorites"

// Keep the same column centres when paging between the library and the chat.
internal fun stickerColumns(width: Dp) = (width / 72.dp).toInt().coerceAtLeast(1)

private data class Shelf(val id: String, val items: List<Sticker>) {
    @Composable fun title() = when (id) {
        RECENT -> stringResource(R.string.sticker_recent)
        FAVORITES -> stringResource(R.string.sticker_library_favorites)
        LOCAL_STICKER_PACK -> stringResource(R.string.sticker_local)
        else -> items.first().title
    }
}

// Match the selected pack's 30 dp disc inside the same 36 dp touch row.
internal object BatchPill : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline = with(density) {
        val x = minOf(2.dp.toPx(), size.width / 2)
        val y = minOf(3.dp.toPx(), size.height / 2)
        Outline.Rounded(RoundRect(x, y, size.width - x, size.height - y, CornerRadius(size.height / 2 - y)))
    }
}

@Composable
internal fun MultiSelectButton(tag: String, listColors: StickerListColors, enabled: Boolean, onClick: () -> Unit) {
    TextButton(onClick = onClick, enabled = enabled, colors = ButtonDefaults.textButtonColors(contentColor = listColors.action),
        modifier = Modifier.height(36.dp).widthIn(max = 156.dp).testTag(tag),
        contentPadding = PaddingValues(horizontal = 8.dp)) {
        Icon(Icons.Outlined.Checklist, null, Modifier.size(17.dp))
        Spacer(Modifier.width(4.dp))
        Text(stringResource(R.string.sticker_library_batch_select),
            fontSize = 13.sp, lineHeight = 17.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

internal data class LibraryBatch(
    val active: Boolean = false, val keys: List<String> = emptyList(), val removing: Boolean = false,
)

@Composable
internal fun rememberLibraryBatch(thread: String): MutableState<LibraryBatch> {
    val batchSaver = remember(thread) {
        listSaver<LibraryBatch, String>(
            save = { if (it.active) listOf(thread, it.removing.toString()) + it.keys else emptyList() },
            restore = { saved -> saved.takeIf { it.firstOrNull() == thread }?.let { values ->
                values.getOrNull(1)?.toBooleanStrictOrNull()?.let { LibraryBatch(true, values.drop(2), it) }
            } },
        )
    }
    return rememberSaveable(thread, stateSaver = batchSaver) { mutableStateOf(LibraryBatch()) }
}

@Composable
internal fun StickerGridPage(
    vm: StickerViewModel,
    scroll: PanelScroll,
    drag: StickerDrag,
    batchState: MutableState<LibraryBatch>,
    requestedPack: String?,
    request: (String?) -> Unit,
    add: () -> Unit,
    onImport: () -> Unit,
    inspect: (Sticker) -> Unit,
    staged: StagingShelf,
    ready: Boolean,
    feedback: Boolean?,
    listColors: StickerListColors,
    remove: UnstageSelection,
    queue: (Sticker) -> Unit,
    export: (List<Sticker>) -> Unit,
    thread: String,
    isCurrent: () -> Boolean,
    openChat: (List<String>) -> Unit,
) = BoxWithConstraints(Modifier.fillMaxSize()) {
    val columns = stickerColumns(maxWidth)
    val colors = MaterialTheme.colorScheme
    val haptics = LocalHapticFeedback.current
    // Save a pending addition by asset. A removal must stay bound to the original shelf row
    // even if the same sticker is staged again while this panel is being restored.
    val queued = staged.bySelection.keys
    fun selectionKey(item: Sticker) = staged.byKey[item.key]?.selectionKey ?: item.key
    fun eligibleKey(key: String, removing: Boolean?) =
        if (key in queued) removing != false else removing != true && key in vm.saved && key !in staged.byKey
    var batch by batchState
    var busy by remember(thread) { mutableStateOf(false) }
    val page = key(thread) { rememberCoroutineScope() }
    // Freeze the operation on the first pick. A refresh must not turn an add into a removal.
    val mode = batch.removing.takeIf { batch.keys.isNotEmpty() }
    val range = if (batch.active && isCurrent()) drag.preview else null
    val picked = remember(range, batch, vm.saved, queued) {
        (range ?: batch.keys).filterTo(linkedSetOf()) { eligibleKey(it, mode) }
    }
    val removing = picked.firstOrNull()?.let(queued::contains)
    LaunchedEffect(vm.saved, queued, vm.loadingLibrary, ready) {
        if (ready && !vm.loadingLibrary && batch.active) {
            batch = batch.copy(keys = batch.keys.filter { eligibleKey(it, batch.removing) })
        }
    }
    fun select(key: String) {
        val keys = batch.keys
        if (keys.isNotEmpty() && (key in queued) != batch.removing) return
        batch = LibraryBatch(true, if (key in keys) keys - key else keys + key, key in queued)
        if (isCurrent()) haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
    }
    fun cancel() {
        if (!busy) {
            drag.cancel()
            batch = LibraryBatch()
        }
    }
    fun submit() {
        fun current() = page.isActive && isCurrent()
        if (!ready || busy || drag.held || !batch.active || batch.keys.isEmpty() || !current()) return
        if (batch.removing) {
            val entries = batch.keys.map { staged.bySelection[it] ?: return }
            busy = true
            remove(entries) { success ->
                busy = false
                if (success) batch = LibraryBatch()
            }
            return
        }
        val items = batch.keys.filterNot(staged.byKey::containsKey).mapNotNull(vm.saved::get)
        if (items.isEmpty()) return
        busy = true
        vm.addCandidates(thread, items, ::current) { added ->
            busy = false
            if (added != null) {
                batch = LibraryBatch()
                if (current()) {
                    if (added.isNotEmpty()) haptics.performHapticFeedback(HapticFeedbackType.Confirm)
                    openChat(added.map { it.selectionKey })
                }
            }
        }
    }
    BackHandler(enabled = batch.active && isCurrent()) { cancel() }
    // Keep the cell under the user's finger stable while queuing several stickers.
    // Refresh the recent shelf on explicit selection or when opening the panel again.
    var recent by rememberSaveable(vm) { mutableStateOf(vm.recentStickers) }
    val (local, packs) = remember(vm.saved) {
        val groups = vm.saved.values.groupBy { it.pack }
        val local = Shelf(LOCAL_STICKER_PACK, groups[LOCAL_STICKER_PACK].orEmpty())
        local to groups.mapNotNull { (id, items) ->
            if (id == LOCAL_STICKER_PACK) null else Shelf(id, items.sortedBy { it.number })
        }
    }
    // Filter before fitting one row. Neither resizing nor starring edits the stored history.
    val shelves = remember(local, packs, recent, vm.favorites, columns) {
        val stars = Shelf(FAVORITES, vm.favorites.mapNotNull(vm.saved::get))
        val latest = recent.asSequence().distinct().filterNot(vm.favorites::contains).mapNotNull(vm.saved::get)
            .take(columns).toList()
        listOf(local, stars, Shelf(RECENT, latest)) + packs
    }
    val starts = remember(shelves) {
        shelves.runningFold(0) { i, shelf -> i + if (shelf.items.isEmpty()) 0 else 1 + shelf.items.size }
    }
    // Keep the image entry first, but open on a populated quick-access row when one exists.
    // Initialize once after the library scan. Later changes must not move a user's viewport.
    val grid = key(vm.loadingLibrary) {
        val quick = shelves.indexOfFirst { (it.id == FAVORITES || it.id == RECENT) && it.items.isNotEmpty() }
        rememberLazyGridState(initialFirstVisibleItemIndex = starts[quick.coerceAtLeast(0)])
    }
    val requested = shelves.indexOfFirst { it.id == requestedPack }.takeIf { it >= 0 }
        ?: shelves.indexOfFirst { it.items.isNotEmpty() }.coerceAtLeast(0)
    val target = shelves[requested]
    val current by remember(grid, starts, requestedPack, requested) {
        derivedStateOf {
            if (requestedPack != null || starts.last() == 0) requested
            else starts.indexOfLast { it <= grid.firstVisibleItemIndex }.coerceIn(0, shelves.lastIndex)
        }
    }
    val online = vm.provider.isNotEmpty()
    val latestRequest by rememberUpdatedState(requestedPack)
    val navigate = rememberStickerShelfNavigator(grid, starts, columns)
    // Highlight the requested pack during the jump, then return control to the
    // first visible shelf. A finger can take over a short animation at any time.
    LaunchedEffect(requestedPack, navigate, vm.adding, vm.loadingLibrary) {
        val id = requestedPack ?: return@LaunchedEffect
        if (vm.adding || vm.loadingLibrary) return@LaunchedEffect
        if (target.id != id) {
            request(null)
            return@LaunchedEffect
        }
        if (target.items.isEmpty()) return@LaunchedEffect
        try {
            scroll.reveal()
            navigate(requested)
        } finally {
            if (latestRequest == id) request(null)
        }
    }
    Column(Modifier.fillMaxSize()) {
        PanelCategories(shelves.size, current, "sticker-pack", keepNeighbor = true, select = { index ->
            scroll.reveal()
            if (shelves[index].id == RECENT) recent = vm.recentStickers
            request(shelves[index].id)
        }, actions = {
            if (batch.active) {
                IconButton(onClick = ::cancel, enabled = !busy, modifier = Modifier.size(36.dp).testTag("sticker-batch-cancel")) {
                    Icon(Icons.Outlined.Close, stringResource(R.string.sticker_cancel), Modifier.size(21.dp),
                        tint = colors.onSurface.copy(alpha = if (busy) .38f else 1f))
                }
                FilledTonalButton(onClick = ::submit, enabled = ready && !busy && picked.isNotEmpty(), shape = BatchPill,
                    colors = ButtonDefaults.filledTonalButtonColors(
                        disabledContainerColor = if (removing == null) listColors.hintContainer else Color.Unspecified),
                    modifier = Modifier.height(36.dp).widthIn(max = 156.dp).testTag("sticker-batch-apply"),
                    contentPadding = PaddingValues(horizontal = 10.dp)) {
                    if (removing == null) {
                        Text(stringResource(R.string.sticker_library_batch_start), color = listColors.caption,
                            fontSize = 13.sp, lineHeight = 17.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    } else {
                        Text(stringResource(if (removing) R.string.sticker_unqueue else R.string.sticker_library_batch_add),
                            Modifier.weight(1f, fill = false),
                            autoSize = TextAutoSize.StepBased(10.sp, 13.sp, .5.sp),
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(" · ${picked.size}", fontSize = 13.sp, maxLines = 1)
                    }
                }
            } else if (feedback != null) {
                Text(stringResource(if (feedback) R.string.sticker_staged_feedback else R.string.sticker_unstaged_feedback),
                    Modifier.widthIn(max = 192.dp).padding(horizontal = 8.dp).testTag("sticker-library-feedback")
                        .semantics { liveRegion = LiveRegionMode.Polite },
                    color = colors.onSurface, lineHeight = 16.sp, maxLines = 1,
                    autoSize = TextAutoSize.StepBased(9.sp, 12.sp, .5.sp), overflow = TextOverflow.Ellipsis)
            } else if (vm.saved.isNotEmpty()) {
                MultiSelectButton("sticker-library-multi", listColors, enabled = ready) {
                    if (isCurrent()) batch = LibraryBatch(true)
                }
            }
        }) { pos, tint ->
            val shelf = shelves[pos]
            when (shelf.id) {
                FAVORITES -> Icon(Icons.Outlined.StarBorder, shelf.title(), Modifier.size(23.dp), tint = tint)
                RECENT -> Icon(recentIcon, shelf.title(), Modifier.size(24.dp), tint = tint)
                LOCAL_STICKER_PACK -> Icon(Icons.Outlined.PhotoLibrary, shelf.title(), Modifier.size(21.dp), tint = tint)
                else -> StickerPicture(vm, shelf.items.first(), Modifier.size(27.dp), label = shelf.title())
            }
        }
        vm.transfer?.let { progress ->
            LinearProgressIndicator(progress = { progress.done.toFloat() / progress.total }, Modifier.fillMaxWidth())
        }
        if (vm.loadingLibrary || vm.adding) {
            if (vm.adding) Text(stringResource(R.string.sticker_adding), Modifier.padding(12.dp))
            LinearProgressIndicator(Modifier.fillMaxWidth())
        } else if (target.items.isEmpty()) {
            EmptyShelf(target.id, online, listColors, add, onImport)
        } else BoxWithConstraints(Modifier.fillMaxSize()) {
            val sliding = if (batch.active && !busy) {
                val tiles = remember(shelves, queued, mode) {
                    buildList<String?> {
                        for (shelf in shelves) if (shelf.items.isNotEmpty()) {
                            add(null)
                            for (item in shelf.items) add(selectionKey(item).takeIf { mode == null || (it in queued) == mode })
                        }
                    }
                }
                Modifier.dragStickerSelection(drag, grid, tiles,
                    selection = { batch.keys }, current = { ready && batch.active && !busy && isCurrent() },
                    commit = { keys -> batch = LibraryBatch(true, keys, keys.firstOrNull()?.let(queued::contains) == true) },
                    stagedKeys = queued)
            } else Modifier
            val last = shelves.last { it.items.isNotEmpty() }
            // A short final pack must still be able to align its own heading with the top edge.
            val rows = (last.items.size + columns - 1) / columns
            val tail = maxOf(52.dp + panelNavigationInset, maxHeight - 27.dp - 82.dp * rows)
            LazyVerticalGrid(GridCells.Fixed(columns), state = grid,
                modifier = Modifier.fillMaxSize().then(sliding)
                    .nestedScroll(scroll.gridConnection(StickerTab.Stickers, grid)).testTag("sticker-grid"),
                contentPadding = PaddingValues(bottom = tail)) {
                shelves.forEachIndexed { pos, shelf ->
                    if (shelf.items.isEmpty()) return@forEachIndexed
                    item(key = shelf.id, span = { GridItemSpan(maxLineSpan) }, contentType = "heading") {
                        ShelfHeader(shelf, vm, listColors, export, add, onImport)
                    }
                    items(shelf.items.size, key = { "${shelf.id}-${shelf.items[it].key}" }) { index ->
                        val item = shelf.items[index]
                        val tag = if (pos == current) "sticker-saved-$index" else "sticker-saved-$pos-$index"
                        val key = selectionKey(item)
                        val added = key in queued
                        val checked = key in picked
                        val eligible = removing == null || removing == added
                        val hint = stringResource(if (added) R.string.sticker_unqueue else R.string.sticker_queue)
                        val shape = RoundedCornerShape(12.dp)
                        val highlight = if (checked) Modifier.background(colors.primary.copy(.12f))
                            .border(1.dp, colors.primary.copy(.55f), shape) else Modifier
                        val input = if (batch.active) {
                            Modifier.toggleable(checked, enabled = ready && !busy && eligible, role = Role.Checkbox) {
                                if (batch.active && !busy && eligible && isCurrent()) select(key)
                            }
                        } else Modifier.stickerPreviewKey(item, onClick = {
                            if (!batch.active && !busy && isCurrent()) queue(item)
                        }, inspect = { inspect(item) })
                        Box(Modifier.height(82.dp).clip(shape).then(highlight).testTag(tag)
                            .semantics {
                                stateDescription = hint
                                if (batch.active) selected = checked
                            }.then(input),
                            contentAlignment = Alignment.Center) {
                            val muted = if (batch.active) !eligible else added
                            StickerPicture(vm, item, Modifier.size(66.dp), muted = muted,
                                label = stringResource(R.string.sticker_preview, index + 1, item.emoji))
                            if (added && !batch.active) Icon(Icons.Outlined.CheckCircle, null,
                                Modifier.align(Alignment.TopEnd).padding(4.dp).size(17.dp)
                                    .background(colors.surface, CircleShape).testTag("queued-$tag"), tint = colors.primary)
                            else if (batch.active && eligible) Icon(if (checked) Icons.Outlined.CheckCircle else Icons.Outlined.RadioButtonUnchecked,
                                null, Modifier.align(Alignment.TopEnd).padding(4.dp).size(20.dp)
                                    .background(if (checked) colors.primary else colors.surface, CircleShape),
                                tint = if (checked) colors.onPrimary else colors.onSurfaceVariant)
                            if (batch.active && added) Icon(Icons.Outlined.Inventory2,
                                stringResource(R.string.sticker_queued),
                                Modifier.align(Alignment.BottomStart).padding(4.dp).size(16.dp)
                                    .background(colors.surface, CircleShape).testTag("queued-$tag"), tint = colors.primary)
                            else if (item.key in vm.favorites && shelf.id != FAVORITES) Icon(Icons.Outlined.Star,
                                stringResource(R.string.sticker_library_favorites),
                                Modifier.align(Alignment.BottomStart).padding(4.dp).size(16.dp)
                                    .background(colors.surface, CircleShape), tint = colors.primary)
                            if (item.format.hasPlaybackPreview) Icon(Icons.Outlined.PlayCircle, null,
                                Modifier.align(Alignment.BottomEnd).padding(4.dp).size(15.dp)
                                    .background(Color.Black.copy(.5f), CircleShape), tint = Color.White)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ShelfHeader(
    shelf: Shelf, vm: StickerViewModel, listColors: StickerListColors, export: (List<Sticker>) -> Unit,
    add: () -> Unit, onImport: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val items = shelf.items
    var menu by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf(false) }
    Row(Modifier.padding(start = 15.dp, end = 9.dp).heightIn(min = 27.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(shelf.title(), Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
            color = listColors.heading, fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium)
        Text(items.size.toString(), color = listColors.caption, fontSize = 12.sp)
        if (shelf.id != RECENT && shelf.id != FAVORITES) Box {
            IconButton(onClick = { menu = true }, modifier = Modifier.size(width = 36.dp, height = 27.dp)) {
                Icon(Icons.Outlined.MoreHoriz, stringResource(R.string.sticker_manage),
                    Modifier.size(19.dp), tint = colors.onSurfaceVariant)
            }
            DropdownMenu(menu, onDismissRequest = { menu = false }) {
                if (shelf.id == LOCAL_STICKER_PACK) {
                    DropdownMenuItem(text = { Text(stringResource(R.string.sticker_add)) },
                        onClick = { menu = false; add() })
                    if (vm.provider.isNotEmpty()) DropdownMenuItem(text = { Text(stringResource(R.string.sticker_import)) },
                        onClick = { menu = false; onImport() })
                }
                DropdownMenuItem(text = { Text(stringResource(R.string.sticker_zip)) },
                    onClick = { menu = false; export(items) })
                DropdownMenuItem(text = { Text(stringResource(R.string.sticker_remove_pack), color = colors.error) },
                    enabled = vm.transfer == null, onClick = { menu = false; removing = true })
            }
        }
    }
    if (removing) ConfirmRemove(pluralStringResource(R.plurals.sticker_remove_pack_hint, items.size, items.size), onRemove = {
        vm.remove(items)
        removing = false
    }, close = { removing = false })
}

@Composable
private fun EmptyShelf(
    id: String, online: Boolean, listColors: StickerListColors, add: () -> Unit, onImport: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())
        .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 54.dp + panelNavigationInset),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        val hint = when {
            id == FAVORITES -> R.string.sticker_library_empty_favorites
            id == RECENT -> R.string.sticker_empty_recent
            online -> R.string.sticker_empty
            else -> R.string.sticker_empty_local
        }
        Icon(when (id) {
            RECENT -> recentIcon
            FAVORITES -> Icons.Outlined.StarBorder
            else -> Icons.Outlined.AutoAwesomeMosaic
        }, null,
            Modifier.size(34.dp), tint = colors.onSurfaceVariant)
        Text(stringResource(hint), Modifier.padding(vertical = 8.dp), textAlign = TextAlign.Center,
            style = MaterialTheme.typography.bodyMedium, color = listColors.caption)
        if (id != FAVORITES) {
            FilledTonalButton(onClick = add) { Text(stringResource(R.string.sticker_add)) }
            if (online) TextButton(onClick = onImport, colors = ButtonDefaults.textButtonColors(contentColor = listColors.action)) {
                Text(stringResource(R.string.sticker_import))
            }
        }
    }
}

@Composable
internal fun ConfirmRemove(
    message: String, confirmLabel: String = stringResource(R.string.sticker_remove),
    onRemove: () -> Unit, close: () -> Unit,
) {
    AlertDialog(onDismissRequest = close, text = { Text(message) },
        confirmButton = {
            TextButton(onClick = onRemove) {
                Text(confirmLabel, color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = { TextButton(onClick = close) { Text(stringResource(R.string.sticker_cancel)) } })
}
