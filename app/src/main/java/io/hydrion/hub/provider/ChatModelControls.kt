package io.hydrion.hub.provider

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.hydrion.hub.R
import java.util.Locale

private val effortLabels = linkedMapOf(
    "off" to R.string.chat_controls_off, "auto" to R.string.chat_controls_auto,
    "minimal" to R.string.chat_controls_minimal, "low" to R.string.chat_controls_low,
    "medium" to R.string.chat_controls_medium, "high" to R.string.chat_controls_high,
    "extra high" to R.string.chat_controls_extra_high, "max" to R.string.chat_controls_max,
    "ultra" to R.string.chat_controls_ultra,
)

private fun String.effortKey() = when (val key = lowercase(Locale.ROOT)) {
    "xhigh" -> "extra high"
    else -> key
}

@Composable
internal fun chatCapabilityLabel(cap: Capability): String = when {
    cap.key == "effort" && cap.label == "Effort" -> stringResource(R.string.chat_controls_effort)
    cap.key == "speed" && cap.label == "Speed" -> stringResource(R.string.chat_controls_speed)
    else -> cap.label
}

@Composable
internal fun chatOptionLabel(cap: Capability, value: String): String {
    val resource = when (cap.key) {
        "effort" -> effortLabels[value.effortKey()]
        "speed" -> when (value) {
            "Fast" -> R.string.chat_controls_fast
            "Standard" -> R.string.chat_controls_standard
            else -> null
        }
        else -> null
    }
    return resource?.let { stringResource(it) } ?: value
}

@Composable
internal fun ChatModelControls(
    model: ProviderModel,
    values: Map<String, String>,
    speeds: ChatSpeedControls,
    preview: String?,
    onPreview: (String?) -> Unit,
    onChoose: (Capability, String) -> Unit,
    onReset: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val caps = remember(model) { model.configureCapabilities() }
    val effort = caps.firstOrNull { it.key == "effort" }
    val adjustable = remember(model, effort) { model.hasAdjustableEffort(effort) }
    val level = if (adjustable && effort != null) values[effort.key] ?: effort.choices.first() else null
    val speed = caps.firstOrNull { it.key == "speed" }
    val levels = remember(effort, model.profile.levels) {
        effort?.let { orderedEffortLevels(it.choices, model.profile.levels) }.orEmpty()
    }
    val shown = preview?.takeIf { adjustable && it in levels } ?: level
    val dark = colors.surface.luminance() < .5f
    val palette = remember(levels, shown, dark) { effortPalette(levels, shown, dark) }
    val accelerated = speeds.selected != null && speeds.selected == speeds.fast
    val titleTint by animateColorAsState(
        targetValue = when {
            level == null -> colors.onSurfaceVariant
            palette.isPeak -> PeakEffortLabelColor
            else -> palette.ink
        },
        animationSpec = tween(200, easing = EffortTintEase), label = "effortTitle",
    )

    val fastTint = when {
        palette.isPeak && dark -> Color(0xFFC39BFF)
        palette.isPeak -> Color(0xFF9B48EB)
        dark -> Color(0xFF7AAAFF)
        else -> Color(0xFF3988F6)
    }
    val fontScale = LocalDensity.current.fontScale.coerceAtLeast(1f)
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val surface = if (dark) Color(0xFF25262A) else colors.surfaceContainerLow
        val rim = colors.onSurface.copy(alpha = if (dark) .14f else .12f)
        val capsule = Modifier.clip(CircleShape).background(surface).border(.66.dp, rim, CircleShape)
        // Use all available space between the conversation title and the model label.
        val narrow = maxWidth < EffortRailHitWidth + 72.dp
        val trackHeight = if (narrow) (maxHeight - 200.dp * fontScale).coerceAtLeast(160.dp) else maxHeight
        val rail = @Composable { modifier: Modifier ->
            // Keep an inert rail above the dismissal target even for fixed-effort models.
            Box(modifier.width(EffortRailHitWidth).height(trackHeight).pointerInput(Unit) {}) {
                Spacer(Modifier.matchParentSize().padding(horizontal = 4.dp).then(capsule))
                if (effort != null && level != null) {
                    EffortTrack(effort, levels, level, peakEffortIndex(levels), accelerated,
                        onPreview = onPreview, onChoose = { onChoose(effort, it) })
                } else FixedEffortTrack()
            }
        }
        val available = if (narrow) maxWidth else maxWidth - EffortRailHitWidth - 8.dp
        val caption = stringResource(R.string.chat_controls_effort)
        val title = if (effort != null && shown != null) chatOptionLabel(effort, shown) else stringResource(R.string.chat_controls_default)
        val reset = stringResource(R.string.chat_controls_reset)
        val details = @Composable {
            val tall = !narrow && trackHeight >= 224.dp * fontScale
            val space = when {
                narrow -> Modifier
                tall -> Modifier.fillMaxHeight()
                else -> Modifier.fillMaxHeight().verticalScroll(rememberScrollState())
            }
            Column(Modifier.widthIn(max = minOf(206.dp * fontScale, available))
                .testTag("chat-effort-details").then(space),
                verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterVertically)) {
                if (tall) Spacer(Modifier.weight(.42f))
                Box(capsule.pointerInput(Unit) {}.testTag("chat-effort-readout")) {
                    EffortHeaderLabels(caption, title, titleTint)
                }
                if (tall) Spacer(Modifier.weight(.58f))
                FastButton(speeds.fast, speeds.off, speeds.selected, fastTint, capsule) {
                    speed?.let { cap -> onChoose(cap, it) }
                }
                val resetAction = if (level == null) Modifier.semantics { disabled() }.pointerInput(Unit) {}
                    else Modifier.clickable(role = Role.Button, onClick = onReset)
                val tint = colors.onSurface.copy(alpha = if (level == null) .46f else .9f)
                EffortAction(capsule.testTag("chat-model-reset").semantics { contentDescription = reset }.then(resetAction),
                    reset, tint) { EffortToolGlyph(resetGlyph, Modifier, tint = { tint }) }
            }
        }
        if (narrow) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                details()
                rail(Modifier.align(Alignment.End))
            }
        } else {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically) {
                details()
                rail(Modifier)
            }
        }
    }
}

private val EffortTintEase = CubicBezierEasing(.25f, .1f, .25f, 1f)
private val nonStrengths = setOf("off", "none", "disabled", "auto", "default")

/** The fallback Auto sent by a typed profile isn't a second user-configured level. */
internal fun ProviderModel.hasAdjustableEffort(capability: Capability?): Boolean {
    if (capability == null || capability.choices.size < 2) return false
    if (profile.type == null) return true
    val declared = profile.levels.filter(String::isNotBlank).ifEmpty {
        capabilities.firstOrNull { it.key == "effort" }?.choices.orEmpty()
    }
    val nonAuto = capability.choices.count { !it.equals("Auto", ignoreCase = true) }
    return nonAuto > 1 || (nonAuto == 1 && declared.any { it.equals("Auto", ignoreCase = true) })
}

internal fun orderedEffortLevels(choices: List<String>, declared: List<String>): List<String> {
    val knownOrder = effortLabels.keys.toList()
    if (choices.all { it.effortKey() in effortLabels }) return choices.sortedBy { knownOrder.indexOf(it.effortKey()) }
    // configureCapabilities puts the default first. Recover the configured order of custom levels.
    return (choices.filter { it.effortKey() in nonStrengths } + declared.filter { it in choices } + choices).distinct()
}

@Composable
private fun EffortAction(modifier: Modifier, label: String, tint: Color, icon: @Composable () -> Unit) {
    Row(modifier.heightIn(min = 48.dp).widthIn(min = 48.dp).padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        icon()
        Text(label, color = tint, fontSize = 15.sp, letterSpacing = 0.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun FastButton(tier: String?, off: String?, selected: String?, activeTint: Color, capsule: Modifier, onChange: (String) -> Unit) {
    val enabled = tier != null && off != null
    val active = tier != null && selected == tier
    val name = stringResource(R.string.chat_controls_fast)
    val description = when {
        enabled -> name
        active -> stringResource(R.string.chat_controls_fixed, name)
        else -> stringResource(R.string.chat_controls_not_connected, name)
    }
    val colors = MaterialTheme.colorScheme
    val targetTint = when {
        active -> activeTint.copy(alpha = if (enabled) 1f else .65f)
        !enabled -> colors.onSurface.copy(alpha = .46f)
        else -> colors.onSurface.copy(alpha = .9f)
    }
    val tint = animateColorAsState(targetTint, tween(250, easing = EffortTintEase), label = "fastBoltTint")
    val fill = animateFloatAsState(if (active) 1f else 0f,
        tween(250, easing = EffortTintEase), label = "fastBoltFill")
    EffortAction(capsule
        .testTag("chat-model-fast")
        .semantics { contentDescription = description }
        .toggleable(active, enabled = enabled, role = Role.Switch) { on ->
            (if (on) tier else off)?.let(onChange)
        }, name, tint.value) {
        EffortToolGlyph(boltGlyph, Modifier.testTag("chat-model-fast-glyph"), tint = { tint.value }, fill = { fill.value })
    }
}

// Native effort panel adapted from github.com/WanX609/dsh-codex-model-effort-selector
// at 0d7546c657aab043cf278e4b1e3a7ed7cf13ef54. See assets/dsh-codex-model-effort-selector-LICENSE.txt.
private val boltGlyph by lazy {
    PathParser().parsePathString(
        "M14.4 2Q16 .2 15.8 2.5L15.1 8.5H20.5Q22 8.5 21 9.8L10.7 21.7Q9 23.4 9.2 21.2L10 14.2H4.2Q2.6 14.2 3.6 12.9L14.4 2Z"
    ).toPath()
}
private val resetGlyph by lazy { PathParser().parsePathString("M3 11a9 9 0 1 1 2.6 7M3 4v7h7").toPath() }

@Composable
private fun EffortToolGlyph(path: Path, modifier: Modifier, tint: () -> Color, fill: () -> Float = { 0f }) {
    Canvas(modifier.size(18.dp)) {
        scale(size.width / 24f, size.height / 24f, Offset.Zero) {
            val ink = tint()
            val amount = fill()
            if (amount > 0f) drawPath(path, ink, alpha = amount)
            drawPath(path, ink, style = Stroke(1.7f - amount, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}
