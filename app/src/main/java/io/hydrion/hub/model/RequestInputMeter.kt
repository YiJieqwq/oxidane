package io.hydrion.hub.model

import io.hydrion.hub.provider.ChatProtocol
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import java.lang.ref.WeakReference
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

internal enum class SocketPhase { Connecting, Connected, Closed }

internal data class RequestInput(val model: String, val estimate: RequestInputEstimate? = null,
    val reported: TokenUsage? = null, val number: Int = 1, val timeline: List<RequestTimeline> = emptyList(),
    // A process-local signal only. Never retain the listener, request or handshake in a reading.
    val socket: StateFlow<SocketPhase>? = null)

/** Counts belong to the latest wire request. Only its ordinal and observed event times go into local history. */
internal class RequestInputMeter(reply: Message, private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L }) :
    AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<RequestInputMeter>

    private val replyId = reply.id
    private var row = WeakReference(reply)
    private var timing: ReplyTiming? = null

    // A translation copies the row but retains this attempt's timing object. A retry or a
    // different selected version can have both the same logical id and the same timestamp.
    fun matches(message: Message?): Boolean = message != null &&
        (row.get() === message || message.id == replyId && timing != null && message.timing === timing)

    fun finished(reply: Message) {
        row = WeakReference(reply)
        timing = reply.timing
    }

    private val mutable = MutableStateFlow<RequestInput?>(null)
    val reading = mutable.asStateFlow()
    @Volatile var wire: Wire? = null
        private set
    private var sealed = false

    @Synchronized fun begin(model: String): RequestInput {
        val previous = mutable.value
        val input = RequestInput(model, number = (previous?.number ?: 0) + 1, timeline = previous?.timeline.orEmpty())
        if (!sealed) {
            wire = Wire(input.number)
            mutable.value = input
        }
        return input
    }

    @Synchronized fun record(input: RequestInput) {
        val current = mutable.value ?: return
        if (!sealed && current.number == input.number)
            mutable.value = input.copy(timeline = current.timeline, socket = current.socket)
    }

    @Synchronized fun finishTimeline(): List<RequestTimeline> {
        wire?.end()
        sealed = true
        return mutable.value?.timeline.orEmpty()
    }

    /** Captured once at the transport boundary. Late events cannot move into a continuation or retry. */
    inner class Wire(private val number: Int) {
        private val seenSlots = mutableSetOf<Int>()

        fun observeSocket(phase: StateFlow<SocketPhase>) = synchronized(this@RequestInputMeter) {
            val current = mutable.value
            if (!sealed && wire === this && current != null) mutable.value = current.copy(socket = phase)
        }

        fun start() = update { it ?: RequestTimeline(number, clockMs()) }

        // OkHttp's send enqueues a frame synchronously. Publish acceptance before a concurrent stop snapshots the reply.
        fun enqueue(send: () -> Boolean): Boolean = synchronized(this@RequestInputMeter) {
            val at = clockMs()
            send().also { accepted -> if (accepted) update { it ?: RequestTimeline(number, at) } }
        }

        fun end() = update { row -> row?.copy(endedMs = clockMs()) }

        fun observe(part: Message) = update { row ->
            if (row == null) return@update null
            val firstBody = row.firstBodyMs == null && part.text.isNotBlank()
            val calls = part.toolCalls.count { call -> call.slot?.let(seenSlots::add) == true }
            val terminal = !part.status.isActive
            if (!firstBody && calls == 0 && !terminal) return@update row
            val at = clockMs()
            row.copy(firstBodyMs = if (firstBody) at else row.firstBodyMs,
                toolMs = if (calls == 0) row.toolMs else row.toolMs + List(calls) { at },
                endedMs = at.takeIf { terminal })
        }

        private inline fun update(change: (RequestTimeline?) -> RequestTimeline?) {
            synchronized(this@RequestInputMeter) {
                if (sealed || wire !== this) return
                val input = mutable.value ?: return
                val last = input.timeline.lastOrNull()?.takeIf { it.number == number }
                if (last?.endedMs != null) return
                val next = change(last) ?: return
                if (next !== last) {
                    val earlier = if (last == null) input.timeline else input.timeline.dropLast(1)
                    mutable.value = input.copy(timeline = earlier + next)
                }
            }
        }
    }
}

internal fun ChatStream.withInputMeter(): ChatStream = { protocol, request, reply ->
    flow {
        val meter = currentCoroutineContext()[RequestInputMeter]
        if (meter == null) {
            emitAll(this@withInputMeter(protocol, request, reply))
        } else {
            var input = meter.begin(request.body.optString("model"))
            val estimate = withContext(Dispatchers.Default) {
                estimateRequestInput(request.body, completions = protocol == ChatProtocol.ChatCompletionsHttp)
            }
            input = input.copy(estimate = estimate)
            meter.record(input)
            this@withInputMeter(protocol, request, reply).collect { part ->
                val reported = part.usage
                if (reported != null && reported != input.reported) {
                    input = input.copy(reported = reported)
                    meter.record(input)
                }
                emit(part)
            }
        }
    }
}
