package io.hydrion.hub.ui.composer

import androidx.annotation.StringRes
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.EaseOutCubic
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.withSaveLayer
import io.hydrion.hub.ui.TimelineTheme
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.*
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import io.hydrion.hub.R
import io.hydrion.hub.ui.ThreadPageSearch
import io.hydrion.hub.ui.chrome.ChatBackdrop
import io.hydrion.hub.ui.chrome.ChatFinish
import io.hydrion.hub.ui.messages.LocalMessageStyle
import io.hydrion.hub.ui.theme.HubShapes
import io.hydrion.hub.ui.theme.HubStyle
import io.hydrion.hub.ui.theme.forChatText

internal object ChatFieldMetrics {
    val FoldedTextStart = 48.dp
    val SingleRowHeight = 48.dp
    const val MaxLines = 5
    @Composable fun hintStyle() = MaterialTheme.typography.bodyLarge.forChatText(FontWeight.Normal)
    fun hintAlignment(toolbar: Float) = BiasAlignment(-toolbar, 0f)
    fun restingInset(nonempty: Float) = lerp(34.dp, 35.dp, nonempty)
    fun dockGap(inset: Dp, navigation: Dp, chat: Boolean = false): Dp {
        val gap = (inset - navigation).coerceAtLeast(8.dp)
        return if (chat) maxOf(28.dp, gap + 6.dp) else gap
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PageSearchComposer(search: ThreadPageSearch, @StringRes hintRes: Int, totalItems: Int = search.items.size,
    transferFocus: Boolean = false) {
    val density = LocalDensity.current
    val nav = WindowInsets.navigationBars.getBottom(density)
    val ime = WindowInsets.ime
    val source = WindowInsets.imeAnimationSource
    val target = WindowInsets.imeAnimationTarget
    val visible = WindowInsets.isImeVisible
    val height = ime.getBottom(density) - nav
    val shape by rememberComposerShape { ComposerMotionInput(height.coerceAtLeast(0),
        (source.getBottom(density) - nav).coerceAtLeast(0), (target.getBottom(density) - nav).coerceAtLeast(0),
        search.focused, hardwareOnly = false, imeVisible = visible) }
    val opened = if (height > 0) shape else 0f
    val rest = ChatFieldMetrics.restingInset(if (search.input.text.isEmpty()) 0f else 1f)
    val side = lerp(rest, HubStyle.ExpandedChatComposerInset, opened)
    val gap = lerp(ChatFieldMetrics.dockGap(rest, with(density) { nav.toDp() }), 12.25.dp, opened)
    val colors = MaterialTheme.colorScheme
    Box(Modifier.fillMaxWidth().padding(start = side, end = side, bottom = gap)) {
        Surface(Modifier.fillMaxWidth().testTag("composer-capsule").border(.66.dp, HubStyle.ComposerBorder, HubShapes.Large),
            shape = HubShapes.Large, color = colors.surfaceContainerHigh) {
            TimelineSearchField(search, hintRes, totalItems, opened,
                active = true, transferFocus = transferFocus)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TimelineSearchField(search: ThreadPageSearch, @StringRes hintRes: Int, fallbackTotal: Int? = null, opened: Float,
    active: Boolean, transferFocus: Boolean, captionAlpha: Float = 1f, glassFace: Color? = null) {
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val fieldFocus = remember { FocusRequester() }
    val keyboardShown = WindowInsets.isImeVisible || WindowInsets.ime.getBottom(LocalDensity.current) >
        WindowInsets.navigationBars.getBottom(LocalDensity.current)
    var sawIme by remember(search) { mutableStateOf(false) }
    LaunchedEffect(active, search.focused, keyboardShown) {
        if (!active || !search.focused) sawIme = false
        else if (keyboardShown) sawIme = true
        else if (sawIme) focus.clearFocus()
    }
    DisposableEffect(search, active) { onDispose {
        if (active) search.focused = false
    } }
    val colors = MaterialTheme.colorScheme
    val hint = stringResource(hintRes)
    val ink = if (colors.darkChatPanel) HubStyle.DarkChatInk else colors.onSurface
    val hintInk = composerHintColor()
    val promptInk = remember(glassFace) { Modifier.glassPromptInk(glassFace) }
    val style = MaterialTheme.typography.bodyLarge.forChatText().copy(letterSpacing = .1.sp, color = ink)
    val hasText = search.input.text.isNotEmpty()
    val toolbar = maxOf(opened, rememberDraftRowMotion(hasText).fraction).coerceIn(0f, 1f)
    val hintStyle = ChatFieldMetrics.hintStyle()
    val hintAlignment = ChatFieldMetrics.hintAlignment(toolbar)
    val row = Modifier.fillMaxWidth().heightIn(min = lerp(ChatFieldMetrics.SingleRowHeight, 46.5.dp, toolbar))
        .padding(top = lerp(4.dp, 16.dp, toolbar), bottom = 4.dp)
    val lines = if (hasText || search.focused) ChatFieldMetrics.MaxLines else 1
    val resize = if (active && search.focused && opened == 1f)
        Modifier.animateContentSize(tween(165, easing = EaseOutCubic), Alignment.TopStart) else Modifier

    LaunchedEffect(active) { if (active && transferFocus) fieldFocus.requestFocus() }
    TimelineSearchRows(search, search.totalTurns ?: fallbackTotal, toolbar, active, captionAlpha, focusEditor = {
        fieldFocus.requestFocus()
        keyboard?.show()
    }) {
        if (!active) {
            // Mirror the editor's measured rows without moving focus during the drag.
            Box(row, contentAlignment = if (hasText) Alignment.CenterStart else hintAlignment) {
                if (!hasText) Text(hint, promptInk, style = hintStyle, color = hintInk, maxLines = 1,
                    overflow = TextOverflow.Ellipsis)
                else Column(Modifier.fillMaxWidth()) {
                    Text(search.input.text, style = style, maxLines = lines, overflow = TextOverflow.Clip)
                    if (search.showFilters) TimelineQueryFeedback(search)
                }
            }
        } else BasicTextField(search.input, search::edit,
            Modifier.fillMaxWidth().testTag("page-search-editor").focusRequester(fieldFocus).onFocusChanged { search.focused = it.isFocused }
                .semantics { contentDescription = hint }, textStyle = style, maxLines = lines,
            cursorBrush = SolidColor(colors.primary), decorationBox = { input ->
                Box(row, contentAlignment = Alignment.CenterStart) {
                    if (!hasText) Text(hint, Modifier.align(hintAlignment).then(promptInk), style = hintStyle, color = hintInk,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Column(Modifier.fillMaxWidth().then(resize)) {
                        input()
                        if (search.showFilters) TimelineQueryFeedback(search)
                    }
                }
            })
    }
}

/** The same editor stays mounted while IME travel reveals the lower row. The total
 * reserves equal space on both sides of the folded prompt, even with large numbers. */
@Composable
private fun TimelineSearchRows(search: ThreadPageSearch, total: Int?, toolbar: Float,
    active: Boolean, captionAlpha: Float, focusEditor: () -> Unit, editor: @Composable () -> Unit) {
    val hasText = search.input.text.isNotEmpty()
    val filtering = search.needle.isNotEmpty()
    val reveal = ((toolbar - .5f) * 2f).coerceIn(0f, 1f)
    val interactive = active && toolbar >= .6f
    val bound = active || total != null
    Layout(modifier = Modifier.fillMaxWidth(), content = {
        editor()
        Row(verticalAlignment = Alignment.CenterVertically) {
            TimelineSearchIcon()
            if (search.showFilters && reveal > 0f) Box(Modifier.alpha(reveal)) { TimelineFilterButton(search, interactive, focusEditor) }
        }
        Box(Modifier.alpha(if (bound) reveal else 0f)) {
            if (filtering) TimelineMatches(search, interactive)
        }
        // The debug snapshot viewer supplies its own completion bar and counts
        // navigation targets, not conversations or turns. Keep its result-only count.
        if (search.externalSearch && filtering) Spacer(Modifier.size(0.dp))
        // Stay empty until this revision has a turn count. Search labels can span
        // several rows per turn and only cover a window of the conversation.
        else if (total == null) Spacer(Modifier.size(32.dp, 28.dp))
        else TimelineTotal(total, filtering)
        if (hasText) TimelineControlButton(onClick = { search.edit(TextFieldValue()) },
            modifier = Modifier.alpha(reveal), enabled = interactive) {
            Icon(Icons.Outlined.Close, stringResource(R.string.page_search_clear), Modifier.size(19.dp))
        }
    }) { children, limits ->
        val width = limits.maxWidth
        val pad = 8.dp.roundToPx()
        val inner = (width - 2 * pad).coerceAtLeast(0)
        val row = ChatFieldMetrics.SingleRowHeight.roundToPx().coerceAtMost(limits.maxHeight)
        val loose = Constraints(maxWidth = inner, maxHeight = row)
        val buttons = children[1].measure(loose)
        val number = children[3].measure(loose.copy(maxWidth = minOf(64.dp.roundToPx(), inner / 6)))
        val matchSpace = (inner - buttons.width - number.width - pad).coerceAtLeast(0)
        val matches = children[2].measure(loose.copy(maxWidth = matchSpace))
        val clear = children.getOrNull(4)?.measure(loose)
        // Keep the prompt clear of the total until the rows have separated vertically.
        val folded = maxOf(ChatFieldMetrics.FoldedTextStart, number.width.toDp() + 10.dp)
        val start = lerp(folded, 15.dp, toolbar).roundToPx()
        val end = if (clear != null) pad + clear.width else lerp(folded, 16.dp, reveal).roundToPx()
        val textWidth = (width - start - end).coerceAtLeast(1)
        val rise = minOf((47.75.dp * toolbar).roundToPx(), (limits.maxHeight - row).coerceAtLeast(0))
        val field = children[0].measure(Constraints(minWidth = textWidth, maxWidth = textWidth,
            maxHeight = limits.maxHeight - rise))
        val height = limits.constrainHeight(field.height + rise)
        layout(width, height) {
            // The parent already fades the controls. A second offscreen buffer for
            // the caption can miss its first translucent frame when reversing.
            field.placeRelativeWithLayer(start, 0) {
                alpha = captionAlpha
                compositingStrategy = CompositingStrategy.ModulateAlpha
            }
            buttons.placeRelative(pad, height - row + (row - buttons.height) / 2)
            number.placeRelative(width - pad - number.width, height - row + (row - number.height) / 2)
            matches.placeRelative(width - 2 * pad - number.width - matches.width, height - row + (row - matches.height) / 2)
            clear?.placeRelative(width - pad - clear.width, (5.dp * toolbar).roundToPx())
        }
    }
}

@Composable
private fun TimelineSearchIcon() {
    // The editor already announces search. Keep its leading inset during a swipe between pages.
    Box(Modifier
        .size(ChatFieldMetrics.FoldedTextStart - 8.dp, ChatFieldMetrics.SingleRowHeight)
        .testTag("page-search-icon").padding(end = 8.dp, top = 8.dp, bottom = 8.dp),
        contentAlignment = Alignment.Center) {
        Icon(Icons.Outlined.Search, null, Modifier.size(21.dp), tint = MaterialTheme.colorScheme.composerControlInk)
    }
}

// The count scales with the system font until it runs out of space between the
// two directions. Even on a narrow dock, retain every digit of the result.
@Composable
private fun countSizing(maximum: TextUnit): TextAutoSize {
    val minimum = with(LocalDensity.current) { 8.dp.toSp().value.coerceAtMost(9f).sp }
    return TextAutoSize.StepBased(minimum, maximum, .5.sp)
}

@Composable
private fun TimelineTotal(total: Int, filtering: Boolean) {
    val colors = MaterialTheme.colorScheme
    val label = total.toString()
    Box(Modifier.testTag("page-search-total")
        .clearAndSetSemantics { text = AnnotatedString(label) }
        .widthIn(min = 32.dp).height(28.dp).background(colors.onSurface.copy(alpha = .08f), CircleShape)
        .padding(horizontal = 5.dp), contentAlignment = Alignment.Center) {
        Text(label, if (filtering) Modifier else Modifier.testTag("page-search-count"),
            maxLines = 1, lineHeight = 1.2.em, color = colors.onSurfaceVariant,
            style = MaterialTheme.typography.labelMediumEmphasized.copy(fontFeatureSettings = "tnum", letterSpacing = 0.sp),
            autoSize = countSizing(12.sp))
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun TimelineMatches(search: ThreadPageSearch, active: Boolean) {
    val colors = MaterialTheme.colorScheme
    val available = search.matches.isNotEmpty()
    Row(horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
        verticalAlignment = Alignment.CenterVertically) {
        MatchButton(previous = true, active = active, available = available) { search.step(-1) }
        Box(Modifier.weight(1f, fill = false).widthIn(min = 32.dp).height(32.dp)
            .background(colors.onSurface.copy(alpha = .08f), RoundedCornerShape(5.dp)).padding(horizontal = 3.dp),
            contentAlignment = Alignment.Center) {
            val pending = search.checking
            val label = stringResource(R.string.timeline_filter_pending)
            Text(if (pending) "…" else "${search.position + 1}/${search.matches.size}",
                Modifier.testTag("page-search-count").semantics { if (pending) contentDescription = label },
                maxLines = 1, lineHeight = 1.2.em, color = colors.onSurface,
                style = MaterialTheme.typography.labelLargeEmphasized.copy(fontFeatureSettings = "tnum", letterSpacing = 0.sp),
                autoSize = countSizing(14.sp))
        }
        MatchButton(previous = false, active = active, available = available) { search.step(1) }
    }
}

// Keep a circular ripple in the taller row. Lock input during a drag without
// dimming the preview. Only an unavailable action should look disabled.
@Composable
internal fun TimelineControlButton(
    onClick: () -> Unit,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    highlighted: Boolean = false,
    compact: Boolean = false,
    available: Boolean = true,
    content: @Composable () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val slot = if (compact) Modifier.size(32.dp)
        else Modifier.size(40.dp, ChatFieldMetrics.SingleRowHeight).padding(vertical = 4.dp)
    val fill = if (highlighted) colors.onSurface.copy(alpha = if (available) .10f else .055f)
        else Color.Transparent
    IconButton(onClick = onClick, enabled = enabled && available, modifier = modifier.then(slot), shape = CircleShape,
        colors = IconButtonDefaults.iconButtonColors(
            contentColor = colors.composerControlInk,
            disabledContentColor = if (available) colors.composerControlInk else colors.onSurface.copy(alpha = .38f),
            containerColor = fill, disabledContainerColor = fill),
        content = content)
}

@Composable
private fun MatchButton(previous: Boolean, active: Boolean, available: Boolean, onClick: () -> Unit) {
    TimelineControlButton(onClick, active, highlighted = true, compact = true, available = available) {
        Icon(if (previous) Icons.Outlined.KeyboardArrowUp else Icons.Outlined.KeyboardArrowDown,
            stringResource(if (previous) R.string.page_search_previous else R.string.page_search_next),
            Modifier.size(22.dp))
    }
}

@Composable
internal fun composerHintColor(): Color {
    val colors = MaterialTheme.colorScheme
    return if (colors.darkChatPanel) HubStyle.ComposerHint else colors.onSurfaceVariant
}

// Inside the glyphs only, remove the photo's saturation and lift the resulting
// gray by a fixed amount. Glass over black matches the solid face, so this keeps
// the original hint there and lets it brighten over photos without a colour cast.
internal fun Modifier.glassPromptInk(face: Color?): Modifier = if (face == null) this else drawWithCache {
    val bounds = Rect(Offset.Zero, size)
    val neutral = Paint().apply { blendMode = BlendMode.Saturation }
    val lift = Paint().apply {
        // Use the same luma weights as Saturation blending.
        val delta = (HubStyle.ComposerHint.red - (.30f * face.red + .59f * face.green + .11f * face.blue))
            .coerceAtLeast(0f)
        colorFilter = ColorFilter.tint(Color(delta, delta, delta))
        blendMode = BlendMode.Plus
    }
    onDrawWithContent {
        drawContext.canvas.withSaveLayer(bounds, neutral) { drawContent() }
        drawContext.canvas.withSaveLayer(bounds, lift) { drawContent() }
    }
}

/** Keep one editor and one material through IME and Timeline transitions.
 * Only a panel covering the editor needs to become opaque. */
@Composable
internal fun MorphingComposerSurface(modifier: Modifier, editorGestures: Modifier, extraInset: Dp,
    shape: Shape, backdrop: ChatBackdrop?, panelProgress: Float, fraction: Float, searching: Boolean,
    hasSearch: Boolean, search: @Composable () -> Unit, home: @Composable () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val fill = colors.surfaceContainerHigh
    val glass = backdrop.takeIf { LocalMessageStyle.current.blueGlassHeader && panelProgress < 1f }
    val solid = if (glass != null) panelProgress.coerceIn(0f, 1f) else 1f
    val dark = colors.darkChatPanel
    val ink = if (dark) HubStyle.DarkChatInk else colors.onSurface
    ComposerFrame(modifier, extraInset) {
        Box(Modifier.fillMaxWidth(), propagateMinConstraints = true) {
            if (glass != null) ChatFinish(glass, shape, fill, editor = true)
            Surface(Modifier.fillMaxWidth().testTag("composer-capsule").then(editorGestures),
                shape = shape, color = fill.copy(alpha = solid), contentColor = ink) {
                if (!hasSearch) {
                    home()
                    return@Surface
                }
                val showHome = !searching || fraction < 1f
                val showSearch = searching || fraction > 0f
                Layout(content = {
                    if (showHome) Box(propagateMinConstraints = true) { home() }
                    if (showSearch) Box(propagateMinConstraints = true) { TimelineTheme(colors, search) }
                }) { children, limits ->
                    val editor = if (showHome) children.first().measure(limits) else null
                    val field = if (showSearch) children.last().measure(limits) else null
                    val height = when {
                        editor == null -> requireNotNull(field).height
                        field == null -> editor.height
                        else -> androidx.compose.ui.util.lerp(editor.height, field.height, fraction)
                    }
                    layout(limits.maxWidth, height) {
                        // Never paint the two strings on top of one another. The magnifier
                        // takes over between the two captions, even if the swipe pauses.
                        // A separate translucent buffer would blend the hint against transparent black.
                        editor?.placeRelativeWithLayer(0, 0) {
                            alpha = (1f - 2f * fraction).coerceAtLeast(0f)
                            if (dark && glass != null) compositingStrategy = CompositingStrategy.ModulateAlpha
                        }
                        field?.placeRelativeWithLayer(0, height - field.height) {
                            alpha = (2f * fraction - .5f).coerceIn(0f, 1f)
                            if (dark && glass != null) compositingStrategy = CompositingStrategy.ModulateAlpha
                        }
                    }
                }
            }
        }
    }
}
