package io.hydrion.hub.model

import io.hydrion.hub.timeline.Outcome
import io.hydrion.hub.timeline.TurnWindow
import io.hydrion.hub.timeline.query
import android.database.sqlite.SQLiteDatabase
import java.util.zip.ZipFile
import java.io.File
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
class ForkRoleIndexTest {
    @get:Rule val temp = TemporaryFolder()
    @Test fun fieldNamedImportAndColdTimeline() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val reusedRoot = temp.newFolder()
        val reusedStore = ThreadChatStore(reusedRoot)
        val reuseChanges = HistoryChanges()
        for (role in listOf(Role.User, Role.Assistant)) for (roleAfterText in listOf(false, true)) {
            val root = Message(role = role, id = "root", sourceId = "copy", text = "z".repeat(70000))
            val child = Conversation(id = "branch", messages = listOf(root))
            val store = ThreadChatStore(temp.newFolder())
            store.stageFork(child)
            val changes = HistoryChanges()
            check(store.write(changes.full(SavedWorkspace(history = listOf(child)))))
            val reply = Message(role = Role.Assistant, id = "reply", sourceId = "observed", text = "Completed", replyTo = root.id)
            val next = child.copy(messages = child.messages + reply)
            check(store.write(changes.full(SavedWorkspace(history = listOf(next)))))
            ChatDispatch(store, child.id, reply) { true }.also {
                it.beforeWrite(local = true)
                it.finish(Outcome.COMPLETED)
            }
            val edited = next.appendEdit(reply, "Saved locally", reply.sourceCreatedAt + 1)
            check(store.write(changes.full(SavedWorkspace(history = listOf(edited)))))
            val native = checkNotNull(store.openCardView(child.id))
            assertEquals(role == Role.User, native.landmarks(listOf(1)).single().complete)
            assertEquals(role == Role.User, native.cards(TurnWindow.After(0), 1).cards.single().display.terminal?.outcome == Outcome.COMPLETED.name)
            val file = File(temp.newFolder(), "source.zip")
            ThreadTransfer(app, store).export(child.id, file)
            val stage = temp.newFolder()
            ThreadPackage.unpack(file, stage)
            openDb(File(stage,"timeline.db"), false).use { db ->
                val data = db.readJson("body:copy")
                val portable = JSONObject()
                if (roleAfterText) portable.put("text", data.getString("text"))
                portable.put("role", data.getString("role")).put("id", data.getString("id"))
                data.keys().forEach { k -> if (!portable.has(k)) portable.put(k,data.get(k)) }
                db.replaceRecord("body:copy", portable)
                assertFalse(db.query("SELECT 1 FROM chat_source WHERE source='copy'").use { it.moveToFirst() })
            }
            val reordered = File(temp.newFolder(), "portable.zip")
            ThreadPackage.pack(stage, child.id, reordered)
            val destination = temp.newFolder()
            val restored = ThreadTransfer(app, ThreadChatStore(destination)).importThread(reordered).first
            assertEquals(role, restored.messages.first().role)
            suspend fun verify(rootDir: File) {
                val cold = requireNotNull(ThreadChatStore(rootDir).openCardView(child.id))
                val completed = role == Role.User
                assertEquals(completed, cold.landmarks(listOf(1)).single().complete)
                assertEquals(completed, cold.cards(TurnWindow.After(0), 1).cards.single().display.terminal?.outcome == Outcome.COMPLETED.name)
            }
            if (reusedStore.load().history.isNotEmpty()) {
                check(reusedStore.write(reuseChanges.full(SavedWorkspace())))
                assertTrue(reusedStore.load().history.isEmpty())
            }
            ThreadTransfer(app, reusedStore).importThread(reordered)
            verify(reusedRoot)
            val reusedDatabase = File(reusedRoot, "$sharedStoreFolder/threads.sqlite")
            SQLiteDatabase.openDatabase(reusedDatabase.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                db.query("SELECT role FROM fork_role WHERE thread_id=? AND source=?", child.id, root.sourceId).use { rows ->
                    assertTrue(rows.moveToFirst())
                    assertEquals(role.name, rows.getString(0))
                    assertFalse(rows.moveToNext())
                }
            }
            if (role == Role.User && roleAfterText) {
                verifyPartialIndex(reordered, child.copy(id = "other"), ::verify)
            }
            verify(destination)
            val reexport = File(temp.newFolder(), "reexport.zip")
            ThreadTransfer(app, ThreadChatStore(destination)).export(child.id, reexport)
            ZipFile(reordered).use { old -> ZipFile(reexport).use { new ->
                val names = old.entries().toList().map { it.name }.toSet()
                assertEquals(names, new.entries().toList().map { it.name }.toSet())
                for (name in names) assertArrayEquals(name, old.getInputStream(old.getEntry(name)).use { it.readBytes() },
                    new.getInputStream(new.getEntry(name)).use { it.readBytes() })
            } }

            // A separate publication registry simulates a new process. This is the stored
            // v77 shape after import, before the derived table existed.
            val legacy = temp.newFolder()
            check(destination.copyRecursively(legacy, overwrite = true))
            val live = File(legacy, "$sharedStoreFolder/threads.sqlite")
            fun admin() = SQLiteDatabase.openDatabase(live.path, null, SQLiteDatabase.OPEN_READWRITE)
            admin().use { it.execSQL("DROP TABLE fork_role") }
            if (roleAfterText) {
                val get = "SELECT bytes FROM s_saved_part WHERE thread_id=? AND owner='body:copy' AND part=0"
                val update = "UPDATE s_saved_part SET bytes=? WHERE thread_id=? AND owner='body:copy' AND part=0"
                val bytes = admin().use { db -> db.query(get, child.id).use { rows -> check(rows.moveToFirst()); rows.getBlob(0) } }
                admin().use { it.execSQL(update, arrayOf(byteArrayOf(0), child.id)) }
                val failed = runCatching { ThreadChatStore(legacy).openCardView(child.id) }
                assertTrue(failed.isFailure)
                admin().use { db ->
                    assertFalse(db.query("SELECT 1 FROM sqlite_master WHERE name='fork_role'").use { it.moveToFirst() })
                    db.execSQL(update, arrayOf(bytes, child.id))
                }
            }
            verify(legacy)
            // On this disposable copy a missing body table makes any rail body lookup fail.
            admin().use { it.execSQL("ALTER TABLE s_saved_part RENAME TO unavailable_parts") }
            val rail = requireNotNull(ThreadChatStore(legacy).openCardView(child.id))
            assertEquals(role == Role.User, rail.landmarks(listOf(1)).single().complete)
        }
    }

    private suspend fun verifyPartialIndex(archive: File, other: Conversation, verify: suspend (File) -> Unit) {
        val root = temp.newFolder()
        val store = ThreadChatStore(root)
        store.stageFork(other)
        check(store.write(HistoryChanges().full(SavedWorkspace(history = listOf(other)))))
        ThreadTransfer(RuntimeEnvironment.getApplication(), store).importThread(archive)
        val cold = temp.newFolder()
        check(root.copyRecursively(cold, overwrite = true))
        val live = File(cold, "$sharedStoreFolder/threads.sqlite")
        fun admin() = SQLiteDatabase.openDatabase(live.path, null, SQLiteDatabase.OPEN_READWRITE)
        val delete = "DELETE FROM fork_role WHERE thread_id='branch' AND source='copy'"
        val update = "UPDATE s_saved_part SET bytes=? WHERE thread_id=? AND owner='body:copy' AND part=0"
        val original = admin().use { db ->
            db.execSQL(delete)
            // The same source ID in a fully indexed neighbour must never be decoded.
            db.execSQL(update, arrayOf(byteArrayOf(0), other.id))
            db.query("SELECT bytes FROM s_saved_part WHERE thread_id='branch' AND owner='body:copy' AND part=0")
                .use { rows -> check(rows.moveToFirst()); rows.getBlob(0) }
        }
        admin().use { it.execSQL(update, arrayOf(byteArrayOf(0), "branch")) }
        assertTrue(runCatching { ThreadChatStore(cold).openCardView("branch") }.isFailure)
        admin().use { db ->
            db.query("SELECT thread_id FROM fork_role").use { rows ->
                assertTrue(rows.moveToFirst())
                assertEquals(other.id, rows.getString(0))
                assertFalse(rows.moveToNext())
            }
            db.execSQL(update, arrayOf(original, "branch"))
        }
        verify(cold)
        admin().use { it.execSQL("ALTER TABLE s_saved_part RENAME TO unavailable_parts") }
        val reopened = temp.newFolder()
        check(cold.copyRecursively(reopened, overwrite = true))
        val rail = requireNotNull(ThreadChatStore(reopened).openCardView("branch"))
        assertTrue(rail.landmarks(listOf(1)).single().complete)
    }

}
