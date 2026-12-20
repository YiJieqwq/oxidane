package io.hydrion.hub.ui.stickers

import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.maxLengthTrim
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.hydrion.hub.R
import kotlinx.coroutines.launch

private val defaults = "😂 😘 ❤️ 😍 😊 😁 👍 ☺️ 😔 😄 😭 💋 😒 😳 😜 🙈 😉 😃 😢 😝 😱 😡 😏 😞 😅 😚 🙊 😌 😀 😋 😆 👌 😐 🐶".split(" ")

@Composable
internal fun EmojiPage(
    vm: StickerViewModel, scroll: PanelScroll, choose: (String) -> Unit,
    search: () -> Unit, settings: () -> Unit, darkGlass: Boolean,
) {
    val colors = MaterialTheme.colorScheme
    val grid = rememberLazyGridState()
    val scope = rememberCoroutineScope()
    val rows = remember(vm.emoji) {
        // Don't move a key while typing. Rebuild recents on the next visit.
        val all = vm.emoji.associateBy { it.emoji }
        val recent = vm.recentEmoji
        val latest = (recent + defaults).distinct().take(maxOf(defaults.size, recent.size)).mapNotNull { value ->
            all[value] ?: vm.emoji.firstOrNull { value in it.variants }?.let { base ->
                base.copy(emoji = value, variants = listOf(base.emoji) + (base.variants - value))
            } ?: if (all.isEmpty()) EmojiEntry(0, value, value, value, "", emptyList()) else null
        }
        val groups = vm.emoji.groupBy { it.group }
        listOf(latest) + (0..8).map { groups[it].orEmpty() }
    }
    val starts = remember(rows) {
        // Search occupies the first full span. Subsequent groups start with a heading.
        rows.runningFold(0) { index, row -> index + row.size + 1 }.dropLast(1)
    }
    val current by remember(starts, grid) { derivedStateOf { starts.indexOfLast { it <= grid.firstVisibleItemIndex } } }
    Box(Modifier.fillMaxSize()) {
        EmojiGrid(Modifier.nestedScroll(scroll.gridConnection(StickerTab.Emoji, grid)), grid) {
            item(span = { GridItemSpan(maxLineSpan) }, contentType = "search") {
                SearchBar(Modifier.testTag("emoji-search").clickable(onClick = search), darkGlass) {
                    Icon(Icons.Outlined.Search, null, Modifier.padding(horizontal = 8.dp).size(20.dp))
                    SearchHint()
                }
            }
            rows.forEachIndexed { section, entries ->
                if (section != 0) item(span = { GridItemSpan(maxLineSpan) }, contentType = "heading") {
                    Text(stringResource(emojiSections[section].first),
                        Modifier.heightIn(min = 27.dp).padding(start = 10.dp, top = 4.dp, bottom = 3.dp),
                        color = colors.onSurfaceVariant,
                        fontSize = 15.sp, lineHeight = 20.sp,
                        fontWeight = FontWeight.Medium)
                }
                items(entries.size, key = { "$section-$it" }) { EmojiButton(entries[it], choose) }
            }
        }
        Box(Modifier.emojiCategoryStrip(scroll, grid)) {
            PanelCategories(emojiSections.size, current, "emoji-group", select = { pos ->
                scroll.reveal()
                scope.launch {
                    if (kotlin.math.abs(grid.firstVisibleItemIndex - starts[pos]) > 9 * grid.layoutInfo.maxSpan)
                        grid.scrollToItem(starts[pos])
                    else grid.animateScrollToItem(starts[pos])
                }
            }, actions = {
                IconButton(onClick = settings, modifier = Modifier.size(width = 40.dp, height = 36.dp)) {
                    Icon(Icons.Outlined.Settings, stringResource(R.string.sticker_options),
                        Modifier.size(22.dp), tint = colors.onSurfaceVariant)
                }
            }) { pos, tint ->
                val (name, icon) = emojiSections[pos]
                Icon(icon, stringResource(name), Modifier.size(24.dp), tint = tint)
            }
        }
    }
}

@Composable
private fun EmojiGrid(
    modifier: Modifier,
    grid: LazyGridState,
    search: Boolean = false,
    content: LazyGridScope.() -> Unit,
) {
    val tablet = LocalConfiguration.current.smallestScreenWidthDp >= 600
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val columns = (maxWidth / (if (tablet) 60.dp else 45.dp)).toInt().coerceAtLeast(1)
        LazyVerticalGrid(GridCells.Fixed(columns), state = grid,
            modifier = Modifier.fillMaxSize().testTag(if (search) "emoji-results" else "emoji-grid"),
            contentPadding = PaddingValues(start = 5.dp, end = 5.dp,
                top = if (search) 0.dp else 36.dp, bottom = if (search) 10.dp else 52.dp + panelNavigationInset),
            content = content)
    }
}

@Composable
private fun EmojiButton(entry: EmojiEntry, choose: (String) -> Unit) {
    var variants by remember(entry) { mutableStateOf(false) }
    val config = LocalConfiguration.current
    val label = if (config.locales[0].language == "zh") entry.chinese else entry.english
    // The platform emoji font has a wider painted box than its nominal type size.
    val size = with(LocalDensity.current) { (if (config.smallestScreenWidthDp >= 600) 34.dp else 28.dp).toSp() }
    Box(Modifier.aspectRatio(1f).clip(CircleShape).semantics { contentDescription = label }
        .testTag("emoji-${entry.emoji}")
        .panelKey(
            holdLabel = stringResource(R.string.sticker_variants),
            onHold = if (entry.variants.isEmpty()) null else ({ variants = true }),
            onClick = { choose(entry.emoji) },
        ), contentAlignment = Alignment.Center) {
        Text(entry.emoji, fontSize = size, lineHeight = size * 1.25, maxLines = 1)
        if (variants) {
            DropdownMenu(expanded = true, onDismissRequest = { variants = false },
                containerColor = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(22.dp)) {
                (listOf(entry.emoji) + entry.variants).chunked(6).forEach { row ->
                    Row(Modifier.padding(horizontal = 4.dp)) {
                        row.forEach { value ->
                            Box(Modifier.size(40.dp).clip(CircleShape).clickable {
                                variants = false
                                choose(value)
                            }, contentAlignment = Alignment.Center) {
                                Text(value, fontSize = with(LocalDensity.current) { 26.dp.toSp() }, maxLines = 1)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SearchBar(modifier: Modifier, darkGlass: Boolean = false, content: @Composable RowScope.() -> Unit) {
    val colors = MaterialTheme.colorScheme
    // Limit bright highlights locally without dimming the grid or the separate search dialog.
    val field = if (darkGlass) colors.surfaceContainerHigh.copy(alpha = .72f) else colors.surfaceContainerHigh
    val ink = colors.onSurfaceVariant
    val shape = MaterialTheme.shapes.large
    CompositionLocalProvider(LocalContentColor provides ink) {
        Row(Modifier.fillMaxWidth().padding(start = 5.dp, end = 5.dp, top = 6.dp, bottom = 8.dp)
            .height(36.dp).clip(shape).background(field).then(modifier),
            verticalAlignment = Alignment.CenterVertically, content = content)
    }
}

@Composable
private fun SearchHint() {
    Text(stringResource(R.string.sticker_search), fontSize = 16.sp, lineHeight = 21.sp, maxLines = 1,
        overflow = TextOverflow.Ellipsis)
}

/** The search field owns its IME in a separate window. Never replace the composer's input connection. */
@Composable
internal fun EmojiSearch(emoji: List<EmojiEntry>, choose: (String) -> Unit, close: () -> Unit) {
    val field = rememberTextFieldState()
    val term = field.text.toString()
    val focus = remember { FocusRequester() }
    val matches = remember(term, emoji) {
        val words = term.trim().split(Regex("\\s+"))
        if (term.isBlank()) emoji else emoji.filter { it.matches(words) }
    }
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false,
        decorFitsSystemWindows = false)) {
        val keyboard = LocalSoftwareKeyboardController.current
        Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.BottomCenter) {
            Spacer(Modifier.matchParentSize().clickable(remember { MutableInteractionSource() }, null, onClick = close)
                .clearAndSetSemantics {})
            Surface(Modifier.widthIn(max = 680.dp).fillMaxWidth().heightIn(max = 360.dp),
                shape = stickerPanelShape, color = stickerPanelSurface) {
                Column {
                    val colors = MaterialTheme.colorScheme
                    Box(Modifier.padding(horizontal = 5.dp, vertical = 4.dp)) {
                        SearchBar(Modifier) {
                            IconButton(close, Modifier.size(36.dp).testTag("emoji-search-back")) {
                                Icon(Icons.AutoMirrored.Outlined.ArrowBack, stringResource(R.string.sticker_close),
                                    Modifier.size(20.dp))
                            }
                            val label = stringResource(R.string.sticker_search)
                            BasicTextField(field, lineLimits = TextFieldLineLimits.SingleLine,
                                inputTransformation = InputTransformation.maxLengthTrim(96),
                                modifier = Modifier.weight(1f).focusRequester(focus).testTag("emoji-query")
                                    .semantics { contentDescription = label },
                                textStyle = TextStyle(fontSize = 16.sp, color = colors.onSurface),
                                cursorBrush = SolidColor(colors.primary),
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                                onKeyboardAction = { keyboard?.hide() },
                                decorator = { edit -> Box(contentAlignment = Alignment.CenterStart) {
                                    if (term.isEmpty()) SearchHint()
                                    edit()
                                } })
                            if (term.isNotEmpty()) IconButton({ field.clearText() }, Modifier.size(36.dp).testTag("emoji-clear")) {
                                Icon(Icons.Outlined.Close, stringResource(R.string.sticker_clear_query), Modifier.size(18.dp))
                            }
                        }
                    }
                    val grid = rememberLazyGridState()
                    LaunchedEffect(Unit) { focus.requestFocus() }
                    LaunchedEffect(term) { grid.requestScrollToItem(0) }
                    if (matches.isEmpty()) Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text(stringResource(R.string.sticker_empty_search), color = colors.onSurfaceVariant)
                    } else EmojiGrid(Modifier.weight(1f), grid, search = true) {
                        items(matches.size, key = { matches[it].emoji }) { EmojiButton(matches[it], choose) }
                    }
                }
            }
        }
    }
}
