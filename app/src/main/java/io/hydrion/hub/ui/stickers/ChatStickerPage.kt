package io.hydrion.hub.ui.stickers

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Collections
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Deselect
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.RemoveCircleOutline
import androidx.compose.material.icons.outlined.SelectAll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.hydrion.hub.R
import io.hydrion.hub.model.MessageSticker
import kotlinx.coroutines.CancellationException
import io.hydrion.hub.stickers.*
import kotlinx.coroutines.launch

private class StagedPack(
    val id: String,
    val title: String,
    val cover: Sticker,
    val cells: List<IndexedValue<ChatSticker>>,
) {
    val ids = cells.map { it.value.selectionKey }
}

@Composable
internal fun ChatStickerPage(
    vm: StickerViewModel,
    scroll: PanelScroll,
    drag: StickerDrag,
    thread: String,
    shelf: StagingShelf,
    selection: () -> List<String>?,
    loading: Boolean,
    listColors: StickerListColors,
    batchFeedback: String?,
    exportAtlas: (String) -> Unit,
    isCurrent: () -> Boolean,
    insert: (MessageSticker) -> Unit,
    choose: (List<String>?) -> Unit,
    inspect: (Sticker) -> Unit,
    remove: UnstageSelection,
    browse: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val entries = shelf.entries
    var preview by rememberSaveable(thread) { mutableStateOf(false) }
    var opened by remember(thread) { mutableStateOf<String?>(null) }
    var busy by remember(thread) { mutableStateOf(false) }
    val selected = selection()
    val selecting = selected != null && entries.isNotEmpty()
    val visibleIds = if (selecting && isCurrent()) drag.preview ?: selected else selected
    val picked = remember(shelf, visibleIds) { visibleIds.orEmpty().mapNotNull(shelf.bySelection::get) }
    val order = remember(shelf, picked) { picked.mapIndexed { i, entry -> entry.selectionKey to i + 1 }.toMap() }
    // Saved pages and grants are immutable unless the user confirms their removal.
    val pending = remember(shelf, picked) { picked.filter { it.sheet == null } }
    val grid = rememberLazyGridState()
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    val localTitle = stringResource(R.string.sticker_local)
    val packs = remember(shelf, vm.saved, localTitle) {
        // Use numeric slots for display, range gestures and group selection together.
        // Keep the shelf rows intact: manual selection and sealed pages have their own order.
        val groups = entries.withIndex().groupBy { it.value.packId }
            .mapValues { (_, cells) -> cells.sortedBy { it.value.slot } }
        val covers = groups.mapValues { (_, cells) -> vm.saved.getValue(cells.first().value.key) }
        val names = covers.mapValues { (_, cover) -> if (cover.pack == LOCAL_STICKER_PACK) localTitle else cover.title }
        val counts = names.values.groupingBy { it }.eachCount()
        groups.map { (id, cells) ->
            val name = names.getValue(id)
            val title = if (counts.getValue(name) == 1) name else "$name · ${cells.first().value.code.substringBefore('-')}"
            StagedPack(id, title, covers.getValue(id), cells)
        }
    }
    val all = remember(packs) { packs.flatMap { it.ids } }
    val starts = remember(packs) { packs.runningFold(1) { i, pack -> i + 1 + pack.cells.size } }
    val tiles = remember(packs) {
        buildList<String?> {
            add(null) // The hint and the pack titles occupy full-width grid rows.
            for (pack in packs) { add(null); addAll(pack.ids) }
        }
    }
    LaunchedEffect(batchFeedback) {
        if (batchFeedback != null) grid.requestScrollToItem(0)
    }
    fun select(ids: List<String>) {
        if (!isCurrent() || busy) return
        choose(ids)
        haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
    }
    fun toggleGroup(ids: List<String>) {
        if (drag.held) return
        val before = selection() ?: return
        val keys = before.toMutableSet()
        if (keys.containsAll(ids)) keys.removeAll(ids.toSet()) else keys.addAll(ids)
        select(keys.toList())
    }
    fun cancel() {
        if (busy) return
        drag.cancel()
        choose(null)
        scroll.reveal()
    }
    fun open(entry: ChatSticker) {
        if (!isCurrent() || busy) return
        val ids = selection()
        when {
            ids != null -> select(if (entry.selectionKey in ids) ids - entry.selectionKey else ids + entry.selectionKey)
            entry.enabled -> scope.launch {
                try {
                    val sticker = vm.prepareSticker(thread, entry)
                    if (isCurrent() && selection() == null) insert(sticker)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    if (isCurrent()) vm.alert(R.string.sticker_unavailable)
                }
            }
            entry.sheet != null -> opened = entry.sheet
            else -> select(listOf(entry.selectionKey))
        }
    }
    BackHandler(enabled = selecting && isCurrent() && !preview) { cancel() }
    val caption = listColors.caption
    val browsing = stringResource(if (entries.any { it.enabled }) R.string.sticker_atlas_here
        else R.string.sticker_staging_hint)
    val instructions = stringResource(R.string.sticker_drag_hint)
    val existing = if (entries.any { it.sheet != null }) stringResource(R.string.sticker_staging_existing) else ""
    val longestMixed = if (existing.isNotEmpty()) pluralStringResource(R.plurals.sticker_staging_mixed,
        entries.size, entries.size) else ""
    val hint = when {
        batchFeedback != null -> batchFeedback
        !selecting -> browsing
        picked.size == pending.size -> instructions
        pending.isEmpty() -> existing
        else -> pluralStringResource(R.plurals.sticker_staging_mixed, pending.size, pending.size)
    }
    // Keep both the pointer target and the grid origin stable when a hint wraps
    // or the confirmation from the previous batch expires under a held finger.
    val displayedHint = if (drag.held) remember { hint } else hint
    BoxWithConstraints(Modifier.fillMaxSize().testTag("sticker-chat")) {
        val columns = stickerColumns(maxWidth)
        var target by remember(thread) { mutableStateOf<String?>(null) }
        val requested = packs.indexOfFirst { it.id == target }
        val current by remember(grid, starts, requested) {
            derivedStateOf {
                if (requested >= 0) requested
                else starts.indexOfLast { it <= grid.firstVisibleItemIndex }.coerceAtLeast(0)
            }
        }
        val navigate = rememberStickerShelfNavigator(grid, starts, columns, rowHeight = 88.dp)
        LaunchedEffect(target, navigate) {
            val pack = target ?: return@LaunchedEffect
            try {
                if (requested >= 0) navigate(requested)
            } finally {
                if (target == pack) target = null
            }
        }
        Column(Modifier.fillMaxSize()) {
            if (packs.isNotEmpty()) {
                PanelCategories(packs.size, current, "sticker-chat-pack", keepNeighbor = true, select = { index ->
                    scroll.reveal()
                    target = packs[index].id
                }, actions = {
                    StagingActions(entries.size, selecting, picked.size, enabled = !busy && !loading,
                        canEnable = pending.isNotEmpty(), listColors = listColors,
                        start = { if (isCurrent()) choose(emptyList()) }, cancel = ::cancel,
                        selectAll = { toggleGroup(all) },
                        unstage = {
                            if (!busy && !drag.held && picked.isNotEmpty() && isCurrent()) {
                                busy = true
                                remove(picked) { success ->
                                    busy = false
                                    if (success) {
                                        choose(null)
                                        scroll.reveal()
                                    }
                                }
                            }
                        },
                        enable = { if (!drag.held && isCurrent()) preview = true })
                }) { pos, tint ->
                    val group = packs[pos]
                    if (group.cover.pack == LOCAL_STICKER_PACK) {
                        Icon(Icons.Outlined.PhotoLibrary, group.title, Modifier.size(21.dp), tint = tint)
                    } else StickerPicture(vm, group.cover, Modifier.size(27.dp), label = group.title)
                }
            } else {
                Row(Modifier.fillMaxWidth().height(36.dp).padding(horizontal = 14.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.sticker_chat_title), Modifier.weight(1f), color = colors.onSurface,
                        fontWeight = FontWeight.Medium, fontSize = 15.sp, lineHeight = 20.sp)
                    if (!loading) StagingTotal(0, caption)
                }
            }
            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            else if (entries.isEmpty()) {
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                    .padding(start = 22.dp, end = 22.dp, bottom = 54.dp + panelNavigationInset),
                    verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(Icons.Outlined.Collections, null, Modifier.size(32.dp), tint = colors.onSurfaceVariant)
                    Text(stringResource(R.string.sticker_chat_empty), Modifier.padding(vertical = 8.dp),
                        textAlign = TextAlign.Center, color = caption, style = MaterialTheme.typography.bodyMedium)
                    FilledTonalButton(browse, Modifier.testTag("sticker-chat-browse")) {
                        Text(stringResource(R.string.sticker_browse))
                    }
                }
            } else BoxWithConstraints(Modifier.fillMaxSize()) {
                val sliding = if (selecting && !busy) Modifier.dragStickerSelection(drag, grid, tiles,
                    selection = { selection().orEmpty() },
                    current = { selection() != null && !busy && isCurrent() }, commit = { choose(it) }) else Modifier
                val lastRows = (packs.last().cells.size + columns - 1) / columns
                val tail = maxOf(54.dp + panelNavigationInset, maxHeight - 27.dp - 88.dp * lastRows)
                LazyVerticalGrid(GridCells.Fixed(columns), state = grid, contentPadding = PaddingValues(bottom = tail),
                    modifier = Modifier.fillMaxSize().then(sliding)
                        .nestedScroll(scroll.gridConnection(StickerTab.Chat, grid)).testTag("sticker-chat-grid")) {
                    item(key = "hint", span = { GridItemSpan(maxLineSpan) }) {
                        BoxWithConstraints(Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, bottom = 6.dp)) {
                            val style = LocalTextStyle.current.copy(fontSize = 12.sp, lineHeight = 17.sp)
                            val minimum = labelHeight(style, browsing, instructions, existing, longestMixed)
                            Text(displayedHint, Modifier.heightIn(min = minimum).testTag("sticker-chat-hint"),
                                style = style, color = caption)
                        }
                    }
                    packs.forEachIndexed { pos, pack ->
                        item(key = "pack-${pack.id}", span = { GridItemSpan(maxLineSpan) }, contentType = "heading") {
                            StagingHeading(pack, pos, listColors, selecting, !busy, order) { toggleGroup(pack.ids) }
                        }
                        items(pack.cells.size, key = { pack.cells[it].value.id }) { i ->
                            val (index, entry) = pack.cells[i]
                            val item = vm.saved[entry.key] ?: return@items
                            val rank = order[entry.selectionKey] ?: 0
                            val codeColor = if (rank == 0) caption else listColors.selectedCode
                            Candidate(vm, item, entry, index, rank, codeColor, selecting, !busy, inspect,
                                manage = { if (isCurrent()) opened = entry.sheet },
                                toggle = { open(entry) })
                        }
                    }
                }
            }
        }
    }
    if (preview && pending.isNotEmpty()) {
        AtlasPreview(vm, thread, pending, null, isCurrent, export = exportAtlas, done = {
            choose(null)
            grid.requestScrollToItem(0)
            scroll.reveal()
        }, close = { preview = false })
    }
    opened?.let { id ->
        AtlasPreview(vm, thread, emptyList(), id, isCurrent, export = exportAtlas, done = scroll::reveal,
            active = entries.any { it.sheet == id && it.enabled }, close = { opened = null })
    }
}

@Composable
private fun StagingTotal(total: Int, caption: Color) {
    val label = stringResource(R.string.sticker_staging_count, total)
    Text(total.toString(), Modifier.padding(horizontal = 5.dp).testTag("sticker-chat-total")
        .semantics { stateDescription = label }, fontSize = 13.sp, lineHeight = 18.sp, color = caption)
}

@Composable
private fun StagingActions(
    total: Int, selecting: Boolean, count: Int, enabled: Boolean, canEnable: Boolean, listColors: StickerListColors,
    start: () -> Unit, cancel: () -> Unit, selectAll: () -> Unit, unstage: () -> Unit, enable: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    if (!selecting) {
        StagingTotal(total, listColors.caption)
        MultiSelectButton("sticker-chat-multi", listColors, enabled, start)
        return
    }
    val ink = IconButtonDefaults.iconButtonColors(contentColor = colors.onSurface,
        disabledContentColor = colors.onSurface.copy(.38f))
    IconButton(cancel, enabled = enabled, colors = ink, modifier = Modifier.size(36.dp).testTag("sticker-chat-cancel")) {
        Icon(Icons.Outlined.Close, stringResource(R.string.sticker_cancel), Modifier.size(21.dp))
    }
    val all = count == total
    IconButton(selectAll, enabled = enabled, modifier = Modifier.size(36.dp).testTag("sticker-chat-all")) {
        Icon(if (all) Icons.Outlined.Deselect else Icons.Outlined.SelectAll,
            stringResource(if (all) R.string.sticker_deselect_all else R.string.sticker_select_all),
            Modifier.size(20.dp), tint = if (all) colors.primary else colors.onSurface)
    }
    val label = stringResource(R.string.sticker_staging_selected, count, total)
    Text("$count/$total", Modifier.widthIn(max = 77.dp).testTag("sticker-selection-count")
        .semantics { liveRegion = LiveRegionMode.Polite; stateDescription = label },
        autoSize = TextAutoSize.StepBased(9.sp, 12.sp, .5.sp), lineHeight = 16.sp, maxLines = 1,
        color = if (all) listColors.action else listColors.caption)
    IconButton(unstage, enabled = enabled && count > 0, colors = ink, modifier = Modifier.size(36.dp).testTag("sticker-unqueue")) {
        Icon(Icons.Outlined.RemoveCircleOutline, stringResource(R.string.sticker_unqueue), Modifier.size(20.dp))
    }
    FilledTonalButton(enable, enabled = enabled && canEnable, shape = BatchPill,
        modifier = Modifier.height(36.dp).widthIn(max = 98.dp).testTag("sticker-preview-atlas"),
        contentPadding = PaddingValues(horizontal = 12.dp)) {
        Text(stringResource(R.string.sticker_atlas_preview), fontSize = 13.sp, lineHeight = 17.sp, maxLines = 1)
    }
}

@Composable
private fun StagingHeading(
    pack: StagedPack, pos: Int, listColors: StickerListColors, selecting: Boolean, enabled: Boolean,
    order: Map<String, Int>, toggle: () -> Unit,
) {
    Row(Modifier.padding(start = 14.dp, end = 10.dp).heightIn(min = 27.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(pack.title, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
            color = listColors.caption, fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium)
        Text(pack.ids.size.toString(), fontSize = 12.sp, color = listColors.caption)
        if (selecting) {
            val all = pack.ids.all(order::containsKey)
            TextButton(toggle, enabled = enabled, colors = ButtonDefaults.textButtonColors(contentColor = listColors.action),
                modifier = Modifier.height(27.dp).testTag("sticker-chat-group-$pos"),
                contentPadding = PaddingValues(horizontal = 6.dp)) {
                Text(stringResource(if (all) R.string.sticker_deselect_pack else R.string.sticker_select_pack),
                    fontSize = 12.sp, lineHeight = 16.sp, maxLines = 1)
            }
        }
    }
}

@Composable
private fun Candidate(
    vm: StickerViewModel, item: Sticker, entry: ChatSticker, index: Int, order: Int,
    codeColor: Color, selecting: Boolean, enabled: Boolean, inspect: (Sticker) -> Unit,
    manage: () -> Unit, toggle: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(15.dp)
    val marked = order != 0
    val label = when {
        entry.enabled -> stringResource(R.string.sticker_insert)
        entry.sheet != null -> stringResource(R.string.sticker_atlas_view)
        else -> stringResource(R.string.sticker_library_batch_select)
    }
    val highlight = if (marked) Modifier.background(colors.primary.copy(.12f), shape)
        .border(1.dp, colors.primary.copy(.5f), shape) else Modifier
    val input = if (selecting) {
        Modifier.semantics { selected = marked }
            .toggleable(marked, enabled = enabled, role = Role.Checkbox) { toggle() }
    } else {
        Modifier.semantics { role = Role.Button; stateDescription = label }
            .stickerPreviewKey(item, onClick = toggle, inspect = { inspect(item) })
    }
    Box(Modifier.heightIn(min = 88.dp).padding(3.dp).clip(shape).then(highlight)
        .testTag("sticker-candidate-$index").then(input), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            StickerPicture(vm, item, Modifier.size(55.dp), label = item.emoji.ifBlank { entry.code },
                muted = if (selecting) !marked else !entry.enabled)
            Text(entry.code, fontSize = 11.sp, lineHeight = 14.sp, maxLines = 1, color = codeColor)
        }
        if (selecting) {
            val badge = if (marked) Modifier.background(colors.primary, CircleShape)
                else Modifier.background(colors.surface, CircleShape)
                    .border(1.dp, colors.onSurfaceVariant.copy(.6f), CircleShape)
            Box(Modifier.align(Alignment.TopEnd).padding(4.dp).sizeIn(minWidth = 18.dp, minHeight = 18.dp)
                .then(badge), contentAlignment = Alignment.Center) {
                if (marked) Text(order.toString(), Modifier.padding(horizontal = 3.dp),
                    maxLines = 1, color = colors.onPrimary, fontWeight = FontWeight.Bold,
                    fontSize = 10.sp, lineHeight = 12.sp)
            }
        } else if (entry.enabled) {
            IconButton(manage, Modifier.align(Alignment.TopEnd).size(32.dp).testTag("sticker-manage-$index")) {
                Icon(Icons.Outlined.Collections, stringResource(R.string.sticker_manage_page),
                    Modifier.size(20.dp).background(colors.primary, CircleShape).padding(3.dp), tint = colors.onPrimary)
            }
        } else if (entry.sheet != null) {
            Icon(Icons.Outlined.Collections, null,
                Modifier.align(Alignment.TopEnd).padding(4.dp).size(18.dp)
                    .background(colors.surface, CircleShape).padding(1.dp).testTag("sticker-local-$index"),
                tint = colors.primary)
        }
    }
}
