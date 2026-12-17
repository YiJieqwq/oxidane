package io.hydrion.hub.model

import android.content.Context
import android.content.ContextWrapper
import io.hydrion.hub.timeline.InputSlice
import io.hydrion.hub.timeline.Observation
import io.hydrion.hub.timeline.Origin
import io.hydrion.hub.timeline.Outcome
import io.hydrion.hub.timeline.ThreadDirectory
import io.hydrion.hub.timeline.TimelineFact
import io.hydrion.hub.timeline.TimelineSettings
import io.hydrion.hub.timeline.TimelineWriter
import io.hydrion.hub.timeline.TurnWindow
import io.hydrion.hub.timeline.preview.page
import io.hydrion.hub.timeline.query
import java.io.File
import java.io.IOException
import java.time.ZoneOffset
import java.util.zip.ZipFile
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class ThreadTransferJourneyTest {
    @get:Rule val temp = TemporaryFolder()
    private val app: Context get() = RuntimeEnvironment.getApplication()
    private val a = "selected-thread"
    private val b = "other-thread"

    private suspend fun record(store: ThreadChatStore, thread: String, user: Message, reply: Message,
        beforeFinish: (String) -> Unit = {}): String {
        val dispatch = ChatDispatch(store, thread, reply) { true }
        dispatch.inputs = listOf(user)
        val request = dispatch.beforeWrite()
        dispatch.written(request)
        beforeFinish(request)
        dispatch.finish(Outcome.COMPLETED)
        return request
    }

    private fun rows(store: ThreadChatStore, thread: String, sql: String) = store.database(thread).use { db ->
        db.query(sql).use { c ->
            buildList { while (c.moveToNext()) add(List(c.columnCount) { n -> if (c.isNull(n)) null else c.getString(n) }) }
        }
    }

    @Test fun oneThreadRestoresItsOwnRevisionsRequestsAndAssetOnACleanInstall() = runBlocking {
        val files = temp.newFolder("source-private-files")
        val sourceContext = object : ContextWrapper(app) {
            override fun getFilesDir(): File = files
        }
        val camera = File(files, "camera-attachments").apply { check(mkdir()) }
        val photo = File(camera, "Photo-synthetic.jpg").apply { writeText("synthetic captured bytes") }
        val photoUri = "content://" + app.packageName + ".images/camera/" + photo.name
        val attachment = Attachment("stable-attachment", "sample.jpg", photoUri, mimeType = "image/jpeg")
        val workspaceRef = Attachment("guest-file", "note.txt", "/workspace/notes/note.txt")
        val question = Message(id = "user-slot", role = Role.User, text = "Selected question")
        val current = Message(id = "reply-slot", sourceId = "current", role = Role.Assistant, text = "Selected response",
            replyTo = question.id, attachments = listOf(attachment, workspaceRef))
        val older = current.copy(sourceId = "earlier", text = "Alternative response", attachments = emptyList())
        val deleted = current.copy(sourceId = "removed", text = "erased-origin-sentinel", attachments = emptyList())
        val route = RemoteModel("fixture-provider", "fixture-model")
        val original = Conversation(id = a, title = "Selected", messages = listOf(question, current),
            modelRoutes = mapOf(Mode.Chat to route),
            contextStart = question.id, versions = mapOf(current.id to MessageVersions(2, listOf(older, deleted))))
        val foreign = Conversation(id = b, title = "other-thread-sentinel", messages = listOf(
            question.copy(text = "unrelated question"), current.copy(text = "unrelated response", attachments = emptyList())))
        val draft = Draft("Keep this draft", listOf(attachment))
        val globalOnly = "global-assistant-sentinel"
        val state = SavedWorkspace(history = listOf(original, foreign), drafts = mapOf(a to draft),
            assistants = listOf(LocalAssistant.Default, LocalAssistant("elsewhere", "Global", systemPrompt = globalOnly)))
        val source = ThreadChatStore(temp.newFolder("source"))
        val edits = HistoryChanges()
        check(source.write(edits.full(state)))
        val deletedRequest = record(source, a, question, deleted)
        val protocol = ThreadDirectory.create(temp.newFolder("protocol-fixture"), a,
            TimelineSettings(original.assistantId, route.providerId, route.modelId))
        val opaque = "synthetic-provider-owned-record".toByteArray()
        val currentRequest = record(source, a, question, current) { request ->
            source.thread(a) { db ->
                val writer = TimelineWriter(db, protocol)
                val generation = "source:" + current.sourceId
                fun append(id: String, fact: TimelineFact, origin: Origin = Origin.CLIENT) {
                    val seq = writer.append(Observation(id, fact, System.currentTimeMillis(), origin))
                    db.query("SELECT eid FROM evt WHERE seq=?", seq).use { row ->
                        check(row.moveToFirst())
                        assertEquals(id, row.getString(0))
                    }
                }
                append("attempt", TimelineFact.Attempt(generation))
                append("dispatch", TimelineFact.Dispatch(request, "attempt", protocol.initialSettings, emptyList()))
                append("response", TimelineFact.Response("dispatch", "provider-response"), Origin.PROVIDER)
                append("signature", TimelineFact.Opaque("response", "signature", opaque, "context"), Origin.PROVIDER)
                append("continuation", TimelineFact.Request(generation))
                append("next-dispatch", TimelineFact.Dispatch("continuation", "attempt", protocol.initialSettings,
                    listOf(InputSlice("signature", null)), "context"))
            }
        }
        val foreignRequest = record(source, b, foreign.messages.first(), foreign.messages.last())
        val selected = original.copy(versions = mapOf(current.id to MessageVersions(1, listOf(older))))
        check(source.write(edits.full(state.copy(history = listOf(selected, foreign)))))
        val archive = File(temp.root, "one.hydrion")
        ThreadTransfer(sourceContext, source).export(a, archive)
        val facts = "SELECT seq,eid,kind,turn,gen,parent,observed,data FROM evt ORDER BY seq"
        val evidence = rows(source, a, facts)
        assertEquals(setOf(deletedRequest, currentRequest, "continuation"),
            evidence.filter { it[2] == "REQUEST" }.map { it[1] }.toSet())
        assertEquals(2, evidence.count { it[2] == "ENTITY_END" })
        assertTrue(evidence.any { it[2] == "VERSION_DELETED" && it[1] == "delete:removed" })
        assertTrue(evidence.any { it[1] == "source:removed" && it[7]!!.contains("deleted") })
        ZipFile(archive).use { zip ->
            val entries = zip.entries().asSequence().toList()
            val bundles = entries.filter { it.name.startsWith("assets/") }
            assertEquals(1, bundles.size)
            assertArrayEquals(photo.readBytes(), zip.getInputStream(bundles.single()).use { it.readBytes() })
            entries.forEach { entry ->
                val bytes = zip.getInputStream(entry).use { it.readBytes() }.toString(Charsets.ISO_8859_1)
                listOf(foreign.title, foreignRequest, globalOnly, deleted.text, photoUri).forEach { forbidden ->
                    assertFalse(entry.name, bytes.contains(forbidden))
                }
            }
        }
        val root = temp.newFolder("fresh-install")
        val destination = ThreadChatStore(root)
        // Each simulated installation has its own files directory for the manifest FileProvider.
        requireNotNull(app.contentResolver.acquireContentProviderClient(app.packageName + ".images")).close()
        val (imported, importedDraft) = ThreadTransfer(app, destination).importThread(archive)
        val freshUri = imported.messages.last().attachments.first().uri!!
        assertNotEquals(photoUri, freshUri)
        val restoredFile = File(app.filesDir, "restored-attachments/" + freshUri.substringAfterLast('/'))
        assertArrayEquals(photo.readBytes(), restoredFile.readBytes())
        val restoredAttachment = attachment.copy(uri = freshUri)
        val expected = selected.copy(messages = listOf(question, current.copy(attachments = listOf(restoredAttachment, workspaceRef))))
        assertEquals(expected, imported)
        assertEquals(draft.copy(attachments = listOf(restoredAttachment)), importedDraft)
        val reopened = ThreadChatStore(root)
        val disk = reopened.load()
        assertEquals(listOf(expected), disk.history)
        assertEquals(importedDraft, disk.drafts[a])
        assertEquals(listOf(LocalAssistant.Default), disk.assistants)
        assertEquals(evidence, rows(reopened, a, facts))
        for (query in listOf("SELECT request,position,source FROM chat_input_ref ORDER BY request,position",
            "SELECT dispatch,pos,event_id,opaque_hash FROM sent_ref ORDER BY dispatch,pos",
            "SELECT hash,hex(body) FROM provider_body ORDER BY hash")) {
            assertEquals(rows(source, a, query), rows(reopened, a, query))
        }
        val before = source.page(a, null, Long.MAX_VALUE, app.resources, ZoneOffset.UTC)
        val after = reopened.page(a, before.at, Long.MAX_VALUE, app.resources, ZoneOffset.UTC)
        assertEquals(before.cards.map { it.turn }, after.cards.map { it.turn })
        assertEquals(question.text, after.cards.single().labels.heading)
        assertFalse(after.cards.toString().contains(deleted.text))
        assertEquals(listOf(selected, foreign), source.load().history)
    }

    @Test fun conflictsDamagedPackageAndFailedCommitLeaveExistingThreadIntactAfterReopen() = runBlocking {
        val source = ThreadChatStore(temp.newFolder("source"))
        val thread = Conversation(id = a, title = "Transferred", messages = listOf(Message(role = Role.User, text = "Saved")))
        check(source.write(HistoryChanges().full(SavedWorkspace(history = listOf(thread)))))
        val archive = File(temp.root, "thread.hydrion")
        ThreadTransfer(app, source).export(a, archive)
        val root = temp.newFolder("target")
        val existing = Conversation(id = b, title = "Untouched")
        val draft = Draft("Untouched draft")
        val baseline = SavedWorkspace(history = listOf(existing), drafts = mapOf(b to draft))
        val store = ThreadChatStore(root)
        check(store.write(HistoryChanges().full(baseline)))
        val broken = File(temp.root, "incomplete.hydrion").apply {
            val bytes = archive.readBytes()
            writeBytes(bytes.copyOf(bytes.size / 2))
        }
        fun unchanged() = assertEquals(baseline, ThreadChatStore(root).load())
        val target = ThreadTransfer(app, store)
        assertThrows(Exception::class.java) { runBlocking { target.importThread(broken) } }
        unchanged()
        assertThrows(ThreadIdConflict::class.java) { runBlocking { target.importThread(archive, setOf(a)) } }
        unchanged()
        var attempts = 0
        val interrupted = ThreadChatStore(root, beforeThreadImportCommit = {
            attempts++
            throw IOException("Injected interruption before SQLite commit")
        })
        val failure = assertThrows(IOException::class.java) {
            runBlocking { ThreadTransfer(app, interrupted).importThread(archive) }
        }
        assertEquals("Injected interruption before SQLite commit", failure.message)
        assertEquals(1, attempts)
        unchanged()
        assertEquals(thread, target.importThread(archive).first)
        val published = ThreadChatStore(root).load()
        assertEquals(listOf(existing, thread), published.history)
        assertEquals(draft, published.drafts[b])
        assertThrows(ThreadIdConflict::class.java) { runBlocking { target.importThread(archive) } }
        assertEquals(published, ThreadChatStore(root).load())
    }

    @Test fun longSelectedThreadKeepsBothPageEdgesAcrossExportImportAndReopen() = runBlocking {
        val count = 512
        val messages = buildList {
            for (n in 1..count) {
                val user = Message(id = "user-$n", role = Role.User, text = "Question $n")
                add(user)
                add(Message(id = "reply-$n", role = Role.Assistant, text = "Reply $n", replyTo = user.id))
            }
        }
        val chat = Conversation(id = a, title = "Long selected thread", messages = messages)
        val other = Conversation(id = b, title = "Other thread", messages = listOf(
            messages.first().copy(text = "Private to second thread"), messages[1].copy(text = "Other reply")))
        val source = ThreadChatStore(temp.newFolder("long-source"))
        check(source.write(HistoryChanges().full(SavedWorkspace(history = listOf(chat, other)))))
        for ((user, reply) in messages.chunked(2)) record(source, a, user, reply)
        val unrelated = record(source, b, other.messages.first(), other.messages.last())
        val newest = source.page(a, null, Long.MAX_VALUE, app.resources, ZoneOffset.UTC)
        val first = messages.first().chatTurnId()
        val oldest = source.page(a, newest.at, Long.MAX_VALUE, app.resources, ZoneOffset.UTC, move = TurnWindow.Around(first))
        assertEquals((1L..24L).toList(), oldest.cards.map { it.turn.number })
        assertEquals((count - 23..count).map { it.toLong() }, newest.cards.map { it.turn.number })

        val archive = File(temp.root, "long.hydrion")
        ThreadTransfer(app, source).export(a, archive)
        val fresh = temp.newFolder("long-fresh")
        ThreadTransfer(app, ThreadChatStore(fresh)).importThread(archive)
        val reopened = ThreadChatStore(fresh)
        assertEquals(listOf(chat), reopened.load().history)
        val late = reopened.page(a, null, Long.MAX_VALUE, app.resources, ZoneOffset.UTC)
        val early = reopened.page(a, newest.at, Long.MAX_VALUE, app.resources, ZoneOffset.UTC, move = TurnWindow.Around(first))
        assertEquals(newest.at, late.at)
        assertEquals(newest.cards.map { it.turn }, late.cards.map { it.turn })
        assertEquals(oldest.cards.map { it.turn }, early.cards.map { it.turn })
        assertEquals("Question 1", early.cards.first().labels.heading)
        assertEquals("Question $count", late.cards.last().labels.heading)
        reopened.database(a).use { db ->
            db.query("SELECT count(*) FROM evt WHERE kind='REQUEST'").use {
                assertTrue(it.moveToFirst())
                assertEquals(count, it.getInt(0))
            }
            db.query("SELECT 1 FROM evt WHERE eid=?", unrelated).use { assertFalse(it.moveToFirst()) }
        }
        assertNull(reopened.snapshot(b))
    }
}
