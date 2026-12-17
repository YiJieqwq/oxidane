package io.hydrion.hub.ui.messages

import io.hydrion.hub.model.Message
import io.hydrion.hub.model.ReplyStep
import io.hydrion.hub.model.ReplyToolCall
import io.hydrion.hub.model.isActive

internal sealed interface ReplyBlock {
    data class Body(val text: String, val start: Int = 0) : ReplyBlock
    data class Chain(val steps: List<ReplyStep>, val unplaced: Boolean = false) : ReplyBlock
}

internal fun Message.toolSlots() = toolCalls.withIndex().associate { (index, call) -> (call.slot ?: -1 - index) to call }

internal fun ReplyStep.pageItemId(reply: String) = if (this is ReplyStep.Tool) "$reply:tool:$slot" else "$reply:thought:$slot"

internal fun Message.displayBlocks(calls: Map<Int, ReplyToolCall>, separateUnordered: Boolean): List<ReplyBlock> {
    val resolved = replyBlocks(calls)
    if (!separateUnordered) return resolved
    return buildList {
        val steps = resolved.filterIsInstance<ReplyBlock.Chain>().flatMap { it.steps }
        val recorded = steps.filterIsInstance<ReplyStep.Tool>().mapTo(mutableSetOf()) { it.slot }
        for (step in steps) add(ReplyBlock.Chain(listOf(step)))
        // Display each surviving legacy record without asserting a position in the body.
        for (slot in calls.keys - recorded) add(ReplyBlock.Chain(listOf(ReplyStep.Tool(slot))))
        if (thought.isNotBlank() && steps.none { it is ReplyStep.Thought })
            add(ReplyBlock.Chain(listOf(ReplyStep.Thought(0, 0, 0, thought.length))))
    }
}

internal fun Message.replyBlocks(calls: Map<Int, ReplyToolCall>): List<ReplyBlock> {
    val order = replySteps.ifEmpty {
        // Legacy replies retain their one aggregate thought and any known tool positions.
        buildList {
            if (thought.isNotBlank()) add(ReplyStep.Thought(0, 0, 0, thought.length))
            for (slot in calls.keys) add(ReplyStep.Tool(slot))
        }
    }
    val placed = sortedMapOf<Int, MutableList<ReplyStep>>()
    val unplaced = mutableListOf<ReplyStep>()
    for (step in order) {
        val offset = when (step) {
            is ReplyStep.Thought -> {
                if ((step.start until step.end).all { thought[it].isWhitespace() }) continue
                step.bodyOffset
            }
            is ReplyStep.Tool -> calls[step.slot]?.bodyOffset
        }
        if (offset == null || offset < 0 || (!status.isActive && offset > text.length)) unplaced += step
        else placed.getOrPut(offset.coerceAtMost(text.length)) { mutableListOf() } += step
    }
    return buildList {
        var chain = mutableListOf<ReplyStep>()
        var cursor = 0
        fun emitBody(end: Int) {
            val start = cursor
            val body = text.substring(start, end)
            cursor = end
            if (body.isBlank()) return
            if (chain.isNotEmpty()) {
                add(ReplyBlock.Chain(chain))
                chain = mutableListOf()
            }
            add(ReplyBlock.Body(body, start))
        }
        for ((offset, steps) in placed) {
            emitBody(offset)
            chain.addAll(steps)
        }
        emitBody(text.length)
        if (chain.isNotEmpty()) add(ReplyBlock.Chain(chain))
        if (unplaced.isNotEmpty()) add(ReplyBlock.Chain(unplaced, unplaced = true))
    }
}
