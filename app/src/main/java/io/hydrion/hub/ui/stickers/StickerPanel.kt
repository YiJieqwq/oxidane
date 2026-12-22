package io.hydrion.hub.ui.stickers

import android.app.Activity
import android.app.Application
import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import io.hydrion.hub.R
import io.hydrion.hub.model.MessageSticker
import io.hydrion.hub.stickers.*
import io.hydrion.hub.ui.chrome.ChatBackdrop
import io.hydrion.hub.ui.chrome.glassOutline
import io.hydrion.hub.ui.chrome.glassTint
import io.hydrion.hub.ui.conversationColors
import io.hydrion.hub.ui.chrome.rememberChatBackdrop
import io.hydrion.hub.ui.composer.BlockPanelTouches
import io.hydrion.hub.ui.composer.ChatFieldMetrics
import io.hydrion.hub.ui.messages.ChatEdgeBrushes
import io.hydrion.hub.ui.messages.EdgeFadeStyle
import io.hydrion.hub.ui.messages.LocalMessageStyle
import io.hydrion.hub.ui.messages.MessageTone
import io.hydrion.hub.ui.messages.chatFadeBands
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Text drawn directly on the panel needs the same contrast as the sticker codes.
 * Keep the accent, tile highlights and dialog palette independent of those labels. */
internal class StickerListColors(scheme: ColorScheme, darkGlass: Boolean) {
    val caption = if (darkGlass) scheme.onSurface.copy(.96f) else scheme.onSurfaceVariant
    val heading = caption
    val action = if (darkGlass) scheme.onSecondaryContainer else scheme.primary
    val selectedCode = if (darkGlass) Color.White else scheme.primary
    // "Hold and drag" is guidance, even though there is no action to submit yet.
    val hintContainer = if (darkGlass) scheme.surfaceContainer.copy(.75f) else scheme.surfaceContainerHigh
}

internal val stickerPanelShape
    @Composable get() = MaterialTheme.shapes.extraLarge.copy(bottomStart = CornerSize(0.dp), bottomEnd = CornerSize(0.dp))

internal val stickerPanelSurface
    @Composable get() = MaterialTheme.colorScheme.surfaceContainerLow

// Fade only the blurred transcript, before the glass tint and keys. Keep the same reach as
// an empty folded chat dock even while the IME moves or the draft grows above the panel.
private fun Modifier.foldedChatFade(background: Color, navigation: WindowInsets) = drawWithCache {
    val nav = navigation.getBottom(this)
    val gap = ChatFieldMetrics.dockGap(ChatFieldMetrics.restingInset(0f), nav.toDp(), chat = true)
    val dock = nav + gap.roundToPx() + ChatFieldMetrics.SingleRowHeight.roundToPx()
    val bands = chatFadeBands(size.height, 0f, dock.toFloat(), null, null, density, EdgeFadeStyle.Chat)
    val brushes = ChatEdgeBrushes(background)
    onDrawWithContent {
        drawContent()
        if (bands.bottomLength > 0f) {
            drawRect(brushes.bottom(bands, size.height), Offset(0f, size.height - bands.bottomLength),
                Size(size.width, bands.bottomLength))
        }
    }
}

/** Keep row ownership and grant evidence from the same successful read. */
internal class StagingShelf(val entries: List<ChatSticker>) {
    val byKey = entries.associateBy { it.key }
    val bySelection = entries.associateBy { it.selectionKey }
}

internal typealias UnstageSelection = (List<ChatSticker>, (Boolean) -> Unit) -> Unit

private class BatchRemoval(
    val entries: List<ChatSticker>, val tab: CoroutineScope, val done: (Boolean) -> Unit,
)

private class StagingNotice(val added: Boolean)

@Composable
internal fun StickerPanel(
    dock: StickerDock,
    backdrop: ChatBackdrop?,
    modifier: Modifier,
    edit: (String) -> Unit,
    thread: String,
    catalog: ChatStickerStore? = null,
    insertSticker: (MessageSticker) -> Unit = {},
    isCurrent: () -> Boolean,
) {
    val app = LocalContext.current.applicationContext as Application
    val vm = viewModel { StickerViewModel(app, TelegramStickers(), catalog ?: ChatStickerStore(app)) }
    val scope = rememberCoroutineScope()
    val style = LocalMessageStyle.current
    val dark = style.tone == MessageTone.Dark
    val glass = backdrop.takeIf { style.blueGlassHeader }
    val darkGlass = dark && glass != null
    val pager = rememberPagerState(initialPage = dock.tab.ordinal) { StickerTab.entries.size }
    val scroll = remember { PanelScroll() }
    val drag = rememberStickerDrag(thread)
    LaunchedEffect(pager.settledPage) { dock.tab = StickerTab.entries[pager.settledPage] }
    LaunchedEffect(pager.isScrollInProgress) { if (pager.isScrollInProgress) scroll.reveal() }
    var settings by remember { mutableStateOf(false) }
    var searching by remember { mutableStateOf(false) }
    var importing by remember { mutableStateOf(false) }
    var detail by remember(thread) { mutableStateOf<Sticker?>(null) }
    var removal by remember(thread) { mutableStateOf<ChatSticker?>(null) }
    var deleteLocal by remember(thread) { mutableStateOf<Sticker?>(null) }
    var requestedPack by rememberSaveable { mutableStateOf<String?>(null) }
    var exportId by rememberSaveable { mutableStateOf<String?>(null) }
    var removalBatch by remember(thread) { mutableStateOf<BatchRemoval?>(null) }
    var shelf by remember(thread) { mutableStateOf<StagingShelf?>(null) }
    // null means browsing. An empty list is a deliberate, still-active selection mode.
    val selectionSaver = remember(thread) {
        listSaver<MutableState<List<String>?>, String>(
            save = { state -> state.value?.let { listOf(thread) + it }.orEmpty() },
            restore = { saved -> mutableStateOf(saved.takeIf { it.firstOrNull() == thread }?.drop(1)) },
        )
    }
    var selected by rememberSaveable(thread, saver = selectionSaver) { mutableStateOf<List<String>?>(null) }
    // The entire selection session owns the gesture, including the time before
    // the first pick and between strokes. Pack tabs and grid scrolling stay live.
    val libraryBatch = rememberLibraryBatch(thread)
    var batchKeys by rememberSaveable(thread, saver = selectionSaver) { mutableStateOf<List<String>?>(null) }
    fun stagingActive() = selected != null || !batchKeys.isNullOrEmpty()
    val selectionPage = when {
        stagingActive() -> StickerTab.Chat
        libraryBatch.value.active -> StickerTab.Stickers
        else -> null
    }
    val multiSelect = selectionPage != null
    LaunchedEffect(thread, selectionPage) {
        if (selectionPage == null) {
            scroll.reveal()
            return@LaunchedEffect
        }
        if (selectionPage == StickerTab.Chat && libraryBatch.value.active) libraryBatch.value = LibraryBatch()
        // A saved pager can point at the source (or halfway across) if the UI is
        // recreated during "Add to staging". Always leave the active Cancel reachable.
        snapshotFlow { pager.isScrollInProgress }.first { !it }
        if (pager.currentPage != selectionPage.ordinal || pager.currentPageOffsetFraction != 0f)
            pager.scrollToPage(selectionPage.ordinal)
    }
    // A second identical change restarts the timeout. Changing pages clears the feedback.
    var singleFeedback by remember(thread, pager.currentPage) { mutableStateOf<StagingNotice?>(null) }
    LaunchedEffect(singleFeedback) {
        if (singleFeedback != null) {
            delay(1250)
            singleFeedback = null
        }
    }
    // Successful multi-select feedback belongs in the staging hint. A floating
    // notice here would hide the selection counter and swallow the next tap.
    var batchFeedback by remember(thread) { mutableStateOf<String?>(null) }
    LaunchedEffect(batchFeedback) {
        if (batchFeedback != null) {
            delay(4000)
            batchFeedback = null
        }
    }
    val revision = vm.shelfRevision
    LaunchedEffect(thread, revision) {
        val updated = try {
            vm.candidates(thread)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            vm.alert(R.string.sticker_failed)
            emptyList()
        }
        // An older read must not consume a selection that belongs to a later add.
        if (revision != vm.shelfRevision) return@LaunchedEffect
        val read = StagingShelf(updated)
        shelf = read
        val keys = batchKeys.orEmpty()
        batchKeys = null
        if (keys.isNotEmpty() && dock.visible && isCurrent()) {
            val added = keys.filter { it in read.bySelection }
            if (added.isNotEmpty()) selected = (selected.orEmpty() + added).distinct()
        }
    }
    val loadedShelf = shelf
    val library = vm.saved
    val candidates = remember(loadedShelf, library) {
        if (loadedShelf != null && loadedShelf.entries.all { it.key in library }) loadedShelf
        else StagingShelf(loadedShelf?.entries.orEmpty().filter { it.key in library })
    }
    val queued = candidates.byKey.keys
    // The initial empty placeholder isn't evidence that a restored choice was removed.
    // Reconcile only against the same completed read that produced these candidates.
    if (loadedShelf != null && !vm.loadingLibrary) {
        LaunchedEffect(loadedShelf, library, revision) {
            if (shelf !== loadedShelf || vm.saved !== library || vm.loadingLibrary ||
                vm.shelfRevision != revision) return@LaunchedEffect
            selected = if (candidates.entries.isEmpty()) null else selected?.filter(candidates.bySelection::containsKey)
        }
    }
    fun current() = dock.visible && isCurrent()
    fun openPack(id: String) {
        if (!current()) return
        requestedPack = id
        scroll.reveal()
        if (pager.currentPage != StickerTab.Stickers.ordinal) {
            scope.launch { pager.animateScrollToPage(StickerTab.Stickers.ordinal) }
        }
    }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) {
            vm.addImages(uris)
            openPack(LOCAL_STICKER_PACK)
        }
    }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val success = result.resultCode == Activity.RESULT_OK
        val uri = result.data?.data?.takeIf { success }
        vm.finishExport(exportId, uri, if (success && uri == null) R.string.sticker_save_failed else null)
        exportId = null
    }
    fun createDocument(id: String, mime: String, filename: String) {
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType(mime).putExtra(Intent.EXTRA_TITLE, filename)
        exportId = id
        try {
            save.launch(intent)
        } catch (_: ActivityNotFoundException) {
            vm.finishExport(id, null, R.string.sticker_export_failed)
            exportId = null
        } catch (_: SecurityException) {
            vm.finishExport(id, null, R.string.sticker_save_failed)
            exportId = null
        }
    }
    fun export(items: List<Sticker>, zip: Boolean) {
        if (items.isEmpty() || exportId != null) return
        val request = StickerExport(items, zip)
        vm.pendingExport = request
        createDocument(request.id, if (zip) "application/zip" else items.single().format.mime,
            if (zip) "stickers.zip" else items.single().filename)
    }
    fun add() {
        try {
            pick.launch(arrayOf("image/png", "image/webp", "image/jpeg", "image/gif"))
        } catch (_: ActivityNotFoundException) {
            vm.alert(R.string.sticker_export_failed)
        }
    }
    val haptics = LocalHapticFeedback.current
    // The view model can finish a write after this tab or conversation has gone away.
    val tab = key(thread, pager.currentPage) { rememberCoroutineScope() }
    fun changed(added: Boolean) {
        if (tab.isActive && current()) {
            haptics.performHapticFeedback(if (added) HapticFeedbackType.ToggleOn else HapticFeedbackType.ToggleOff)
        }
    }
    fun stageChanged(added: Boolean) {
        if (!tab.isActive || !current()) return
        changed(added)
        if (pager.currentPage == StickerTab.Stickers.ordinal) singleFeedback = StagingNotice(added)
    }
    fun applyRemoval(operation: BatchRemoval) {
        fun live() = operation.tab.isActive && current()
        vm.unstageSelection(thread, operation.entries, ::live) { success ->
            if (success && live()) changed(false)
            operation.done(success)
        }
    }
    fun removeSelected(entries: List<ChatSticker>, done: (Boolean) -> Unit) {
        if (!tab.isActive || !current() || entries.isEmpty() || removalBatch != null) {
            done(false)
            return
        }
        val removal = BatchRemoval(entries, tab, done)
        if (entries.any { it.sheet != null }) removalBatch = removal else applyRemoval(removal)
    }
    fun unstage(item: Sticker) {
        if (!current()) return
        val entry = candidates.byKey[item.key] ?: return
        if (entry.sheet != null) removal = entry else removeSelected(listOf(entry)) {}
    }
    fun toggle(item: Sticker) {
        if (!current() || shelf == null) return
        vm.dismissNotice()
        vm.toggleCandidate(thread, item, ::stageChanged) { entry -> if (tab.isActive && current()) removal = entry }
        detail = null
    }
    fun queue(item: Sticker) {
        if (!dock.visible || !isCurrent()) return
        val installed = vm.saved[item.key] ?: return
        vm.dismissNotice()
        if (item.key !in queued) vm.addCandidate(thread, installed) { stageChanged(true) }
        detail = null
    }
    fun choose(value: String) {
        scroll.reveal()
        edit(value)
        vm.rememberEmoji(value)
        searching = false
    }
    val packKey = vm.pack?.items?.firstOrNull()?.item?.pack
    fun closeImport() {
        vm.closeLookup()
        if (packKey != null && vm.saved.values.any { it.pack == packKey }) openPack(packKey)
        importing = false
    }
    val palette = conversationColors(style.tone)
    val shape = stickerPanelShape
    val listColors = remember(palette, darkGlass) { StickerListColors(palette, darkGlass) }
    MaterialTheme(colorScheme = palette) {
        val inChat = pager.currentPage == StickerTab.Chat.ordinal
        StickerPreviewHost(vm, thread, inChat,
            viewPack = { item -> openPack(item.pack) },
            remove = { item ->
                if (inChat) unstage(item) else if (current()) deleteLocal = item
            },
            saveOriginal = { item -> if (current()) export(listOf(item), false) },
            favorite = { item -> if (current()) vm.toggleFavorite(item.key, ::changed) },
            stage = { item ->
                if (inChat || item.key in queued) null else ({ queue(item) })
            },
        ) { measurePanel ->
            val frame = if (glass != null) Modifier.glassOutline(shape) else Modifier
            Box(modifier.then(measurePanel).clip(shape).then(frame).testTag("sticker-panel")
                .then(scroll.observeTouches)
                // A disabled pager lets horizontal drags reach the chat drawer. While selecting,
                // consume only drags that the grid and pack strip have not already claimed.
                .draggable(rememberDraggableState { }, Orientation.Horizontal, enabled = multiSelect)) {
                val panelBackdrop = rememberChatBackdrop()
                Box(Modifier.fillMaxSize().then(panelBackdrop?.source ?: Modifier)) {
                    val surface = stickerPanelSurface
                    val tint = if (glass == null) surface else {
                        // A wider blur keeps transcript strokes out of the keys.
                        val sample = Modifier.matchParentSize().foldedChatFade(palette.background, WindowInsets.navigationBars)
                        glass.Sample(sample, editor = true, blurRadius = if (dark) 14.dp else 6.dp)
                        surface.glassTint(dark)
                    }
                    Spacer(Modifier.matchParentSize().background(tint))
                    HorizontalPager(pager, Modifier.fillMaxSize().testTag("sticker-pages"),
                        userScrollEnabled = !multiSelect) { page ->
                        when (StickerTab.entries[page]) {
                            StickerTab.Emoji -> EmojiPage(vm, scroll, ::choose, search = { searching = true },
                                settings = { settings = true }, darkGlass = darkGlass)
                            StickerTab.Stickers -> StickerGridPage(
                                vm, scroll, drag, libraryBatch, requestedPack, request = { requestedPack = it },
                                add = ::add, onImport = { importing = true }, inspect = { detail = it },
                                staged = candidates, ready = shelf != null && !stagingActive(), feedback = singleFeedback?.added,
                                listColors = listColors,
                                queue = ::toggle, remove = ::removeSelected, export = { export(it, true) },
                                thread = thread, isCurrent = {
                                    current() && !stagingActive() && pager.currentPage == StickerTab.Stickers.ordinal
                                },
                                openChat = { keys ->
                                    batchKeys = keys
                                    batchFeedback = vm.notice
                                    vm.dismissNotice()
                                    scroll.reveal()
                                    scope.launch { pager.animateScrollToPage(StickerTab.Chat.ordinal) }
                                },
                            )
                            StickerTab.Chat -> ChatStickerPage(
                                vm, scroll, drag, thread, candidates, selection = { selected }, loading = shelf == null || vm.loadingLibrary,
                                listColors = listColors,
                                isCurrent = { tab.isActive && current() && pager.currentPage == StickerTab.Chat.ordinal },
                                insert = insertSticker,
                                batchFeedback = batchFeedback,
                                exportAtlas = { createDocument(it, "application/zip", "sticker-atlas.zip") },
                                choose = { selected = it; batchFeedback = null }, inspect = { detail = it },
                                remove = ::removeSelected,
                                browse = { scope.launch { pager.animateScrollToPage(StickerTab.Stickers.ordinal) } },
                            )
                        }
                    }
                }
                PanelFooter(pager, panelBackdrop, scroll, multiSelect,
                    erase = { edit("") }, settings = { settings = true },
                    modifier = Modifier.align(Alignment.BottomCenter))
                // The grid continues under system navigation, but its keys must not accept taps there.
                val inset = panelNavigationInset
                if (inset > 0.dp) BlockPanelTouches(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(inset))
                // Leave both ends of the strip and the pack actions usable after returning from an export.
                if (!importing && detail == null) StickerNotice(vm, Modifier.align(Alignment.TopCenter).padding(horizontal = 72.dp))
            }
        }
        removalBatch?.let { operation ->
            val count = operation.entries.size
            val pages = operation.entries.mapNotNullTo(mutableSetOf()) { it.sheet }.size
            ConfirmRemove(pluralStringResource(R.plurals.sticker_unstage_sheets, count, count, pages),
                confirmLabel = stringResource(R.string.sticker_unqueue), onRemove = {
                    removalBatch = null
                    applyRemoval(operation)
                }, close = {
                    removalBatch = null
                    operation.done(false)
                })
        }
        removal?.let { entry ->
            ConfirmRemove(stringResource(R.string.sticker_unstage_sheet),
                confirmLabel = stringResource(R.string.sticker_unqueue), onRemove = {
                if (current()) vm.unstageSelection(thread, listOf(entry), ::current) { success ->
                    if (success) stageChanged(false)
                }
                removal = null
            }, close = { removal = null })
        }
        deleteLocal?.let { item ->
            ConfirmRemove(stringResource(R.string.sticker_remove_hint), onRemove = {
                if (current()) vm.remove(listOf(item))
                deleteLocal = null
            }, close = { deleteLocal = null })
        }
        if (searching) EmojiSearch(vm.emoji, ::choose) { searching = false }
        if (settings) StickerSettings(vm,
            add = {
                if (settings && tab.isActive && current() && !vm.adding) {
                    settings = false
                    add()
                }
            },
            onImport = {
                if (settings && tab.isActive && current() && vm.provider.isNotEmpty()) {
                    settings = false
                    importing = true
                }
            },
            close = { settings = false },
        )
        if (importing) TelegramImport(vm, inspect = { detail = it }, export = { export(it, true) }, close = ::closeImport)
        detail?.let { item ->
            val remove = remember(item) { ::unstage }
            StickerDetails(vm, item, queued = item.key in queued, queue = { queue(item) },
                export = { export(listOf(item), false) }, removeFromChat = if (inChat && !importing) remove else null
            ) { detail = null }
        }
    }
}

@Composable
internal fun StickerNotice(vm: StickerViewModel, modifier: Modifier = Modifier) {
    val message = vm.notice ?: return
    LaunchedEffect(message) { delay(4000); vm.dismissNotice() }
    Surface(modifier.padding(8.dp), shape = RoundedCornerShape(16.dp), shadowElevation = 6.dp,
        color = MaterialTheme.colorScheme.inverseSurface) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(message, Modifier.weight(1f, fill = false).padding(start = 14.dp), style = MaterialTheme.typography.bodySmall)
            IconButton(onClick = vm::dismissNotice) { Icon(Icons.Outlined.Close, stringResource(R.string.sticker_close)) }
        }
    }
}
