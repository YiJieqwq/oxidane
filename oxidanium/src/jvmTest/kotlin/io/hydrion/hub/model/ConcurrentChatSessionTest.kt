package io.hydrion.hub.model

import io.hydrion.hub.provider.ChatProtocol
import io.hydrion.hub.timeline.Outcome
import java.security.MessageDigest
import java.util.HexFormat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ConcurrentChatSessionTest {
    private val a = ChatRoute(RemoteModel("a", "a-id"), ChatProtocol.ResponsesHttp, "wire-a")
    private val b = ChatRoute(RemoteModel("b", "b-id"), ChatProtocol.ResponsesHttp, "wire-b")
    private val questionTool = "ask_user_input_v0"
    private val callId = "shared-call"
    private val blue = """{"answers":{"pick":{"type":"single","skipped":false,"custom":false,"value":"Blue"}}}"""

    private data class Answer(val callId: String, val value: String) {
        val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.encodeToByteArray()))
    }

    private data class Write(val request: SessionRequest, val route: ChatRoute, val outputs: List<Answer>, val slots: Set<Int>)
    private data class End(val thread: String, val source: String, val outcome: Outcome)

    // These are in-memory adapter inputs and response gates. The Android counterpart observes
    // the serialized HTTP request bodies and the SQLite write and terminal receipts.
    private inner class MockTransport {
        val catalog = mutableMapOf(a.model to a, b.model to b)
        val credentialLookups = mutableListOf<RemoteModel>()
        val writes = mutableListOf<Write>()
        val ends = mutableListOf<End>()
        val questionOpened = CompletableDeferred<Int>()
        val submit = CompletableDeferred<String>()
        val aWaiting = CompletableDeferred<Unit>()
        val finishA = CompletableDeferred<Unit>()
        val bWaiting = CompletableDeferred<Unit>()
        val finishB2 = CompletableDeferred<Unit>()

        fun exchange(request: SessionRequest) = object : SessionExchange {
            override suspend fun stream(recordAnswer: (Message) -> Unit): Flow<Message> {
                val reply = request.reply
                val recorded = ChatRoute.recorded(requireNotNull(reply.remoteModel), reply.parameters)
                val candidate = catalog[recorded.model]
                assertNull(recorded.issueFor(candidate, request.retry))
                val route = requireNotNull(candidate)
                credentialLookups += route.model
                return toolReplyRounds(emptyList<Answer>(), questionTool, requestLimit = 3, reject = { error(it.name) }) { outputs, calls ->
                    val slots = calls.matchingResults(outputs.asSequence().map { it.callId to it.digest })
                    val asks = route == a && outputs.isEmpty()
                    val replies = flow {
                        writes += Write(request, route, outputs, slots)
                        when {
                            asks -> {
                                assertTrue(request.questionsAllowed)
                                assertTrue(calls.claim(listOf(callId)))
                                val call = ReplyToolCall(questionTool, ToolCallState.Requested, slot = 0)
                                emit(reply.copy(status = Generation.Completed, toolCalls = listOf(call)))
                            }
                            route == a -> {
                                // Opening the reader can emit a local empty row before any provider evidence.
                                emit(reply.copy(status = Generation.Generating))
                                aWaiting.complete(Unit)
                                finishA.await()
                                emit(reply.copy(status = Generation.Completed, text = "Finished Interleaved A"))
                            }
                            else -> {
                                val version = writes.count { it.route == b }
                                if (version == 2) {
                                    bWaiting.complete(Unit)
                                    finishB2.await()
                                }
                                emit(reply.copy(status = Generation.Completed, text = "B reply $version"))
                            }
                        }
                    }
                    ToolExchange(replies, slots, hasCalls = { asks }) { answers ->
                        val slot = answers.start(0)
                        questionOpened.complete(slot)
                        val answer = Answer(callId, submit.await())
                        recordAnswer(answers.submitted(slot, answer.value))
                        answers.confirm(callId, slot, answer.digest)
                        listOf(answer)
                    }
                }
            }

            override fun terminal(reply: Message, outcome: Outcome) {
                ends += End(request.chat.id, reply.sourceId, outcome)
            }
        }
    }

    @Test fun twoThreadsKeepTheirRequestsReceiptsAndReplyVersionsIndependent() = runBlocking {
        withTimeout(10_000) {
            val peer = MockTransport()
            var saved = SavedWorkspace()
            val checkpoints = mutableListOf<Pair<String, Message>>()
            val session = object : ChatSession(this, { saved = it }, checkpoint = { thread, row -> checkpoints += thread to row }) {
                override fun prepareTurn(request: SessionRequest): SessionExchange = peer.exchange(request)
            }
            session.restore(SavedWorkspace())
            session.setManualPanelTool(LocalAssistant.Default.id, ManualPanelTool.AskUser, true)
            fun current() = session.state.value.current
            fun send(route: ChatRoute, prompt: String) {
                session.selectModel(Mode.Chat, route.model)
                session.setDraft(prompt)
                val parameters = mapOf(CHAT_PROTOCOL_PARAMETER to requireNotNull(route.protocol).name,
                    "model" to requireNotNull(route.externalModelId))
                session.send(route.model.modelId, parameters, null, null, remoteModel = route.model)
            }
            suspend fun completedB(number: Int) = session.state.first {
                val row = it.current.messages.last()
                row.status == Generation.Completed && row.text == "B reply $number"
            }.current.messages.last()
            fun retryVisible(): ChatRouteIssue? {
                val reply = current().messages.last()
                val user = current().messages.single { it.id == reply.replyTo }
                val route = requireNotNull(retryChatModel(user, reply))
                val issue = ChatRoute.recorded(route, reply.parameters).issueFor(peer.catalog[route], retry = true)
                if (issue == null) session.regenerate(reply.id)
                return issue
            }

            send(a, "Interleaved A")
            val threadA = current().id
            val userA = current().messages.first()
            assertEquals(0, peer.questionOpened.await())
            assertEquals(ToolCallState.Running, current().messages.last().toolCalls.single().state)
            assertEquals(1, peer.writes.size)
            peer.submit.complete(blue)
            peer.aWaiting.await()
            val pendingA = current().messages.last()
            val call = pendingA.toolCalls.single()
            assertTrue(pendingA.status.isActive)
            assertEquals(0, call.slot)
            assertEquals(blue, call.result)
            assertEquals(ToolCallState.Completed, call.state)
            assertEquals(ToolResultDelivery.Unconfirmed, call.delivery)
            assertTrue(checkpoints.any { (thread, row) -> thread == threadA && row.sourceId == pendingA.sourceId && row.toolCalls == listOf(call) })
            assertTrue(peer.ends.isEmpty())

            session.newConversation()
            val threadB = current().id
            assertNotEquals(threadA, threadB)
            send(b, "Interleaved B")
            val b1 = completedB(1)
            val userB = current().messages.first()
            assertNull(retryVisible())
            peer.bWaiting.await()
            val b2Source = current().messages.last().sourceId
            session.chooseMessageVersion(b1.id, 0)
            assertEquals(b2Source, current().messages.last().sourceId)
            assertEquals(1, current().versions.getValue(b1.id).selected)
            assertEquals(pendingA, session.state.value.history.single { it.id == threadA }.messages.last())
            peer.finishB2.complete(Unit)
            val b2 = completedB(2)
            assertEquals(b2Source, b2.sourceId)
            session.chooseMessageVersion(b1.id, 0)
            assertEquals(b1.sourceId, current().messages.last().sourceId)
            session.selectModel(Mode.Chat, a.model)
            val beforeBlockedRetry = current()
            val writtenBeforeRetry = peer.writes.toList()
            val keysBeforeRetry = peer.credentialLookups.toList()
            assertEquals(listOf(a, a, b, b), writtenBeforeRetry.map { it.route })
            assertEquals(listOf(a.model, b.model, b.model), keysBeforeRetry)
            val drift = listOf(b.copy(protocol = ChatProtocol.ChatCompletionsHttp) to ChatRouteIssue.ProtocolChanged,
                b.copy(externalModelId = "wire-b-changed") to ChatRouteIssue.ExternalModelChanged)
            for ((changed, expected) in drift) {
                peer.catalog[b.model] = changed
                assertEquals(expected, retryVisible())
                yield()
                assertEquals(beforeBlockedRetry, current())
                assertEquals(beforeBlockedRetry, saved.history.single { it.id == threadB })
                assertEquals(keysBeforeRetry, peer.credentialLookups)
                assertEquals(writtenBeforeRetry, peer.writes)
                assertEquals(pendingA, session.state.value.history.single { it.id == threadA }.messages.last())
            }
            peer.catalog[b.model] = b
            assertNull(retryVisible())
            val b3 = completedB(3)
            assertEquals(a.model, peer.writes.last().request.chat.modelRoutes?.get(Mode.Chat))
            assertEquals(b.model, b3.remoteModel)
            session.chooseMessageVersion(b1.id, 1)
            session.chooseMessageVersion(b1.id, 0)
            assertEquals(b1.sourceId, current().messages.last().sourceId)

            val bEnds = listOf(b1, b2, b3).map { End(threadB, it.sourceId, Outcome.COMPLETED) }
            assertEquals(3, bEnds.map { it.source }.distinct().size)
            assertEquals(bEnds, peer.ends)
            peer.finishA.complete(Unit)
            session.state.first { state -> state.history.single { it.id == threadA }.messages.last().status == Generation.Completed }
            assertEquals(threadB, current().id)
            assertEquals(b1.sourceId, current().messages.last().sourceId)
            val finalA = saved.history.single { it.id == threadA }.messages.last()
            assertEquals(pendingA.sourceId, finalA.sourceId)
            assertEquals(a.model, finalA.remoteModel)
            assertEquals("Finished Interleaved A", finalA.text)
            assertEquals(call.copy(delivery = ToolResultDelivery.Acknowledged), finalA.toolCalls.single())
            val finalB = saved.history.single { it.id == threadB }
            val versions = finalB.versions.getValue(b1.id)
            assertEquals(0, versions.selected)
            assertEquals(listOf(b1, b2, b3), versions.ordered(finalB.messages.last()))
            assertTrue(listOf(b1, b2, b3).all { it.id == b1.id && it.remoteModel == b.model && it.toolCalls.isEmpty() })
            assertEquals(bEnds + End(threadA, finalA.sourceId, Outcome.COMPLETED), peer.ends)

            assertEquals(listOf(a.model, b.model, b.model, b.model), peer.credentialLookups)
            assertEquals(listOf(a, a, b, b, b), peer.writes.map { it.route })
            assertEquals(listOf(threadA, threadA, threadB, threadB, threadB), peer.writes.map { it.request.chat.id })
            assertEquals(listOf(finalA, finalA, b1, b2, b3).map { it.sourceId }, peer.writes.map { it.request.reply.sourceId })
            assertEquals(listOf(userA, userA, userB, userB, userB).map { listOf(it) }, peer.writes.map { it.request.history })
            assertEquals(listOf("Interleaved A", "Interleaved B"), listOf(userA.text, userB.text))
            assertEquals(listOf(false, false, false, true, true), peer.writes.map { it.request.retry })
            assertEquals(listOf(true, true, true, false, false), peer.writes.map { it.request.freshSend })
            assertEquals(listOf(emptyList(), listOf(Answer(callId, blue)), emptyList(), emptyList(), emptyList()), peer.writes.map { it.outputs })
            assertEquals(listOf(emptySet(), setOf(0), emptySet(), emptySet(), emptySet()), peer.writes.map { it.slots })

            val reopened = object : ChatSession(this, {}) {
                override fun prepareTurn(request: SessionRequest): SessionExchange = error("Opening a saved thread dispatched a new request")
            }
            reopened.restore(saved)
            reopened.openConversation(threadA)
            assertEquals(finalA, reopened.state.value.current.messages.last())
            reopened.openConversation(threadB)
            assertEquals(finalB, reopened.state.value.current)
        }
    }
}
