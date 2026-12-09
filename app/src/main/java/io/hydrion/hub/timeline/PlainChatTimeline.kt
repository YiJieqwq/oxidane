package io.hydrion.hub.timeline

import io.hydrion.hub.model.ASK_USER
import io.hydrion.hub.model.ToolRecordText
import io.hydrion.hub.model.ToolCallState
import io.hydrion.hub.model.GenerationToolCalls
import io.hydrion.hub.model.toolOutputDigests
import io.hydrion.hub.model.CHAT_PROTOCOL_PARAMETER
import io.hydrion.hub.model.Generation
import io.hydrion.hub.model.Conversation
import io.hydrion.hub.model.Message
import io.hydrion.hub.model.Mode
import io.hydrion.hub.model.Role
import io.hydrion.hub.provider.ChatProtocol
import io.hydrion.hub.model.chatRequestHistory
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.json.JSONObject
import io.hydrion.hub.timeline.TimelineFact as F

private val threadName = Regex("[A-Za-z0-9_-]{1,128}")

private fun resolveThread(root: File, thread: String): File {
    require(threadName.matches(thread))
    val folder = File(root, thread)
    require(folder.canonicalFile == File(root.canonicalFile, thread))
    return folder
}

internal data class OutputOwner(val thread: String, val turn: String)
/** One bounded display batch per active isolated turn. Raw fragments never enter this state. */
internal data class LiveToolOutput(val proposal: String, val at: Long, val pending: List<OutputChunk> = emptyList())

/** Internal opt-in. The normal app supplies no recorder or storage location. */
internal class PlainChatTimeline(
    private val root: File,
    val process: PlainChatProcess = PlainChatProcess.current,
    val observedOutputTool: String? = null,
    private val onWriteFailure: (Exception) -> Unit,
) {

    private val output = MutableStateFlow(emptyMap<OutputOwner, LiveToolOutput>())
    val liveOutput = output.asStateFlow()

    /** Resolve only within the explicitly injected isolation root. Call on the IO dispatcher. */
    fun threadDirectory(thread: String): File = resolveThread(root, thread)

    fun turn(chat: Conversation, reply: Message, history: List<Message>): PlainChatTurn? {
        val user = history.lastOrNull() ?: return null
        val route = reply.remoteModel ?: return null
        if (chat.mode != Mode.Chat || user.role != Role.User || user.id != reply.replyTo ||
            reply.imageInvocation != null || reply.parameters[CHAT_PROTOCOL_PARAMETER] != ChatProtocol.ResponsesHttp.name ||
            history.any { message ->
                message.id in chat.versions || message.attachments.isNotEmpty() || message.imageKeys.isNotEmpty() ||
                    message.toolCalls.any { it.name != ASK_USER && it.name != observedOutputTool }
            } ||
            !threadName.matches(chat.id)) return null
        val model = reply.parameters["model"] ?: return null
        return PlainChatTurn(root, chat.id, TimelineSettings(chat.assistantId, route.providerId, model),
            history, reply, process, observedOutputTool, output, onWriteFailure)
    }
}

internal class PlainChatTurn(
    private val root: File, private val thread: String, private val settings: TimelineSettings,
    private val history: List<Message>, reply: Message, private val process: PlainChatProcess,
    private val observedOutputTool: String?, private val output: MutableStateFlow<Map<OutputOwner, LiveToolOutput>>,
    private val onWriteFailure: (Exception) -> Unit,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<PlainChatTurn> {
        private val terminalTypes = setOf("response.completed", "response.failed", "response.incomplete")
        private val responseTypes = terminalTypes + setOf("response.created", "response.in_progress")
    }

    private val clockRun = process.incarnation
    private val journal = Mutex()
    private val checkpointText = mutableMapOf<String, String>()
    private var finalized = false
    private val user = history.last()
    private val acceptedElapsed = android.os.SystemClock.elapsedRealtime()
    private val createdAt = reply.createdAt
    private val turn = "turn:" + user.id
    private val outputOwner = OutputOwner(thread, turn)
    private val replyId = reply.id
    private val generation = "generation:$replyId"
    private var round = 1
    private val dispatchSuffix get() = if (round == 1) replyId else "$replyId:$round"
    private val request get() = "request:$dispatchSuffix"
    private val attempt get() = "attempt:$dispatchSuffix"
    private val dispatch get() = "dispatch:$dispatchSuffix"
    private val response get() = "response:$dispatchSuffix"
    private var awaitingOutput = false
    private var questionRound = false
    private var betweenRequests = false
    private var privacy = ToolRecordText()
    private data class Call(val proposal: String, val streamsOutput: Boolean, var state: ToolCallState = ToolCallState.Requested) {
        val execution get() = "execute:$proposal"
        val result get() = "result:$proposal"
    }
    private val calls = mutableMapOf<String, Call>()
    private val receipts = GenerationToolCalls<String>()
    private fun safeId(raw: String) = if ((questionRound || observedOutputTool != null) && (privacy.name(raw) != raw || raw.startsWith("hash:")))
        "hash:" + digest(raw.toByteArray()) else raw
    private val itemScope get() = "generation:$dispatchSuffix"
    private fun itemKey(id: String) = "begin:$itemScope:" + digest(id.toByteArray())
    private val boundary = "input:" + user.id
    private var db: ThreadTimeline? = null
    private var disabled = false
    private var attempted = false
    private var sent = false
    private var providerId: String? = null
    private val openItems = mutableSetOf<String>()
    private val endedItems = mutableSetOf<String>()
    private var visibleText: ((String) -> String?)? = null
    private var providerEnd: Outcome? = null

    private fun observation(id: String, fact: F, origin: Origin = Origin.CLIENT) =
        Observation(id, fact, System.currentTimeMillis(), origin, clockRun = clockRun,
            elapsedMs = android.os.SystemClock.elapsedRealtime())

    /** Observation failures must never fail, retry or otherwise change a chat request. */
    private suspend fun record(block: suspend () -> Unit) {
        try { withContext(NonCancellable) { journal.withLock { if (!disabled && !finalized) block() } } } catch (cancel: CancellationException) { throw cancel }
        catch (error: Exception) { disabled = true; onWriteFailure(error) }
    }

    suspend fun begin() = record {
        withContext(Dispatchers.IO) {
            val folder = resolveThread(root, thread)
            db = if (folder.exists()) ThreadTimeline.open(folder, thread) else ThreadTimeline.create(root, thread, settings)
            val store = requireNotNull(db)
            check(store.threadId == thread)
            store.beginCapture(turn, process, listOf(
                Observation(turn, F.Turn, user.createdAt, clockRun = clockRun, elapsedMs = acceptedElapsed),
                Observation(generation, F.Generation(turn), createdAt),
                Observation(boundary, F.Input(generation, user.text), user.createdAt),
                Observation(request, F.Request(generation), createdAt),
            ))
        }
    }

    /** Sample normalized, identified text on the same cadence as the ordinary chat checkpoint. */
    suspend fun checkpoint() = withContext(Dispatchers.IO) {
        journal.withLock {
            val store = db ?: return@withLock
            if (disabled || finalized) return@withLock
            val changed = openItems.mapNotNull { id ->
                val key = "\n" + itemKey(id)
                visibleText?.invoke(id)?.takeIf { it != checkpointText[key] }?.let { key to it }
            }.toMap()
            if (changed.isEmpty()) return@withLock
            try {
                store.checkpoint(turn, checkpointText, changed)
                checkpointText.putAll(changed)
            } catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) { onWriteFailure(error) }
        }
    }

    suspend fun connecting(questions: Boolean, headers: Map<String, String>) = record {
        val starts = mutableListOf<Observation>()
        if (attempted) {
            round++
            starts += observation(request, F.Request(generation))
            providerEnd = null
            providerId = null
            openItems.clear()
            endedItems.clear()
            checkpointText.clear()
            visibleText = null
            sent = false
            betweenRequests = false
        }
        awaitingOutput = false
        questionRound = questions
        if (questions || observedOutputTool != null) privacy = ToolRecordText(headers)
        starts += observation(attempt, F.Attempt(generation))
        requireNotNull(db).append(starts)
        attempted = true
    }

    /** This hook follows successful body write and close. It makes no claim of server acknowledgement. */
    suspend fun dispatched(body: JSONObject) = record {
        val store = requireNotNull(db)
        if (sent || body.optString("model") != settings.model || body.has("instructions")) return@record
        if (body.has("tools")) {
            val tools = body.optJSONArray("tools") ?: return@record
            if (!questionRound || tools.length() != 1 || tools.optJSONObject(0)?.optString("name") != ASK_USER) return@record
        }
        val input = body.optJSONArray("input") ?: return@record
        val sentAt = System.currentTimeMillis()
        val elapsed = android.os.SystemClock.elapsedRealtime()
        if (round > 1) {
            // The host appends the tool outputs to the actual wire body. Match IDs AND exact
            // serialized answers in memory. Do not persist raw answers, replay envelopes or arguments.
            val written = receipts.matchingResults(body.toolOutputDigests())
            if (written.isEmpty()) return@record
            val fact = F.Dispatch(request, attempt, store.registerSettings(settings), emptyList(), observedResults = written.toList())
            val facts = mutableListOf(Observation(dispatch, fact, sentAt, clockRun = clockRun, elapsedMs = elapsed))
            for (result in written) facts += Observation("sent:$dispatch:$result", F.ToolDelivery(result, dispatch),
                sentAt, clockRun = clockRun, elapsedMs = elapsed)
            val at = store.append(facts).last()
            val active = output.value[outputOwner]
            if (active != null && calls.values.any { it.proposal == active.proposal && it.result in written })
                output.update { it + (outputOwner to active.copy(at = at)) }
            sent = true
            return@record
        }
        val transcript = history.chatRequestHistory()
        val slices = mutableListOf<InputSlice>()
        if (input.length() != transcript.size) return@record
        for ((index, row) in transcript.withIndex()) {
            val actual = input.optJSONObject(index) ?: return@record
            val isUser = row.role == Role.User
            if (actual.optString("role") != (if (isUser) "user" else "assistant") || actual.opt("content") != row.text) return@record
            val owner = (if (isUser) "input:" else "generation:") + row.id
            val reference = store.sentTextReference(owner, isUser, row.text, row.status == Generation.Stopped) ?: return@record
            slices += InputSlice(reference, row.text)
        }
        val revision = store.registerSettings(settings)
        store.append(listOf(Observation(dispatch, F.Dispatch(request, attempt, revision, slices), sentAt,
            clockRun = clockRun, elapsedMs = elapsed)))
        sent = true
    }

    suspend fun toolStarted(callId: String) = record {
        val call = calls[callId] ?: return@record
        if (call.state != ToolCallState.Requested) return@record
        val at = requireNotNull(db).append(listOf(observation(call.execution, F.ToolExecution(call.proposal)))).single()
        if (call.streamsOutput) output.update { it + (outputOwner to LiveToolOutput(call.proposal, at)) }
        call.state = ToolCallState.Running
    }

    /** Display batches have no input reference or delivery. Only an observed execution may own them. */
    suspend fun toolOutput(callId: String, chunks: List<OutputChunk>, flush: Boolean) = record {
        val call = calls[callId] ?: return@record
        if (!call.streamsOutput || call.state != ToolCallState.Running || chunks.isEmpty()) return@record
        require(chunks.size <= 16 && chunks.all { it.display != null && it.text.length <= 256 })
        val current = output.value[outputOwner]?.takeIf { it.proposal == call.proposal } ?: return@record
        val next = if (flush) {
            val at = requireNotNull(db).append(chunks.map { chunk ->
                observation("output:${call.execution}:${chunk.number}",
                    F.ToolOutput(call.execution, chunk.number, chunk.channel, chunk.text, chunk.display))
            }).last()
            current.copy(at = at, pending = emptyList())
        } else current.copy(pending = chunks.toList())
        output.update { it + (outputOwner to next) }
    }

    suspend fun toolAnswered(callId: String, answer: JSONObject, safeReceipt: String?) = record {
        val call = calls[callId] ?: return@record
        if (call.state != ToolCallState.Running) return@record
        val display = safeReceipt?.takeIf { it.endsWith('}') }
        val at = requireNotNull(db).append(listOf(observation(call.result,
            F.ToolResult(call.execution, ToolOutcome.SUCCEEDED, displayJson = display)))).single()
        if (call.streamsOutput) output.update { it + (outputOwner to LiveToolOutput(call.proposal, at)) }
        receipts.confirm(callId, call.result, digest(answer.toString().toByteArray()))
        call.state = ToolCallState.Completed
    }

    /** Consume the already parsed frame. Raw frames and tool arguments remain transient. */
    suspend fun frame(type: String, event: JSONObject, visibleText: (String) -> String?, awaitingAnswers: Boolean) {
        if (!sent || disabled || providerEnd != null) return
        if (type !in responseTypes && type != "response.output_item.added" && type != "response.output_item.done") return
        val payload = if (type in responseTypes) event.optJSONObject("response") else null
        val item = if (payload == null) event.optJSONObject("item") else null
        if (payload == null && item == null) return
        record {
            this.visibleText = visibleText
            val facts = mutableListOf<Observation>()
            val remote = payload?.opt("id") as? String
            if (remote != null) {
                if (providerId != null && providerId != remote) { disabled = true; return@record }
                if (providerId == null) {
                    facts += observation(response, F.Response(dispatch, safeId(remote)), Origin.PROVIDER)
                    providerId = remote
                }
            }
            if (providerId == null) {
                // The parser can accept a question response lacking a provider ID. The exchange
                // ended, but no response binding or associated tool facts can be asserted.
                if (awaitingAnswers && type == "response.completed") {
                    requireNotNull(db).append(listOf(observation("end:$attempt", F.EntityEnd(attempt, Outcome.COMPLETED))))
                    betweenRequests = true
                }
                return@record
            }
            fun itemFact(value: JSONObject, added: Boolean) {
                val name = value.optString("name")
                if (value.optString("type") == "function_call" && ((questionRound && name == ASK_USER) || name == observedOutputTool)) {
                    val id = (value.opt("call_id") as? String)?.takeIf { it.isNotBlank() && it.length <= 256 && it.none(Char::isISOControl) } ?: return
                    if (name == observedOutputTool) awaitingOutput = true
                    if (receipts.claim(listOf(id))) {
                        val call = Call("proposal:$generation:" + digest(id.toByteArray()), name == observedOutputTool)
                        facts += observation(call.proposal, F.ToolProposed(response, safeId(id), name), Origin.PROVIDER)
                        calls[id] = call
                    }
                    return
                }
                if (value.optString("type") != "message" || value.optString("role") != "assistant") return
                val id = value.opt("id") as? String ?: return
                val key = digest(id.toByteArray())
                if (added) {
                    facts += observation(itemKey(id), F.ItemBegin(response, safeId(id), boundary, ItemType.TEXT), Origin.PROVIDER)
                    if (id !in endedItems) openItems.add(id)
                } else {
                    val outcome = when (value.optString("status")) {
                        "completed" -> Outcome.COMPLETED
                        "incomplete" -> Outcome.INTERRUPTED
                        "failed" -> Outcome.FAILED
                        else -> return
                    }
                    facts += observation("end:$itemScope:$key", F.ItemEnd(response, safeId(id), outcome,
                        visibleText = visibleText(id)), Origin.PROVIDER)
                    openItems.remove(id)
                    endedItems.add(id)
                }
            }
            if (item != null && type in setOf("response.output_item.added", "response.output_item.done")) {
                itemFact(item, type == "response.output_item.added")
            }
            if (payload != null && type in terminalTypes) {
                val outcome = when (if (type == "response.completed") payload.optString("status", "completed") else type.substringAfter('.')) {
                    "completed" -> Outcome.COMPLETED
                    "failed" -> Outcome.FAILED
                    "incomplete" -> Outcome.INTERRUPTED
                    else -> null
                }
                val output = payload.optJSONArray("output")
                if (output != null) for (i in 0 until output.length()) output.optJSONObject(i)?.let { itemFact(it, false) }
                if (outcome != null) {
                    val seconds = (payload.opt("completed_at") as? Number)?.takeIf { outcome == Outcome.COMPLETED }
                    val endedAt = seconds?.toString()?.toLongOrNull()?.takeIf { it in 0..Long.MAX_VALUE / 1000 }?.times(1000)
                    facts += observation("end:$response", F.EntityEnd(response, outcome, endedAt), Origin.PROVIDER)
                    providerEnd = outcome
                }
            }
            val terminal = providerEnd
            if (terminal == Outcome.COMPLETED && (awaitingAnswers || awaitingOutput)) {
                facts += observation("end:$attempt", F.EntityEnd(attempt, terminal))
                requireNotNull(db).append(facts)
                betweenRequests = true
            } else if (terminal != null) complete(requireNotNull(db), terminal, facts)
            else if (facts.isNotEmpty()) requireNotNull(db).append(facts)
        }
    }

    private suspend fun complete(store: ThreadTimeline, outcome: Outcome, facts: MutableList<Observation>) {
        // A completed response can omit individual item statuses. Leave those items open.
        if (!betweenRequests && outcome != Outcome.COMPLETED) for (id in openItems) {
            val partial = if (outcome == Outcome.CANCELLED) Outcome.CANCELLED else Outcome.INTERRUPTED
            facts += observation("local-end:$itemScope:" + digest(id.toByteArray()),
                F.ItemEnd(response, safeId(id), partial, visibleText = visibleText?.invoke(id)))
        }
        if (providerId != null && providerEnd == null) {
            facts += observation("local-end:$response", F.EntityEnd(response, outcome))
        }
        for (call in calls.values) if (call.state == ToolCallState.Running) {
            facts += observation("unknown:${call.proposal}", F.ToolResult(call.execution, ToolOutcome.UNKNOWN))
        }
        if (attempted && !betweenRequests) facts += observation("end:$attempt", F.EntityEnd(attempt, outcome))
        facts += observation("end:$generation", F.EntityEnd(generation, outcome))
        facts += observation("end:$turn", F.EntityEnd(turn, outcome))
        store.finishCapture(turn, facts)
        finalized = true
    }

    suspend fun finish(localOutcome: Outcome?) = withContext(NonCancellable + Dispatchers.IO) {
        try {
            record {
                val store = db ?: return@record
                val outcome = providerEnd?.takeUnless { betweenRequests } ?: localOutcome ?: return@record
                complete(store, outcome, mutableListOf())
            }
        } finally {
            journal.withLock {
                output.update { active ->
                    if (calls.values.any { it.streamsOutput && it.proposal == active[outputOwner]?.proposal }) active - outputOwner else active
                }
                try { db?.close() } catch (error: Exception) { onWriteFailure(error) }
                db = null
            }
        }
    }
}
