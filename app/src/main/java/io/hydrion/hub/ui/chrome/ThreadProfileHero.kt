package io.hydrion.hub.ui.chrome

import android.os.Build
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.lerp
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.lerp as blend
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp as mix
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import io.hydrion.hub.R
import io.hydrion.hub.model.LocalAssistant
import io.hydrion.hub.ui.messages.LocalMessageStyle
import io.hydrion.hub.ui.messages.MessageTone
import io.hydrion.hub.ui.settings.AssistantTab
import io.hydrion.hub.ui.sidebar.AssistantAvatar
import io.hydrion.hub.ui.sidebar.AssistantMark
import io.hydrion.hub.ui.sidebar.hasAppMark

/** The entrance follows the source in window coordinates. Inside the page, the
 * finger controls height and the photo animates from the stretched round portrait. */
@Composable
internal fun ProfileHero(
    profile: ThreadProfileState, progress: () -> Float, assistant: LocalAssistant, title: String,
    top: Dp, side: Dp, glass: Boolean, collapse: ProfileCollapse, expansion: ProfileExpansion,
    photo: State<Float>, navigationOnCover: Boolean, frostedBar: Boolean,
    showMore: Boolean, onRename: (() -> Unit)?, onExpand: () -> Unit,
    configureAgent: ((AssistantTab) -> Unit)?, onSubagents: () -> Unit,
) {
    val wide = photo.value
    val cover = wide > 0f
    val colors = MaterialTheme.colorScheme
    val ink = blend(colors.onSurface, Color.White, wide)
    val density = LocalDensity.current
    var origin by remember { mutableStateOf(Offset.Zero) }
    var centerX by remember { mutableFloatStateOf(0f) }
    val cutout = WindowInsets.cutoutPath?.getBounds()
    BoxWithConstraints(Modifier.fillMaxWidth().zIndex(1f).testTag("profile-hero")
        .onSizeChanged { collapse.heroHeight = it.height }
        .offset { IntOffset(0, collapse.squeeze) }
        .onGloballyPositioned {
            origin = it.positionInRoot() + Offset(0f, collapse.consumed.toFloat())
            centerX = it.positionInWindow().x + it.size.width / 2f
        }) {
        val pull = expansion.fraction
        val extra = with(density) { expansion.stretchPx.toDp() }
        val minimum = mix(top + CompactProfileHeight, side, pull) + extra
        val circle = mix(minOf(96.dp, maxWidth * .3f), 138.dp, (pull * 3f).coerceAtMost(1f))
        val inset = top + 35.dp
        val round = with(density) {
            Rect(Offset((maxWidth - circle).toPx() / 2, inset.toPx()), Size(circle.toPx(), circle.toPx()))
        }
        // Keep the photo edge-to-edge while the visible window folds up.
        val diameter = mix(circle, side, wide)
        val camera = with(density) { profileCamera(cutout, centerX, top.toPx()) }
        val widthPx = with(density) { maxWidth.toPx() }
        val targetY = with(density) { inset.toPx() * (1f - wide) +
            wide * ((minimum - extra - side).toPx() * .4f) }
        val endY = camera?.center?.y ?: with(density) { top.toPx() }
        fun centerY(t: Float, width: Float): Float {
            val start = targetY + width / 2f
            return start + (endY - start) * t * (.78f + .22f * t) + collapse.consumed
        }
        val from = profile.portrait.translate(-origin)
        val backdrop = if (assistant.hasAppMark) Color.White else colors.surfaceContainerHigh
        val shape = remember { Path() }
        val dark = LocalMessageStyle.current.tone == MessageTone.Dark
        val coverColor = if (glass) Color.Unspecified else blend(colors.primary, colors.scrim, if (dark) .68f else .42f)
        val wash = remember(assistant.hasAppMark, glass, dark, side, density, coverColor) {
            when {
                !glass -> SolidColor(coverColor)
                assistant.hasAppMark -> Brush.radialGradient(
                    0f to Color(if (dark) 0xFF798693 else 0xFF8596BD),
                    .46f to Color(if (dark) 0xFF535F6B else 0xFF566896),
                    .74f to Color(if (dark) 0xFF3B4550 else 0xFF40537D),
                    1f to Color(if (dark) 0xFF242B33 else 0xFF253652),
                    center = with(density) { Offset(side.toPx() * .13f, side.toPx() * .74f) },
                    radius = with(density) { side.toPx() * 1.02f })
                else -> Brush.verticalGradient(listOf(Color(0xFF26374A), Color(0xFF415C86)))
            }
        }
        // Keep this outside the frost, so the mask and the readability scrim never
        // get picked up by the same sample as the portrait.
        val colorIn = (wide * 2.8f).coerceAtMost(1f)
        val artwork = if (cover) Modifier.drawWithCache {
            // Keep the travelling edge legible as it crosses the name. This
            // soft edge disappears before the shortcuts become translucent.
            val crossing = (4f * wide * (1f - wide))
            val fadeStart = (size.height - (ProfileActionBand + 114.dp + 52.dp * crossing).toPx()).coerceAtLeast(0f)
            val bounds = lerp(round, Rect(Offset.Zero, size), wide)
            val edge = if (wide == 1f) null else Brush.verticalGradient(
                listOf(Color.Transparent, colors.background), bounds.bottom - 56.dp.toPx(), bounds.bottom)
            val shade = Brush.verticalGradient(
                0f to Color.Transparent, .36f to Color(0x7208111E),
                .65f to Color(0x9908111E), 1f to Color(0x9908111E),
                startY = fadeStart, endY = size.height)
            onDrawWithContent {
                val p = progress()
                val frame = lerp(from, bounds, p)
                val radius = frame.width * (1f - wide * p.interval(.12f, .96f)) / 2f
                shape.rewind()
                shape.addRoundRect(RoundRect(frame, CornerRadius(radius)))
                clipPath(shape) {
                    this@onDrawWithContent.drawContent()
                    drawRect(shade, alpha = p * colorIn * if (glass) .78f else 1f)
                    if (edge != null) drawRect(edge, alpha = p * crossing)
                }
            }
        }.profileFrost(glass, top, navigationOnCover && collapse.consumed == 0, showMore,
            portraitBottom = with(density) { targetY.toDp() } + diameter + extra
        ) { progress() * wide }.drawBehind {
            drawRect(backdrop)
            drawRect(wash, alpha = progress().interval(0f, .55f) * colorIn)
        } else Modifier.drawBehind {
            // Hold the bar over the scrolling cards only once the name has landed.
            if (!frostedBar && collapse.squeeze > 0) drawRect(colors.background, size = Size(size.width, collapse.nameBottom.toFloat()))
            if (camera != null) {
                val t = collapse.portrait
                val hole = camera.translate(Offset(0f, collapse.consumed.toFloat()))
                portraitBridge(shape, hole, centerY(t, circle.toPx()), circle.toPx() * (1f - .84f * t) / 2f, t)
            }
        }
        Box(Modifier.matchParentSize().then(artwork)) {
            val expandLabel = stringResource(R.string.profile_expand_avatar)
            val canExpand by remember(collapse) { derivedStateOf { collapse.portrait < .58f } }
            val tap = if (cover) Modifier else Modifier.clip(RoundedCornerShape(50))
                .then(if (canExpand) Modifier.semantics { contentDescription = expandLabel }
                    .clickable(role = Role.Button, onClick = onExpand) else Modifier.clearAndSetSemantics {})
                .drawWithContent {
                    drawContent()
                    if (camera != null) drawRect(Color.Black, alpha = collapse.portrait.interval(.38f, .89f))
                }
            Box(Modifier.align(AbsoluteAlignment.TopLeft).size(diameter).testTag("profile-portrait")
                .graphicsLayer {
                    val p = progress()
                    transformOrigin = TransformOrigin(0f, 0f)
                    val t = if (cover) 0f else collapse.portrait
                    val zoom = 1f + extra.toPx() / size.width - .84f * t
                    scaleX = (from.width / size.width) * (1f - p) + zoom * p
                    scaleY = scaleX
                    val left = (widthPx - size.width * zoom) / 2f
                    val y = if (cover) targetY else centerY(t, size.width) - size.height * zoom / 2f
                    translationX = from.left + (left - from.left) * p
                    translationY = from.top + (y - from.top) * p
                    alpha = 1f - t.interval(if (camera == null) .64f else .9f, 1f)
                    if (t > .35f && t < 1f && Build.VERSION.SDK_INT >= 31) {
                        val blur = 6.dp.toPx() * t.interval(.35f, .8f)
                        renderEffect = BlurEffect(blur, blur, TileMode.Decal)
                    } else renderEffect = null
                }.then(tap), contentAlignment = Alignment.Center) {
                when {
                    !cover -> AssistantAvatar(assistant, diameter)
                    assistant.hasAppMark -> Image(painterResource(R.drawable.ic_profile_oxidane), null, Modifier.fillMaxSize())
                    else -> AssistantMark(assistant, diameter, Color.White)
                }
            }
        }
        // Follow the moving lower edge of the cover. A stationary action row
        // would straddle the clip and pick up two backgrounds during the reveal.
        val caption = if (!cover) Modifier else Modifier.graphicsLayer {
            val remaining = 1f - progress()
            transformOrigin = TransformOrigin(.5f, 1f)
            scaleX = 1f + (from.width / size.width.coerceAtLeast(1f) - 1f) * remaining
            scaleY = scaleX
            translationX = (from.center.x - size.width / 2f) * remaining
            translationY = (from.bottom - size.height) * remaining
        }
        Column(Modifier.fillMaxWidth().then(caption)) {
            val clear = mix(inset + circle + 10.dp, top + 56.dp, wide)
            ProfileHeading(title, assistant.name, profile.title, progress, collapse, top, minimum, clear, wide, ink, widthPx, onRename)
            ProfileActions(progress, collapse, wide, frostedBar, configureAgent, onSubagents)
        }
    }
}

@Composable
private fun ProfileHeading(
    title: String, assistant: String, source: Rect, progress: () -> Float, collapse: ProfileCollapse,
    top: Dp, minimum: Dp, clear: Dp, wide: Float, ink: Color, widthPx: Float, onRename: (() -> Unit)?,
) {
    val colors = MaterialTheme.colorScheme
    val density = LocalDensity.current
    val cover = wide > 0f
    val subtitle = colors.primary
    val sub = blend(subtitle, Color(0xD9FFFFFF), wide)
    val align = BiasAlignment.Horizontal(-wide)
    val bar = with(density) { collapse.barHeight.toDp() } - top
    val compact by remember(collapse) { derivedStateOf { collapse.pin > .68f } }
    val editTitle = if (onRename == null) Modifier else Modifier
        .clickable(role = Role.Button, onClickLabel = stringResource(R.string.header_rename_chat), onClick = onRename)
    val gutter = ChatHeaderLayout.SidePadding + ChatHeaderLayout.ActionSize + ChatHeaderLayout.Gap
    var headingSize by remember { mutableStateOf(IntSize.Zero) }
    val needsEllipsis = !cover && with(density) {
        headingSize.width * .855f > widthPx - 2 * gutter.toPx() || headingSize.height * .855f > bar.toPx()
    }
    Box(Modifier.fillMaxWidth().onSizeChanged { collapse.nameBottom = it.height }
        .heightIn(min = minimum).then(if (compact) Modifier.pointerInput(Unit) {} else Modifier),
        contentAlignment = Alignment.BottomCenter) {
        Column(Modifier.then(if (cover) Modifier.fillMaxWidth() else Modifier)
            .padding(top = clear, bottom = mix(14.dp, 12.dp, wide))
            .onSizeChanged { headingSize = it }
            .graphicsLayer {
                val pin = collapse.pin
                val scale = 1f - .145f * pin
                scaleX = scale
                scaleY = scale
                translationY = (14.dp.toPx() + (size.height - bar.toPx()) / 2f) * pin
                alpha = if (needsEllipsis) 1f - pin.interval(.55f, .69f) else 1f
            }.then(when {
                !compact -> Modifier
                needsEllipsis -> Modifier.clearAndSetSemantics {}
                else -> Modifier.testTag("profile-pinned-title")
            }),
            horizontalAlignment = align) {
            var titleOrigin by remember { mutableStateOf(Offset.Zero) }
            Text(title, Modifier.padding(horizontal = 18.dp).testTag("profile-title")
                .onGloballyPositioned { if (!cover && collapse.consumed == 0) titleOrigin = it.positionInRoot() }
                .graphicsLayer {
                    val p = progress()
                    // The cover name fades on at the lower edge. The compact title follows
                    // the avatar, falling just ahead of it to avoid crossing the glyph.
                    val left = 1f - p
                    val startScale = (source.width / size.width.coerceAtLeast(1f)).coerceIn(.35f, .75f)
                    val s = if (cover) 1f else startScale + (1f - startScale) * p
                    transformOrigin = TransformOrigin(0f, 0f)
                    scaleX = s
                    scaleY = s
                    if (!cover) {
                        translationX = (source.center.x - startScale * size.width / 2 - titleOrigin.x) * left
                        translationY = (source.center.y - startScale * size.height / 2 - titleOrigin.y) * left * left
                        if (size.height > source.height * 2) alpha = (p * 3f).coerceAtMost(1f)
                    } else {
                        alpha = ((p - .4f) / .6f).coerceIn(0f, 1f)
                        translationY = 8.dp.toPx() * left
                    }
                }.then(if (compact && needsEllipsis) Modifier else editTitle).semantics { heading() },
                fontSize = (19.6f + 4.4f * wide).sp,
                lineHeight = (24f + 6f * wide).sp, fontWeight = FontWeight.SemiBold,
                letterSpacing = 0.sp, textAlign = if (wide >= .5f) TextAlign.Start else TextAlign.Center,
                maxLines = 2, overflow = TextOverflow.Ellipsis, color = ink)
            Text(assistant, Modifier.padding(start = 20.dp, end = 20.dp, top = mix(3.dp, 5.dp, wide))
                .graphicsLayer { alpha = progress() }, fontSize = 13.5.sp, lineHeight = 18.sp, color = sub,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        // Most titles travel as a single layer. Only crossfade to an ellipsized
        // line when the natural label would reach a button. Keep the scroll extent.
        if (needsEllipsis) Box(Modifier.matchParentSize(), contentAlignment = Alignment.BottomCenter) {
            Column(Modifier.fillMaxWidth().padding(horizontal = gutter).height(bar)
                .graphicsLayer {
                    val pin = collapse.pin
                    alpha = pin.interval(.64f, .78f)
                    translationY = -8.dp.toPx() * (1f - pin)
                }.then(if (compact) Modifier.testTag("profile-pinned-title") else Modifier.clearAndSetSemantics {}),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                Text(title, Modifier.then(if (compact) editTitle else Modifier).semantics { heading() },
                    fontSize = 17.sp, lineHeight = 20.sp,
                    letterSpacing = 0.sp, fontWeight = FontWeight.SemiBold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, color = colors.onSurface)
                Text(assistant, fontSize = 12.sp, lineHeight = 16.sp, color = subtitle,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ProfileActions(
    progress: () -> Float, collapse: ProfileCollapse, wide: Float, frosted: Boolean,
    configureAgent: ((AssistantTab) -> Unit)?, onSubagents: () -> Unit,
) {
    // These three shortcuts keep their neutral colors in both finishes.
    val dark = LocalMessageStyle.current.tone == MessageTone.Dark
    val surface = if (dark) Color(0xFF2B333C) else Color(0xFFE6E0E9)
    val ink = if (dark) Color(0xFFF1F4F7) else Color(0xFF202124)
    val shape = RoundedCornerShape(16.dp)
    // The outer shortcuts stay opaque until the expanding portrait reaches them.
    // Without live blur, keep the same opaque controls as on the round portrait.
    val coverage = if (frosted) ((wide - .72f) / .28f).coerceIn(0f, 1f) else 0f
    val fill = blend(surface, Color(0x7506090D), coverage)
    val content = blend(ink, Color.White, coverage)
    Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, top = 8.dp, bottom = 12.dp)
        .onSizeChanged { collapse.shortcutHeight = it.height }
        .graphicsLayer {
            val p = progress()
            alpha = p.interval(.15f, .88f)
            if (wide == 0f) translationY = -size.height * .7f * (1f - p)
        }, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
        val enabled = configureAgent != null
        val cutoff = with(LocalDensity.current) { 14.dp.toPx() }
        val spacing = 2.dp
        val folded by remember(collapse, cutoff) { derivedStateOf { collapse.squeeze >= cutoff } }
        @Composable fun shortcut(id: String, label: Int, icon: Int, click: () -> Unit) {
            var labelHeight by remember { mutableIntStateOf(0) }
            val text = content.copy(alpha = if (enabled) 1f else .44f)
            val press = remember { MutableInteractionSource() }
            val zoom = animateFloatAsState(
                if (press.collectIsPressedAsState().value) .86f else 1f,
                animationSpec = MaterialTheme.motionScheme.fastSpatialSpec(), label = "Profile shortcut")
            val action = if (folded) Modifier.clearAndSetSemantics {}
                else Modifier.testTag("profile-action:$id")
                    .clickable(interactionSource = press, indication = LocalIndication.current,
                        enabled = enabled, role = Role.Button, onClick = click)
            Column(Modifier.weight(1f).clip(shape).drawBehind {
                val h = (size.height - collapse.squeeze).coerceAtLeast(0f)
                // Draw only the remaining band. Measuring a shorter button would move the snap anchor.
                val opacity = (h / size.height).interval(0f, .65f)
                if (h > 0f) drawOutline(shape.createOutline(Size(size.width, h), layoutDirection, this), fill,
                    alpha = opacity)
            }.then(action)
                .heightIn(min = 54.dp).padding(vertical = 5.dp, horizontal = 2.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(spacing, Alignment.CenterVertically)) {
                Icon(painterResource(icon), null, Modifier.size(24.dp).graphicsLayer {
                    val fold = (collapse.squeeze.toFloat() / collapse.shortcutHeight.coerceAtLeast(1)).coerceAtMost(1f)
                    alpha = 1f - fold.interval(.24f, .72f)
                    scaleX = (1f - .66f * fold) * zoom.value
                    scaleY = scaleX
                    // Reclaim the caption's share of the centred stack as it fades.
                    val reclaimed = (labelHeight + spacing.roundToPx()) * (collapse.squeeze / cutoff).coerceAtMost(1f)
                    translationY = (reclaimed - collapse.squeeze) * .5f
                }, tint = text)
                Text(stringResource(label), Modifier.onSizeChanged { labelHeight = it.height }.graphicsLayer {
                    alpha = 1f - (collapse.squeeze / cutoff).coerceAtMost(1f)
                    translationY = -collapse.squeeze.toFloat() * .5f
                }, color = text, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, lineHeight = 14.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, letterSpacing = 0.sp)
            }
        }
        shortcut("Prompt", AssistantTab.Prompt.label, R.drawable.lucide_file_pen) {
            configureAgent?.invoke(AssistantTab.Prompt)
        }
        shortcut("Memory", AssistantTab.Memory.label, R.drawable.lucide_brain) {
            configureAgent?.invoke(AssistantTab.Memory)
        }
        shortcut("Subagents", R.string.profile_subagents, R.drawable.lucide_bot, onSubagents)
    }
}
