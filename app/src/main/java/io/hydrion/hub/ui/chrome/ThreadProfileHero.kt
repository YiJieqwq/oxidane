package io.hydrion.hub.ui.chrome

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.lerp
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.lerp as blend
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp as mix
import androidx.compose.ui.unit.sp
import io.hydrion.hub.R
import io.hydrion.hub.model.LocalAssistant
import io.hydrion.hub.ui.composer.HostToolPage
import io.hydrion.hub.ui.composer.WorkspaceActions
import io.hydrion.hub.ui.sidebar.AssistantAvatar
import io.hydrion.hub.ui.sidebar.AssistantMark
import io.hydrion.hub.ui.sidebar.hasAppMark

/** The entrance follows the source in window coordinates. Inside the page, the
 * finger controls height and the photo animates from the stretched round portrait. */
@Composable
internal fun ProfileHero(
    profile: ThreadProfileState, progress: () -> Float, assistant: LocalAssistant, title: String,
    top: Dp, side: Dp, glass: Boolean, pinned: Boolean, expansion: ProfileExpansion,
    photo: State<Float>, onExpand: () -> Unit, actions: WorkspaceActions, onControls: (() -> Unit)?,
) {
    val wide = photo.value
    val cover = wide > 0f
    val colors = MaterialTheme.colorScheme
    val ink = blend(colors.onSurface, Color.White, wide)
    val sub = blend(colors.onSurfaceVariant, Color(0xD9FFFFFF), wide)
    val density = LocalDensity.current
    var origin by remember { mutableStateOf(Offset.Zero) }
    BoxWithConstraints(Modifier.fillMaxWidth().onGloballyPositioned { origin = it.positionInRoot() }
        .testTag("profile-hero")) {
        val pull = expansion.fraction
        val minimum = mix(top + CompactProfileHeight, side, pull)
        val circle = mix(minOf(96.dp, maxWidth * .3f), 138.dp, (pull * 3f).coerceAtMost(1f))
        val inset = top + 35.dp
        val round = with(density) {
            Rect(Offset((maxWidth - circle).toPx() / 2, inset.toPx()), Size(circle.toPx(), circle.toPx()))
        }
        val diameter = mix(circle, minOf(side, minimum), wide)
        val target = with(density) { Offset((maxWidth - diameter).toPx() / 2, inset.toPx() * (1f - wide)) }
        val from = profile.portrait.translate(-origin)
        val source = profile.title.translate(-origin)
        val backdrop = if (assistant.hasAppMark) Color.White else colors.surfaceContainerHigh
        val shape = remember { Path() }
        val wash = remember(assistant.hasAppMark, glass, side, density) {
            when {
                !glass -> SolidColor(Color(0xFF37393E))
                assistant.hasAppMark -> Brush.radialGradient(
                    0f to Color(0xFFE3EEFF), .46f to Color(0xFFA8B8FF),
                    .74f to Color(0xFF596EB5), 1f to Color(0xFF39508A),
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
            // soft edge disappears before the four shortcuts become translucent.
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
                val radius = (from.width * (1f - p) + frame.width * (1f - wide) * p) / 2f
                shape.rewind()
                shape.addRoundRect(RoundRect(frame, CornerRadius(radius)))
                clipPath(shape) {
                    this@onDrawWithContent.drawContent()
                    drawRect(shade, alpha = p * colorIn)
                    if (edge != null) drawRect(edge, alpha = p * crossing)
                }
            }
        }.profileFrost(glass, top, !pinned) { progress() * wide }.drawBehind {
            drawRect(backdrop)
            drawRect(wash, alpha = progress() * colorIn)
        } else Modifier
        Box(Modifier.matchParentSize().then(artwork)) {
            val expandLabel = stringResource(R.string.profile_expand_avatar)
            val tap = if (cover) Modifier else Modifier.clip(RoundedCornerShape(50))
                .semantics { contentDescription = expandLabel }
                .clickable(role = Role.Button, onClick = onExpand)
            Box(Modifier.align(AbsoluteAlignment.TopLeft).size(diameter).testTag("profile-portrait")
                .graphicsLayer {
                    val p = progress()
                    transformOrigin = TransformOrigin(0f, 0f)
                    translationX = from.left + (target.x - from.left) * p
                    translationY = from.top + (target.y - from.top) * p
                    scaleX = (from.width / size.width) * (1f - p) + p
                    scaleY = scaleX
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
            val align = BiasAlignment.Horizontal(-wide)
            val clear = mix(inset + circle + 10.dp, top + 56.dp, wide)
            Column(Modifier.fillMaxWidth().heightIn(min = minimum).padding(top = clear, bottom = mix(14.dp, 12.dp, wide)),
                verticalArrangement = Arrangement.Bottom, horizontalAlignment = align) {
                var titleOrigin by remember { mutableStateOf(Offset.Zero) }
                Text(title, Modifier.padding(horizontal = 18.dp).testTag("profile-title")
                    .onGloballyPositioned { titleOrigin = it.positionInRoot() - origin }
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
                    }.semantics { heading() },
                    fontSize = (19.6f + 4.4f * wide).sp,
                    lineHeight = (24f + 6f * wide).sp, fontWeight = FontWeight.SemiBold,
                    letterSpacing = 0.sp, textAlign = if (cover) TextAlign.Start else TextAlign.Center,
                    maxLines = 2, overflow = TextOverflow.Ellipsis, color = ink)
                Text(assistant.name, Modifier.padding(start = 20.dp, end = 20.dp, top = mix(3.dp, 5.dp, wide))
                    .graphicsLayer { alpha = progress() }, fontSize = 13.5.sp, lineHeight = 18.sp, color = sub,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, top = 8.dp, bottom = 12.dp)
                .graphicsLayer {
                    val p = progress()
                    alpha = ((p - .18f) / .82f).coerceIn(0f, 1f)
                    if (!cover) translationY = -size.height * .7f * (1f - p)
                }, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                @Composable fun shortcut(id: String, label: Int, icon: Painter, enabled: Boolean, click: () -> Unit) {
                    val tile = RoundedCornerShape(16.dp)
                    val fill = profileButtonSurface(wide, glass)
                    val text = ink.copy(alpha = if (enabled) 1f else .44f)
                    Column(Modifier.weight(1f).clip(tile).background(fill)
                        .testTag("profile-action:$id").clickable(enabled = enabled, role = Role.Button, onClick = click)
                        .heightIn(min = 54.dp).padding(vertical = 5.dp, horizontal = 2.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically)) {
                        Icon(icon, null, Modifier.size(24.dp), tint = text)
                        Text(stringResource(label), color = text, fontSize = 11.sp, fontWeight = FontWeight.Medium, lineHeight = 14.sp,
                            maxLines = 1, overflow = TextOverflow.Ellipsis, letterSpacing = 0.sp)
                    }
                }
                @Composable fun workspace(page: HostToolPage, label: Int, icon: Painter) =
                    shortcut(page.name, label, icon, actions.enabled(page)) { actions.show(page) }
                workspace(HostToolPage.Settings, R.string.profile_settings, rememberVectorPainter(Icons.Outlined.Settings))
                workspace(HostToolPage.Files, R.string.profile_files, painterResource(R.drawable.lucide_folder_open))
                workspace(HostToolPage.Terminal, R.string.panel_terminal, painterResource(R.drawable.lucide_terminal))
                if (onControls != null) shortcut("Controls", R.string.profile_controls,
                    painterResource(R.drawable.ic_chat_toolbox), true, onControls)
            }
        }
    }
}
