package io.hydrion.hub.ui.composer

import androidx.annotation.StringRes
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.platform.*
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import io.hydrion.hub.R
import io.hydrion.hub.ui.ThreadPageSearch
import io.hydrion.hub.ui.theme.HubShapes
import io.hydrion.hub.ui.theme.HubStyle
import io.hydrion.hub.ui.theme.chatControlEdge
import io.hydrion.hub.ui.theme.forChatText

internal object ChatFieldMetrics {
    val FoldedTextStart = 48.dp
    val SingleRowHeight = 48.dp
    const val MaxLines = 5
    fun restingInset(nonempty: Float) = lerp(34.dp, 35.dp, nonempty)
    fun dockGap(inset: Dp, navigation: Dp) = (inset - navigation).coerceAtLeast(8.dp)
}

private enum class FieldSlot { Leading, Trailing, Editor }

/** A single editor session in both layouts. Only the text moves onto the row above the controls. */
@Composable
internal fun AdaptiveComposerField(value: TextFieldValue, style: TextStyle, multiline: Boolean, widthToGain: Dp,
    leading: @Composable () -> Unit, trailing: @Composable () -> Unit, editor: @Composable (Int) -> Unit) {
    val measurer = rememberTextMeasurer()
    SubcomposeLayout(Modifier.fillMaxWidth().animateContentSize(alignment = Alignment.BottomCenter)) { limits ->
        val row = ChatFieldMetrics.SingleRowHeight.roundToPx().coerceAtMost(limits.maxHeight)
        val pad = 8.dp.roundToPx()
        val inner = (limits.maxWidth - 2 * pad).coerceAtLeast(0)
        val loose = Constraints(maxWidth = inner, maxHeight = row)
        val icon = subcompose(FieldSlot.Leading, leading).single().measure(loose)
        val actions = subcompose(FieldSlot.Trailing, trailing).single().measure(loose.copy(maxWidth = (inner - icon.width).coerceAtLeast(0)))
        val inline = (inner - icon.width - actions.width).coerceAtLeast(1)
        val capacity = inline + widthToGain.roundToPx()
        val stack = value.text.isNotEmpty() && (value.text.contains('\n') || measurer.measure(value.text, style,
            maxLines = 1, overflow = TextOverflow.Ellipsis, constraints = Constraints(maxWidth = capacity)).hasVisualOverflow)
        val textInset = if (stack) icon.width else 0
        val textWidth = if (stack) (inner - textInset - pad).coerceAtLeast(1) else inline
        val top = if (stack) 10.dp.roundToPx() else 0
        val available = if (stack) (limits.maxHeight - row - top).coerceAtLeast(0) else row
        val field = subcompose(FieldSlot.Editor) { editor(if (stack && multiline) ChatFieldMetrics.MaxLines else 1) }
            .single().measure(Constraints(minWidth = textWidth, maxWidth = textWidth, maxHeight = available))
        val height = limits.constrainHeight(if (stack) top + field.height + row else row)
        layout(limits.maxWidth, height) {
            icon.placeRelative(pad, height - row + (row - icon.height) / 2)
            actions.placeRelative(limits.maxWidth - pad - actions.width, height - row + (row - actions.height) / 2)
            field.placeRelative(pad + if (stack) textInset else icon.width, if (stack) top else (row - field.height) / 2)
        }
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
            TimelineSearchField(search, hintRes, totalItems, opened, if (height > 0) (side - HubStyle.ExpandedChatComposerInset) * 2 else 0.dp,
                active = true, transferFocus = transferFocus)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TimelineSearchField(search: ThreadPageSearch, @StringRes hintRes: Int, totalItems: Int, opened: Float,
    widthToGain: Dp, active: Boolean, transferFocus: Boolean) {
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
    val style = MaterialTheme.typography.bodyLarge.forChatText().copy(letterSpacing = .1.sp, color = ink)
    AdaptiveComposerField(search.input, style, opened >= .99f, widthToGain,
        leading = {
            IconButton({ fieldFocus.requestFocus(); keyboard?.show() }, Modifier.size(ChatFieldMetrics.FoldedTextStart - 8.dp, ChatFieldMetrics.SingleRowHeight)
                .testTag("page-search-icon"), enabled = active) {
                Icon(Icons.Outlined.Search, hint, Modifier.size(23.dp))
            }
        }, trailing = {
            // A first visit binds the search index at settlement. An unbound count is not zero.
            val showCount = active || search.items.isNotEmpty()
            Row(Modifier.alpha(if (showCount) 1f else 0f), verticalAlignment = Alignment.CenterVertically) {
                if (search.needle.isEmpty()) Text(totalItems.toString(), Modifier.padding(horizontal = 8.dp).testTag("page-search-count"),
                    fontSize = 12.sp)
                else {
                    IconButton({ search.step(-1) }, Modifier.width(36.dp), enabled = active && search.matches.isNotEmpty()) {
                        Icon(Icons.Outlined.KeyboardArrowUp, stringResource(R.string.page_search_previous))
                    }
                    Text("${search.position + 1}/${search.matches.size}", Modifier.testTag("page-search-count"),
                        style = MaterialTheme.typography.labelLarge, maxLines = 1)
                    IconButton({ search.step(1) }, Modifier.width(36.dp), enabled = active && search.matches.isNotEmpty()) {
                        Icon(Icons.Outlined.KeyboardArrowDown, stringResource(R.string.page_search_next))
                    }
                }
                if (search.input.text.isNotEmpty()) IconButton({ search.edit(TextFieldValue()) }, Modifier.width(36.dp), enabled = active) {
                    Icon(Icons.Outlined.Close, stringResource(R.string.page_search_clear), Modifier.size(19.dp))
                }
            }
        }) { lines ->
        LaunchedEffect(active) { if (active && transferFocus) fieldFocus.requestFocus() }
        if (!active) {
            Text(search.input.text.ifEmpty { hint }, Modifier.fillMaxWidth(), style = style,
                color = if (search.input.text.isEmpty()) HubStyle.ComposerHint else ink,
                maxLines = lines, overflow = TextOverflow.Ellipsis)
        } else BasicTextField(search.input, search::edit,
            Modifier.fillMaxWidth().testTag("page-search-editor").focusRequester(fieldFocus).onFocusChanged { search.focused = it.isFocused }
                .semantics { contentDescription = hint }, textStyle = style, maxLines = lines,
            cursorBrush = SolidColor(colors.primary), decorationBox = { input ->
                Box(Modifier.fillMaxWidth().heightIn(min = if (lines == 1) 40.dp else 24.dp),
                    contentAlignment = Alignment.CenterStart) {
                    if (search.input.text.isEmpty()) Text(hint, style = style, color = HubStyle.ComposerHint,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    input()
                }
            })
    }
}


internal val EnvironmentStripHeight = 36.dp
private val StripOverlap = 10.dp

@Composable
internal fun ComposerEnvironment(name: String?, modifier: Modifier) {
    val title = stringResource(R.string.panel_work)
    val label = name ?: stringResource(R.string.panel_unbound)
    val colors = MaterialTheme.colorScheme
    val darkChat = colors.darkChatPanel
    Surface(
        modifier = modifier.fillMaxWidth().padding(horizontal = 10.dp),
        color = if (darkChat) HubStyle.Raised else colors.surfaceContainerHighest,
        contentColor = if (darkChat) HubStyle.DarkChatInk else colors.onSurface,
        shape = RoundedCornerShape(topStart = 14.dp, topEnd = 14.dp),
    ) {
        Row(Modifier.padding(bottom = StripOverlap).testTag("composer-environment")
            .clearAndSetSemantics { contentDescription = "$title, $label" }
            .heightIn(min = EnvironmentStripHeight).padding(horizontal = 14.dp, vertical = 7.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(painterResource(R.drawable.ic_header_environment), null, Modifier.size(16.dp))
            Text(label, fontSize = 13.sp, lineHeight = 18.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** The picker, message fades and insets see one dock, including the exposed part of the strip. */
@Composable
internal fun MorphingComposerSurface(modifier: Modifier, environment: @Composable () -> Unit, darkChat: Boolean,
    shape: Shape, color: Color, fraction: Float, searching: Boolean,
    hasSearch: Boolean, search: @Composable () -> Unit, home: @Composable () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val edge = if (darkChat) Modifier.chatControlEdge(shape) else Modifier.border(.66.dp, HubStyle.ComposerBorder, shape)
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(-StripOverlap)) {
        environment()
        Surface(Modifier.fillMaxWidth().testTag("composer-capsule").then(edge), shape = shape, color = color,
            contentColor = if (darkChat) HubStyle.DarkChatInk else colors.onSurface) {
            if (!hasSearch) {
                home()
                return@Surface
            }
            val showHome = !searching || fraction < 1f
            val showSearch = searching || fraction > 0f
            Layout(content = {
                if (showHome) Box(propagateMinConstraints = true) { home() }
                if (showSearch) Box(propagateMinConstraints = true) { search() }
            }) { children, limits ->
                val editor = if (showHome) children.first().measure(limits) else null
                val field = if (showSearch) children.last().measure(limits) else null
                val height = when {
                    editor == null -> requireNotNull(field).height
                    field == null -> editor.height
                    else -> androidx.compose.ui.util.lerp(editor.height, field.height, fraction)
                }
                layout(limits.maxWidth, height) {
                    // Hand off the two captions late, without drawing two legible strings atop each other.
                    editor?.placeRelativeWithLayer(0, 0) { alpha = ((.88f - fraction) / .26f).coerceIn(0f, 1f) }
                    field?.placeRelativeWithLayer(0, height - field.height) { alpha = ((fraction - .84f) / .16f).coerceIn(0f, 1f) }
                }
            }
        }
    }
}
