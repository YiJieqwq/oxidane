package io.hydrion.hub.model

import java.util.zip.ZipFile
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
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
class MessageStickerHistoryTest {
    @get:Rule val files = TemporaryFolder()
    // Synthetic 2 x 2 WebP. The tests never create a sticker library.
    private val webp = "UklGRjQAAABXRUJQVlA4ICgAAACQAQCdASoCAAIAAgA0JZgCdLoAA5gA/u8VB9qYJIzC390X2oq3YAAA"
    private val input = MessageSticker(newId(), newId(), "01-001", "🦊", webp)
    private val result = MessageSticker(newId(), newId(), "02-001", "", webp)
    private val user = Message(role = Role.User, stickers = listOf(input, input.copy(id = newId())))
    private val reply = user.pendingReply({ 42 }) { null }.copy(status = Generation.Completed,
        text = "[sticker:02-001]", stickers = listOf(result))
    private val chat = Conversation(messages = listOf(user, reply))
    private val draft = Draft(stickers = listOf(input.copy(id = newId())))
    private val workspace = SavedWorkspace(history = listOf(chat), drafts = mapOf(chat.id to draft))

    @Test fun historyUsesOnlySnapshotFieldsAndPreservesPreStickerRecords() {
        val legacy = Message(role = Role.User, text = "legacy")
        val old = writeMessage(legacy)
        assertFalse(old.has("stickers"))
        assertEquals(legacy, readMessage(old))
        val oldDraft = encodeWorkspace(SavedWorkspace(drafts = mapOf(chat.id to Draft("text"))))
        assertFalse(oldDraft.getJSONObject("drafts").getJSONObject(chat.id).has("stickers"))
        assertEquals(Draft("text"), decodeWorkspace(oldDraft).drafts[chat.id])
        val json = encodeWorkspace(workspace)
        val row = json.getJSONArray("history").getJSONObject(0).getJSONArray("messages").getJSONObject(0)
        assertEquals(0, row.getJSONArray("attachments").length())
        val sticker = row.getJSONArray("stickers").getJSONObject(0)
        assertEquals(setOf("id", "stickerId", "code", "emoji", "preview"), sticker.keys().asSequence().toSet())
        assertEquals(workspace, decodeWorkspace(JSONObject(json.toString())))
        fun reject(field: String, value: Any) {
            val invalid = JSONObject(row.toString())
            invalid.getJSONArray("stickers").getJSONObject(0).put(field, value)
            assertThrows(IllegalArgumentException::class.java) { readMessage(invalid) }
        }
        reject("id", user.stickers.last().id)
        reject("preview", "content://unknown")
        reject("preview", "A".repeat(131_076))
        reject("enabled", true)
        reject("note", "private")
        reject("uri", "file:///untrusted")
        reject("emoji", JSONObject.NULL)
    }

    @Test fun optionalDraftProofIsPerOccurrenceAndMissingOrInvalidEvidenceNeverHidesTheDraft() {
        val fresh = input.copy(draftRegistration = newId() + ":1")
        val pending = Draft("keep me", stickers = listOf(draft.stickers.single(), fresh))
        val local = workspace.copy(drafts = mapOf(chat.id to pending))
        val json = encodeWorkspace(local)
        val row = json.getJSONObject("drafts").getJSONObject(chat.id)
        val registrations = row.getJSONObject(DRAFT_STICKER_REGISTRATIONS)
        assertEquals(setOf(fresh.id), registrations.keys().asSequence().toSet())
        assertEquals(local, decodeWorkspace(JSONObject(json.toString())))
        assertFalse(json.getJSONArray("history").toString().contains(DRAFT_STICKER_REGISTRATIONS))
        val plain = pending.copy(stickers = pending.stickers.map(MessageSticker::snapshot))
        fun unbound() = assertEquals(plain, decodeWorkspace(json).drafts[chat.id])
        registrations.put(fresh.id, 1)
        unbound()
        row.put(DRAFT_STICKER_REGISTRATIONS, "not an object")
        unbound()
        row.remove(DRAFT_STICKER_REGISTRATIONS)
        unbound()
    }

    @Test fun bothExportFormatsKeepRevisionsAndDraftWithoutSourceFilesOrMediaGrants() = runBlocking {
        val edited = chat.appendEdit(reply, "manual answer", 52)
        val expected = workspace.copy(history = listOf(edited))
        val selected = draft.stickers.single().copy(draftRegistration = newId() + ":2")
        val local = expected.copy(drafts = mapOf(chat.id to draft.copy(stickers = listOf(selected))))
        val zip = ChatArchive.export(files.newFolder(), local, { error("Unexpected URI read") },
            { _, _ -> error("Unexpected image read") })
        val parsed = zip.inputStream().use { ChatArchive.inspect(files.newFolder(), it) }
        assertTrue(parsed.blobs.isEmpty())
        assertEquals(expected, parsed.restored({ error("Unexpected attachment") }, { error("Unexpected image") }))

        val store = ThreadChatStore(files.newFolder())
        check(store.write(HistoryChanges().full(local)))
        assertEquals(local, ThreadChatStore(store.root).load())
        val thread = files.newFile("thread.zip")
        val app = RuntimeEnvironment.getApplication()
        ThreadTransfer(app, store).export(chat.id, thread)
        ZipFile(thread).use { archive ->
            assertFalse(archive.entries().asSequence().any { it.name.startsWith("assets/") })
        }
        val fresh = ThreadChatStore(files.newFolder())
        val imported = ThreadTransfer(app, fresh).importThread(thread)
        assertEquals(edited, imported.first)
        assertEquals(draft, imported.second)
        val cold = ThreadChatStore(fresh.root).load()
        assertEquals(edited, cold.history.single())
        assertEquals(draft, cold.drafts[chat.id])
        assertEquals(listOf(result), cold.history.single().withVersion(reply.id, 0).messages.last().stickers)
        assertTrue(cold.history.single().messages.last().stickers.isEmpty())
    }

    @Test fun removedRevisionsAndClearedDraftDoNotRemainInAPortableThread() = runBlocking {
        val store = ThreadChatStore(files.newFolder())
        val changes = HistoryChanges()
        check(store.write(changes.full(workspace)))
        val session = ConversationSession(this, FakeGenerationRepository {}, { check(store.write(changes.full(it))) },
            threadStore = store)
        session.restore(store.load())
        session.openConversation(chat.id)
        session.removeSticker(draft.stickers.single().id)
        session.deleteMessage(user.id)
        val cold = ThreadChatStore(store.root).load()
        assertTrue(cold.history.single().messages.isEmpty())
        assertFalse(chat.id in cold.drafts)
        val file = files.newFile("clean.zip")
        ThreadTransfer(RuntimeEnvironment.getApplication(), store).export(chat.id, file)
        ZipFile(file).use { archive ->
            val records = archive.getInputStream(archive.getEntry("rows/saved_part")).use { it.readBytes().decodeToString() }
            assertFalse(records.contains(input.stickerId))
            assertFalse(records.contains(result.stickerId))
            assertFalse(records.contains(webp))
        }
    }

    @Test fun peerEditingOnlyStickersIsMergedWithTextButNeverConsumedByAStaleSend() = runBlocking {
        val root = files.newFolder()
        val a = ThreadChatStore(root)
        check(a.write(HistoryChanges().full(workspace)))
        val b = ThreadChatStore(root)
        val seen = b.load()
        val changed = draft.copy(stickers = listOf(result.copy(id = newId())))
        fun saveSticker(d: Draft) = check(b.write(HistoryChanges().full(seen.copy(drafts = mapOf(chat.id to d)))))
        val session = ConversationSession(this, FakeGenerationRepository {}, {}, threadStore = a)
        session.restore(a.load())
        session.openConversation(chat.id)
        val observed = a.observedPromptOrder(chat.id)
        val send = checkNotNull(session.prepareSend("fixture", emptyMap(), null, null))
        val proposal = HistoryChanges().proposal(checkNotNull(session.projectSend(send)))
        saveSticker(changed)
        assertThrows(FreshSendRejected::class.java) { a.acceptFreshSend(proposal, send, observed) }
        saveSticker(draft)
        assertThrows(FreshSendRejected::class.java) { a.acceptFreshSend(proposal, send, observed) }
        saveSticker(changed)
        check(a.write(HistoryChanges().full(workspace.copy(drafts = mapOf(chat.id to draft.copy(text = "later"))))))
        val cold = ThreadChatStore(root).load()
        assertEquals(changed.copy(text = "later"), cold.drafts[chat.id])
        assertEquals(chat.messages, cold.history.single().messages)
        assertEquals(draft, session.state.value.draft)
    }

    @Test fun deletingAndRecreatingTheSameThreadIdDoesNotAuthorizeAnOldStickerDraft() = runBlocking {
        val root = files.newFolder()
        val a = ThreadChatStore(root)
        check(a.write(HistoryChanges().full(workspace)))
        val session = ConversationSession(this, FakeGenerationRepository {}, {}, threadStore = a)
        session.restore(a.load())
        session.openConversation(chat.id)
        val send = checkNotNull(session.prepareSend("fixture", emptyMap(), null, null))
        val b = ThreadChatStore(root)
        b.load()
        check(b.write(HistoryChanges().full(SavedWorkspace())))
        val replacement = SavedWorkspace(history = listOf(Conversation(id = chat.id, title = "Replacement")))
        check(b.write(HistoryChanges().full(replacement)))
        val proposed = HistoryChanges().proposal(checkNotNull(session.projectSend(send)))
        assertThrows(FreshSendRejected::class.java) {
            a.acceptFreshSend(proposed, send, a.observedPromptOrder(chat.id))
        }
        assertEquals(replacement, ThreadChatStore(root).load())
        assertEquals(draft, session.state.value.draft)
    }
}
