package io.hydrion.hub.model

import io.hydrion.hub.timeline.ThreadDirectory
import io.hydrion.hub.timeline.TimelineSettings
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.nio.file.Files
import java.util.Base64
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
class ThreadBackupMediaTest {
    @get:Rule val tmp = TemporaryFolder()
    private val id = "selected"
    private val png = Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGMQrjoAAAHxAU4a9qNiAAAAAElFTkSuQmCC")
    private val uri = "content://picked.invalid/document/fixture%3Anote"
    private val picked = Attachment(uri, "note.txt", uri, mimeType = "text/plain")
    private val note = "synthetic note".toByteArray()
    private val images by lazy { GeneratedImageStore(tmp.newFolder("images")) { bytes, _ -> bytes.contentEquals(png) } }
    private val restored by lazy { tmp.newFolder("restored") }

    private fun fixture(visible: Message, draft: Draft, alternate: Message? = null): File {
        val stage = ThreadDirectory.create(tmp.newFolder(), id, TimelineSettings("default", null, null)).root
        val chat = Conversation(id = id)
        openDb(File(stage, "timeline.db"), false).use { db ->
            db.installParts()
            db.execSQL("CREATE TABLE chat_revision(source TEXT PRIMARY KEY,slot TEXT,position INTEGER,version INTEGER,selected INTEGER,turn_id TEXT)")
            db.execSQL("CREATE TABLE chat_source(source TEXT PRIMARY KEY,event TEXT UNIQUE,deleted INTEGER NOT NULL DEFAULT 0)")
            db.writeJson("thread", writeConversation(chat))
            db.writeJson("draft", encodeWorkspace(SavedWorkspace(drafts = mapOf(id to draft))).getJSONObject("drafts"))
            for ((version, row) in listOfNotNull(visible, alternate).withIndex()) {
                db.execSQL("INSERT INTO chat_revision VALUES(?,?,?,?,?,?)", arrayOf<Any>(row.sourceId, row.id, 0, version,
                    if (version == 0) 1 else 0, "turn"))
                db.writeJson("body:" + row.sourceId, writeMessage(row))
            }
        }
        return stage
    }
    private fun read(stage: File) = openDb(File(stage, "timeline.db")).use { it.readChat(id) }
    private fun media(open: (String) -> java.io.InputStream = { error("unexpected content read") }) =
        ThreadBackupMedia(restored, open, { "content://restored.invalid/" + it.name }, images)

    @Test fun currentAlternateDraftAndGeneratedOutputsShareVerifiedBytesWithoutWorkspaceReads() = runBlocking {
        val before = images.saveBatch(listOf(png)).single()
        val workspace = Attachment("path-label", "src.kt", "/workspace/project/src.kt")
        val old = Message(id = "one", sourceId = "original", role = Role.Assistant, imageKeys = listOf(before),
            attachments = listOf(picked.copy(id = "keep-this-id")))
        val current = old.copy(sourceId = "new", attachments = listOf(picked, workspace), imageKeys = emptyList())
        val draft = Draft("draft", listOf(Attachment("image-ref", "reference", imageKey = before), picked))
        val live = fixture(current, draft, old)
        val stage = File(tmp.newFolder(), "copy").also { assertTrue(live.copyRecursively(it)) }
        val reads = mutableListOf<String>()
        val transfer = media { raw -> reads += raw; assertEquals(uri, raw); note.inputStream() }
        transfer.export(stage, id)
        assertEquals(listOf(uri), reads)
        assertEquals(uri, read(live).first.messages.single().attachments.first().id)
        assertEquals(before, read(live).second!!.attachments.first().imageKey)
        val (wire, stagedDraft) = read(stage)
        val attach = wire.messages.single().attachments.first()
        assertNotEquals(uri, attach.id)
        assertTrue(attach.uri!!.startsWith(THREAD_BLOB))
        assertEquals(workspace, wire.messages.single().attachments.last())
        assertEquals(attach.uri, stagedDraft!!.attachments[1].uri)
        val archived = wire.versions.getValue("one").others.single()
        assertEquals("keep-this-id", archived.attachments.single().id)
        assertEquals(stagedDraft.attachments.first().imageKey, archived.imageKeys.single())
        openDb(File(stage, "timeline.db")).use { db ->
            assertEquals(File(stage, "assets").list()!!.toSet(), referencedThreadMedia(db, id))
        }
        assertFalse(File(stage, "timeline.db").readBytes().toString(Charsets.ISO_8859_1).contains(uri))
        transfer.withRestored(stage, id) {
            val (back, restoredDraft) = read(stage)
            val imported = back.messages.single().attachments.first()
            assertEquals(attach.id, imported.id)
            assertEquals(imported.uri, restoredDraft!!.attachments[1].uri)
            assertArrayEquals(note, File(restored, imported.uri!!.substringAfterLast('/')).readBytes())
            val image = back.versions.getValue("one").others.single().imageKeys.single()
            assertEquals(image, restoredDraft.attachments.first().imageKey)
            assertNotEquals(before, image)
            val actual = ByteArrayOutputStream().also { images.copyPng(image, it) }.toByteArray()
            assertArrayEquals(png, actual)
        }
    }

    @Test fun rollbackOnlyDiscardsNewlyAllocatedOutputs() = runBlocking {
        val original = images.saveBatch(listOf(png)).single()
        val preserved = File(restored, "existing").apply { writeText("already published") }
        val live = fixture(Message(role = Role.User, attachments = listOf(picked), imageKeys = listOf(original)), Draft())
        val transfer = media { note.inputStream() }
        transfer.export(live, id)
        val second = File(tmp.newFolder(), "second").also { assertTrue(live.copyRecursively(it)) }
        lateinit var committedFile: File
        lateinit var committedImage: String
        transfer.withRestored(second, id) {
            val row = read(second).first.messages.single()
            committedFile = File(restored, row.attachments.single().uri!!.substringAfterLast('/'))
            committedImage = row.imageKeys.single()
        }
        lateinit var rejectedImage: String
        assertTrue(runCatching {
            transfer.withRestored(live, id) {
                rejectedImage = read(live).first.messages.single().imageKeys.single()
                error("synthetic publication failure")
            }
        }.isFailure)
        assertNotEquals(committedImage, rejectedImage)
        assertEquals(setOf(committedFile.name, preserved.name), restored.list()!!.toSet())
        assertArrayEquals(note, committedFile.readBytes())
        images.requireAvailable(original)
        images.requireAvailable(committedImage)
        assertTrue(runCatching { images.requireAvailable(rejectedImage) }.isFailure)
        openDb(File(live, "timeline.db")).use { assertEquals(2, referencedThreadMedia(it, id).size) }
        transfer.withRestored(live, id) { assertNotEquals(rejectedImage, read(live).first.messages.single().imageKeys.single()) }
    }

    @Test fun refusedPermissionMissingOriginalUnsupportedAndBadDigestNeverPublish() = runBlocking {
        val row = Message(role = Role.User, attachments = listOf(picked))
        val stage = fixture(row, Draft())
        for ((failure, reason) in listOf(SecurityException() to ThreadAttachmentUnavailable.Reason.MissingPermission,
            FileNotFoundException() to ThreadAttachmentUnavailable.Reason.MissingOriginal)) {
            val ex = runCatching { media { throw failure }.export(stage, id) }.exceptionOrNull()
            assertEquals(reason, (ex as ThreadAttachmentUnavailable).reason)
            assertEquals(row, read(stage).first.messages.single())
        }
        val unknown = fixture(row.copy(attachments = listOf(picked.copy(uri = "custom://opaque/value"))), Draft())
        val ex = runCatching { media().export(unknown, id) }.exceptionOrNull()
        assertEquals(ThreadAttachmentUnavailable.Reason.UnsupportedSource, (ex as ThreadAttachmentUnavailable).reason)
        val transfer = media { note.inputStream() }
        transfer.export(stage, id)
        File(stage, "assets").listFiles()!!.single().writeText("changed")
        var published = false
        assertTrue(runCatching { transfer.withRestored(stage, id) { published = true } }.isFailure)
        assertFalse(published)
        assertTrue(restored.list()!!.isEmpty())
    }

    @Test fun uncertainCommitKeepsPrivateRestoredMediaAndLocalReferences() = runBlocking {
        val original = images.saveBatch(listOf(png)).single()
        val stage = fixture(Message(role = Role.Assistant, attachments = listOf(picked),
            imageKeys = listOf(original)), Draft())
        val transfer = media { note.inputStream() }
        transfer.export(stage, id)
        val uncertain = ThreadCommitUncertain(IllegalStateException("synthetic commit probe"))
        val reported = runCatching { transfer.withRestored(stage, id) { throw uncertain } }.exceptionOrNull()
        assertTrue(reported is ThreadCommitUncertain)
        assertTrue(generateSequence(reported) { it.cause }.any { it === uncertain.cause })
        val row = read(stage).first.messages.single()
        assertTrue(row.attachments.single().uri!!.startsWith("content://restored.invalid/"))
        val file = File(restored, row.attachments.single().uri!!.substringAfterLast('/'))
        assertArrayEquals(note, file.readBytes())
        val key = row.imageKeys.single()
        assertNotEquals(original, key)
        images.requireAvailable(key)
        images.requireAvailable(original)
    }

    @Test fun wrongSlotAndResidualDeletedPromptFailBeforeReadingAttachmentBytes() = runBlocking {
        val response = Message(id = "display", role = Role.Assistant, sourceId = "answer", promptSourceId = "removed")
        val samples = listOf(
            response to "UPDATE chat_revision SET slot='other'",
            response.copy(prompt = "obsolete synthetic prompt") to
                "INSERT INTO chat_source VALUES('removed','synthetic',1)",
            response.copy(attachments = listOf(picked)) to
                "INSERT INTO chat_source VALUES('removed','synthetic',1)",
        )
        for ((row, sql) in samples) {
            val stage = fixture(row, Draft())
            openDb(File(stage, "timeline.db"), false).use { it.execSQL(sql) }
            var opened = false
            assertTrue(runCatching { media { opened = true; note.inputStream() }.export(stage, id) }.isFailure)
            assertFalse(opened)
        }
        val clean = fixture(response.copy(text = "keep the answer"), Draft())
        openDb(File(clean, "timeline.db"), false).use { it.execSQL("INSERT INTO chat_source VALUES('removed','synthetic',1)") }
        media().export(clean, id)
        assertEquals("keep the answer", read(clean).first.messages.single().text)
    }

    @Test fun aForeignDraftOrAnUnpackagedContentUriIsRejectedWithoutOpeningIt() = runBlocking {
        val stage = fixture(Message(role = Role.User, attachments = listOf(picked)), Draft())
        openDb(File(stage, "timeline.db"), false).use { db ->
            assertTrue(runCatching { referencedThreadMedia(db, id) }.isFailure)
            val draft = db.readJson("draft").put("another-thread", JSONObject())
            db.execSQL("DELETE FROM saved_part WHERE owner='draft'")
            db.writeJson("draft", draft)
        }
        var opened = false
        assertTrue(runCatching { media { opened = true; note.inputStream() }.export(stage, id) }.isFailure)
        assertFalse(opened)
    }

    @Test fun ownedFileProviderAcceptsOnlyNamedOriginsAndRejectsLinkedFiles() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val bucket = File(app.filesDir, "camera-attachments").apply { mkdirs() }
        val photo = File.createTempFile("Photo-", ".jpg", bucket).apply { writeBytes(note) }
        val base = "content://" + app.packageName + ".images"
        fun source(raw: String) = fixture(Message(role = Role.User, attachments = listOf(picked.copy(uri = raw))), Draft())
        val boundary = ThreadBackupMedia(app, images)
        try {
            val stage = source(base + "/camera/" + photo.name)
            boundary.export(stage, id)
            assertArrayEquals(note, File(stage, "assets").listFiles()!!.single().readBytes())
            val outside = runCatching { boundary.export(source(base + "/private/fixture"), id) }.exceptionOrNull()
            assertEquals(ThreadAttachmentUnavailable.Reason.UnsupportedSource, (outside as ThreadAttachmentUnavailable).reason)
            val link = File.createTempFile("Photo-", ".jpg", bucket).apply { delete() }
            try {
                Files.createSymbolicLink(link.toPath(), photo.toPath())
                val denied = runCatching { boundary.export(source(base + "/camera/" + link.name), id) }.exceptionOrNull()
                assertEquals(ThreadAttachmentUnavailable.Reason.MissingOriginal, (denied as ThreadAttachmentUnavailable).reason)
            } finally { link.delete() }
        } finally { photo.delete() }
    }

    @Test fun conflictingBytesForOneGeneratedIdentityAreRejectedAtInspection() = runBlocking {
        val key = images.saveBatch(listOf(png)).single()
        val first = THREAD_IMAGE + "0".repeat(64) + ":" + key
        val second = THREAD_IMAGE + "1".repeat(64) + ":" + key
        val stage = fixture(Message(role = Role.Assistant, imageKeys = listOf(first)), Draft(
            attachments = listOf(Attachment("new", "image", imageKey = second))))
        openDb(File(stage, "timeline.db")).use { db ->
            assertTrue(runCatching { referencedThreadMedia(db, id) }.isFailure)
        }
    }
}
