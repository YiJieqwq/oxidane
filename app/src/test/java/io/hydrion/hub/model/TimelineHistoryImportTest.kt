package io.hydrion.hub.model

import android.content.Context
import android.content.ContextWrapper
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import io.hydrion.hub.timeline.ThreadTimeline
import io.hydrion.hub.timeline.digest
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class TimelineHistoryImportTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun history(): HistoryFile {
        val base = ApplicationProvider.getApplicationContext<Context>()
        return HistoryFile(object : ContextWrapper(base) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir() = tmp.root
            override fun getNoBackupFilesDir() = tmp.root
        })
    }

    @Test fun importsCommittedOverlayVersionsAttachmentsAndParkedDraftWithoutInventingEvents() = runBlocking {
        val file = history()
        val attachment = Attachment("attachment", "sample.txt", uri = "content://fixture/document")
        val user = Message(id = "user", role = Role.User, text = "same", createdAt = 1, attachments = listOf(attachment))
        val reply = Message(id = "reply", role = Role.Assistant, status = Generation.Generating, createdAt = 2, replyTo = user.id)
        val old = user.copy(text = "first")
        val chat = Conversation(id = "thread one", messages = listOf(user, reply),
            versions = mapOf(user.id to MessageVersions(1, listOf(old, user))))
        val second = Conversation(id = "thread two", messages = listOf(user.copy(attachments = emptyList())))
        val pending = Conversation(id = "draft")
        val saved = SavedWorkspace(history = listOf(chat, second), drafts = mapOf(pending.id to Draft("unsent", listOf(attachment))), unsent = pending)
        val changes = HistoryChanges()
        assertTrue(file.write(changes.full(saved)))
        val latest = reply.copy(text = "active:" + "水".repeat(90000))
        assertTrue(file.write(changes.checkpoint(chat.id, latest)!!))
        val baseBytes = file.path.readBytes()
        val activeFile = File(file.path.parentFile, file.path.name + ".active")
        val activeBytes = activeFile.readBytes()
        val dest = File(tmp.root, "candidate")
        val snapshot = TimelineHistoryImport.prepare(file, dest)
        val expected = file.load()
        assertEquals(expected, snapshot.read())
        assertEquals(latest, snapshot.read().history.first().messages.last())
        val dir = File(dest, digest(chat.id.toByteArray()))
        fun sources() = SQLiteDatabase.openDatabase(File(dir, "timeline.db").path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("SELECT source FROM saved_revision ORDER BY position,version", null).use { rows ->
                buildList { while (rows.moveToNext()) add(rows.getString(0)) }
            }
        }
        val ids = sources()
        assertEquals(4, ids.distinct().size)
        ThreadTimeline.open(dir, chat.id).use { store ->
            assertEquals(0L, store.watermark())
            assertNull(store.settingsAt(0).provider)
        }
        assertEquals(expected, TimelineHistoryImport.prepare(file, dest).read())
        assertEquals(ids, sources())
        assertArrayEquals(baseBytes, file.path.readBytes())
        assertArrayEquals(activeBytes, activeFile.readBytes())
        // A new disk commit invalidates this candidate, even if its base file and nonce did not change.
        assertTrue(file.write(changes.checkpoint(chat.id, latest.copy(text = "newer"))!!))
        assertThrows(IllegalStateException::class.java) { TimelineHistoryImport.prepare(file, dest) }
        assertEquals(expected, snapshot.read())
        assertEquals("newer", file.load().history.first().messages.last().text)
    }

    @Test fun rejectsDamagedSourceOrCandidateWithoutReplacingEither() {
        val file = history()
        val row = Message(role = Role.Assistant, status = Generation.Generating)
        val chat = Conversation(messages = listOf(row))
        val changes = HistoryChanges()
        assertTrue(file.write(changes.full(SavedWorkspace(listOf(chat)))))
        assertTrue(file.write(changes.checkpoint(chat.id, row.copy(text = "durable"))!!))
        val dest = File(tmp.root, "checked")
        TimelineHistoryImport.prepare(file, dest)
        val db = File(File(dest, digest(chat.id.toByteArray())), "timeline.db")
        SQLiteDatabase.openDatabase(db.path, null, SQLiteDatabase.OPEN_READWRITE).use { it.execSQL("DELETE FROM saved_part WHERE owner='thread'") }
        assertThrows(IllegalArgumentException::class.java) { TimelineHistoryImport.prepare(file, dest) }
        assertEquals("durable", file.load().history.single().messages.single().text)
        val overlay = File(file.path.parentFile, file.path.name + ".active")
        overlay.writeText("{")
        val fresh = File(tmp.root, "other")
        assertThrows(org.json.JSONException::class.java) { TimelineHistoryImport.prepare(file, fresh) }
        assertFalse(fresh.exists())
        assertEquals("{", overlay.readText())
    }
}
