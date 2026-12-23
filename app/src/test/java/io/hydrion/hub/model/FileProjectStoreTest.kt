package io.hydrion.hub.model

import android.content.ContextWrapper
import io.hydrion.hub.project.CopyResult
import io.hydrion.hub.project.ProjectAttachment
import io.hydrion.hub.project.ProjectBinding
import io.hydrion.hub.project.ProjectOutcome
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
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
class FileProjectStoreTest {
    @get:Rule val temp = TemporaryFolder()
    private val context by lazy {
        object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            private val user = temp.newFolder("files")
            private val privateData = temp.newFolder("nobackup")
            override fun getFilesDir() = user
            override fun getNoBackupFilesDir() = privateData
        }
    }
    private val root by lazy { temp.newFolder("threads") }
    private val owner by lazy { ThreadChatStore(root) }
    private val files by lazy { FileProjectStore(context, owner) }
    private val allowed = { true }

    private fun sent(key: String, body: String, name: String = "Notes.txt"): Message {
        val media = File(context.filesDir, "restored-attachments").apply { mkdirs() }
        File(media, "picked-$key.txt").writeText(body)
        return Message(role = Role.User, text = "message $key", attachments = listOf(
            Attachment("same-id", name, "content://${context.packageName}.images/restored/picked-$key.txt", mimeType = "text/plain")))
    }

    private fun selected(m: Message) = ProjectAttachment(m.id, m.sourceId, 0, m.attachments.single())
    private fun ThreadChatStore.commit(vararg chats: Conversation) {
        check(writeChat(HistoryChanges().full(SavedWorkspace(history = chats.toList()))) is ChatWriteResult.Committed)
    }
    private fun start(vararg messages: Message): Conversation {
        val chat = Conversation(id = "human-id", messages = messages.toList())
        owner.load()
        owner.commit(chat)
        return chat
    }
    private fun project(binding: ProjectBinding) = File(context.noBackupFilesDir, "file-projects-v1/${binding.environmentId}")
    private fun workspace(binding: ProjectBinding) = File(project(binding), "workspace")
    private fun cold(): FileProjectStore {
        // A different canonical path also forces fresh registry, publication and SQLite handles.
        val snapshot = temp.newFolder()
        check(root.copyRecursively(snapshot))
        return FileProjectStore(context, ThreadChatStore(snapshot).also { it.load() })
    }
    private inline fun <reified T : Throwable> denied(block: () -> Unit) {
        try { block(); fail("Expected ${T::class.simpleName}") }
        catch (e: Throwable) { if (e !is T) throw e }
    }

    @Test fun refusedProjectUpdateRollsBackTheChatAndLeavesTheSameChoiceRetryable() {
        val chat = start(sent("rollback", "saved"))
        val id = chat.id
        val legacy = newId()
        val initial = requireNotNull(owner.projectBinding(id))
        val off = owner.selectProjectEnvironment(initial, legacy, filesOnly = false)
        assertEquals(initial.copy(enabled = false, generation = initial.generation + 1), off.binding)
        val revision = owner.projectRevision.value
        owner.database(id).use {
            it.execSQL("""CREATE TRIGGER hub.reject_switch BEFORE UPDATE OF enabled ON file_project
                WHEN NEW.enabled=1 BEGIN SELECT RAISE(ABORT, 'reject second write'); END""")
        }
        denied<android.database.sqlite.SQLiteException> { owner.selectProjectEnvironment(off.binding, null, true) }
        assertEquals(revision, owner.projectRevision.value)
        val reader = ThreadChatStore(root)
        assertEquals(chat.copy(environmentId = legacy), reader.load().history.single())
        assertEquals(off, reader.projectEnvironment(id))
        owner.database(id).use { it.execSQL("DROP TRIGGER hub.reject_switch") }
        val restored = owner.selectProjectEnvironment(off.binding, null, true)
        assertEquals(initial.copy(generation = initial.generation + 2), restored.binding)
        assertEquals(chat, reader.load().history.single())
        assertEquals(restored, reader.projectEnvironment(id))
    }

    @Test fun stalePickerCannotClearOrRebindAfterRoundTripReplacementOrRevocation() {
        val chat = start(sent("guard", "saved"))
        val id = chat.id
        val peer = ThreadChatStore(root).also { it.load() }
        val initial = requireNotNull(owner.projectBinding(id))
        val off = peer.selectProjectEnvironment(initial, newId(), false)
        val back = peer.selectProjectEnvironment(off.binding, null, true)
        denied<ProjectAccessChanged> { owner.selectProjectEnvironment(initial, newId(), false) }
        denied<ProjectAccessChanged> { owner.selectProjectEnvironment(initial, null, false) }
        denied<ProjectAccessChanged> { owner.selectProjectEnvironment(off.binding, null, true) }
        assertEquals(back, owner.projectEnvironment(id))
        owner.commit(chat.copy(panelActionsDenied = true))
        val revoked = requireNotNull(owner.projectBinding(id))
        denied<ProjectAccessChanged> { peer.selectProjectEnvironment(revoked, null, true) }
        owner.commit()
        owner.commit(chat)
        val replacement = requireNotNull(owner.projectBinding(id))
        assertNotEquals(initial.instance, replacement.instance)
        denied<ProjectAccessChanged> { peer.selectProjectEnvironment(back.binding, null, true) }
        denied<ProjectAccessChanged> { peer.selectProjectEnvironment(replacement, newId(), false) }
        assertEquals(replacement, owner.projectBinding(id))
    }

    @Test fun conflictingOldPairIsReadAsDisabledUntilExplicitReselection() = runBlocking {
        val chat = start(sent("old", "retained"))
        val legacy = newId()
        val first = requireNotNull(owner.projectBinding(chat.id))
        val off = owner.selectProjectEnvironment(first, legacy, false)
        owner.database(chat.id).use { it.execSQL("UPDATE hub.file_project SET enabled=1") }
        assertEquals(off, owner.projectEnvironment(chat.id))
        denied<ProjectAccessChanged> { files.list(off.binding.copy(enabled = true), allowed) }
        owner.database(chat.id).use { assertTrue(requireNotNull(it.fileBinding(chat.id)).enabled) }
        val restored = owner.selectProjectEnvironment(off.binding, null, true)
        assertEquals(first.environmentId, restored.binding.environmentId)
        assertTrue(files.list(restored.binding, allowed).isEmpty())
        assertEquals(chat, ThreadChatStore(root).load().history.single())
    }

    @Test fun firstShortNameSaveWithAndroidHardLinksDenied() = runBlocking {
        val first = sent("short", "上午十点，在栈桥集合。", "a.txt")
        val binding = requireNotNull(files.binding(start(first).id))
        val plan = files.prepare(binding, selected(first), allowed)
        val saved = files.copy(plan, false, allowed) as CopyResult.Saved
        val reopened = cold()
        assertEquals(saved.receipt, reopened.list(binding, allowed).single().receipt)
        assertEquals("上午十点，在栈桥集合。", reopened.preview(binding, plan.operationId, allowed).text)
    }

    @Test fun longNamesKeepBothAndSkipOccupiedShorterNamesAcrossReopen() = runBlocking {
        val long = "字".repeat(83) + ".txt"
        val prefix = "字".repeat(82)
        val a = sent("a", "original", long)
        val b = sent("b", "second", long)
        val c = sent("c", "third", "$prefix.txt")
        val thread = start(a, b, c)
        val binding = files.binding(thread.id)!!
        suspend fun save(message: Message) =
            (files.copy(files.prepare(binding, selected(message), allowed), true, allowed) as CopyResult.Saved).receipt
        val first = save(a)
        val duplicate = files.prepare(binding, selected(b), allowed)
        assertEquals(CopyResult.NameTaken, files.copy(duplicate, false, allowed))
        val second = (files.copy(duplicate, true, allowed) as CopyResult.Saved).receipt
        val occupied = File(workspace(binding), "$prefix.txt").apply { writeText("untouched") }
        val third = save(c)
        assertEquals(listOf(long, "$prefix (2).txt", "$prefix (3).txt"), listOf(first.name, second.name, third.name))
        val reopened = cold()
        val current = requireNotNull(reopened.binding(thread.id))
        assertEquals(setOf(first, second, third), reopened.list(current, allowed).map { it.receipt }.toSet())
        assertEquals("original", reopened.preview(current, first.operationId, allowed).text)
        assertEquals("second", reopened.preview(current, second.operationId, allowed).text)
        assertEquals("third", reopened.preview(current, third.operationId, allowed).text)
        assertEquals("untouched", occupied.readText())
    }

    @Test fun sameNameAndAttachmentIdDifferentMessagesKeepBothAndReopen() = runBlocking {
        val old = File(context.filesDir, "proot-v1/original/workspace/Notes.txt")
        old.parentFile!!.mkdirs()
        old.writeText("legacy")
        val a = sent("a", "first")
        val b = sent("b", "另一个版本")
        val thread = start(a, b)
        val binding = files.binding(thread.id)!!
        assertNull(thread.environmentId)
        assertTrue(files.list(binding, allowed).isEmpty())
        val first = files.prepare(binding, selected(a), allowed)
        val second = files.prepare(binding, selected(b), allowed)
        val one = (files.copy(first, false, allowed) as CopyResult.Saved).receipt
        assertEquals(CopyResult.NameTaken, files.copy(second, false, allowed))
        assertEquals(listOf("Notes.txt"), workspace(binding).list()!!.toList())
        val two = (files.copy(second, true, allowed) as CopyResult.Saved).receipt
        assertNotEquals(one.sourceRef, two.sourceRef)
        assertEquals("Notes (2).txt", two.name)
        assertEquals("/oxidane/environments/${binding.environmentId}/workspace/Notes (2).txt", two.destination)
        val reopened = cold()
        assertEquals(binding, reopened.binding(thread.id))
        assertEquals(setOf(one, two), reopened.list(binding, allowed).map { it.receipt }.toSet())
        assertEquals("first", reopened.preview(binding, one.operationId, allowed).text)
        assertEquals("另一个版本", reopened.preview(binding, two.operationId, allowed).text)
        assertEquals(CopyResult.Saved(two), reopened.copy(second, true, allowed))
        denied<ProjectSourceChanged> { reopened.copy(second, false, allowed) }
        denied<ProjectSourceChanged> { reopened.copy(first.copy(source = second.source), false, allowed) }
        assertEquals(2, workspace(binding).list()!!.size)
        assertEquals("legacy", old.readText())
    }

    @Test fun doubleConfirmAcrossWindowsReturnsOneReceiptEvenWithKeepBoth() = runBlocking {
        val m = sent("c", "content")
        val thread = start(m)
        val binding = files.binding(thread.id)!!
        val peer = FileProjectStore(context, ThreadChatStore(root).also { it.load() })
        val initial = files.prepare(binding, selected(m), allowed)
        files.copy(initial, false, allowed)
        val plan = peer.prepare(binding, selected(m), allowed)
        val results = coroutineScope {
            listOf(files, peer, peer, files).map { source ->
                async { source.copy(plan, true, allowed) as CopyResult.Saved }
            }.awaitAll()
        }
        assertEquals(1, results.distinct().size)
        assertEquals(2, files.list(binding, allowed).size)
        assertEquals(2, workspace(binding).list()!!.size)
    }

    @Test fun rebindRoundTripInvalidatesPlanButNotPreviousReceipts() = runBlocking {
        val a = sent("a", "alpha")
        val b = sent("b", "beta")
        val thread = start(a, b)
        val before = files.binding(thread.id)!!
        val saved = files.copy(files.prepare(before, selected(a), allowed), false, allowed) as CopyResult.Saved
        val pending = files.prepare(before, selected(b), allowed)
        val peer = ThreadChatStore(root).also { it.load() }
        peer.commit(thread.copy(environmentId = newId()))
        denied<ProjectAccessChanged> { files.list(before, allowed) }
        peer.commit(thread)
        denied<ProjectAccessChanged> { files.copy(pending, true, allowed) }
        val after = files.binding(thread.id)!!
        assertEquals(before.environmentId, after.environmentId)
        assertTrue(after.generation > before.generation)
        assertEquals(saved.receipt, files.list(after, allowed).single().receipt)
        assertEquals("alpha", files.preview(after, saved.receipt.operationId, allowed).text)
        val plan = files.prepare(after, selected(b), allowed)
        peer.invalidateProjectConfirmation(thread.id)
        denied<ProjectAccessChanged> { files.copy(plan, true, allowed) }
        assertEquals(1, workspace(before).list()!!.size)
    }

    @Test fun changedSelectionContentPermissionAndLinkedSourcesAreRejected() = runBlocking {
        val message = sent("a", "original")
        val thread = start(message)
        val binding = files.binding(thread.id)!!
        val initial = files.prepare(binding, selected(message), allowed)
        val source = File(context.filesDir, "restored-attachments/picked-a.txt")
        source.writeText("modified")
        denied<ProjectSourceChanged> { files.copy(initial, false, allowed) }
        assertTrue(files.list(binding, allowed).isEmpty())
        val updated = files.prepare(binding, selected(message), allowed)
        val peer = ThreadChatStore(root).also { it.load() }
        peer.commit(thread.appendEdit(message, "edited", message.createdAt + 1000))
        denied<ProjectSourceChanged> { files.copy(updated, false, allowed) }
        denied<ProjectSourceChanged> { files.prepare(binding, selected(message), allowed) }
        peer.commit(thread)
        denied<ProjectAccessChanged> { files.prepare(binding, selected(message)) { false } }
        val other = File(context.filesDir, "other").toPath()
        Files.createLink(other, source.toPath())
        denied<ProjectFileChanged> { files.prepare(binding, selected(message), allowed) }
        Files.delete(source.toPath())
        Files.createSymbolicLink(source.toPath(), other)
        denied<java.io.IOException> { files.prepare(binding, selected(message), allowed) }
        assertTrue(files.list(binding, allowed).isEmpty())
    }

    private class PowerLoss : Error()

    @Test fun cleanupAfterCommitCannotHideReceiptsOrAdoptAnUnrelatedEntry() = runBlocking {
        val first = sent("old", "preserved", "unchanged.txt")
        val next = sent("new", "published")
        val binding = requireNotNull(files.binding(start(first, next).id))
        val old = files.copy(files.prepare(binding, selected(first), allowed), false, allowed) as CopyResult.Saved
        val plan = files.prepare(binding, selected(next), allowed)
        val stopped = FileProjectStore(context, owner) { if (it == ProjectPhase.Committed) throw PowerLoss() }
        denied<PowerLoss> { stopped.copy(plan, false, allowed) }
        val file = File(workspace(binding), "Notes.txt")
        assertTrue(file.delete())
        val restored = cold()
        val rows = restored.list(binding, allowed)
        assertEquals(setOf(old.receipt.operationId, plan.operationId), rows.map { it.receipt.operationId }.toSet())
        assertEquals("preserved", restored.preview(binding, old.receipt.operationId, allowed).text)
        denied<ProjectFileChanged> { restored.preview(binding, plan.operationId, allowed) }
        file.writeText("unrelated")
        assertEquals(rows, restored.list(binding, allowed))
        assertEquals("unrelated", file.readText())
        assertTrue(File(project(binding), ".${plan.operationId}.proof").isFile)
    }

    @Test fun renamedFileRecoversAfterSqlRefusalWithoutTheOriginalOrASecondPublish() = runBlocking {
        val name = "桥🌉.txt"
        val first = sent("a", "first", name)
        val second = sent("b", "second", name)
        val chat = start(first, second)
        val binding = requireNotNull(files.binding(chat.id))
        val old = files.copy(files.prepare(binding, selected(first), allowed), false, allowed) as CopyResult.Saved
        val plan = files.prepare(binding, selected(second), allowed)
        val marker = File(project(binding), ".${plan.operationId}.proof")
        val target = File(workspace(binding), "桥🌉 (2).txt")
        owner.database(chat.id).use {
            it.execSQL("""CREATE TRIGGER hub.stop_receipt BEFORE UPDATE OF state ON project_copy
                WHEN NEW.state='Saved' BEGIN SELECT RAISE(ABORT, 'receipt refused'); END""")
        }
        denied<android.database.sqlite.SQLiteException> { files.copy(plan, true, allowed) }
        val pending = owner.projectTransaction(binding, allowed) {
            it.copyRecords(binding.environmentId, plan.operationId).single()
        }
        assertEquals(ProjectOutcome.Pending, pending.state)
        assertEquals("second", target.readText())
        assertTrue(marker.isFile)
        assertFalse(File(project(binding), ".${plan.operationId}.part").exists())
        assertTrue(File(context.filesDir, "restored-attachments/picked-b.txt").delete())
        denied<android.database.sqlite.SQLiteException> { cold().list(binding, allowed) }
        assertTrue(marker.isFile)
        owner.database(chat.id).use { it.execSQL("DROP TRIGGER hub.stop_receipt") }
        val restored = cold()
        val records = restored.list(binding, allowed)
        assertEquals(setOf(old.receipt, pending.receipt), records.map { it.receipt }.toSet())
        assertTrue(records.all { it.state == ProjectOutcome.Saved })
        assertEquals(CopyResult.Saved(pending.receipt), restored.copy(plan, true, allowed))
        assertEquals("second", restored.preview(binding, plan.operationId, allowed).text)
        assertEquals("first", File(workspace(binding), name).readText())
        assertEquals(2, workspace(binding).list()!!.size)
        assertFalse(marker.exists())
    }

    @Test fun interruptedMoveNeverAdoptsReplacedMissingOrUnprovedFiles() = runBlocking {
        val messages = listOf("replaced", "lost", "unproved", "changed").map { sent(it, it, "$it.txt") }
        val binding = requireNotNull(files.binding(start(*messages.toTypedArray()).id))
        val interrupted = FileProjectStore(context, owner) { if (it == ProjectPhase.Linked) throw PowerLoss() }
        for ((index, message) in messages.withIndex()) {
            val plan = files.prepare(binding, selected(message), allowed)
            denied<PowerLoss> { interrupted.copy(plan, false, allowed) }
            val target = File(workspace(binding), message.attachments.single().name)
            val marker = File(project(binding), ".${plan.operationId}.proof")
            assertTrue(marker.isFile)
            when (index) {
                0 -> {
                    // Same content, size and mtime on a distinct inode.
                    val other = File(project(binding), "other")
                    target.copyTo(other)
                    Files.setLastModifiedTime(other.toPath(), Files.getLastModifiedTime(target.toPath()))
                    assertTrue(target.delete())
                    assertTrue(other.renameTo(target))
                }
                1 -> assertTrue(target.delete())
                2 -> assertTrue(marker.delete())
                3 -> {
                    val time = Files.getLastModifiedTime(target.toPath())
                    target.writeText("CHANGED")
                    Files.setLastModifiedTime(target.toPath(), time)
                }
            }
            val restored = cold()
            val row = restored.list(binding, allowed).single { it.receipt.operationId == plan.operationId }
            assertEquals(ProjectOutcome.Unknown, row.state)
            assertEquals(CopyResult.Uncertain, restored.copy(plan, false, allowed))
            val again = restored.prepare(binding, selected(message), allowed)
            assertEquals(CopyResult.Uncertain, restored.copy(again, true, allowed))
            denied<ProjectAccessChanged> { restored.preview(binding, plan.operationId, allowed) }
            assertEquals(index != 2, marker.exists())
        }
        assertEquals(setOf("replaced", "unproved", "CHANGED"),
            workspace(binding).listFiles()!!.map { it.readText() }.toSet())
    }

    @Test fun noReplaceRejectsLateDanglingSymlinkAndKeepsUncertainStage() = runBlocking {
        val message = sent("incoming", "new")
        val binding = requireNotNull(files.binding(start(message).id))
        val plan = files.prepare(binding, selected(message), allowed)
        val target = File(workspace(binding), "Notes.txt")
        val other = File(project(binding), "elsewhere")
        val racing = FileProjectStore(context, owner) {
            if (it == ProjectPhase.Staged) Files.createSymbolicLink(target.toPath(), other.toPath())
        }
        denied<java.nio.file.FileAlreadyExistsException> { racing.copy(plan, false, allowed) }
        val reopened = cold()
        assertEquals(ProjectOutcome.Unknown, reopened.list(binding, allowed).single().state)
        assertEquals(CopyResult.Uncertain, reopened.copy(plan, false, allowed))
        assertEquals(other.toPath(), Files.readSymbolicLink(target.toPath()))
        assertFalse(other.exists())
        assertEquals("new", File(project(binding), ".${plan.operationId}.part").readText())
        assertTrue(File(project(binding), ".${plan.operationId}.proof").exists())
    }

    @Test fun receiptRecoveryRequiresCurrentProjectAccessEvenAfterRename() = runBlocking {
        val message = sent("current", "permitted")
        val chat = start(message)
        val binding = requireNotNull(files.binding(chat.id))
        val plan = files.prepare(binding, selected(message), allowed)
        val interrupted = FileProjectStore(context, owner) { if (it == ProjectPhase.Linked) throw PowerLoss() }
        denied<PowerLoss> { interrupted.copy(plan, false, allowed) }
        val off = owner.selectProjectEnvironment(binding, newId(), filesOnly = false).binding
        denied<ProjectAccessChanged> { cold().list(binding, allowed) }
        val marker = File(project(binding), ".${plan.operationId}.proof")
        assertTrue(marker.isFile)
        val current = owner.selectProjectEnvironment(off, null, filesOnly = true).binding
        val restored = cold()
        denied<ProjectAccessChanged> { restored.list(current) { false } }
        denied<ProjectAccessChanged> { restored.copy(plan, false, allowed) }
        assertTrue(marker.isFile)
        val saved = restored.list(current, allowed).single()
        assertEquals(ProjectOutcome.Saved, saved.state)
        assertEquals(binding.generation, saved.receipt.generation)
        assertEquals(plan.operationId, saved.receipt.operationId)
        assertFalse(marker.exists())
        assertEquals("permitted", restored.preview(current, plan.operationId, allowed).text)
    }

    @Test fun diskRestartBeforeAndAfterLinkHasOneKnownOutcomeForEachOperation() = runBlocking {
        val phases = listOf(ProjectPhase.Reserved, ProjectPhase.Staged, ProjectPhase.Linked)
        val messages = phases.map { sent("phase-$it", "$it", "$it.txt") }
        val thread = start(*messages.toTypedArray())
        val binding = files.binding(thread.id)!!
        val expected = mutableSetOf<String>()
        for ((i, phase) in phases.withIndex()) {
            val plan = files.prepare(binding, selected(messages[i]), allowed)
            val interrupted = FileProjectStore(context, owner) { if (it == phase) throw PowerLoss() }
            denied<PowerLoss> { interrupted.copy(plan, false, allowed) }
            val restored = cold()
            if (phase >= ProjectPhase.Linked) expected.add(plan.operationId)
            val rows = restored.list(binding, allowed)
            assertEquals(phase.name, expected, rows.map { it.receipt.operationId }.toSet())
            assertTrue(rows.all { it.state == ProjectOutcome.Saved })
            if (phase >= ProjectPhase.Linked) {
                val saved = restored.copy(plan, false, allowed) as CopyResult.Saved
                assertEquals(plan.operationId, saved.receipt.operationId)
                assertEquals(phase.name, restored.preview(binding, plan.operationId, allowed).text)
            } else denied<ProjectSourceChanged> { restored.copy(plan, false, allowed) }
            assertEquals(expected.size, workspace(binding).list()!!.size)
            assertFalse(project(binding).list()!!.any { it.endsWith(".part") })
            if (phase != ProjectPhase.Linked) files.list(binding, allowed)
        }
    }

    @Test fun interruptedCommitReplaysTheReceiptAndCleansItsStagingLink() = runBlocking {
        val message = sent("c", "committed")
        val thread = start(message)
        val binding = files.binding(thread.id)!!
        val plan = files.prepare(binding, selected(message), allowed)
        val interrupted = FileProjectStore(context, owner) { if (it == ProjectPhase.Committed) throw PowerLoss() }
        denied<PowerLoss> { interrupted.copy(plan, false, allowed) }
        val reopened = cold()
        assertEquals(plan.operationId, (reopened.copy(plan, false, allowed) as CopyResult.Saved).receipt.operationId)
        assertEquals("committed", reopened.preview(binding, plan.operationId, allowed).text)
        assertEquals(1, workspace(binding).list()!!.size)
        assertFalse(project(binding).list()!!.any { it.endsWith(".part") })
    }

    @Test fun sameBytesWithoutPublicationProofStayUnknownAndBlockNewOperation() = runBlocking {
        val message = sent("h", "identical")
        val thread = start(message)
        val binding = files.binding(thread.id)!!
        val plan = files.prepare(binding, selected(message), allowed)
        val interrupted = FileProjectStore(context, owner) { if (it == ProjectPhase.Staged) throw PowerLoss() }
        denied<PowerLoss> { interrupted.copy(plan, false, allowed) }
        File(workspace(binding), "Notes.txt").writeText("identical")
        val reopened = cold()
        assertEquals(ProjectOutcome.Unknown, reopened.list(binding, allowed).single().state)
        assertEquals(CopyResult.Uncertain, reopened.copy(plan, false, allowed))
        val newPlan = reopened.prepare(binding, selected(message), allowed)
        assertEquals(CopyResult.Uncertain, reopened.copy(newPlan, true, allowed))
        denied<ProjectAccessChanged> { reopened.preview(binding, plan.operationId, allowed) }
        assertEquals("identical", workspace(binding).listFiles()!!.single().readText())
    }

    @Test fun revocationDuringStagingStopsPublication() = runBlocking {
        val message = sent("r", "blocked")
        val thread = start(message)
        val binding = files.binding(thread.id)!!
        val plan = files.prepare(binding, selected(message), allowed)
        var active = true
        val interrupted = FileProjectStore(context, owner) { if (it == ProjectPhase.Staged) active = false }
        denied<ProjectAccessChanged> { interrupted.copy(plan, false) { active } }
        assertTrue(cold().list(binding, allowed).isEmpty())
        assertEquals(0, workspace(binding).list()!!.size)
    }

    @Test fun sameAssistantBranchDeletionAndIdReuseDoNotInheritProject() = runBlocking {
        val m = sent("a", "private")
        val thread = start(m)
        val original = files.binding(thread.id)!!
        val receipt = (files.copy(files.prepare(original, selected(m), allowed), false, allowed) as CopyResult.Saved).receipt
        val fork = thread.copy(environmentId = newId()).copyThrough(0, "branch", 2000, true)
        assertNull(fork.environmentId)
        owner.commit(thread, fork)
        val other = files.binding(fork.id)!!
        assertNotEquals(original.environmentId, other.environmentId)
        assertTrue(files.list(other, allowed).isEmpty())
        denied<ProjectAccessChanged> { files.preview(other, receipt.operationId, allowed) }
        val oldEditor = FileProjectStore(context, ThreadChatStore(root).also { it.load() })
        owner.commit(fork)
        denied<ProjectAccessChanged> { oldEditor.list(original, allowed) }
        owner.commit(thread, fork)
        val replacement = files.binding(thread.id)!!
        assertNotEquals(original.instance, replacement.instance)
        assertNotEquals(original.environmentId, replacement.environmentId)
        assertTrue(files.list(replacement, allowed).isEmpty())
        assertNull(oldEditor.binding(thread.id))
        assertEquals("private", workspace(original).listFiles()!!.single().readText())
    }

    @Test fun clearPersistsAcrossReopenAndOnlyAnExplicitSelectionRestoresAccess() = runBlocking {
        val a = sent("a", "saved")
        val thread = start(a)
        val original = files.binding(thread.id)!!
        val oldPlan = files.prepare(original, selected(a), allowed)
        val saved = files.copy(oldPlan, false, allowed) as CopyResult.Saved
        val peer = ThreadChatStore(root).also { it.load() }
        peer.invalidateProjectConfirmation(thread.id, enabled = false, expected = original)
        val disabled = files.binding(thread.id)!!
        assertFalse(disabled.enabled)
        val reopened = cold()
        assertEquals(disabled, reopened.binding(thread.id))
        denied<ProjectAccessChanged> { reopened.list(disabled, allowed) }
        denied<ProjectAccessChanged> { reopened.preview(original, saved.receipt.operationId, allowed) }
        denied<ProjectAccessChanged> { owner.invalidateProjectConfirmation(thread.id, true, original) }
        owner.invalidateProjectConfirmation(thread.id, true, disabled)
        val active = files.binding(thread.id)!!
        assertTrue(active.enabled && active.generation > disabled.generation)
        denied<ProjectAccessChanged> { files.copy(oldPlan, false, allowed) }
        assertEquals(saved.receipt, files.list(active, allowed).single().receipt)
    }

    @Test fun importOfSameIdNeverRestoresOldGrantOrBindsAnEnvironmentById() = runBlocking {
        val message = sent("a", "original private file")
        val thread = start(message)
        val binding = files.binding(thread.id)!!
        val receipt = (files.copy(files.prepare(binding, selected(message), allowed), false, allowed) as CopyResult.Saved).receipt
        val older = FileProjectStore(context, ThreadChatStore(root).also { it.load() })
        val legacyId = newId()
        owner.commit(thread.copy(messages = listOf(Message(role = Role.User, text = "portable")), environmentId = legacyId))
        val transfer = ThreadTransfer(context, owner)
        val archive = temp.newFile("portable.zip")
        transfer.export(thread.id, archive)
        val inspection = temp.newFolder("portable")
        ThreadPackage.unpack(archive, inspection)
        openDb(File(inspection, "timeline.db")).use { db ->
            db.rawQuery("SELECT 1 FROM sqlite_master WHERE name IN ('file_project','project_copy')", null).use {
                assertFalse(it.moveToFirst())
            }
        }
        owner.commit()
        val loaded = transfer.importThread(archive)
        assertEquals(thread.id, loaded.first.id)
        assertNull(loaded.first.environmentId)
        assertEquals("portable", loaded.first.messages.single().text)
        assertNull(files.binding(thread.id))
        assertNull(older.binding(thread.id))
        denied<ProjectAccessChanged> { older.preview(binding, receipt.operationId, allowed) }
        assertNull(cold().binding(thread.id))
        assertEquals("original private file", workspace(binding).listFiles()!!.single().readText())
    }

    @Test fun ungrantedExternalDocumentAndUnsafeComponentsNeverReachDisk() = runBlocking {
        val file = Attachment("fake", "example.txt", "content://other.provider/document/secret")
        val external = Message(role = Role.User, text = "external", attachments = listOf(file))
        val invalid = sent("local", "x", "../outside")
        val thread = start(external, invalid)
        val binding = files.binding(thread.id)!!
        denied<ThreadAttachmentUnavailable> { files.prepare(binding, selected(external), allowed) }
        denied<IllegalArgumentException> { files.prepare(binding, selected(invalid), allowed) }
        denied<ProjectSourceChanged> { files.prepare(binding, selected(external).copy(ordinal = 1), allowed) }
        assertFalse(project(binding).exists())
    }

    @Test fun modifiedFileCannotBeDisplayedAsTheOriginalOrOverwritten() = runBlocking {
        val message = sent("z", "original")
        val thread = start(message)
        val binding = files.binding(thread.id)!!
        val plan = files.prepare(binding, selected(message), allowed)
        val saved = (files.copy(plan, false, allowed) as CopyResult.Saved).receipt
        val file = workspace(binding).listFiles()!!.single()
        file.writeText("modified")
        denied<ProjectFileChanged> { files.preview(binding, saved.operationId, allowed) }
        assertEquals(saved, files.list(binding, allowed).single().receipt)
        assertEquals(CopyResult.NameTaken, files.copy(files.prepare(binding, selected(message), allowed), false, allowed))
        assertEquals("modified", file.readText())
        file.delete()
        assertEquals(CopyResult.NameTaken, files.copy(files.prepare(binding, selected(message), allowed), false, allowed))
        assertFalse(file.exists())
    }

    @Test fun twoConcurrentNewOperationsReserveDifferentNamesOnlyWithExplicitKeepBoth() = runBlocking {
        val a = sent("x", "east")
        val b = sent("y", "west")
        val thread = start(a, b)
        val peer = FileProjectStore(context, ThreadChatStore(root).also { it.load() })
        val binding = files.binding(thread.id)!!
        val requests = listOf(files.prepare(binding, selected(a), allowed), peer.prepare(binding, selected(b), allowed))
        val results = coroutineScope {
            listOf(files, peer).mapIndexed { index, store ->
                async { store.copy(requests[index], false, allowed) }
            }.awaitAll()
        }
        assertEquals(1, results.count { it is CopyResult.Saved })
        val retry = requests[results.indexOf(CopyResult.NameTaken)]
        assertEquals("Notes (2).txt", (peer.copy(retry, true, allowed) as CopyResult.Saved).receipt.name)
        assertEquals(setOf("east", "west"), workspace(binding).listFiles()!!.map { it.readText() }.toSet())
    }

    @Test fun replacingAFileAfterStagingCancelsBeforeTheDirectoryEntryIsPublished() = runBlocking {
        val m = sent("q", "source")
        val thread = start(m)
        val binding = files.binding(thread.id)!!
        val first = files.prepare(binding, selected(m), allowed)
        val replacement = File(context.filesDir, "restored-attachments/picked-q.txt")
        val replacing = FileProjectStore(context, owner) { phase ->
            if (phase == ProjectPhase.Staged) replacement.writeText("a different source")
        }
        denied<ProjectSourceChanged> { replacing.copy(first, false, allowed) }
        assertTrue(files.list(binding, allowed).isEmpty())
        val second = files.prepare(binding, selected(m), allowed)
        val staged = File(project(binding), ".${second.operationId}.part")
        val swapped = FileProjectStore(context, owner) { phase ->
            if (phase == ProjectPhase.Staged) staged.writeText("an unapproved file")
        }
        denied<ProjectFileChanged> { swapped.copy(second, false, allowed) }
        assertTrue(files.list(binding, allowed).isEmpty())
        assertTrue(workspace(binding).list()!!.isEmpty())
        assertFalse(staged.exists())
    }

    @Test fun replacementCannotReuseAnEarlierConfirmationEvenIfTheSourceStayedTheSame() = runBlocking {
        val m = sent("s", "same")
        val thread = start(m)
        val binding = files.binding(thread.id)!!
        val plan = files.prepare(binding, selected(m), allowed)
        val checkpoint = owner.load()
        val updated = checkpoint.copy(history = listOf(thread.copy(title = "Updated")))
        owner.prepareReplacement(updated, expected = checkpoint).use { it.commit() }
        val next = FileProjectStore(context, ThreadChatStore(root).also { it.load() })
        val newBinding = next.binding(thread.id)!!
        assertTrue(newBinding.generation > binding.generation)
        denied<ProjectAccessChanged> { next.copy(plan, false, allowed) }
        assertTrue(next.list(newBinding, allowed).isEmpty())
    }

    @Test fun anOlderStoreAndLegacyDirectoryAreNotAdoptedOrMigrated() = runBlocking {
        val legacy = Conversation(id = "legacy", messages = listOf(Message(role = Role.User, text = "existing")))
        val snapshot = SavedWorkspace(history = listOf(legacy))
        check(owner.write(HistoryChanges().full(snapshot)))
        val sentinel = File(context.filesDir, "proot-v1/workspaces/existing/private").apply {
            parentFile!!.mkdirs()
            writeText("untouched")
        }
        val oldFile = Files.readAttributes(sentinel.toPath(), "unix:fileKey,lastModifiedTime,size")
        // Model the old shared catalog with neither of the two additive tables.
        owner.database(legacy.id).use { db ->
            db.execSQL("DROP TABLE hub.project_copy")
            db.execSQL("DROP TABLE hub.file_project")
        }
        val restored = temp.newFolder()
        check(root.copyRecursively(restored))
        val reader = ThreadChatStore(restored)
        assertEquals(snapshot, reader.load())
        val service = FileProjectStore(context, reader)
        assertNull(service.binding(legacy.id))
        val next = Conversation(messages = listOf(sent("new", "fresh")))
        reader.commit(next, legacy)
        val binding = service.binding(next.id)!!
        val plan = service.prepare(binding, selected(next.messages.single()), allowed)
        assertTrue(service.copy(plan, false, allowed) is CopyResult.Saved)
        assertNull(service.binding(legacy.id))
        assertEquals("untouched", sentinel.readText())
        assertEquals(oldFile, Files.readAttributes(sentinel.toPath(), "unix:fileKey,lastModifiedTime,size"))
        assertEquals(listOf("private"), sentinel.parentFile!!.list()!!.toList())
    }

    @Test fun binaryEmptyAndUnboundedTextAreSafelyDistinguishedWithoutChangingOriginalBytes() = runBlocking {
        val binary = sent("binary", "x", "data.dat")
        val empty = sent("empty", "", "empty.txt")
        val huge = sent("huge", "a".repeat(2049), "one-line.txt")
        val raw = byteArrayOf(0, 1, -1, 2)
        File(context.filesDir, "restored-attachments/picked-binary.txt").writeBytes(raw)
        val binding = files.binding(start(binary, empty, huge).id)!!
        for (row in listOf(binary, empty, huge)) {
            val plan = files.prepare(binding, selected(row), allowed)
            val saved = (files.copy(plan, false, allowed) as CopyResult.Saved).receipt
            val preview = files.preview(binding, saved.operationId, allowed)
            assertEquals(if (row == empty) "" else null, preview.text)
            assertEquals(saved, preview.receipt)
        }
        assertArrayEquals(raw, File(workspace(binding), "data.dat").readBytes())
        assertEquals(2049L, File(workspace(binding), "one-line.txt").length())
        assertEquals(0L, File(workspace(binding), "empty.txt").length())
    }

    @Test fun untrackedStagingNameAndLateTargetRemainUntouched() = runBlocking {
        val message = sent("a", "approved")
        val binding = files.binding(start(message).id)!!
        val plan = files.prepare(binding, selected(message), allowed)
        files.list(binding, allowed)
        val part = File(project(binding), ".${plan.operationId}.part").apply { writeText("unrelated") }
        denied<ProjectFileChanged> { files.copy(plan, false, allowed) }
        assertEquals("unrelated", part.readText())
        val fresh = files.prepare(binding, selected(message), allowed)
        val destination = File(workspace(binding), "Notes.txt")
        val racing = FileProjectStore(context, owner) { phase ->
            if (phase == ProjectPhase.Staged) destination.writeText("other publisher")
        }
        denied<java.nio.file.FileAlreadyExistsException> { racing.copy(fresh, false, allowed) }
        assertEquals(ProjectOutcome.Unknown, files.list(binding, allowed).single().state)
        assertEquals("other publisher", destination.readText())
        assertEquals("unrelated", part.readText())
    }
}
