package io.hydrion.hub.ui.messages

import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.core.EaseInCubic
import androidx.compose.animation.core.EaseOutCubic
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.ui.MotionDurationScale
import androidx.compose.foundation.IndicationNodeFactory
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.semantics.Role as UiRole
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.FontFamily
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.offset
import androidx.compose.ui.unit.sp
import io.hydrion.hub.R
import io.hydrion.hub.ui.LocalThreadPageSearch
import io.hydrion.hub.ui.VerticalDisclosure
import io.hydrion.hub.ui.pageSearchTarget
import io.hydrion.hub.ui.uiMotionEnabled
import android.content.res.Resources
import io.hydrion.hub.model.*
import io.hydrion.hub.provider.chatProtocol
import io.hydrion.hub.provider.route
import io.hydrion.hub.ui.theme.ChatMessageWeight
import io.hydrion.hub.ui.theme.HubShapes
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNot
import java.math.BigDecimal

@Composable
internal fun TurnByline(name: String, modifier: Modifier = Modifier) {
    Text(name, modifier, style = MaterialTheme.typography.labelLarge, fontSize = 13.sp,
        color = MaterialTheme.colorScheme.onSurface.copy(alpha = .78f),
        maxLines = 1, overflow = TextOverflow.Ellipsis)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ReplyUsageButton(msg: Message, modifier: Modifier = Modifier) {
    val reading = remember(msg) { replyUsageReading(msg) } ?: return
    val total = reading.total
    val visible = remember(msg.sourceId) { MutableTransitionState(false) }
    val colors = MaterialTheme.colorScheme
    val gap = with(LocalDensity.current) { 8.dp.roundToPx() }
    Box(modifier) {
        FlowRow(Modifier.testTag("turn-usage-button").clickable(role = UiRole.Button) { visible.targetState = true }
            .heightIn(min = 28.dp),
            verticalArrangement = Arrangement.Center, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            val ink = colors.onSurface.copy(alpha = .62f)
            reading.tokensPerSecond?.let { speed ->
                Text(stringResource(R.string.turn_tps_value, speed) + " ·", Modifier.align(Alignment.CenterVertically), color = ink, fontSize = 11.sp, lineHeight = 14.sp)
            }
            Row(Modifier.align(Alignment.CenterVertically), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Icon(painterResource(R.drawable.lucide_boxes), null, Modifier.size(12.dp), tint = ink)
                val label = if (total != null) stringResource(R.string.turn_tokens, formatBriefTokenCount(total))
                    else stringResource(R.string.turn_usage)
                Text(label, fontWeight = MaterialTheme.typography.labelLarge.fontWeight,
                    fontSize = 11.sp, lineHeight = 14.sp, letterSpacing = 0.sp, color = ink)
            }
            reading.windowUsed?.let { fraction ->
                Text(stringResource(R.string.turn_context_fraction, replyUsagePercent(fraction)), Modifier.align(Alignment.CenterVertically), fontSize = 11.sp, lineHeight = 14.sp, color = ink)
            }
        }
        if (visible.targetState || !visible.isIdle || visible.currentState) Popup(remember(gap) { UsagePosition(gap) }, onDismissRequest = { visible.targetState = false },
            properties = PopupProperties(focusable = true)) {
            val duration = if (uiMotionEnabled()) 180 else 0
            AnimatedVisibility(visibleState = visible, enter = fadeIn(tween(duration, easing = EaseOutCubic)),
                exit = fadeOut(tween(duration, easing = EaseInCubic))) {
                ReplyUsagePanel(reading)
            }
        }
    }
}

@Composable
internal fun formatBriefTokenCount(tokens: Long): String {
    if (tokens < 100_000L) return tokens.toString()
    return stringResource(R.string.turn_count_thousands, BigDecimal.valueOf(tokens, 3))
}

@Composable
internal fun localizedDuration(millis: Long) = if (millis < 1000L) stringResource(R.string.turn_millis, millis)
    else stringResource(R.string.turn_seconds, BigDecimal.valueOf(millis, 3))

private class UsagePosition(val gap: Int) : PopupPositionProvider {
    override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection,
        popupContentSize: IntSize): IntOffset {
        val x = if (layoutDirection == LayoutDirection.Ltr) anchorBounds.left else anchorBounds.right - popupContentSize.width
        val above = anchorBounds.top - gap - popupContentSize.height
        val y = if (above >= gap) above else anchorBounds.bottom + gap
        return IntOffset(x.coerceIn(gap, (windowSize.width - popupContentSize.width - gap).coerceAtLeast(gap)),
            y.coerceIn(gap, (windowSize.height - popupContentSize.height - gap).coerceAtLeast(gap)))
    }
}

@Composable
internal fun ReplyTimeline(msg: Message, query: String, chatId: String? = null, inbox: AskUserInbox? = null,
    separateUnordered: Boolean = false, proseWeight: FontWeight = ChatMessageWeight, inlineSteps: Boolean = true) {
    var selected by rememberSaveable(msg.id) { mutableStateOf<Int?>(null) }
    var expansions by rememberSaveable(msg.id, query) { mutableStateOf(mapOf<Int, Boolean>()) }
    val calls = remember(msg.toolCalls) { msg.toolSlots() }
    val blocks = remember(msg.replySteps, msg.text, msg.thought, calls, msg.status.isActive, separateUnordered) {
        msg.displayBlocks(calls, separateUnordered)
    }
    val stickers = rememberAssistantStickers(msg)
    val lastChain = blocks.lastOrNull() as? ReplyBlock.Chain
    // Legacy aggregates can place several tools at the same offset without any recorded order.
    val loneStep = calls.size + (if (msg.thought.isBlank()) 0 else 1) == 1
    val currentStep = if (inlineSteps && msg.status == Generation.Generating && lastChain != null &&
        (msg.replySteps.isNotEmpty() || loneStep) && (!lastChain.unplaced || loneStep && msg.text.isBlank()))
        lastChain.steps.lastOrNull() else null
    val liveThought = if (inlineSteps) (currentStep as? ReplyStep.Thought)?.takeIf { !it.endObserved && it.observedMs == null } else if (msg.remoteModel != null && msg.status.isActive)
        lastChain?.steps?.lastOrNull() as? ReplyStep.Thought else null
    val readingsByBlock = key(msg.id, msg.sourceId) {
        val steps = remember(blocks) { blocks.filterIsInstance<ReplyBlock.Chain>().flatMap { it.steps } }
        val active = msg.status == Generation.Generating
        val measured = stepReadings(steps, calls, inlineSteps, active, liveThought?.slot)
        val readings = animatedStepReadings(steps, measured, inlineSteps && active)
        var offset = 0
        blocks.map { block ->
            if (block !is ReplyBlock.Chain) emptyList() else {
                val first = offset
                offset += block.steps.size
                readings.subList(first, offset)
            }
        }
    }
    val forms = if (inbox != null && msg.status.isActive && calls.values.any { it.name == ASK_USER }) {
        val pending by inbox.pending.collectAsStateWithLifecycle()
        remember(pending, chatId, msg.id) {
            pending.values.filter { it.ticket.turn.chatId == chatId && it.ticket.turn.replyId == msg.id }
                .associateBy { it.ticket.slot }
        }
    } else emptyMap()
    // A find hit can move a row between the animated prefix and the visible tail.
    // Own manual choices by reply revision and tool slot, outside both containers.
    val openedTools = if (inlineSteps && calls.isNotEmpty()) key(msg.id, msg.sourceId) {
        rememberSaveable { mutableStateOf(emptySet<Int>()) }
    } else null
    if (separateUnordered) {
        if (msg.text.isNotBlank()) AssistantBody(msg.text, query, Mode.Chat, pageItem = "${msg.id}:body:0", proseWeight = proseWeight, stickers = stickers)
        Text(stringResource(R.string.timeline_unordered), style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    msg.tool?.let { name ->
        Row(Modifier.pageSearchTarget("${msg.id}:local"), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(painterResource(replyToolIcon(name)), null, Modifier.size(14.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(stringResource(R.string.turn_local_tool), style = MaterialTheme.typography.labelSmall)
            Text(highlighted(name, query), style = MaterialTheme.typography.labelMedium)
        }
    }
    val plan = remember(blocks, msg.status.isActive) { if (msg.status.isActive) null else richMessagePlan(blocks) }
    val graphics = remember(plan) { plan?.let { RichImages() } }
    // Related rows share an x axis, even if a paragraph separates two groups of steps.
    val longestTime = if (inlineSteps) readingsByBlock.maxOfOrNull { group ->
        group.maxOfOrNull { it.elapsedMs ?: -1L } ?: -1L
    }?.takeIf { it >= 0L } else null
    val timeColumn = longestTime?.let { ms ->
        val text = stringResource(R.string.turn_step_seconds, BigDecimal.valueOf(ms, 3))
        val measurer = rememberTextMeasurer()
        val style = MaterialTheme.typography.labelSmall
        val px = remember(text, style, measurer) { measurer.measure(text, style, maxLines = 1).size.width }
        with(LocalDensity.current) { px.toDp().coerceAtLeast(40.dp) }
    }
    for ((index, block) in blocks.withIndex()) when (block) {
        is ReplyBlock.Body -> {
            val fragments = plan?.bodies?.get(index)
            val target = "${msg.id}:body:${block.start}"
            val marks = remember(stickers, block) { stickers.slice(block.start, block.text.length) }
            if (plan == null || graphics == null || fragments == null) AssistantBody(block.text, query, Mode.Chat, pageItem = target, proseWeight = proseWeight, stickers = marks)
            else if (plan.items.isNotEmpty() && index == plan.bodies.keys.first()) BoxWithConstraints {
                AssistantBody(block.text, query, Mode.Chat, fragments, graphics.entries, target, proseWeight, marks)
                RichRenderHost(plan, (maxWidth.value / LocalDensity.current.fontScale).toInt(), graphics)
            } else AssistantBody(block.text, query, Mode.Chat, fragments, graphics.entries, target, proseWeight, marks)
        }
        is ReplyBlock.Chain -> key(if (inlineSteps) msg.sourceId else msg.id, block.steps.first().slot, block.steps.first() is ReplyStep.Thought) {
            val followedByBody = inlineSteps && blocks.getOrNull(index + 1) is ReplyBlock.Body
            ReplyToolChain(msg.id, block, readingsByBlock[index], calls, query, msg.thought, forms.keys,
                inlineSteps, followedByBody, msg.status == Generation.Generating, timeColumn,
                (currentStep as? ReplyStep.Tool)?.slot, openedTools, answerCard = { call ->
                if (inbox != null) AskUserCard(call, forms[call.slot], inbox)
            }, openRecord = { selected = it }) { step, index, count, reading ->
                val detail = remember(msg.thought, step.start, step.end) { msg.thought.substring(step.start, step.end) }
                val automatic = step == liveThought
                val target = Modifier.pageSearchTarget(step.pageItemId(msg.id))
                val thinking = stringResource(R.string.turn_thinking)
                if (inlineSteps) {
                    val searchOpen = remember(query) {
                        !automatic && query.isNotBlank() && detail.contains(query, ignoreCase = true)
                    }
                    var full by rememberSaveable(query, automatic) { mutableStateOf(searchOpen) }
                    var lastObservedRunning by remember { mutableStateOf(false) }
                    if (msg.status.isActive && automatic != lastObservedRunning) SideEffect { lastObservedRunning = automatic }
                    val interruptedByError = lastObservedRunning && msg.status == Generation.Error && step == lastChain?.steps?.lastOrNull() &&
                        step.observedMs == null && !step.endObserved
                    val visible = (automatic || full) && detail.isNotBlank()
                    // Keep the last visible geometry for the duration of a collapse.
                    var leavingFull by remember { mutableStateOf(false) }
                    if (visible && leavingFull != full) SideEffect { leavingFull = full }
                    val summary = remember(detail, automatic) { thoughtSummary(detail, automatic) }
                    TimelineStep(R.drawable.thinking_idea, thinking, query, index, count, reading,
                        modifier = target.testTag("step-thought-header:${step.slot}"), chatStep = ChatStepPresentation(ChatStepKind.Thought, step.slot,
                            running = automatic, failed = interruptedByError, summary = summary), timeColumn = timeColumn, open = full, toggle = { full = !full })
                    InlineStepDetail(visible, "thought:${step.slot}") {
                        ChatThoughtContent(detail, query, step.slot, if (visible) full else leavingFull)
                    }
                } else {
                    val open = expansions[step.slot] ?: (automatic || (query.isNotEmpty() && detail.contains(query, ignoreCase = true)))
                    TimelineStep(R.drawable.thinking_idea, thinking, query, index, count, reading,
                        modifier = target, detail = detail, open = open, toggle = { expansions = expansions + (step.slot to !open) })
                }
            }
        }
    }
    // A streaming update can move a step to a different text block while its sheet is open.
    selected?.let { id ->
        val call = calls[id] ?: return@let
        val offset = call.bodyOffset?.takeIf { it in 0..msg.text.length }
        val position = when (offset) {
            null -> null
            0 -> stringResource(R.string.turn_tool_before_body)
            else -> stringResource(R.string.turn_tool_position, msg.text.codePointCount(0, offset))
        }
        RecordedToolSheet(call.name.ifBlank { stringResource(R.string.turn_unnamed_tool) },
            stringResource(toolStatus(call.state)), position, call, chatCommand = inlineSteps && call.name in shellToolNames) { selected = null }
    }
}

private fun toolStatus(state: ToolCallState): Int = when (state) {
    ToolCallState.Requested -> R.string.turn_tool_requested
    ToolCallState.Running -> R.string.turn_tool_running
    ToolCallState.Completed -> R.string.turn_tool_done
    ToolCallState.Failed -> R.string.turn_tool_failed
    ToolCallState.Incomplete -> R.string.turn_tool_incomplete
}

private val stepIconColumn = 24.dp
private val stepNodeSize = 20.dp
private val stepColumnGap = 8.dp
internal val stepBodyPadding = PaddingValues(start = stepIconColumn + stepColumnGap, top = 4.dp, bottom = 8.dp)

// The card uses the text column's left inset while its right edge stays aligned with the reply.
private val replyCardWidth = Modifier.fillMaxWidth().layout { measurable, constraints ->
    val inset = assistantTextInset.roundToPx()
    val card = measurable.measure(constraints.offset(horizontal = inset))
    layout(card.width - inset, card.height) { card.place(-inset, 0) }
}

private data class StepInterval(val start: Float, val end: Float,
    val movingStart: State<Float>? = null, val movingEnd: State<Float>? = null)
private data class StepReading(val elapsedMs: Long?, val interval: StepInterval? = null, val animate: Boolean = false)

/** Each row uses the same ordered timeline, including the steps hidden by the fold control. */
private fun measureSteps(steps: List<ReplyStep>, clocks: List<LiveStepTime?>, motion: Boolean): List<StepReading> {
    val elapsed = steps.mapIndexed { index, step -> step.observedMs?.takeIf { it >= 0 } ?: clocks[index]?.elapsedMs() }
    val total = elapsed.sumOf { it?.toDouble() ?: 0.0 }
    var cursor = 0.0
    return elapsed.mapIndexed { index, ms ->
        val animate = motion && clocks[index] != null && ms != null
        val interval = if (ms == null || total == 0.0) null else {
            val start = cursor
            cursor += ms.toDouble()
            StepInterval((start / total).toFloat(), (cursor / total).toFloat())
        }
        StepReading(ms, interval, animate)
    }
}

@Composable
private fun stepReadings(steps: List<ReplyStep>, calls: Map<Int, ReplyToolCall>, inline: Boolean,
    active: Boolean, thoughtSlot: Int?): List<StepReading> {
    if (!inline) return remember(steps) { steps.map { StepReading(it.observedMs) } }
    val clocks = remember(steps, calls, active, thoughtSlot) {
        steps.map { step ->
            if (!active || step.observedMs != null) null else when (step) {
                is ReplyStep.Thought -> step.liveTime.takeIf { step.slot == thoughtSlot }
                is ReplyStep.Tool -> step.liveTime.takeIf { calls[step.slot]?.state == ToolCallState.Running }
            }
        }
    }
    val live = clocks.any { it != null }
    val lifecycle = if (live) LocalLifecycleOwner.current.lifecycle else null
    val scale = if (live) rememberCoroutineScope().coroutineContext[MotionDurationScale] else null
    val motion = lifecycle != null && lifecycle.currentStateFlow.collectAsState().value.isAtLeast(Lifecycle.State.STARTED) &&
        uiMotionEnabled(scale)
    var readings by remember(steps, clocks, motion) { mutableStateOf(measureSteps(steps, clocks, motion)) }
    if (lifecycle != null) {
        LaunchedEffect(steps, clocks, lifecycle, scale, motion) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    readings = measureSteps(steps, clocks, uiMotionEnabled(scale))
                    delay(100)
                }
            }
        }
    }
    return readings
}

/** Each cumulative boundary belongs to the reply version, even when prose or a fold separates its rows. */
@Composable
private fun animatedStepReadings(steps: List<ReplyStep>, readings: List<StepReading>,
    active: Boolean): List<StepReading> {
    if (!active || readings.none { it.interval != null } || !uiMotionEnabled()) return readings
    val live = readings.any { it.animate }
    var previous: State<Float>? = null
    return readings.mapIndexed { i, reading ->
        val interval = reading.interval ?: return@mapIndexed reading
        val start = previous
        val end = key(steps[i].slot, steps[i] is ReplyStep.Thought) {
            val spring = animateFloatAsState(interval.end,
                animationSpec = if (live) ProgressIndicatorDefaults.ProgressAnimationSpec else snap(),
                label = "Step interval boundary")
            when {
                interval.start == interval.end -> start
                !live || interval.end == 1f -> null
                else -> remember(spring, start) {
                    derivedStateOf { spring.value.coerceIn(start?.value ?: 0f, 1f) }
                }
            }
        }
        previous = end
        reading.copy(interval = interval.copy(movingStart = start, movingEnd = end))
    }
}

@Composable
private fun ReplyToolChain(replyId: String, block: ReplyBlock.Chain, readings: List<StepReading>, calls: Map<Int, ReplyToolCall>, query: String, thought: String, pendingSlots: Set<Int>,
    inline: Boolean, followedByBody: Boolean, generating: Boolean, timeColumn: Dp?, currentTool: Int?,
    openedTools: MutableState<Set<Int>>?, answerCard: @Composable (ReplyToolCall) -> Unit, openRecord: (Int) -> Unit,
    thoughtRow: @Composable (ReplyStep.Thought, Int, Int, StepReading) -> Unit) {
    val hasThought = block.steps.any { it is ReplyStep.Thought }
    // The caller keys each chain by reply revision and its first step. A body delta
    // changes the automatic cutoff, never a user's decision to open this chain.
    var expanded by rememberSaveable { mutableStateOf(false) }
    val hidden = remember(block.steps, followedByBody, generating, pendingSlots, calls, query, thought) {
        val limit = if (followedByBody) block.steps.size else (block.steps.size - 2).coerceAtLeast(0)
        val watchTools = followedByBody && generating
        if (!watchTools && pendingSlots.isEmpty() && query.isBlank()) return@remember limit
        // Never tuck an answer form, live tool or highlighted search hit behind the summary.
        (0 until limit).firstOrNull { i ->
            when (val step = block.steps[i]) {
                is ReplyStep.Tool -> {
                    val call = calls.getValue(step.slot)
                    step.slot in pendingSlots || (watchTools &&
                        (call.state == ToolCallState.Running || call.state == ToolCallState.Requested)) ||
                        (query.isNotBlank() && call.name.contains(query, ignoreCase = true))
                }
                is ReplyStep.Thought -> query.isNotBlank() &&
                    thought.substring(step.start, step.end).contains(query, ignoreCase = true)
            }
        } ?: limit
    }
    val search = LocalThreadPageSearch.current
    val target = search?.current?.id
    if (target != null) LaunchedEffect(target, search.visit) {
        if (block.steps.take(hidden).any { it.pageItemId(replyId) == target }) expanded = true
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (block.unplaced) Text(stringResource(R.string.turn_tool_position_unknown), fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        val tag = if (hasThought) "message-thought" else "message-tool-chain"
        val steps: @Composable () -> Unit = {
            Column(Modifier.padding(horizontal = if (inline) 0.dp else 12.dp, vertical = 4.dp)) {
                val rows: @Composable (IntRange, Int) -> Unit = { indices, start ->
                    val count = block.steps.size - start
                    for (index in indices) {
                        val step = block.steps[index]
                        val reading = readings[index]
                        key(step.slot, step is ReplyStep.Thought) {
                            when (step) {
                                is ReplyStep.Thought -> thoughtRow(step, index - start, count, reading)
                                is ReplyStep.Tool -> RecordedToolStep(calls.getValue(step.slot), reading, query, index - start, count,
                                    slot = step.slot, inline = inline, generating = generating, timeColumn = timeColumn,
                                    isCurrent = step.slot == currentTool, pendingForm = step.slot in pendingSlots, openedTools = openedTools,
                                    modifier = Modifier.pageSearchTarget(step.pageItemId(replyId)),
                                    answerCard = answerCard, openRecord = { openRecord(step.slot) })
                            }
                        }
                    }
                }
                if (hidden > 0) ChainFoldControl(expanded, hidden, plain = inline) { expanded = !expanded }
                // Appending a step can increase the automatic cutoff. Keep existing rows in
                // their original container while open, and never clip a pending form.
                val prefix = if (expanded) minOf(remember { hidden }, hidden) else hidden
                if (prefix > 0) {
                    VerticalDisclosure(expanded) {
                        Column { rows(0 until prefix, 0) }
                    }
                }
                rows(prefix until block.steps.size, if (expanded) 0 else hidden)
            }
        }
        if (inline) {
            Box(Modifier.fillMaxWidth().testTag(tag)) {
                val ink = if (LocalMessageStyle.current.tone == MessageTone.Dark) Color(0xFFB5CAD7)
                    else MaterialTheme.colorScheme.onBackground
                CompositionLocalProvider(LocalContentColor provides ink, content = steps)
            }
        } else {
            ChatTintedSurface(ChatSurface.ThoughtAndTools, replyCardWidth.testTag(tag), steps)
        }
    }
}

internal fun ReplyToolCall.stepTitle(resources: Resources): String {
    val argument = titleArgument()
    return when {
        name == ASK_USER -> resources.getString(R.string.panel_ask_user)
        argument != null -> resources.getString(if (name in shellToolNames) R.string.turn_shell_title else R.string.turn_search_title, argument)
        else -> name.ifBlank { resources.getString(R.string.turn_unnamed_tool) }
    }
}

@Composable
private fun RecordedToolStep(call: ReplyToolCall, reading: StepReading, query: String, index: Int, count: Int,
    slot: Int, inline: Boolean, generating: Boolean, timeColumn: Dp?, isCurrent: Boolean, pendingForm: Boolean, modifier: Modifier,
    openedTools: MutableState<Set<Int>>?, answerCard: @Composable (ReplyToolCall) -> Unit, openRecord: () -> Unit) {
    val asking = call.name == ASK_USER
    val resources = androidx.compose.ui.platform.LocalContext.current.resources
    val icon = remember(call.name, call.arguments) { replyToolIcon(call.name, call.arguments) }
    val shell = remember(call.name, call.result) { call.shellPreview() }
    // A late result can reach a completed call before the next step starts. An older,
    // still-running parallel call never takes over the current inline detail.
    var sawRunning by remember(isCurrent) { mutableStateOf(false) }
    if (isCurrent && (call.state == ToolCallState.Running || pendingForm) && !sawRunning) SideEffect { sawRunning = true }
    val automatic = isCurrent && (call.state == ToolCallState.Running || sawRunning || reading.elapsedMs != null)
    // A live override expires with its automatic state. Never promote it to a saved choice.
    val liveOpen = if (isCurrent) {
        if (openedTools != null && slot in openedTools.value) SideEffect { openedTools.value -= slot }
        key(automatic) { rememberSaveable { mutableStateOf(automatic) } }
    } else null
    val detailOpen = liveOpen?.value ?: (slot in openedTools?.value.orEmpty())
    val record = if (inline && !asking) remember(call.name, call.arguments, call.result) {
        InlineToolRecord.from(call)
    } else null
    val label = remember(call.name, call.arguments, record, LocalConfiguration.current) {
        if (inline && call.name in shellToolNames) {
            val detail = record?.structured as? RecordedToolDetail.Shell
            detail?.description?.lineSequence()?.joinToString(" ") ?: detail?.command?.let { command ->
                val line = command.lineSequence().joinToString(" ").trim()
                val end = line.offsetByCodePoints(0, line.codePointCount(0, line.length).coerceAtMost(40))
                val title = if (end < line.length) line.substring(0, end) + "…" else line
                resources.getString(R.string.turn_shell_title, title)
            } ?: resources.getString(R.string.turn_shell_name)
        } else call.stepTitle(resources)
    }
    val receipt = inline && asking && !pendingForm && call.state == ToolCallState.Completed && call.result != null
    val toggleDetail: (() -> Unit)? = if (openedTools == null || record == null && !receipt) null else fun() {
        when {
            liveOpen != null -> liveOpen.value = !detailOpen
            detailOpen -> openedTools.value -= slot
            else -> openedTools.value += slot
        }
    }
    TimelineStep(icon, label, query, index, count, modifier = modifier, status = stringResource(toolStatus(call.state)), reading = reading,
        showStatusWithTime = call.state != ToolCallState.Completed, timeColumn = timeColumn,
        chatStep = if (inline && !asking) ChatStepPresentation(ChatStepKind.Tool, slot,
            running = generating && call.state == ToolCallState.Running, failed = call.state == ToolCallState.Failed,
            incomplete = call.state == ToolCallState.Incomplete) else null,
        detail = call.result.takeUnless { asking || inline }, shell = shell, summaryExit = shell?.exitCode.takeIf { inline && !detailOpen },
        inlineToggle = toggleDetail, inlineToggleTag = "step-inline-toggle:tool:$slot",
        open = if (inline) detailOpen else !asking && call.result != null, toggle = openRecord)
    if (record != null) InlineStepDetail(detailOpen, "tool:$slot") { InlineToolFields(record, query, openRecord) }
    if (asking && (!inline || pendingForm)) {
        if (inline) StepDetailDivider(Modifier.padding(start = stepIconColumn + stepColumnGap))
        Box(if (inline) Modifier else Modifier.stepContinuation(index + 1 < count)) { answerCard(call) }
    } else if (receipt) VerticalDisclosure(detailOpen) {
        Column(Modifier.fillMaxWidth().testTag("step-inline-detail:tool:$slot")) {
            StepDetailDivider(Modifier.padding(start = stepIconColumn + stepColumnGap))
            answerCard(call)
        }
    }
}

@Composable
private fun InlineStepDetail(open: Boolean, tag: String, content: @Composable () -> Unit) {
    VerticalDisclosure(open) {
        Column(Modifier.fillMaxWidth().testTag("step-inline-detail:$tag").padding(stepBodyPadding),
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            StepDetailDivider()
            val colors = chatStepColors(LocalMessageStyle.current.tone == MessageTone.Dark)
            CompositionLocalProvider(LocalContentColor provides colors.onSurface, content = content)
        }
    }
}

@Composable
private fun StepDetailDivider(modifier: Modifier = Modifier) {
    HorizontalDivider(modifier.testTag("step-detail-divider"), thickness = .5.dp,
        color = LocalContentColor.current.copy(alpha = .18f))
}

@Composable
private fun ThoughtDetail(value: String, query: String) {
    val ink = LocalContentColor.current
    SelectionContainer {
        Text(highlighted(value, query), Modifier.fillMaxWidth(), style = MaterialTheme.typography.bodySmall,
            color = if (LocalMessageStyle.current.tone == MessageTone.Dark) Color(0xFFDCE2E5) else ink.copy(alpha = .8f))
    }
}

@Composable
private fun ChainFoldControl(expanded: Boolean, hidden: Int, plain: Boolean, toggle: () -> Unit) {
    val state = stringResource(if (expanded) R.string.turn_expanded else R.string.turn_collapsed)
    val label = if (expanded) stringResource(R.string.turn_collapse_steps)
        else pluralStringResource(R.plurals.turn_show_steps, hidden, hidden)
    val control = Modifier.fillMaxWidth().testTag("steps-fold-control")
        .clickable(interactionSource = null, indication = StepIndication, role = UiRole.Button, onClick = toggle)
        .semantics { stateDescription = state }
    if (plain) {
        Box(control.padding(vertical = 6.dp)) {
            // Keep the original tap height and prose position with the smaller label.
            Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.labelMedium, lineHeight = MaterialTheme.typography.labelLarge.lineHeight)
        }
    } else {
        val dark = LocalMessageStyle.current.tone == MessageTone.Dark
        val ink = if (dark) Color(0xFF91D0EE) else MaterialTheme.colorScheme.primary
        Row(control.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(stepColumnGap)) {
            Box(Modifier.width(stepIconColumn), contentAlignment = Alignment.Center) {
                Icon(painterResource(if (expanded) R.drawable.lucide_chevron_up else R.drawable.lucide_chevron_down),
                    null, Modifier.size(16.dp), tint = ink)
            }
            Text(label, color = ink, style = MaterialTheme.typography.labelMedium)
        }
    }
}

private fun DrawScope.stepAxisX(): Float {
    val inset = stepIconColumn.toPx() / 2
    return if (layoutDirection == LayoutDirection.Ltr) inset else size.width - inset
}

@Composable
private fun Modifier.stepContinuation(continues: Boolean, line: Color = LocalContentColor.current.copy(alpha = .16f)): Modifier {
    if (!continues) return this
    return drawBehind {
        val x = stepAxisX()
        drawLine(line, Offset(x, 0f), Offset(x, size.height), 1.dp.toPx())
    }
}

// Keep the Material focus and hover feedback on these rows while dropping only the press ripple.
internal data object StepIndication : IndicationNodeFactory {
    override fun create(interactionSource: InteractionSource) = ripple().create(object : InteractionSource {
        override val interactions = interactionSource.interactions.filterNot { it is PressInteraction }
    })
}

private enum class ChatStepKind(val tag: String) { Thought("thought"), Tool("tool") }

// Ocean role colors for the controls and inline detail inside chat Steps.
internal data class ChatStepColors(val primary: Color, val secondary: Color, val error: Color,
    val onSurface: Color, val onSurfaceVariant: Color, val outlineVariant: Color)

private val darkChatSteps = ChatStepColors(
    primary = Color(0xFF8BD0EF), secondary = Color(0xFFB4CAD6), error = Color(0xFFFFB4AB),
    onSurface = Color(0xFFDFE3E7), onSurfaceVariant = Color(0xFFC0C8CD), outlineVariant = Color(0xFF40484C)
)
private val lightChatSteps = ChatStepColors(
    primary = Color(0xFF116682), secondary = Color(0xFF4D616C), error = Color(0xFFBA1A1A),
    onSurface = Color(0xFF171C1F), onSurfaceVariant = Color(0xFF40484C), outlineVariant = Color(0xFFC0C8CD)
)
internal fun chatStepColors(dark: Boolean) = if (dark) darkChatSteps else lightChatSteps
private data class ChatStepPresentation(val kind: ChatStepKind, val slot: Int, val running: Boolean,
    val failed: Boolean = false, val incomplete: Boolean = false, val summary: String? = null)

@Composable
private fun TimelineStep(@DrawableRes icon: Int, label: String, query: String, index: Int, count: Int,
    reading: StepReading, status: String? = null, showStatusWithTime: Boolean = false,
    detail: String? = null, shell: ShellPreview? = null, summaryExit: Int? = null,
    inlineToggle: (() -> Unit)? = null, inlineToggleTag: String = "",
    modifier: Modifier = Modifier, open: Boolean = false, toggle: (() -> Unit)? = null,
    chatStep: ChatStepPresentation? = null, timeColumn: Dp? = null) {
    val dark = LocalMessageStyle.current.tone == MessageTone.Dark
    val colors = chatStepColors(dark)
    val ink = if (chatStep == null) LocalContentColor.current else colors.secondary
    val line = if (chatStep == null) ink.copy(alpha = .16f) else colors.outlineVariant
    val stepMotion = chatStep != null && uiMotionEnabled() &&
        LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState().value.isAtLeast(Lifecycle.State.STARTED)
    val highlight = if (chatStep == null && reading.animate) {
        rememberInfiniteTransition(label = "Running step").animateFloat(0f, 1f,
            infiniteRepeatable(tween(1600, easing = LinearEasing)), label = "Step text highlight")
    } else null
    val state = stringResource(if (open) R.string.turn_expanded else R.string.turn_collapsed)
    val duration = reading.elapsedMs?.takeIf { it >= 0 }?.let { stringResource(R.string.turn_step_seconds, BigDecimal.valueOf(it, 3)) }
    val rowState = when {
        status == null -> state
        duration != null -> stringResource(R.string.turn_step_duration, status, duration)
        else -> null
    }
    val interaction = if (toggle == null) Modifier else Modifier.clickable(
        interactionSource = null, indication = StepIndication, role = UiRole.Button,
        onClickLabel = if (status != null) stringResource(R.string.turn_tool_details) else null, onClick = toggle
    ).then(if (rowState != null) Modifier.semantics { stateDescription = rowState } else Modifier)
    Row(modifier.fillMaxWidth().drawBehind {
        val x = stepAxisX()
        val middle = size.height / 2
        val cut = stepNodeSize.toPx() / 2
        if (index > 0) drawLine(line, Offset(x, 0f), Offset(x, (middle - cut).coerceAtLeast(0f)), 1.dp.toPx())
        if (index + 1 < count) drawLine(line, Offset(x, (middle + cut).coerceAtMost(size.height)), Offset(x, size.height), 1.dp.toPx())
    }.then(interaction).padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(stepColumnGap)) {
        Box(Modifier.size(width = stepIconColumn, height = stepNodeSize), contentAlignment = Alignment.Center) {
            val iconInk = when (chatStep?.kind) {
                ChatStepKind.Thought -> ink
                ChatStepKind.Tool -> colors.onSurface.copy(alpha = .7f)
                null -> ink.copy(alpha = .78f)
            }
            if (chatStep?.kind == ChatStepKind.Tool && chatStep.running) {
                val opacity = if (!stepMotion) null else rememberInfiniteTransition(label = "Running tool")
                    .animateFloat(.3f, 1f, infiniteRepeatable(tween(600), RepeatMode.Reverse), label = "Tool activity opacity")
                Spacer(Modifier.size(10.dp).testTag("step-tool-activity:${chatStep.slot}")
                    .graphicsLayer { alpha = opacity?.value ?: .65f }.background(colors.primary, CircleShape))
            } else Icon(painterResource(icon), null, Modifier.size(14.dp), tint = iconInk)
        }
        val title: @Composable (Modifier) -> Unit = { textModifier ->
            if (chatStep?.kind == ChatStepKind.Thought) ThoughtHeading(label, chatStep.summary, query, chatStep.running, stepMotion, ink, textModifier)
            else if (chatStep?.running == true) ThoughtHeading(label, null, query, true, stepMotion, ink, textModifier)
            else {
                val modifier = if (highlight == null) textModifier else textModifier.wrapContentWidth(Alignment.Start)
                    .testTag("step-running-title").stepHighlight(highlight)
                Text(highlighted(label, query), modifier, style = MaterialTheme.typography.titleSmall,
                    color = ink, overflow = TextOverflow.Ellipsis, maxLines = 2)
            }
        }
        val metadata: @Composable () -> Unit = {
            summaryExit?.let { ShellExitLabel(it) }
            if (duration != null && chatStep == null) {
                Column(horizontalAlignment = Alignment.End) {
                    if (showStatusWithTime && status != null) Text(status, style = MaterialTheme.typography.labelSmall, color = ink)
                    val modifier = if (highlight == null) Modifier else Modifier.testTag("step-running-duration").stepHighlight(highlight)
                    Text(duration, modifier, softWrap = false, style = MaterialTheme.typography.labelSmall, color = ink)
                }
            } else if (status != null && (duration == null || showStatusWithTime)) Text(status, style = MaterialTheme.typography.labelSmall,
                color = if (dark) ink else ink.copy(alpha = .65f))
        }
        if (inlineToggle == null) {
            title(Modifier.weight(1f))
            metadata()
        } else BoxWithConstraints(Modifier.weight(1f)) {
            // Reserve both trailing actions first. Large text can wrap underneath the title.
            if (maxWidth < 96.dp * LocalDensity.current.fontScale) {
                Column(Modifier.fillMaxWidth()) {
                    title(Modifier.fillMaxWidth())
                    metadata()
                }
            } else Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(stepColumnGap),
                verticalAlignment = Alignment.CenterVertically) {
                title(Modifier.weight(1f))
                metadata()
            }
        }
        if (inlineToggle != null) {
            val action = stringResource(if (open) R.string.model_collapse_section else R.string.model_expand_section, label)
            Box(Modifier.size(width = 32.dp, height = 24.dp).testTag(inlineToggleTag).clickable(interactionSource = null, indication = StepIndication,
                role = UiRole.Button, onClickLabel = action, onClick = inlineToggle).semantics { stateDescription = state },
                contentAlignment = Alignment.Center) {
                Icon(painterResource(if (open) R.drawable.lucide_chevron_up else R.drawable.lucide_chevron_down),
                    action, Modifier.size(16.dp), tint = if (chatStep == null) ink.copy(alpha = .72f) else colors.onSurfaceVariant)
            }
        }
        if (toggle != null) Icon(painterResource(if (status != null) R.drawable.lucide_chevron_right
            else if (open) R.drawable.lucide_chevron_up else R.drawable.lucide_chevron_down),
            null, Modifier.size(16.dp), tint = if (chatStep == null) ink.copy(alpha = .55f) else colors.onSurfaceVariant)
    }
    val noFraction = chatStep != null && (chatStep.running || chatStep.failed || chatStep.incomplete)
    if (noFraction || reading.interval != null || chatStep != null && duration != null) {
        val progressInk = if (chatStep?.failed == true) colors.error else ink
        Row(Modifier.fillMaxWidth().stepContinuation(index + 1 < count, line)
            .padding(start = stepIconColumn + stepColumnGap, end = if (chatStep == null) 24.dp else 2.dp,
                bottom = if (chatStep == null) 4.dp else 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) {
                if (noFraction && chatStep != null) UnmeasuredStepBar(progressInk, chatStep.kind.tag, chatStep.running && stepMotion)
                else reading.interval?.let { StepDurationBar(it, ink, reading.animate) }
            }
            if (chatStep != null && timeColumn != null) {
                Spacer(Modifier.width(stepColumnGap))
                val timeBounds = if (duration != null) Modifier.testTag("step-${chatStep.kind.tag}-time:${chatStep.slot}") else Modifier
                Box(timeBounds.width(timeColumn), contentAlignment = Alignment.CenterEnd) {
                    if (duration != null) ThoughtElapsedText(duration, chatStep.running, stepMotion, progressInk)
                }
            }
        }
    }
    VerticalDisclosure(open && detail != null) {
        if (detail == null) return@VerticalDisclosure
        Box(Modifier.fillMaxWidth().stepContinuation(index + 1 < count, line).padding(stepBodyPadding)) {
            val previewAction = Modifier.fillMaxWidth().clickable(interactionSource = null, indication = StepIndication,
                role = UiRole.Button, onClickLabel = stringResource(R.string.turn_tool_details), onClick = { toggle?.invoke() })
            if (status == null) ThoughtDetail(detail, query) else if (shell != null) {
                Column(previewAction, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    shell.exitCode?.let { ShellExitLabel(it) }
                    shell.stdout?.let { stdout ->
                        val desc = stringResource(R.string.turn_shell_stdout)
                        Box(Modifier.fillMaxWidth().background(Color(0xFF1B2023), HubShapes.Small)
                            .semantics { stateDescription = desc }.padding(horizontal = 8.dp, vertical = 6.dp)) {
                            Text(highlighted(stdout, query), style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp, lineHeight = 14.sp, color = Color(0xFFDCE2E5), maxLines = 8, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            } else {
                Text(highlighted(detail, query), previewAction, fontSize = 12.sp, lineHeight = 16.8.sp, letterSpacing = 0.sp,
                    color = if (dark) Color(0xFFBFE5F6) else ink.copy(alpha = .8f), maxLines = 4, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/** A moving highlight on the existing text layer. Only drawing observes the per-frame phase. */
private fun Modifier.stepHighlight(phase: State<Float>): Modifier =
    graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }.drawWithCache {
        val band = size.width * .7f
        val clear = Color.White.copy(alpha = 0f)
        val brush = Brush.horizontalGradient(listOf(clear, Color.White.copy(alpha = .26f), clear),
            endX = band.coerceAtLeast(1f))
        onDrawWithContent {
            drawContent()
            val progress = if (layoutDirection == LayoutDirection.Ltr) phase.value else 1f - phase.value
            translate(left = (size.width + band) * progress - band) {
                drawRect(brush, size = Size(band, size.height), blendMode = BlendMode.SrcAtop)
            }
        }
    }

@Composable
private fun UnmeasuredStepBar(ink: Color, kind: String, motion: Boolean) {
    val track = ink.copy(alpha = .15f)
    Box(Modifier.fillMaxWidth().height(WavyProgressIndicatorDefaults.LinearContainerHeight).testTag("step-duration-bar"),
        contentAlignment = Alignment.Center) {
        if (motion) LinearWavyProgressIndicator(Modifier.fillMaxSize().testTag("step-$kind-indeterminate"),
            color = ink, trackColor = track)
        else MeasuredBarSegment(track, Modifier.fillMaxWidth().height(4.dp))
    }
}

@Composable
private fun StepDurationBar(interval: StepInterval, ink: Color, running: Boolean) {
    val start = interval.movingStart?.value ?: interval.start
    val end = interval.movingEnd?.value ?: interval.end
    val straight = Modifier.fillMaxWidth().height(4.dp)
    Box(Modifier.fillMaxWidth().height(WavyProgressIndicatorDefaults.LinearContainerHeight).testTag("step-duration-bar"),
        contentAlignment = Alignment.CenterStart) {
        MeasuredBarSegment(ink.copy(alpha = .15f), straight)
        MeasuredBarSegment(ink, if (running) Modifier.matchParentSize() else straight,
            startFraction = start, lengthFraction = end - start, running = running)
    }
}

@Composable
internal fun ReplyTranslationBody(chatId: String, msg: Message, query: String, translations: ReplyTranslations) {
    val runs = translations.progress.collectAsState()
    val run = remember(chatId, msg, runs) {
        derivedStateOf { runs.value[msg.id]?.takeIf { it.chatId == chatId && it.source === msg } }
    }.value
    val saved = msg.translation
    if (run == null && saved == null) return
    val language = run?.language ?: saved?.language.orEmpty()
    val value = run?.text ?: saved?.text.orEmpty()
    var expanded by rememberSaveable(msg.id, language, query) { mutableStateOf(true) }
    ChatTintedSurface(ChatSurface.Translation, Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth().clickable { expanded = !expanded }, verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(painterResource(R.drawable.lucide_languages), null, Modifier.size(18.dp))
                Text(stringResource(R.string.turn_translation_in, language), Modifier.weight(1f),
                    fontSize = 13.sp, fontWeight = MaterialTheme.typography.labelLarge.fontWeight)
                Icon(painterResource(if (expanded) R.drawable.lucide_chevron_up else R.drawable.lucide_chevron_down),
                    null, Modifier.size(14.dp))
            }
            if (run != null) TextButton(onClick = { translations.cancel(msg.id) }) {
                Text(stringResource(if (run.failed) android.R.string.ok else R.string.settings_cancel))
            }
            VerticalDisclosure(expanded) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (run?.failed == true) Text(stringResource(R.string.turn_translation_failed), color = MaterialTheme.colorScheme.error)
                    else if (run != null && value.isEmpty()) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (value.isNotBlank()) MarkdownBody(value, query, Modifier.fillMaxWidth(),
                        MaterialTheme.typography.bodyMedium.copy(fontSize = 15.5.sp, lineHeight = 21.7.sp, letterSpacing = 0.sp), chat = true)
                }
            }
        }
    }
}

@Composable
internal fun TranslationDialog(chatId: String, msg: Message, vm: HubViewModel, close: () -> Unit) {
    val locale = LocalConfiguration.current.locales[0]
    var language by rememberSaveable(chatId, msg.id) { mutableStateOf(msg.translation?.language ?: locale.displayLanguage) }
    val catalog by vm.providers.catalog.collectAsState()
    val entry = catalog.selectedEntry(Mode.Chat)?.takeIf { (_, provider) -> provider.chatProtocol() != null }
    val route = entry?.route
    val keyIssue = entry?.let { (model, provider) -> provider.chatKeyIssue(model, vm.providers.sessionKey(provider)) }
    val runs by vm.translations.progress.collectAsState()
    AlertDialog(onDismissRequest = close, title = { Text(stringResource(R.string.turn_translate)) },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(language, { if (it.length <= 80 && it.none(Char::isISOControl)) language = it }, singleLine = true,
                label = { Text(stringResource(R.string.turn_target_language)) })
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (choice in listOf("中文", "English", "日本語"))
                    AssistChip(onClick = { language = choice }, label = { Text(choice) })
            }
            if (route == null) Text(stringResource(R.string.turn_translation_model_needed), color = MaterialTheme.colorScheme.error)
            else Text(stringResource(R.string.turn_translation_model, entry.second.name, entry.first.name),
                style = MaterialTheme.typography.bodySmall)
            if (keyIssue != null) Text(keyIssue, color = MaterialTheme.colorScheme.error)
            if (msg.translation != null || runs[msg.id] != null) TextButton(onClick = { vm.translations.clear(chatId, msg); close() }) {
                Text(stringResource(R.string.turn_translation_clear))
            }
        } }, confirmButton = { TextButton(enabled = route != null && keyIssue == null && language.isNotBlank(), onClick = {
            if (route != null && vm.providers.catalog.value.selectedEntry(Mode.Chat)?.route == route)
                vm.translations.start(chatId, msg, language, route)
            close()
        }) { Text(stringResource(R.string.turn_translate)) } },
        dismissButton = { TextButton(onClick = close) { Text(stringResource(R.string.settings_cancel)) } })
}
