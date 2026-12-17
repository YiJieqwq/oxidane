package io.hydrion.hub.timeline.preview

import io.hydrion.hub.model.ChatStream
import io.hydrion.hub.model.Generation
import io.hydrion.hub.model.Message
import io.hydrion.hub.model.ResponsesTransport
import io.hydrion.hub.model.ToolCallState
import io.hydrion.hub.model.ToolResultDelivery
import io.hydrion.hub.provider.ChatProtocol
import io.hydrion.hub.provider.LocalModelRequest
import io.hydrion.hub.timeline.OutputChannel
import io.hydrion.hub.timeline.OutputChunk
import io.hydrion.hub.timeline.OutputDisplay
import io.hydrion.hub.timeline.PlainChatTurn
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import org.json.JSONObject

internal const val OUTPUT_FIXTURE_TOOL = "sample_progress"
private const val callId = "sample-progress-call"
internal val outputFixturePrompts = setOf("sample-output", "sample-output-hold")

internal fun outputFixtureCall() = JSONObject().put("id", "sample-call-item").put("type", "function_call")
    .put("name", OUTPUT_FIXTURE_TOOL).put("call_id", callId).put("arguments", "{}").put("status", "completed")

/** Only complete fixture status lines are public. Arbitrary text and prefixes of overlong lines
 * never leave these bounded channel buffers. Number lines in the order their terminators arrive. */
internal class FixtureOutputBatches(private val publish: suspend (List<OutputChunk>, Boolean) -> Unit) {
    private class Line(val buffer: StringBuilder = StringBuilder(), var overlong: Boolean = false)
    private val lines = OutputChannel.entries.associateWith { Line() }
    private val pending = mutableListOf<OutputChunk>()
    private var next = 1L

    suspend fun receive(channel: OutputChannel, fragment: String) {
        val line = lines.getValue(channel)
        for (character in fragment) {
            if (character == '\n') {
                val display = when {
                    line.overlong -> OutputDisplay.TRUNCATED
                    line.buffer.toString() in publicLines -> OutputDisplay.TEXT
                    else -> OutputDisplay.REDACTED
                }
                val text = if (display == OutputDisplay.TEXT) line.buffer.toString() else display.name
                pending += OutputChunk(next++, channel, text, display)
                line.buffer.clear()
                line.overlong = false
                if (pending.size == 2) flush() else publish(pending.toList(), false)
            } else if (line.buffer.length < 128) line.buffer.append(character)
            else line.overlong = true
        }
    }

    suspend fun flush() {
        if (pending.isEmpty()) return
        publish(pending.toList(), true)
        pending.clear()
    }

    private companion object {
        val publicLines = setOf("Reading sample", "Checking sample", "Sample ready")
    }
}

/** Only installed by the internal QA launcher. The in-memory peer proposes a fixed tool without
 * adding it to the model catalogue. Recording and reopening have no way to start this producer. */
internal fun fixtureToolStream(transport: ResponsesTransport, pause: suspend () -> Unit = { delay(1_000) }): ChatStream =
    { protocol, prepared, reply -> flow {
        check(protocol == ChatProtocol.ResponsesHttp)
        val input = prepared.body.getJSONArray("input")
        val prompt = input.optJSONObject(input.length() - 1)?.optString("content")
        if (prompt !in outputFixturePrompts) {
            emitAll(transport.stream(prepared, reply))
            return@flow
        }
        val recorder = requireNotNull(currentCoroutineContext()[PlainChatTurn])
        var proposal: Message? = null
        transport.stream(prepared, reply).collect { part ->
            if (part.status == Generation.Completed) proposal = part else emit(part)
        }
        val first = requireNotNull(proposal)
        val tool = first.toolCalls.single()
        check(tool.name == OUTPUT_FIXTURE_TOOL)
        recorder.toolStarted(callId)
        emit(first.copy(status = Generation.Generating, toolCalls = listOf(tool.copy(state = ToolCallState.Running))))

        val batch = FixtureOutputBatches { chunks, flush -> recorder.toolOutput(callId, chunks, flush) }
        batch.receive(OutputChannel.STDOUT, "Reading sam")
        batch.receive(OutputChannel.STDOUT, "ple\n")
        batch.receive(OutputChannel.STDERR, "Checking sample\n")
        pause()
        batch.receive(OutputChannel.STDERR, "sample-credential-")
        batch.receive(OutputChannel.STDERR, "violet-731\n")
        batch.receive(OutputChannel.STDOUT, "x".repeat(129) + "\n")
        batch.receive(OutputChannel.STDOUT, "Sample ready\n") // Pending until the explicit final flush.
        if (prompt == "sample-output-hold") awaitCancellation()
        pause()
        batch.flush()

        val result = JSONObject().put("status", "ready")
        recorder.toolAnswered(callId, result, result.toString())
        val completed = tool.copy(state = ToolCallState.Completed, result = result.toString(), delivery = ToolResultDelivery.Unconfirmed)
        emit(first.copy(status = Generation.Generating, toolCalls = listOf(completed)))
        val body = JSONObject(prepared.body.toString())
        body.getJSONArray("input").put(outputFixtureCall()).put(JSONObject().put("type", "function_call_output")
            .put("call_id", callId).put("output", result.toString()))
        val follow = LocalModelRequest(prepared.model, prepared.headers, body, prepared.parameters, prepared.url, prepared.questions)
        transport.stream(follow, reply).collect { part ->
            val receipt = if (part.status == Generation.Completed) completed.copy(delivery = ToolResultDelivery.Acknowledged) else completed
            emit(part.copy(toolCalls = listOf(receipt), replySteps = first.replySteps))
        }
    } }
