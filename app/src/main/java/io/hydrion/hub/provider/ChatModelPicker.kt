package io.hydrion.hub.provider

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import io.hydrion.hub.R
import io.hydrion.hub.model.Mode
import io.hydrion.hub.model.RemoteModel
import io.hydrion.hub.ui.composer.darkChatPanel
import io.hydrion.hub.ui.theme.HubStyle
import kotlin.math.roundToInt

internal class ChatModelPickerState {
    enum class Page { Controls, Models, Search, Options }
    enum class SearchScroll { Filter, Submit, Favorites }

    var page by mutableStateOf<Page?>(null)
        private set
    val hasControls get() = page == Page.Controls || page == Page.Options
    var controlsProgress by mutableFloatStateOf(0f)
    val controlsVisible by derivedStateOf { controlsProgress > 0f }
    var drawingBubble by mutableStateOf(false)
    private var effortPreview by mutableStateOf<Pair<RemoteModel, String>?>(null)

    // The rail, capsules, scrim and model dock have separate hit paths. At their
    // common ancestor, cancel a live rail drag before any child can act on a
    // second down. Keep consuming through the last up, even after preview clears.
    val effortTouches = Modifier.pointerInput(this) {
        awaitEachGesture {
            var cancelled = false
            do {
                val changes = awaitPointerEvent(PointerEventPass.Initial).changes
                if (changes.size > 1 && effortPreview != null) cancelled = true
                if (cancelled) changes.forEach { it.consume() }
            } while (changes.any { it.pressed })
        }
    }

    fun previewFor(route: RemoteModel?): String? = effortPreview?.takeIf { it.first == route }?.second

    fun previewEffort(route: RemoteModel, choice: String?) {
        if (choice == null) {
            if (effortPreview?.first == route) effortPreview = null
        } else if (page == Page.Controls) {
            effortPreview = route to choice
        }
    }

    val modelListNavigation: Boolean
        get() = page == Page.Models || page == Page.Search
    var optionKey by mutableStateOf("")
        private set
    var composerBounds by mutableStateOf<IntRect?>(null)
    var editorBounds by mutableStateOf<IntRect?>(null)
    var editorTextBounds by mutableStateOf<IntRect?>(null)
    var triggerBounds by mutableStateOf<IntRect?>(null)
    var modelLabelInTrigger by mutableStateOf<IntRect?>(null)
    val modelLabelBounds: IntRect?
        get() = triggerBounds?.let { hit ->
            modelLabelInTrigger?.translate(hit.topLeft)?.intersect(hit)?.takeIf { it.width > 0 && it.height > 0 }
        }
    var searchQuery by mutableStateOf(TextFieldValue())
        private set
    var pendingSearchScroll by mutableStateOf<SearchScroll?>(null)
        private set
    var pendingBrowseRestore by mutableStateOf<PickerBrowseSnapshot?>(null)
        private set

    fun restoreBrowsing(snapshot: PickerBrowseSnapshot) {
        effortPreview = null
        page = snapshot.page
        searchQuery = snapshot.query.copy(composition = null)
        pendingSearchScroll = null
        pendingBrowseRestore = snapshot
    }

    fun consumeBrowseRestore(snapshot: PickerBrowseSnapshot) {
        if (pendingBrowseRestore === snapshot) {
            pendingBrowseRestore = null
        }
    }

    private fun show(next: Page?) {
        effortPreview = null
        pendingBrowseRestore = null
        if (next == null || next == Page.Controls || next == Page.Options) {
            searchQuery = TextFieldValue()
        }
        if (next != Page.Search) pendingSearchScroll = null
        page = next
    }
    // Retain the original editor inset for the reading position across HUD ↔ model list.
    // The list's own animation starts with a parked keyboard.
    var editorImePx by mutableIntStateOf(0)
        private set
    fun openFromEditor(imeHeight: Int) {
        editorImePx = imeHeight
        open()
    }
    fun open() = show(Page.Controls)
    fun models() {
        if (page == Page.Controls) show(Page.Search)
    }
    fun clearSearchQuery(scrollToFavorites: Boolean = false) {
        if (!modelListNavigation) return
        searchQuery = TextFieldValue()
        pendingSearchScroll = if (scrollToFavorites) SearchScroll.Favorites else null
    }
    fun updateSearchQuery(value: TextFieldValue) {
        if (!modelListNavigation) return
        if (value.text != searchQuery.text && page != Page.Search) show(Page.Search)
        val term = value.text.trim()
        if (term != searchQuery.text.trim()) pendingSearchScroll = if (term.isEmpty()) null else SearchScroll.Filter
        searchQuery = value
    }
    fun submitSearch() {
        if (!modelListNavigation) return
        if (page != Page.Search) show(Page.Search)
        pendingSearchScroll = SearchScroll.Submit
    }
    fun consumeSearchScroll() { pendingSearchScroll = null }
    fun options(cap: Capability) { optionKey = cap.key; show(Page.Options) }
    fun dismiss() { show(null) }
    fun dismissEffort() {
        if (page == Page.Controls) dismiss()
    }
    fun systemBack() {
        if (page == Page.Options) open() else dismiss()
    }
}

@Composable
internal fun ChatModelPicker(
    store: ProviderStore, picker: ChatModelPickerState, chatOverride: RemoteModel?, headerBottom: Float,
    suspended: Boolean, hideForReturn: Boolean, modelBrowseProgress: () -> Float,
    modifier: Modifier = Modifier,
) {
    val page = picker.page
    val face = when (page) {
        ChatModelPickerState.Page.Controls -> PickerBubbleFace.Effort
        ChatModelPickerState.Page.Options -> PickerBubbleFace.List
        else -> PickerBubbleFace.Label
    }
    val showing = picker.hasControls
    val paused = suspended || hideForReturn
    val browseTravel by rememberUpdatedState(modelBrowseProgress)
    val browsePageInFront by remember { derivedStateOf { browseTravel() > 0f } }
    val select = stringResource(R.string.chat_controls_select_model)
    val close = stringResource(R.string.chat_picker_close)
    if (showing && !paused) ChatModelPickerBack(onBack = picker::systemBack, imeFirst = browsePageInFront)
    if (!showing && !picker.drawingBubble && !picker.modelListNavigation && !browsePageInFront) return
    val catalog by store.catalog.collectAsState()
    val entry = remember(catalog) { catalog.selectedEntry(Mode.Chat) }
    val colors = MaterialTheme.colorScheme
    val dark = colors.onSurface.luminance() > colors.surface.luminance()

    // The screen owns the dimmed dismissal target. Only a nested options list adds a second level.
    val accessibility = if (paused || browsePageInFront) Modifier.clearAndSetSemantics {} else Modifier
    var origin by remember { mutableStateOf<IntOffset?>(null) }
    var safeTop by remember { mutableFloatStateOf(0f) }
    Box(modifier.then(accessibility).windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Vertical))) {
        // Use safe viewport coordinates for transitions without a measured toolbar.
        Spacer(Modifier.matchParentSize().onGloballyPositioned {
            origin = it.positionInWindow().round()
            safeTop = it.positionInRoot().y
        })
        if (page == ChatModelPickerState.Page.Options && !paused && !browsePageInFront) {
            PickerDismissLayer(
                picker, close, Modifier.matchParentSize(),
                fieldBounds = { origin?.let { picker.editorTextBounds?.translate(-it) } },
                triggerBounds = { origin?.let { picker.triggerBounds?.translate(-it) } },
            )
        }
        PickerBubbleLayout(
            picker = picker, face = face, origin = origin, hideForReturn = hideForReturn,
            modelBrowseProgress = modelBrowseProgress, browsingModels = picker.modelListNavigation,
            listColor = if (colors.darkChatPanel) HubStyle.DarkChatControl else colors.surface,
            effortColor = when {
                colors.darkChatPanel -> HubStyle.DarkChatControl
                dark -> Color(0xFF2A2B2E)
                else -> Color(0xFFF8F8F8)
            },
            effortBorder = if (colors.darkChatPanel) HubStyle.DarkChatControlRim else Color(0xFF3E3E3E),
            modifier = Modifier.fillMaxSize().testTag("chat-picker-viewport"),
            headerHeight = (headerBottom - safeTop).roundToInt().coerceAtLeast(0),
            paneTitle = select,
        ) {
            if (page == ChatModelPickerState.Page.Controls) {
                ComposerModelControls(store, picker, chatOverride)
            } else if (page == ChatModelPickerState.Page.Options && entry != null) {
                val (model, provider) = entry
                val values = catalog.parameters(model, provider)
                val haptics = LocalHapticFeedback.current
                val cap = model.configureCapabilities().find { it.key == picker.optionKey }
                if (cap == null) {
                    LaunchedEffect(picker, entry) { picker.open() }
                } else {
                    PickerList(chatCapabilityLabel(cap), selectedIndex = cap.choices.indexOf(values[cap.key])) {
                        items(cap.choices, key = { it }) { value ->
                            PickerOption(chatOptionLabel(cap, value), values[cap.key] == value) {
                                store.tickOnChange(haptics) {
                                    store.configureChatParameters(entry.route, model.choose(values, cap.key, value))
                                }
                                picker.open()
                            }
                        }
                    }
                }
            }
        }
    }
}

private inline fun ProviderStore.tickOnChange(haptics: HapticFeedback, change: () -> Unit) {
    val before = selection(Mode.Chat)
    change()
    if (selection(Mode.Chat) != before) haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
}

@Composable
internal fun ComposerModelControls(store: ProviderStore, picker: ChatModelPickerState, chatOverride: RemoteModel?) {
    val catalog by store.catalog.collectAsState()
    val entry = remember(catalog) { catalog.selectedEntry(Mode.Chat) }
    if (entry == null) {
        Box(Modifier.fillMaxWidth()) {
            Surface(Modifier.widthIn(max = 228.dp), shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                UnavailableChatModelChoices(catalog.entries(Mode.Chat).isNotEmpty(), catalog.perChatModel && chatOverride != null,
                    onModels = picker::models)
            }
        }
    } else key(picker, entry.route) {
        val haptics = LocalHapticFeedback.current
        val (model, provider) = entry
        val values = catalog.parameters(model, provider)
        Box(Modifier.fillMaxWidth().testTag("chat-model-card")) {
            val speeds = remember(model, provider, values) { model.chatSpeedControls(provider, values) }
            ChatModelControls(model, values, speeds = speeds, preview = picker.previewFor(entry.route),
                onPreview = { picker.previewEffort(entry.route, it) },
                onChoose = { capability, choice ->
                    // Back or a profile change can arrive while the rail still owns a pointer.
                    if (picker.page == ChatModelPickerState.Page.Controls &&
                        store.catalog.value.selectedEntry(Mode.Chat)?.route == entry.route) {
                        store.tickOnChange(haptics) {
                            store.configureChatParameters(entry.route, model.choose(values, capability.key, choice))
                        }
                    }
                },
                onReset = {
                    catalog.defaultEntry(Mode.Chat)?.let { default ->
                        store.tickOnChange(haptics) {
                            store.configure(Mode.Chat, default.route, catalog.parameters(default.first, emptyMap()))
                        }
                    }
                })
        }
    }
}

@Composable
private fun UnavailableChatModelChoices(hasOptions: Boolean, canClearOverride: Boolean, onModels: () -> Unit) {
    Column(Modifier.padding(12.dp)) {
        Text(stringResource(if (hasOptions) R.string.model_settings_unavailable else R.string.chat_picker_no_models),
            style = MaterialTheme.typography.bodyMedium)
        if (hasOptions || canClearOverride) {
            TextButton(onClick = onModels, modifier = Modifier.testTag("chat-choose-available").focusProperties { canFocus = false }) {
                Text(stringResource(R.string.chat_controls_select_model))
            }
        }
    }
}

internal val ChatPickerEasing = CubicBezierEasing(0.25f, 0.1f, 0.25f, 1f)

internal data class PickerSpace(val left: Int, val edgeY: Int, val width: Int, val maxHeight: Int, val above: Boolean)

private val PickerGap = 11.5.dp
private val PickerMargin = 12.dp
internal val ModelHeaderClearance = PickerMargin * 2
// Reserve room for the scrollable effort or capability controls above the editor.
private val PickerMinListHeight = 104.dp

internal fun Density.pickerSpace(
    composer: IntRect, viewport: IntSize, direction: LayoutDirection, reasoning: Boolean = false,
    headerHeight: Int = 0,
): PickerSpace {
    val sideMargin = minOf(PickerMargin.roundToPx(), viewport.width / 2)
    val preferredWidth = if (reasoning) viewport.width
        else (viewport.width * 0.6f).roundToInt().coerceIn(240.dp.roundToPx(), 248.dp.roundToPx())
    val width = minOf(preferredWidth, viewport.width - 2 * sideMargin)
    val endAligned = if (direction == LayoutDirection.Ltr) composer.right - width else composer.left
    val left = if (reasoning) (viewport.width - width) / 2
        else endAligned.coerceIn(sideMargin, viewport.width - sideMargin - width)
    // The title chip is measured, including its compact layout and font scale.
    val reserved = if (reasoning && headerHeight > 0) headerHeight + PickerMargin.roundToPx() else 0
    val above = (composer.top - reserved).coerceIn(0, viewport.height)
    val below = viewport.height - composer.bottom.coerceIn(0, viewport.height)
    val minimum = PickerMinListHeight.roundToPx()
    val gap = PickerGap.roundToPx()
    val margin = PickerMargin.roundToPx()
    val placeAbove = above >= minimum + gap + margin || above >= below
    val room = if (placeAbove) above else below
    // Give up decorative space first in split screen. The card stays clear of the editor.
    val spare = (room - minimum).coerceAtLeast(0)
    val actualGap = minOf(gap, spare)
    val maxHeight = room - actualGap - minOf(margin, spare - actualGap)
    val edge = if (placeAbove) composer.top.coerceIn(0, viewport.height) - actualGap
        else viewport.height - below + actualGap
    return PickerSpace(left, edge, width, maxHeight, placeAbove)
}

@Composable
internal fun PickerHeading(title: String, color: Color = MaterialTheme.colorScheme.onSurfaceVariant) {
    Text(title, Modifier.padding(horizontal = 14.dp, vertical = 5.dp).semantics { heading() },
        style = MaterialTheme.typography.labelSmall, color = color)
}

@Composable
private fun PickerList(
    title: String, modifier: Modifier = Modifier, selectedIndex: Int,
    items: LazyListScope.() -> Unit,
) {
    Column(modifier.padding(vertical = 6.dp)) {
        PickerHeading(title)
        val scroll = rememberLazyListState(initialFirstVisibleItemIndex = (selectedIndex - 1).coerceAtLeast(0))
        LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false).selectableGroup(), state = scroll, content = items)
    }
}

@Composable
@OptIn(ExperimentalFoundationApi::class)
internal fun PickerOption(label: String, isSelected: Boolean, modifier: Modifier = Modifier, maxLines: Int = 2,
    labelColor: Color = Color.Unspecified, onEditModel: (() -> Unit)? = null, onPick: () -> Unit) {
    val interaction = if (onEditModel == null) {
        Modifier.selectable(isSelected, role = Role.RadioButton, onClick = onPick)
    } else {
        Modifier.semantics { selected = isSelected }.combinedClickable(role = Role.RadioButton,
            onLongClickLabel = stringResource(R.string.chat_picker_edit_model), onLongClick = onEditModel, onClick = onPick)
    }
    Row(modifier.fillMaxWidth().focusProperties { canFocus = false }.then(interaction)
        .heightIn(min = 48.dp).padding(horizontal = 14.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = labelColor,
            maxLines = maxLines, overflow = TextOverflow.Ellipsis)
        if (isSelected) Icon(Icons.Outlined.Check, null, Modifier.size(18.dp))
    }
}
