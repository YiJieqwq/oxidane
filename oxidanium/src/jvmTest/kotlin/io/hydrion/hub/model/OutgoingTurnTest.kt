package io.hydrion.hub.model

import io.hydrion.hub.timeline.Outcome
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlin.test.*

class OutgoingTurnTest {
    @Test fun invalidDraftsDoNotUseTheClockOrSelectATool() {
        val file = Attachment("fixture", "file.txt")
        for ((draft, model) in listOf(Draft(" \n\t ") to "model", Draft(attachments = listOf(file)) to "  ")) {
            assertNull(OutgoingTurn.prepare(draft, model, emptyMap(), null, null,
                now = { error("Rejected draft used the clock") }, localTool = { error("Rejected draft selected a tool") }))
        }
    }

    @Test fun aRemoteDraftProducesLinkedMessagesAndCollectsOneSyntheticReply() = runBlocking {
        val route = RemoteModel("provider-A", "model-A")
        val parameters = mutableMapOf("setting" to "at-send")
        val times = listOf(100L, 103L).iterator()
        val draft = Draft("  Line one\nLine two  ")
        val (user, reply) = assertNotNull(OutgoingTurn.prepare(draft, "Remote model", parameters, null, route,
            times::next) { error("Remote request selected a local tool") })
        parameters["setting"] = "changed after send"
        assertEquals("  Line one\nLine two  ", draft.text)
        assertEquals("Line one\nLine two", user.text)
        assertEquals(Role.User, user.role)
        assertEquals(Generation.Completed, user.status)
        assertEquals(Role.Assistant, reply.role)
        assertEquals(Generation.Sending, reply.status)
        assertNotEquals(user.id, reply.id)
        assertEquals(user.id, reply.replyTo)
        assertEquals(user.sourceId, reply.promptSourceId)
        assertEquals(user.text, reply.prompt)
        assertEquals(listOf(100L, 103L), listOf(user.createdAt, reply.createdAt))
        assertEquals(listOf(100L, 103L), listOf(user.sourceCreatedAt, reply.sourceCreatedAt))
        assertEquals(route, reply.remoteModel)
        assertNull(reply.tool)
        assertEquals(mapOf("setting" to "at-send"), user.parameters)
        assertEquals(user.parameters, reply.parameters)

        val generation = ReplyGeneration("fixture-thread", reply)
        val seen = mutableListOf<Message>()
        generation.collect(open = {
            flow {
                emit(reply.copy(status = Generation.Generating, text = "Part"))
                emit(reply.copy(status = Generation.Completed, text = "Part two"))
            }
        }, publish = seen::add)
        assertEquals(listOf("Part", "Part two"), seen.map { it.text })
        assertTrue(seen.all { it.id == reply.id && it.sourceId == reply.sourceId && it.promptSourceId == user.sourceId })
        assertEquals(Outcome.COMPLETED, generation.outcome)
    }

    @Test fun attachmentsAndTheImageRouteAreRetainedForAnEmptyTextAndACopiedRevision() {
        val file = Attachment("fixture", "picture.png", imageKey = "generated-key", mimeType = "image/png")
        val draft = Draft(" \n ", attachments = listOf(file))
        val imageArgs = mutableMapOf("size" to "original")
        val image = ImageInvocation("Image model", imageArgs, RemoteModel("provider-B", "image-B"))
        var selected = 0
        val (user, reply) = assertNotNull(OutgoingTurn.prepare(draft, "Image route", mapOf("size" to "chat"), image,
            remoteModel = null, now = { 17L }) { selected++; "image-tool" })
        imageArgs["size"] = "later"
        assertEquals(1, selected)
        assertEquals("", user.text)
        assertEquals(draft.attachments, user.attachments)
        assertEquals(draft.attachments, reply.attachments)
        assertEquals(mapOf("size" to "chat"), user.parameters)
        assertEquals(mapOf("size" to "original"), user.imageInvocation?.parameters)
        assertEquals(user.imageInvocation, reply.imageInvocation)
        assertEquals("Image model", reply.model)
        assertEquals(mapOf("size" to "original"), reply.parameters)
        assertEquals("image-tool", reply.tool)

        val copied = user.copy(id = "branch-visible-slot", sourceId = "branch-source-version", text = " kept spaces ")
        val branchReply = copied.pendingReply(now = { 21L }) { null }
        assertEquals(copied.id, branchReply.replyTo)
        assertEquals(copied.sourceId, branchReply.promptSourceId)
        assertEquals(" kept spaces ", branchReply.prompt)
        assertEquals(21L, branchReply.createdAt)
    }
}
