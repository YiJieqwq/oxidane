package io.hydrion.hub.timeline.preview

import io.hydrion.hub.model.*
import io.hydrion.hub.timeline.*
import io.hydrion.hub.timeline.FactKind.*
import io.hydrion.hub.timeline.query.TimelineQuery
import io.hydrion.hub.ui.PageSearchItem
import io.hydrion.hub.ui.orderedHits
import io.hydrion.hub.ui.TurnTimeFormatter
import java.time.ZoneOffset
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS")
class TimelineSearchFactsTest {
    private val threadTurn = "turn:question"
    private val version = "source:reply"
    private val resources get() = RuntimeEnvironment.getApplication().resources

    private fun event(seq: Long, id: String, kind: FactKind, gen: String? = null,
        parent: String? = gen ?: threadTurn, subject: String? = null, ordinal: Long? = null, outcome: Outcome? = null) =
        EventHead(seq, id, kind, threadTurn, gen, parent, ordinal, 1_700_000_000_000L + seq, Origin.CLIENT,
            null, null, subject, outcome?.name, null)

    private fun facts(deleted: Boolean = false, tool: String = "shell",
        result: String? = """{"exit_code":1,"stdout":"hidden-output"}"""): TimelineCardFacts {
        val start = event(101, threadTurn, TURN, parent = null, ordinal = 47)
        val input = event(104, "source:question", INPUT, subject = "question")
        val end = event(155, "terminated", ENTITY_END, version, outcome = Outcome.CANCELLED)
        val events = listOf(
            start, input, event(108, version, GENERATION, version, threadTurn, "reply"),
            event(111, "request", REQUEST, version),
            event(128, "writing", REQUEST_WRITTEN, version, "request"),
            event(145, "followup", REQUEST, version), end,
        ) + if (deleted) listOf(event(171, "delete", VERSION_DELETED, version)) else emptyList()
        val selected = listOf(SelectedChatRevision("question", "question", 0), SelectedChatRevision("reply", "reply", 0))
        val requests = listOf(TimelineRequest("request", version, RequestEvidence.WRITTEN),
            TimelineRequest("followup", version, RequestEvidence.UNCONFIRMED))
        val recorded = RecordedChatTurn(TimelineTurn(threadTurn, start.seq, start), selected, version,
            requests, listOf("local"), emptyList())
        val copy = Message(id = "local", role = Role.Assistant, text = "Older reply")
        val prompt = Message(id = "question", role = Role.User, text = "Yellow tulip HTTP 403")
        val reply = Message(id = "reply", role = Role.Assistant, text = "Fresh reply " + "a".repeat(640) + " replytail 314159",
            thought = "Check path " + "b".repeat(640) + " thoughttail", status = Generation.Stopped, error = "hidden-error",
            toolCalls = listOf(ReplyToolCall(tool, ToolCallState.Failed, bodyOffset = 0,
                arguments = """{"command":"hidden-command"}""", result = result, slot = 7)))
        return TimelineCardFacts(DisplayGeneration(listOf("source:local", version), version, end), recorded,
            events, if (deleted) setOf(version) else emptySet(),
            mapOf("question" to prompt, "reply" to reply), listOf(copy),
            RequestWriteSnapshot.at(171, events, { it }) { emptySet() },
            mapOf("request" to listOf(InputReference("hidden-reference", false))))
    }

    private fun TimelineCardFacts.rows(): List<PageSearchItem> {
        val card = projectChatTurn(resources, TurnTimeFormatter.from(resources, ZoneOffset.UTC))
        return searchFacts(card, resources).also { results ->
            val targets = card.labels.lines.map { it.id } + card.generations + card.turn.id
            assertTrue(results.all { it.turn == threadTurn && it.id in targets })
        }
    }

    private fun List<PageSearchItem>.matching(expression: String): List<PageSearchItem> {
        val query = TimelineQuery.parse(expression, ZoneOffset.UTC)
        assertNull(expression, query.problem)
        return filter { query.matches(it.record, it.text) }
    }

    private fun TimelineCardFacts.labels() =
        projectChatTurn(resources, TurnTimeFormatter.from(resources, ZoneOffset.UTC)).searchText(resources)

    @Test fun plainWordsIndexVisibleContentNotInternalReferencesOrMarkdownDestinations() {
        val base = facts()
        val reply = base.bodies.getValue("reply")
        val linked = base.copy(bodies = base.bodies + ("reply" to reply.copy(
            text = reply.text + " [linkLabel](https://example.invalid/hidden-target)",
            thought = reply.thought + " [thoughtLabel](https://example.invalid/hidden-reasoning)",
        )))
        val labels = linked.labels()
        for (rows in listOf(labels, linked.rows())) {
            assertTrue(rows.none { "hidden-" in it.text || "hidden-" in it.body })
            assertEquals(1, rows.matching("linkLabel replytail").size)
            assertEquals(1, rows.matching("thoughtLabel thoughttail").size)
        }
        assertTrue(facts(deleted = true).labels().none { version in it.text || "replytail" in it.text })
        val byTime = TimelineQuery.parse("(keyword:tulip OR keyword:replytail) sort:time-desc", ZoneOffset.UTC)
        assertNull(byTime.problem)
        val hits = byTime.orderedHits(labels.filter { byTime.matches(it.record, it.text, it.body) })
        assertEquals(listOf(1_700_000_000_108L, 1_700_000_000_104L), hits.map { it.timeMs })
        assertEquals(threadTurn, hits.last().id)
        assertNull(labels.single { "Older reply" in it.text }.timeMs)
    }

    @Test fun titleSortUsesTheInputTimeEvenWhenTheMessageWasRevisedAfterItsFirstReply() {
        val base = facts()
        val updated = event(159, "source:question", INPUT, subject = "question")
        val later = base.copy(events = base.events.filterNot { it.kind == INPUT } + updated)
        val query = "keyword:tulip OR keyword:replytail"
        val plain = TimelineQuery.parse("($query) sort:time-desc", ZoneOffset.UTC)
        val structured = TimelineQuery.parse("is:item ($query) sort:time-desc", ZoneOffset.UTC)
        val first = plain.orderedHits(later.labels().filter { plain.matches(it.record, it.text, it.body) })
        val second = structured.orderedHits(later.rows().filter { structured.matches(it.record, it.text, it.body) })
        assertEquals(2, first.size)
        assertEquals(threadTurn, first.first().id)
        assertEquals(first.map { it.id }, second.map { it.id })
        assertEquals(updated.observedAtMs, first.first().timeMs)
        assertEquals(updated.observedAtMs, second.first().record?.timeMs)
        assertEquals(1_700_000_000_101L, later.rows().matching("is:turn id:47").single().record?.timeMs)
    }

    @Test fun actualTurnAndEventNumbersSurviveCopiesAndVersionChanges() {
        val rows = facts().rows()
        assertEquals(threadTurn, rows.matching("is:turn id:47").single().id)
        assertEquals(threadTurn, rows.matching("is:item from:user type:text tulip").single().id)
        assertEquals(104L, rows.matching("is:evt type:input from:user").single().record?.id)
        assertEquals("source:local", rows.matching("is:gen id:1 turn:47").single().id)
        assertNull(rows.matching("is:gen id:1").single().record?.timeMs)
        assertEquals(version, rows.matching("is:generation id:2 state:stopped").single().id)
        assertEquals("request", rows.matching("is:event id:128 gen:2").single().id)
        assertEquals(version, rows.matching("is:event id:155 evt:end state:stopped").single().id)
        assertEquals(1_700_000_000_108L, rows.matching("is:event id:108 evt:begin").single().record?.timeMs)
        assertTrue(rows.matching("attempt:1").isEmpty())
        assertTrue(rows.matching("state:unsent").isEmpty())
        assertTrue(rows.matching("is:item id:7").isEmpty())
        assertTrue(rows.none { it.record?.kind == "event" && it.record?.seq != it.record?.id })
    }

    @Test fun copyAsHeadingKeepsOtherInputAddressableByBodyAndEvent() {
        val base = facts()
        val original = Message(id = "original", role = Role.User, text = "Blue iris")
        val fork = base.copy(
            recorded = base.recorded.copy(selected = listOf(SelectedChatRevision("question", original.sourceId, 0)),
                copiedSourceIds = listOf(original.sourceId, "local")),
            copies = listOf(original) + base.copies,
        )
        val rows = fork.rows()
        assertEquals(threadTurn, fork.labels().matching("iris").single().id)
        assertEquals("source:question", fork.labels().matching("tulip").single().id)
        assertEquals(threadTurn, rows.matching("is:item from:user iris").single().id)
        assertEquals("source:question", rows.matching("is:item from:user type:text tulip").single().id)
        assertEquals("source:question", rows.matching("is:event id:104").single().id)
        val hidden = fork.copy(deleted = setOf("source:question"))
        assertTrue(hidden.labels().matching("tulip").isEmpty())
        assertTrue(hidden.rows().matching("tulip").isEmpty())
    }

    @Test fun copiedResponseGetsAnOrderingTimeOnlyWithAnObservedGeneration() {
        val base = facts()
        val copy = base.copies.single()
        val id = "source:" + copy.sourceId
        val observed = event(105, id, GENERATION, id, threadTurn, copy.sourceId)
        val recorded = base.copy(events = base.events + observed)
        assertNull(base.labels().matching("Older").single().timeMs)
        assertEquals(observed.observedAtMs, recorded.labels().matching("Older").single().timeMs)
        assertEquals(observed.observedAtMs, recorded.rows().matching("is:item Older").single().record?.timeMs)
    }

    @Test fun browsingACopiedReplyCannotBorrowTheRecordedVersionsTerminalOrSteps() {
        val base = facts()
        val card = base.projectChatTurn(resources, TurnTimeFormatter.from(resources, ZoneOffset.UTC))
        val copy = card.previewVersion("source:local")
        assertEquals(Outcome.CANCELLED, card.outcome)
        assertNull(copy.start)
        assertNull(copy.end)
        assertNull(copy.outcome)
        assertNull(copy.terminalOrigin)
        assertTrue(copy.labels.lines.all { it.visibleIn("source:local") })
        assertEquals(resources.turnMetrics(null, 1, null), copy.metrics(resources))
        val selected = card.previewVersion(version)
        assertEquals(Outcome.CANCELLED, selected.outcome)
        assertTrue(selected.labels.lines.none { it.generation == "source:local" })
        assertTrue(card.labels.lines.any { it.generation == "source:local" })
        assertEquals("source:local", card.generationForMatch("source:local:copy", version))
        assertEquals(version, card.recordedGeneration)
    }

    @Test fun onlyTheTypedProcessResultHasAnExitCode() {
        val rows = facts().rows()
        val call = rows.matching("is:item type:fc from:assistant shell").single()
        val output = rows.matching("is:item type:fco from:tool exit:1").single()
        assertEquals("$version:tool:7", call.id)
        assertEquals(call.id, output.id)
        assertTrue(rows.matching("from:assistant exit:1").isEmpty())
        assertTrue(rows.matching("from:tool shell").isEmpty())
        assertTrue(rows.matching("code:403 OR error:hidden-error").isEmpty())
        assertTrue(rows.none { "hidden-" in it.text })
        assertEquals(1, rows.matching("gen:2 type:reasoning").size)
        assertTrue(facts(tool = "read_file").rows().matching("exit:1").isEmpty())
        assertTrue(facts(result = """{"exit_code":"1"}""").rows().matching("exit:1").isEmpty())
        assertTrue(facts(result = null).rows().matching("type:fco").isEmpty())
    }

    @Test fun fullBodyAndReasoningUseTheMatchingGenerationDateWithoutIndexingOrdinals() {
        val saved = facts()
        val rows = saved.rows()
        val date = "date:2023-11-14..2023-11-14"
        val body = rows.matching("is:item from:assistant type:text replytail $date").single()
        assertEquals(1_700_000_000_108L, body.record?.timeMs)
        assertEquals(body.id, rows.matching("gen:2 keyword:314159").single().id)
        assertEquals(1, rows.matching("type:reasoning thoughttail after:2023-11-13 before:2023-11-15").size)
        assertTrue(rows.matching("type:text replytail before:2023-11-14").isEmpty())
        assertTrue(rows.matching("is:turn keyword:47").isEmpty())
        assertTrue(rows.matching("is:event 128").isEmpty())
        assertTrue(rows.matching("is:item gen:1 $date").isEmpty())
        val undated = saved.copy(events = saved.events.map {
            if (it.id == version) it.copy(observedAtMs = -1) else it
        }).rows()
        assertTrue(undated.matching("is:item gen:2 $date").isEmpty())
        assertEquals(1, undated.matching("is:item gen:2 replytail").size)
    }

    @Test fun providerEndReasonBelongsOnlyToItsMatchingResponseEvent() {
        val saved = facts()
        val result = ProviderResponseEnd(ProviderResult.INCOMPLETE, "max_output_tokens")
        val requests = saved.recorded.requests.map { if (it.id == "request") it.copy(responseEnd = result) else it }
        val end = event(140, "remote-end", ENTITY_END, version, "request", result.reason,
            outcome = result.result.format1Outcome).copy(origin = Origin.PROVIDER)
        fun rowsFor(head: EventHead) = saved.copy(recorded = saved.recorded.copy(requests = requests),
            events = (saved.events + head).sortedBy { it.seq }).rows()
        val rows = rowsFor(end)
        val labels = saved.copy(recorded = saved.recorded.copy(requests = requests),
            events = (saved.events + end).sortedBy { it.seq }).labels()
        assertEquals("request", labels.matching("max_output_tokens").single().id)
        val match = rows.matching("type:response evt:end max_output_tokens").single()
        assertEquals("request", match.id)
        assertEquals(140L, match.record?.id)
        assertEquals(end.observedAtMs, match.record?.timeMs)
        assertTrue(rows.matching("type:request evt:begin max_output_tokens").isEmpty())
        assertTrue(rows.matching("is:event id:140 state:interrupted").isEmpty())
        assertEquals(1, rows.matching("is:event max_output_tokens").size)
        for (unconfirmed in listOf(end.copy(origin = Origin.CLIENT), end.copy(generation = "other"),
            end.copy(parent = "followup"), end.copy(subject = "content_filter"), end.copy(outcome = Outcome.FAILED.name))) {
            assertTrue(rowsFor(unconfirmed).matching("is:event max_output_tokens").isEmpty())
        }
    }

    @Test fun deletedReplyCannotSupplyTextToolsOrExitCodesEvenWithAStaleBody() {
        val rows = facts(deleted = true).rows()
        assertTrue(rows.matching("is:item gen:2").isEmpty())
        assertTrue(rows.matching("type:fc OR exit:1").isEmpty())
        assertTrue(rows.none { "Fresh reply" in it.text || "Check path" in it.text })
        assertTrue(rows.matching("replytail OR thoughttail").isEmpty())
        assertEquals("delete", rows.matching("is:event id:171").single().id)
        assertEquals("source:local:copy", rows.matching("is:item gen:1 type:text").single().id)
    }

    @Test fun localForkWithoutObservationsHasNoSyntheticEventOrClock() {
        val base = facts()
        val prompt = Message(id = "copy", role = Role.User, attachments = listOf(Attachment("a", "photo.png")))
        val fork = base.copy(
            display = DisplayGeneration(listOf("source:local"), "source:local", null),
            recorded = RecordedChatTurn(TimelineTurn(threadTurn, 65, null), emptyList(), null,
                emptyList(), listOf("copy", "local"), emptyList()),
            events = emptyList(), bodies = emptyMap(), copies = listOf(prompt) + base.copies, references = emptyMap(),
        ).rows()
        assertEquals(threadTurn, fork.matching("turn:65 from:user photo.png").single().id)
        assertTrue(fork.matching("is:event OR (from:user type:text)").isEmpty())
        assertTrue(fork.all { it.record?.seq == null && it.record?.timeMs == null })
    }
}
