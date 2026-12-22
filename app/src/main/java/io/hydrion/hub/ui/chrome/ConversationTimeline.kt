package io.hydrion.hub.ui.chrome

import android.content.res.Resources
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role as UiRole
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.hydrion.hub.R
import io.hydrion.hub.ui.theme.ChatTextWeight
import io.hydrion.hub.model.AskUserInbox
import io.hydrion.hub.model.Conversation
import io.hydrion.hub.model.Generation
import io.hydrion.hub.model.LocalAssistant
import io.hydrion.hub.model.Message
import io.hydrion.hub.model.ReplyStep
import io.hydrion.hub.model.Role
import io.hydrion.hub.timeline.preview.searchState
import io.hydrion.hub.timeline.preview.timelineInputLabel
import io.hydrion.hub.timeline.query.TimelineRecord
import io.hydrion.hub.ui.messages.ReplyBlock
import io.hydrion.hub.ui.messages.ReplyTimeline
import io.hydrion.hub.ui.messages.ReplyAvatar
import io.hydrion.hub.ui.messages.StepIndication
import io.hydrion.hub.ui.messages.replyPlainText
import io.hydrion.hub.ui.messages.replyBlocks
import io.hydrion.hub.ui.messages.displayBlocks
import io.hydrion.hub.ui.messages.pageItemId
import io.hydrion.hub.ui.messages.shellPreview
import io.hydrion.hub.ui.messages.stepTitle
import io.hydrion.hub.ui.messages.toolSlots
import io.hydrion.hub.ui.LocalThreadPageSearch
import io.hydrion.hub.ui.PageSearchItem
import io.hydrion.hub.ui.ThreadPageSearch
import io.hydrion.hub.ui.TurnTimeFormatter
import io.hydrion.hub.ui.pageSearchTarget
import io.hydrion.hub.ui.messages.shellToolNames
import java.time.ZoneId

private val thoughtColor = Color(0xFFBCA2EB)
private val replyColor = Color(0xFF88C4E8)
private val unknownColor = Color(0xFF89909C)

private data class TimelineEvent(val label: Int, val color: Color, val tool: String? = null)

private fun toolEvent(name: String): TimelineEvent {
    val color = when (name) {
        in shellToolNames -> Color(0xFFE7B66F)
        "read_file" -> Color(0xFF80C6A5)
        "web_search_call", "web_search", "web_search_preview", "search_web", "builtin_search", "chat_search" -> Color(0xFF86A5DF)
        else -> Color.hsl(Math.floorMod(name.hashCode(), 360).toFloat(), .48f, .70f)
    }
    return TimelineEvent(R.string.turn_unnamed_tool, color, name.takeIf { it.isNotBlank() })
}

/** Body offsets and ordered steps belong to the displayed reply revision. A request clock cannot order them. */
private fun Message.timelineEvents(): List<TimelineEvent> {
    val unknown = TimelineEvent(R.string.timeline_unordered, unknownColor)
    val thoughtEvent = TimelineEvent(R.string.turn_thinking, thoughtColor)
    val body = TimelineEvent(R.string.timeline_reply, replyColor)
    val calls = toolSlots()
    if (replySteps.isEmpty()) {
        val legacyTool = tool
        if (thought.isNotBlank()) {
            return if (text.isBlank() && calls.isEmpty() && legacyTool == null) listOf(thoughtEvent) else listOf(unknown)
        }
        if (legacyTool != null) return if (text.isBlank() && calls.isEmpty()) listOf(toolEvent(legacyTool)) else listOf(unknown)
        // The old aggregate format does not order tools at the same body offset.
        if (calls.size > 1 && calls.values.distinctBy { it.bodyOffset }.size != calls.size) return listOf(unknown)
    } else {
        if (replySteps.filterIsInstance<ReplyStep.Tool>().map { it.slot }.toSet() != calls.keys ||
            (thought.isNotBlank() && replySteps.none { it is ReplyStep.Thought })) return listOf(unknown)
    }
    if (text.isBlank() && replySteps.isNotEmpty()) return replySteps.map { step ->
        when (step) {
            is ReplyStep.Thought -> thoughtEvent
            is ReplyStep.Tool -> toolEvent(calls.getValue(step.slot).name)
        }
    }
    val blocks = replyBlocks(calls)
    if (blocks.any { it is ReplyBlock.Chain && it.unplaced }) {
        if (calls.size == 1 && text.isBlank() && thought.isBlank()) return listOf(toolEvent(calls.values.single().name))
        return listOf(unknown)
    }
    return buildList {
        for (block in blocks) when (block) {
            is ReplyBlock.Body -> add(body)
            is ReplyBlock.Chain -> for (step in block.steps) add(when (step) {
                is ReplyStep.Thought -> thoughtEvent
                is ReplyStep.Tool -> toolEvent(calls.getValue(step.slot).name)
            })
        }
        if (isEmpty()) add(TimelineEvent(R.string.timeline_no_events, unknownColor))
    }
}

private data class TimelineTurn(val prompt: Message?, val replies: List<Message>) {
    val first: Message get() = prompt ?: replies.first()
    val label: String get() = prompt?.timelineInputLabel().orEmpty()
    val headingId: String get() = "${first.id}:heading"
    val events by lazy(LazyThreadSafetyMode.NONE) { replies.map { it.timelineEvents() } }
    val bands by lazy(LazyThreadSafetyMode.NONE) { events.flatten().ifEmpty { listOf(TimelineEvent(R.string.timeline_no_events, unknownColor)) } }
    val axis by lazy(LazyThreadSafetyMode.NONE) {
        TurnAxisBands(bands.map { it.color }, replies.lastOrNull()?.status == Generation.Completed)
    }
}

// The visible message sequence already reflects version selection. Assistant continuations stay with their prompt.
private fun List<Message>.timelineTurns(): List<TimelineTurn> = buildList {
    var index = 0
    while (index < this@timelineTurns.size) {
        val prompt = this@timelineTurns[index].takeIf { it.role == Role.User }
        if (prompt != null) index++
        val start = index
        while (index < this@timelineTurns.size && this@timelineTurns[index].role == Role.Assistant) index++
        add(TimelineTurn(prompt, this@timelineTurns.subList(start, index)))
    }
}

private val whitespace = Regex("""\s+""")

private fun Generation.searchState() = when (this) {
    Generation.Sending, Generation.Generating -> "running"
    Generation.Completed -> "completed"
    Generation.Stopped -> "stopped"
    Generation.Error -> "failed"
}

private class TurnSearchItems(val labels: List<PageSearchItem>, val facts: List<PageSearchItem>)

private fun TimelineTurn.searchItems(number: Int, stamp: String, resources: Resources): TurnSearchItems {
    val labels = mutableListOf<PageSearchItem>()
    val facts = mutableListOf<PageSearchItem>()
    val turn = number.toLong()
    val title = label
    // One visible target may carry several facts. Neither a tool slot nor a body offset is a public item ID.
    fun addItem(id: String, text: String, record: TimelineRecord) {
        if (text.isBlank()) return
        val target = PageSearchItem(id, text, first.id,
            body = if (id == headingId) title else text, timeMs = record.timeMs)
        labels += target
        facts += target.copy(record = record)
    }
    val headingTime = first.createdAt.takeIf { it >= 0 }
    addItem(headingId, "$title #$number, $stamp", TimelineRecord("turn", turn, turn,
        state = replies.lastOrNull()?.status?.searchState(), timeMs = headingTime))
    if (prompt != null && title.isNotBlank()) {
        facts += PageSearchItem(headingId, title, first.id, TimelineRecord("item", null, turn,
            type = if (prompt.text.isBlank()) "input" else "text", from = "user", timeMs = headingTime))
    }
    val item = TimelineRecord("item", null, turn, from = "assistant")
    for ((i, reply) in replies.withIndex()) {
        val calls = reply.toolSlots()
        val unordered = events[i].firstOrNull()?.label == R.string.timeline_unordered
        val body = item.copy(type = "text", state = reply.status.searchState(), timeMs = reply.createdAt.takeIf { it >= 0 })
        if (unordered) addItem("${reply.id}:body:0", replyPlainText(reply.text), body)
        reply.tool?.let { addItem("${reply.id}:local", it, item.copy(type = "function_call")) }
        for (block in reply.displayBlocks(calls, unordered)) when (block) {
            is ReplyBlock.Body -> addItem("${reply.id}:body:${block.start}", replyPlainText(block.text), body)
            is ReplyBlock.Chain -> for (step in block.steps) {
                val id = step.pageItemId(reply.id)
                when (step) {
                    is ReplyStep.Thought -> addItem(id, resources.getString(R.string.turn_thinking), item.copy(type = "reasoning"))
                    is ReplyStep.Tool -> calls[step.slot]?.let { call ->
                        val state = call.state.searchState()
                        addItem(id, call.name + " " + call.stepTitle(resources), item.copy(type = "function_call", state = state))
                        // Output shares the call's target, but its raw content is never searchable.
                        if (call.result != null) facts += PageSearchItem(id, "", first.id,
                            item.copy(type = "function_call_output", from = "tool", state = state, exit = call.shellPreview()?.exitCode))
                    }
                }
            }
        }
    }
    return TurnSearchItems(labels, facts)
}

private fun TimelineTurn.preview(): String = buildString {
    for (reply in replies) {
        if (length >= 384) break
        val snippet = replyPlainText(reply.text.take(384 - length)).replace(whitespace, " ").trim()
        if (snippet.isNotEmpty()) {
            if (isNotEmpty()) append(' ')
            append(snippet)
        }
    }
}

@Composable
private fun PublishTimelineItems(thread: String, turns: List<TimelineTurn>, timestamps: TurnTimeFormatter, search: ThreadPageSearch) {
    val config = LocalConfiguration.current
    val resources = LocalContext.current.resources
    val byTurn = turns.mapIndexed { i, turn ->
        key(turn.first.id) {
            remember(turn, i, config, timestamps) {
                turn.searchItems(i + 1, timestamps.format(turn.first.createdAt), resources)
            }
        }
    }
    val items = remember(byTurn) { byTurn.flatMap { it.labels } }
    val typedItems = remember(byTurn) { byTurn.flatMap { it.facts } }
    SideEffect {
        search.scopeThread = thread
        search.scan = null
        search.labelsOnly = false
        search.totalTurns = turns.size
        search.publish(0, items, facts = typedItems)
    }
}

@Composable
internal fun ConversationTimeline(chat: Conversation, assistant: LocalAssistant?, inbox: AskUserInbox) {
    val turns = remember(chat.messages) { chat.messages.timelineTurns() }
    val list = rememberLazyListState()
    val search = LocalThreadPageSearch.current
    val zone = ZoneId.systemDefault()
    val timestamps = TurnTimeFormatter.current(zone)
    if (search != null) PublishTimelineItems(chat.id, turns, timestamps, search)
    val hit = search?.current
    val index = remember(turns, hit?.turn) { turns.indexOfFirst { it.first.id == hit?.turn } }
    LaunchedEffect(hit?.id, index, search?.visit) {
        if (index >= 0 && list.layoutInfo.visibleItemsInfo.none { it.key == hit?.turn }) list.scrollToItem(index)
    }
    val recordedTime = remember(turns) { { index: Int -> turns[index].first.createdAt } }
    TimelineAxisLayout(chat.id, list, turns.size, { turns[it].axis }, recordedTime, zone) { full ->
        TimelineCards(chat, assistant, inbox, turns, list, full, search, timestamps)
    }
}

@Composable
private fun TimelineCards(chat: Conversation, assistant: LocalAssistant?, inbox: AskUserInbox,
    turns: List<TimelineTurn>, list: LazyListState, full: Boolean, search: ThreadPageSearch?, timestamps: TurnTimeFormatter) {
    val colors = MaterialTheme.colorScheme
    val hit = search?.current
    val rail = timelineRailMotion()
    LazyColumn(Modifier.fillMaxSize().testTag("thread-timeline-list"), state = list,
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 24.dp)) {
        if (turns.isEmpty()) item {
            Text(stringResource(R.string.thread_timeline_empty), color = colors.onSurfaceVariant)
        }
        itemsIndexed(turns, key = { _, turn -> turn.first.id }) { index, turn ->
            val events = turn.events
            val bands = turn.bands
            val last = index == turns.lastIndex
            var expanded by rememberSaveable(chat.id, turn.first.id) { mutableStateOf(false) }
            val target = hit?.takeIf { it.turn == turn.first.id }
            if (target != null && target.id != turn.headingId) LaunchedEffect(target.id, search.visit) { expanded = true }
            val state = stringResource(if (expanded) R.string.turn_expanded else R.string.turn_collapsed)
            val stamp = remember(turn.first.createdAt, timestamps) { timestamps.format(turn.first.createdAt) }
            TimelineCard(Modifier.fillMaxWidth().then(if (full) Modifier else Modifier.localTurnAxis(turn.axis, index == 0, last, colors.onSurface, rail))
                .railInset(rail).padding(bottom = if (last) 0.dp else 12.dp)
                .testTag("timeline-turn-" + turn.first.id)) {
                Column(Modifier.fillMaxWidth().clickable(interactionSource = null, indication = StepIndication,
                    enabled = turn.replies.isNotEmpty(), role = UiRole.Button) { expanded = !expanded }
                    .semantics { stateDescription = state }.padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    TimelineHeading(turn.label, "#${index + 1}, $stamp", expanded,
                        modifier = Modifier.pageSearchTarget(turn.headingId), prompt = true, expandable = turn.replies.isNotEmpty())
                    if (!expanded) {
                        val reply = turn.replies.lastOrNull()
                        if (reply != null) {
                            val preview = remember(turn.replies) { turn.preview() }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                ReplyAvatar(reply, assistant, 20.dp, Modifier.testTag("timeline-avatar"))
                                Text(preview.ifEmpty { bands.first().let { it.tool ?: stringResource(it.label) } },
                                    Modifier.weight(1f).testTag("timeline-preview"), maxLines = 2, overflow = TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                            }
                        } else Text(stringResource(R.string.thread_timeline_empty), style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant)
                    }
                }
                if (expanded) TimelineDetails {
                    turn.replies.forEachIndexed { i, reply ->
                        key(reply.id) {
                            if (i > 0) HorizontalDivider(Modifier.padding(start = 28.dp), color = colors.outlineVariant)
                            Row(Modifier.fillMaxWidth().padding(vertical = 4.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                ReplyAvatar(reply, assistant, 20.dp)
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    ReplyTimeline(reply, "", chat.id, inbox, proseWeight = ChatTextWeight, inlineSteps = false,
                                        separateUnordered = events[i].firstOrNull()?.label == R.string.timeline_unordered)
                                    if (events[i].singleOrNull()?.label == R.string.timeline_no_events)
                                        Text(stringResource(R.string.timeline_no_events), style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
