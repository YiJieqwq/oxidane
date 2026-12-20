package io.hydrion.hub.ui.stickers

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.hydrion.hub.R
import io.hydrion.hub.stickers.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private enum class AtlasAction { Register, Unregister, Export }

private class SheetView(val bitmap: Bitmap, val labels: List<StickerLabel>, val layout: AtlasPage? = null)

@Composable
internal fun AtlasPreview(
    vm: StickerViewModel, thread: String, selected: List<ChatSticker>, id: String?,
    isCurrent: () -> Boolean, export: (String) -> Unit, done: () -> Unit,
    active: Boolean = false, close: () -> Unit,
) {
    val library = vm.saved
    var choices by rememberSaveable(thread, selected, id) { mutableStateOf(emptyList<Int>()) }
    var index by rememberSaveable(thread, selected, id) { mutableIntStateOf(0) }
    val plan = remember(id, selected, choices) {
        if (id == null) arrangeAtlas(selected, choices) else emptyList()
    }
    val position = index.coerceIn(0, plan.lastIndex.coerceAtLeast(0))
    val layout = plan.getOrNull(position)
    // Keep one complete image and its table visible while the next layout renders.
    // A different conversation, selection or saved sheet must never borrow it.
    var page by remember(thread, selected, id) { mutableStateOf<SheetView?>(null) }
    val renderLock = remember { Mutex() }
    val request = remember(thread, selected, id, layout) { CompletableDeferred<SheetView?>() }
    var failed by remember(request) { mutableStateOf(false) }
    var pending by remember(thread, selected, id) { mutableStateOf<AtlasAction?>(null) }
    var ticket by rememberSaveable(thread, selected, id) { mutableStateOf<String?>(null) }
    val receipt = vm.atlasResult?.takeIf { it.first == ticket }?.second
    LaunchedEffect(receipt) {
        if (receipt != null) {
            delay(3500)
            ticket = null
        }
    }
    var remove by remember(thread, id) { mutableStateOf(false) }
    LaunchedEffect(request) {
        try {
            val next = page?.takeIf { it.layout == layout } ?: renderLock.withLock {
                if (id == null) withContext(Dispatchers.IO) {
                    val draft = requireNotNull(layout)
                    val names = atlasLabels(draft.entries, library)
                    SheetView(vm.store.renderAtlas(draft.entries, library, draft.columns), names, draft)
                } else {
                    // A saved preview always uses its original bytes, even a partially filled old 4×4.
                    val saved = vm.page(thread, id)
                    withContext(Dispatchers.Default) { SheetView(stickerBitmap(saved.artwork, MAX_ATLAS_SIDE), saved.labels) }
                }
            }
            page = next
            request.complete(next)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            ensureActive()
            page = null
            failed = true
        } finally {
            if (!request.isCompleted) request.complete(null)
        }
    }

    val haptics = LocalHapticFeedback.current
    val submission = pending
    val exporting = submission == AtlasAction.Export || (ticket != null && vm.exportingAtlas == ticket)
    val busy = submission != null || exporting
    val available = !busy && page != null
    fun commit(action: AtlasAction) {
        if (pending == null && available && isCurrent()) {
            ticket = null
            pending = action
        }
    }
    // Resolve this frame's final layout for both actions. A quick tap right
    // after a grid change must never submit the previous bitmap.
    LaunchedEffect(submission) {
        val action = submission ?: return@LaunchedEffect
        val enable = action == AtlasAction.Register
        val changed = try {
            val current = request.await() ?: return@LaunchedEffect
            if (!isCurrent()) return@LaunchedEffect
            if (action == AtlasAction.Export) {
                val token = vm.beginAtlasExport(plan, position, current.bitmap, current.labels)
                if (!isCurrent()) {
                    vm.finishExport(token, null)
                    return@LaunchedEffect
                }
                ticket = token
                export(token)
                return@LaunchedEffect
            }
            if (id == null) {
                vm.savePreviews(thread, plan, position, current.bitmap, current.labels, enable = true)
                true
            } else vm.enablePreview(thread, id, enable)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            failed = true
            return@LaunchedEffect
        } finally {
            pending = null
        }
        if (isCurrent()) {
            if (changed) haptics.performHapticFeedback(
                if (id != null && !enable) HapticFeedbackType.ToggleOff else HapticFeedbackType.Confirm)
            done()
            close()
        }
    }
    StickerSheet(stringResource(R.string.sticker_atlas_title), { if (pending == null && !exporting) close() }, actions = {
        if (plan.size > 1) AtlasNavigation(position, plan.size, !busy) {
            if (pending == null && !exporting && it != index && isCurrent()) {
                haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
                index = it
            }
        }
    }) {
        AtlasBody(layout, page, failed, controls = {
            if (layout != null) {
                AtlasControls(layout, choices.getOrNull(position) ?: 0, !busy) { columns ->
                    if (pending != null || exporting || !isCurrent() || columns == (choices.getOrNull(position) ?: 0)) return@AtlasControls
                    haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
                    // Keep later manual choices if switching to or from Auto leaves the page intact.
                    val prefix = List(position) { choices.getOrNull(it) ?: 0 } + columns
                    choices = if (arrangeAtlas(selected, prefix)[position] == layout) {
                        prefix + choices.drop(position + 1)
                    } else prefix
                }
            }
        }, footer = {
            if (failed && page != null) {
                Text(stringResource(R.string.sticker_save_preview_failed), color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall)
            }
            val status = when {
                active -> R.string.sticker_atlas_enabled
                id != null -> R.string.sticker_atlas_local
                else -> R.string.sticker_atlas_actions
            }
            Text(stringResource(receipt ?: status),
                Modifier.fillMaxWidth().padding(vertical = 8.dp).testTag("sticker-preview-status")
                    .semantics { liveRegion = LiveRegionMode.Polite }, textAlign = TextAlign.Center,
                fontSize = 13.sp, lineHeight = 18.sp,
                color = if (receipt != null && receipt != R.string.sticker_saved) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.onSurfaceVariant)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (id != null) {
                    OutlinedButton(onClick = { remove = true }, enabled = !busy,
                        modifier = Modifier.weight(1f).testTag("sticker-remove-preview"),
                        contentPadding = PaddingValues(horizontal = 8.dp)) {
                        Text(stringResource(R.string.sticker_remove_preview), textAlign = TextAlign.Center)
                    }
                } else {
                    OutlinedButton(onClick = { commit(AtlasAction.Export) }, enabled = available && vm.exportingAtlas == null,
                        modifier = Modifier.weight(1f).testTag("sticker-export-atlas"),
                        contentPadding = PaddingValues(horizontal = 8.dp)) {
                        if (exporting) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        else Text(stringResource(R.string.sticker_export_atlas), textAlign = TextAlign.Center)
                    }
                }
                Button(onClick = { commit(if (active) AtlasAction.Unregister else AtlasAction.Register) }, enabled = available,
                    modifier = Modifier.weight(1f).testTag(if (active) "sticker-disable" else "sticker-enable"),
                    contentPadding = PaddingValues(horizontal = 8.dp)) {
                    val caption = when {
                        active -> stringResource(R.string.sticker_disable)
                        plan.size > 1 -> pluralStringResource(R.plurals.sticker_enable_pages, plan.size, plan.size)
                        else -> stringResource(R.string.sticker_enable)
                    }
                    BoxWithConstraints {
                        val height = if (selected.size > 1) labelHeight(LocalTextStyle.current,
                            stringResource(R.string.sticker_enable),
                            pluralStringResource(R.plurals.sticker_enable_pages, selected.size, selected.size)) else 0.dp
                        Box(Modifier.heightIn(min = height), contentAlignment = Alignment.Center) {
                            if (busy && !exporting) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onPrimary)
                            else Text(caption, textAlign = TextAlign.Center)
                        }
                    }
                }
            }
        })
    }
    if (remove && id != null) ConfirmRemove(stringResource(R.string.sticker_remove_preview_hint),
        confirmLabel = stringResource(R.string.sticker_remove_preview), onRemove = {
            if (isCurrent()) {
                vm.removePreview(thread, id) {
                    if (isCurrent()) haptics.performHapticFeedback(HapticFeedbackType.ToggleOff)
                }
                done()
            }
            close()
        }, close = { remove = false })
}

@Composable
private fun AtlasBody(
    layout: AtlasPage?, current: SheetView?, failed: Boolean,
    controls: @Composable () -> Unit, footer: @Composable () -> Unit,
) {
    val scroll = rememberScrollState()
    LaunchedEffect(layout) { scroll.scrollTo(0) }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val short = maxHeight < 200.dp + 132.dp * LocalDensity.current.fontScale
        when {
            short && maxWidth >= 380.dp -> {
                // In landscape leave a full square beside the controls. The code table
                // scrolls with the artwork, independently of the layout and save buttons.
                val edge = minOf(maxHeight, maxWidth * .43f)
                Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Column(Modifier.width(edge).fillMaxHeight().verticalScroll(scroll)) {
                        AtlasArtwork(current, layout, failed, edge)
                    }
                    Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                        controls()
                        footer()
                    }
                }
            }
            short -> {
                // Small split windows may not have space for even the fixed controls.
                Column(Modifier.fillMaxSize().verticalScroll(scroll)) {
                    controls()
                    AtlasArtwork(current, layout, failed, this@BoxWithConstraints.maxWidth)
                    footer()
                }
            }
            else -> Column(Modifier.fillMaxWidth()) {
                controls()
                BoxWithConstraints(Modifier.fillMaxWidth().weight(1f, fill = layout != null)) {
                    val edge = minOf(maxWidth, maxOf(176.dp, maxHeight))
                    Column(Modifier.fillMaxWidth().verticalScroll(scroll), horizontalAlignment = Alignment.CenterHorizontally) {
                        AtlasArtwork(current, layout, failed, edge)
                    }
                }
                footer()
            }
        }
    }
}

@Composable
private fun AtlasArtwork(current: SheetView?, layout: AtlasPage?, failed: Boolean, edge: Dp) {
    Box(Modifier.size(edge).clip(RoundedCornerShape(16.dp)),
        contentAlignment = Alignment.Center) {
        when {
            current == null && failed -> Text(stringResource(R.string.sticker_failed))
            current == null -> CircularProgressIndicator()
            else -> Image(current.bitmap.asImageBitmap(), stringResource(R.string.sticker_atlas_title),
                Modifier.fillMaxSize().then(if (current.layout == layout) Modifier.testTag("sticker-atlas") else Modifier))
        }
    }
    current?.labels?.forEach { label ->
        Row(Modifier.fillMaxWidth().padding(vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(label.code, Modifier.width(76.dp), fontSize = 13.sp, color = MaterialTheme.colorScheme.primary)
            Text(label.pack.ifBlank { stringResource(R.string.sticker_local) }, Modifier.weight(1f),
                maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 13.sp)
            if (label.emoji.isNotBlank()) Text(label.emoji, fontSize = 16.sp, maxLines = 1,
                modifier = Modifier.widthIn(max = 68.dp))
        }
    }
}

@Composable
private fun AtlasNavigation(position: Int, count: Int, enabled: Boolean, goTo: (Int) -> Unit) {
    IconButton({ goTo(position - 1) }, Modifier.size(38.dp).testTag("atlas-prev"),
        enabled = enabled && position > 0) {
        Icon(Icons.AutoMirrored.Outlined.KeyboardArrowLeft, stringResource(R.string.sticker_previous_page))
    }
    Text(stringResource(R.string.sticker_atlas_page, position + 1, count),
        Modifier.testTag("atlas-page").semantics { liveRegion = LiveRegionMode.Polite },
        fontSize = 14.sp, lineHeight = 18.sp, fontWeight = FontWeight.Medium)
    IconButton({ goTo(position + 1) }, Modifier.size(38.dp).testTag("atlas-next"),
        enabled = enabled && position < count - 1) {
        Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, stringResource(R.string.sticker_next_page))
    }
    Spacer(Modifier.width(6.dp))
}

@Composable
private fun AtlasControls(page: AtlasPage, choice: Int, enabled: Boolean, choose: (Int) -> Unit) {
    val colors = MaterialTheme.colorScheme
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val slots = MAX_ATLAS_COLUMNS + 1
        val perRow = if (maxWidth >= 43.dp * slots * LocalDensity.current.fontScale) slots else 3
        Column(Modifier.fillMaxWidth().selectableGroup(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            for (row in (0..MAX_ATLAS_COLUMNS).chunked(perRow)) {
                Row(Modifier.fillMaxWidth().background(colors.onSurface.copy(alpha = .065f), CircleShape)
                    .padding(3.dp), verticalAlignment = Alignment.CenterVertically) {
                    for (size in row) {
                        val selected = choice == size
                        val mark = if (selected) Modifier.background(colors.secondaryContainer) else Modifier
                        Box(Modifier.weight(1f).heightIn(min = 38.dp).clip(CircleShape).then(mark)
                            .testTag("atlas-grid-$size")
                            .selectable(selected = selected, enabled = enabled, role = Role.RadioButton) {
                                if (!selected) choose(size)
                            }, contentAlignment = Alignment.Center) {
                            Text(if (size == 0) stringResource(R.string.sticker_atlas_auto) else "$size×$size",
                                color = if (selected) colors.onSecondaryContainer else colors.onSurfaceVariant,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                fontSize = 13.sp, lineHeight = 17.sp)
                        }
                    }
                }
            }
        }
    }
    BoxWithConstraints(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        val style = LocalTextStyle.current.copy(fontSize = 12.sp, lineHeight = 17.sp)
        val height = labelHeight(style, gridHint(RECOMMENDED_ATLAS_COLUMNS - 1),
            gridHint(RECOMMENDED_ATLAS_COLUMNS), gridHint(MAX_ATLAS_COLUMNS))
        Box(Modifier.fillMaxWidth().heightIn(min = height), contentAlignment = Alignment.Center) {
            Text(gridHint(page.columns, page.entries.size),
                Modifier.fillMaxWidth().testTag("atlas-grid-hint").semantics { liveRegion = LiveRegionMode.Polite },
                textAlign = TextAlign.Center, style = style,
                color = if (page.columns == RECOMMENDED_ATLAS_COLUMNS) colors.primary else colors.onSurfaceVariant)
        }
    }
}

@Composable
private fun gridHint(columns: Int, count: Int = columns * columns): String {
    val hint = when {
        columns < RECOMMENDED_ATLAS_COLUMNS -> R.plurals.sticker_atlas_small
        columns > RECOMMENDED_ATLAS_COLUMNS -> R.plurals.sticker_atlas_dense
        else -> R.plurals.sticker_atlas_recommended
    }
    return pluralStringResource(hint, count, "$columns×$columns", count)
}

// Reserve only the space needed by the longest localized choice at this width and font scale.
@Composable
internal fun BoxWithConstraintsScope.labelHeight(style: TextStyle, vararg labels: String): Dp {
    val measurer = rememberTextMeasurer()
    val limits = Constraints(maxWidth = constraints.maxWidth)
    return with(LocalDensity.current) {
        labels.maxOf { measurer.measure(it, style, constraints = limits).size.height }.toDp()
    }
}
