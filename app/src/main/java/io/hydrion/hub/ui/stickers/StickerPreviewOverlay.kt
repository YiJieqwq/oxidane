package io.hydrion.hub.ui.stickers

import android.graphics.Bitmap
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.lerp
import androidx.compose.ui.window.DialogProperties
import io.hydrion.hub.R
import io.hydrion.hub.stickers.Sticker
import io.hydrion.hub.stickers.StickerFormat
import io.hydrion.hub.ui.chrome.ChatHeaderLayout

@Composable
internal fun StickerPreviewOverlay(
    vm: StickerViewModel, item: Sticker, menu: Boolean, editing: Boolean, panelHeightPx: Int,
    edit: () -> Unit, dismiss: () -> Unit, save: (String) -> Unit,
    saveOriginal: () -> Unit, star: () -> Unit, inChat: Boolean,
    stage: (() -> Unit)?, viewPack: () -> Unit, remove: () -> Unit,
) {
    val visible = remember { Animatable(0f) }
    LaunchedEffect(Unit) { visible.animateTo(1f, tween(150)) }
    val controls by animateFloatAsState(if (menu) 1f else 0f, tween(150), label = "Sticker commands")
    val title = stringResource(R.string.sticker_peek_menu)
    val caption = if (menu) vm.caption(item.key) else ""
    val captionAction = if (caption.isEmpty()) R.string.sticker_peek_add_caption else R.string.sticker_peek_edit
    Box(Modifier.fillMaxSize().testTag("sticker-peek").semantics { paneTitle = title }
        .clickable(remember { MutableInteractionSource() }, null,
            onClickLabel = stringResource(R.string.sticker_close), onClick = dismiss)) {
        Spacer(Modifier.matchParentSize().drawBehind {
            drawRect(Color.Black, alpha = visible.value * lerp(.16f, .55f, controls))
        })
        val panel = with(LocalDensity.current) { panelHeightPx.toDp() }
        val bottom = WindowInsets.safeDrawing.asPaddingValues().calculateBottomPadding()
        BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 10.dp, vertical = 6.dp)) {
            val landscape = maxWidth >= 480.dp && maxWidth > maxHeight
            val preferred = minOf(224.dp, maxWidth * .56f, maxHeight * if (landscape) .49f else .30f)
            // Use the space above the dock. Keep the symbol below the unblurred
            // chat header, and let a long menu scroll without moving the art.
            val top = maxHeight * .075f
            val header = ChatHeaderLayout.ActionSize + ChatHeaderLayout.TopPadding
            val room = maxHeight - (panel - bottom).coerceAtLeast(0.dp) - maxOf(top, header)
            // Apply the same fraction on the limiting axis. A very tall keyboard
            // should never shrink the artwork to the size of a thumbnail.
            val side = if (landscape) preferred else (room * .56f).coerceIn(preferred * (2f / 3f), preferred)
            val clearance = if (landscape) 0.dp else (header - top).coerceAtLeast(0.dp)
            val menuWidth = minOf(maxWidth, (maxWidth * .67f).coerceIn(242.dp, 296.dp))
            val art = @Composable {
                StickerPeekArt(vm, item, side, clearance,
                    Modifier.graphicsLayer {
                        alpha = visible.value
                        scaleX = .72f + .28f * visible.value
                        scaleY = scaleX
                    })
            }
            val commands = @Composable {
                if (menu) {
                    Column(Modifier.width(menuWidth).graphicsLayer {
                        alpha = controls
                        translationY = (1f - controls) * -8.dp.toPx()
                    }.clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surfaceContainer.copy(.97f))
                        .padding(vertical = 4.dp).testTag("sticker-peek-menu")) {
                        if (stage != null) Command("stage", Icons.Outlined.Add, R.string.sticker_peek_stage, action = stage)
                        Command("edit", Icons.Outlined.EditNote, captionAction, action = edit)
                        val favorite = item.key in vm.favorites
                        Command("favorite", if (favorite) Icons.Outlined.Star else Icons.Outlined.StarOutline,
                            if (favorite) R.string.sticker_peek_unfavorite else R.string.sticker_peek_favorite, action = star)
                        Command("set", Icons.Outlined.GridView, R.string.sticker_peek_set, action = viewPack)
                        Command("export", Icons.Outlined.Download, R.string.sticker_export, action = saveOriginal)
                        Command("modify", Icons.Outlined.Edit, R.string.sticker_peek_modify, enabled = false) { }
                        HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(.1f))
                        Command("remove", if (inChat) Icons.Outlined.RemoveCircleOutline else Icons.Outlined.DeleteOutline,
                            if (inChat) R.string.sticker_peek_unstage else R.string.sticker_peek_remove,
                            color = Color(0xFFFF6A63), enabled = inChat || vm.transfer == null, action = remove)
                    }
                }
            }
            if (landscape) {
                Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f).verticalScroll(rememberScrollState()),
                        horizontalAlignment = Alignment.CenterHorizontally) { art() }
                    if (menu) Column(Modifier.weight(1f).verticalScroll(rememberScrollState()),
                        horizontalAlignment = Alignment.CenterHorizontally) { commands() }
                }
            } else {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(top = top),
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    art()
                    Spacer(Modifier.height(10.dp))
                    commands()
                }
            }
        }
    }
    if (editing) CaptionEditor(caption, captionAction, save, dismiss)
}

// Use only the cached, software-decoded still. Move the symbol into clear space
// without cropping the sticker or chasing a changing video frame.
private fun Bitmap.clearTopFraction(centerOnly: Boolean): Float {
    val rows = height / 8
    if (!hasAlpha() || rows == 0) return 0f
    val left = if (centerOnly) width / 4 else 0
    val span = width - 2 * left
    val pixels = IntArray(span * rows)
    getPixels(pixels, 0, span, left, 0, span, rows)
    val first = pixels.indexOfFirst { it ushr 24 != 0 }
    return (if (first < 0) rows else first / span) / height.toFloat()
}

@Composable
private fun StickerPeekArt(vm: StickerViewModel, item: Sticker, side: Dp, clearance: Dp, modifier: Modifier) {
    val name = if (item.number > 0) stringResource(R.string.sticker_preview, item.number, item.emoji)
        else stringResource(R.string.sticker_local)
    val colors = MaterialTheme.colorScheme
    var failed by remember(item.key) { mutableStateOf(false) }
    val poster = remember(vm, item) { vm.cachedLocalPreview(item) }
    val still = poster?.takeUnless { item.format.hasPlaybackPreview }
    val aspect = when {
        still != null -> still.width.toFloat() / still.height
        item.width > 0 && item.height > 0 -> item.width.toFloat() / item.height
        else -> 1f
    }
    val height = (side / aspect.coerceAtLeast(1f)).coerceAtLeast(1.dp)
    val shadow = Shadow(Color.Black.copy(.85f), blurRadius = 8f)
    Column(modifier.widthIn(max = 340.dp).fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        if (item.emoji.isNotBlank()) {
            val symbol = with(LocalDensity.current) { 36.sp.toDp() }
            val padding = remember(still, item.emoji, side, symbol) {
                val single = item.emoji.codePointCount(0, item.emoji.length) == 1
                val centerOnly = single && symbol <= minOf(side, height * aspect) / 2
                minOf(24.dp, height * (still?.clearTopFraction(centerOnly) ?: 0f))
            }
            Text(item.emoji, Modifier.padding(top = (clearance - padding).coerceAtLeast(0.dp))
                .offset(y = padding).testTag("sticker-peek-emoji"),
                fontSize = 28.sp, lineHeight = 30.sp, maxLines = 1, style = LocalTextStyle.current.copy(shadow = shadow))
        } else Spacer(Modifier.height(clearance))
        Box(Modifier.size(side, height).testTag("sticker-peek-image"), contentAlignment = Alignment.Center) {
            key(item.key) {
                StickerPreviewMedia(vm, item, name, placeholder = poster) { failed = true }
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(stringResource(R.string.sticker_peek_file, item.format.extension.uppercase(),
            item.width, item.height, item.size),
            Modifier.testTag("sticker-peek-details").background(colors.surface, CircleShape)
                .padding(horizontal = 13.dp, vertical = 7.dp),
            fontSize = 12.sp, lineHeight = 16.sp, textAlign = TextAlign.Center, color = colors.onSurface)
        if (failed || item.format == StickerFormat.Animated) {
            Text(stringResource(if (failed) R.string.sticker_clip else R.string.sticker_tgs_hint),
                Modifier.padding(top = 4.dp).background(colors.surface, RoundedCornerShape(12.dp))
                    .padding(horizontal = 10.dp, vertical = 4.dp),
                color = colors.onSurface, textAlign = TextAlign.Center, fontSize = 12.sp, lineHeight = 17.sp)
        }
    }
}

@Composable
private fun Command(
    name: String, icon: ImageVector, label: Int, enabled: Boolean = true,
    color: Color = MaterialTheme.colorScheme.onSurface, action: () -> Unit,
) {
    val ink = if (enabled) color else color.copy(.38f)
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("sticker-peek-$name")
        .clickable(enabled = enabled, role = Role.Button, onClick = action)
        .padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(21.dp), tint = ink)
        Text(stringResource(label), Modifier.padding(start = 14.dp), color = ink, fontSize = 15.sp, lineHeight = 20.sp)
    }
}

private const val CAPTION_LIMIT = 320

@Composable
private fun CaptionEditor(initial: String, title: Int, save: (String) -> Unit, dismiss: () -> Unit) {
    var text by remember { mutableStateOf(initial) }
    // Preserve the complete pasted string so a user can fix it without splitting emoji.
    val count = text.codePointCount(0, text.length)
    val valid = count <= CAPTION_LIMIT
    val focus = remember { FocusRequester() }
    // Match the message editor. Platform wrap-content sizing can repeatedly
    // remeasure a multiline editor and its actions at competing widths.
    AlertDialog(onDismissRequest = dismiss, properties = DialogProperties(usePlatformDefaultWidth = false),
        modifier = Modifier.padding(horizontal = 16.dp), containerColor = MaterialTheme.colorScheme.surfaceContainer,
        title = { Text(stringResource(title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(text, { text = it },
                    modifier = Modifier.fillMaxWidth().focusRequester(focus).testTag("sticker-peek-input"),
                    minLines = 2, maxLines = 5, isError = !valid,
                    placeholder = { Text(stringResource(R.string.sticker_peek_optional)) },
                    trailingIcon = {
                        if (text.isNotEmpty()) IconButton({ text = "" }, Modifier.testTag("sticker-peek-clear")) {
                            Icon(Icons.Outlined.Clear, stringResource(R.string.sticker_peek_clear))
                        }
                    })
                Text(stringResource(R.string.sticker_peek_count, count, CAPTION_LIMIT),
                    Modifier.fillMaxWidth().padding(vertical = 4.dp).testTag("sticker-peek-count"),
                    textAlign = TextAlign.End, style = MaterialTheme.typography.bodySmall,
                    color = if (valid) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error)
                Text(stringResource(R.string.sticker_peek_disclosure), style = MaterialTheme.typography.bodySmall)
            }
            LaunchedEffect(Unit) { focus.requestFocus() }
        },
        confirmButton = {
            TextButton({
                if (text.codePointCount(0, text.length) <= CAPTION_LIMIT) save(text)
            }, Modifier.testTag("sticker-peek-save"), enabled = valid) { Text(stringResource(R.string.sticker_apply)) }
        },
        dismissButton = {
            TextButton(dismiss, Modifier.testTag("sticker-peek-cancel")) { Text(stringResource(R.string.sticker_cancel)) }
        })
}
