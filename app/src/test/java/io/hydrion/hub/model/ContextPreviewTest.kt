package io.hydrion.hub.model

import io.hydrion.hub.provider.ChatProtocol
import io.hydrion.hub.provider.ModelProfile
import io.hydrion.hub.provider.Provider
import io.hydrion.hub.provider.ProviderModel
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class ContextPreviewTest {
    private val model = ProviderModel("m", "Fixture")
    private val provider = Provider("p", Mode.Chat, "Fixture", ChatProtocol.ResponsesHttp.label, "https://fixture.invalid/v1", listOf(model))
    private fun q(id: String) = Message(id = id, role = Role.User, text = "Question")
    private fun a(id: String, question: String) = Message(id = id, role = Role.Assistant, replyTo = question, text = "Answer")

    @Test fun failedPairsEmptyPlaceholdersAndEditedContinuationsMatchReplayRules() {
        val history = listOf(q("failed"), a("f", "failed").copy(status = Generation.Error),
            q("blank"), a("b", "blank").copy(text = ""), q("kept"),
            a("stopped", "kept").copy(status = Generation.Stopped),
            a("continuation", "kept").copy(status = Generation.Error, continuesAssistant = true))
        val preview = nextContextPreview(history, emptyMap(), null, null, model to provider, false)
        assertEquals(PreviewScope.LocalHistory, preview.scope)
        assertEquals(listOf("kept", "stopped"), preview.rows.filter { it.disposition == PreviewDisposition.Included }.map { it.id })
        assertEquals(5, preview.rows.count { it.disposition == PreviewDisposition.FilteredExchange })
        assertEquals(history.map { it.id }, preview.rows.map { it.id })
        assertEquals(0, nextContextPreview(history, emptyMap(), null, 1, model to provider, false).included)
    }

    @Test fun unknownOrHostedInputDoesNotReuseTheLocalListOrExposeItsContents() {
        val messages = listOf(q("q"))
        fun scope(template: String) = nextContextPreview(messages, emptyMap(), null, null,
            model.copy(profile = ModelProfile(requestBody = template)) to provider, false)
        for (field in listOf("conversation", "previous_response_id", "prompt")) {
            val hosted = scope("""{"$field":"private-fixture"}""")
            assertEquals(PreviewScope.Hosted, hosted.scope)
            assertTrue(hosted.rows.isEmpty())
            assertFalse(hosted.toString().contains("private-fixture"))
        }
        assertEquals(PreviewScope.InvalidConfig, scope("{").scope)
        val custom = scope("""{"metadata":{"sample":"private-fixture"}}""")
        assertTrue(custom.customInput)
        assertFalse(custom.toString().contains("private-fixture"))
        assertEquals(PreviewScope.NoModel, nextContextPreview(messages, emptyMap(), null, null, null, false).scope)
        assertEquals(PreviewScope.Busy, nextContextPreview(messages, emptyMap(), null, null, model to provider, true).scope)
        assertEquals(PreviewScope.InvalidHistory, nextContextPreview(messages, emptyMap(), "missing", null, model to provider, false).scope)
        val local = nextContextPreview(messages, emptyMap(), null, null, model to provider.copy(id = "demo-chat", protocol = "local"), false)
        assertEquals(PreviewScope.CurrentMessageOnly, local.scope)
        assertEquals(PreviewDisposition.ChatOnly, local.rows.single().disposition)
    }

    @Test fun attachmentsAreNotOpenedAndUnreplayableSelectedOutputsAreNotReportedAsSent() {
        val photo = Attachment("sample", "fixture.png", uri = "content://fixture.invalid/unreadable", mimeType = "image/png")
        val old = q("old").copy(attachments = listOf(photo))
        val generated = a("image", "old").copy(imageKeys = listOf("opaque-fixture"))
        val latest = q("latest")
        fun preview(rows: List<Message>, anchor: String? = null) =
            nextContextPreview(rows, emptyMap(), anchor, null, model to provider, false)
        val selected = preview(listOf(old))
        assertTrue(selected.uncheckedAttachments)
        assertEquals(1, selected.included)
        assertFalse(selected.toString().contains("fixture.png"))
        assertEquals(PreviewScope.InvalidHistory, preview(listOf(old, generated, latest)).scope)
        val anchored = preview(listOf(old, generated, latest), latest.id)
        assertEquals(listOf(PreviewDisposition.BeforeStart, PreviewDisposition.BeforeStart, PreviewDisposition.Included),
            anchored.rows.map { it.disposition })
        assertFalse(anchored.uncheckedAttachments)
    }
}
