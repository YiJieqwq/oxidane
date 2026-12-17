package io.hydrion.hub.model

import android.app.Application
import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.onNodeWithText
import androidx.lifecycle.viewmodel.compose.viewModel
import io.hydrion.hub.R
import io.hydrion.hub.provider.demoCatalog
import io.hydrion.hub.timeline.Outcome
import io.hydrion.hub.timeline.PlainChatFixture
import io.hydrion.hub.timeline.query
import io.hydrion.hub.ui.messages.MessageStyle
import io.hydrion.hub.ui.settings.BackupSettings
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.SQLiteMode

@SQLiteMode(SQLiteMode.Mode.NATIVE)
class ThreadApplicationBackupTest : PlainChatFixture() {
    @Composable override fun AppContent() = BackupSettings(viewModel(), {})

    @Test fun settingsRefusesLossyReplacementAndLeavesPreDeletionRollbackPrivateAfterRestart() {
        val base = isolatedApp()
        val app = object : Application() {
            init { attachBaseContext(base) }
            override fun getApplicationContext(): Context = this
            override fun getNoBackupFilesDir(): File = File(base.filesDir, "no-backup")
        }
        val restoreRoot = File(app.noBackupFilesDir, "app-restore-v1")
        val gone = Message(role = Role.User, text = "synthetic redacted source")
        val retained = Message(role = Role.User, text = "retained question")
        fun answer(user: Message) = Message(role = Role.Assistant, text = "answer", replyTo = user.id)
        val messages = listOf(gone, answer(gone), retained, answer(retained))
        val chat = Conversation(title = "Backup fixture", messages = messages)
        val before = SavedWorkspace(history = listOf(chat), lastThreads = mapOf(chat.assistantId to chat.id))
        val settings = AppBackupSettings(demoCatalog(), MessageStyle())
        fun work() = Files.createTempDirectory(app.filesDir.toPath(), "backup-fixture-").toFile()
        val original = runBlocking { ChatArchive.write(work(), before, settings, { error("No file") }, { _, _ -> error("No image") }) }
        val originalBytes = original.readBytes()

        // Reopen a generation left by the earlier SQLite writer, including its genuine archived projection.
        val publisher = AppRestoreStore(restoreRoot)
        val stage = publisher.stage()
        publisher.prepare(stage, before, settings, original)
        publisher.publish(stage)
        val location = AppRestoreStore(restoreRoot)
        val source = ThreadChatStore(location.threads(app.filesDir))
        assertTrue(source.write(HistoryChanges().full(before)))
        assertTrue(location.history(app.filesDir).delete())
        for ((user, reply) in messages.chunked(2)) runBlocking {
            val dispatch = ChatDispatch(source, chat.id, reply) { true }
            dispatch.inputs = listOf(user)
            dispatch.beforeWrite(local = true)
            dispatch.finish(Outcome.COMPLETED)
        }
        val after = before.copy(history = listOf(chat.copy(messages = messages.drop(2))))
        assertTrue(source.write(HistoryChanges().full(after)))
        fun events(repository: ThreadChatStore) = repository.database(chat.id).use { db ->
            db.query("SELECT eid,kind,data FROM evt ORDER BY seq").use { rows ->
                buildList { while (rows.moveToNext()) add(Triple(rows.getString(0), rows.getString(1), rows.getString(2))) }
            }
        }
        val recorded = events(source)
        assertEquals(2, recorded.count { it.second == "REQUEST" })
        assertEquals(2, recorded.count { it.second == "ENTITY_END" })
        assertTrue(recorded.any { it.first == "delete:" + gone.sourceId && it.second == "VERSION_DELETED" })
        val previous = requireNotNull(location.previousBackup)
        val priorPreview = previous.inputStream().use { ChatArchive.inspect(work(), it, application = true) }
        assertEquals(gone.text, priorPreview.workspace.history.single().messages.first().text)

        val vm = attach(app, null, ResponsesTransport { error("Backup opened a transport") })
        try {
            assertFalse(vm.canReplaceFromAppBackup)
            assertNull(vm.previousAppBackup())
            screen.onNodeWithText(app.getString(R.string.app_backup_sqlite_scope)).assertExists()
            screen.onNodeWithText(app.getString(R.string.app_backup_previous)).assertDoesNotExist()
            val snapshot = screen.runOnIdle { vm.backupSnapshot() }
            val exported = runBlocking { vm.backups.export(work(), snapshot, vm.appBackupSettings()) }
            val projection = runBlocking { exported.inputStream().use { vm.backups.inspect(work(), it, true) } }
            assertFalse(encodeWorkspace(projection.workspace).toString().contains(gone.text))
            // This was the restore algorithm: chat equality succeeds even after every timeline fact is lost.
            val rebuilt = ThreadChatStore(File(work(), "threads"))
            assertTrue(rebuilt.write(HistoryChanges().full(projection.workspace)))
            assertEquals(projection.workspace, rebuilt.load())
            assertTrue(events(rebuilt).isEmpty())

            for (archive in listOf(projection, priorPreview)) {
                assertThrows(IllegalStateException::class.java) { runBlocking { vm.replaceFromAppBackup(archive) } }
            }
            assertFalse(vm.appRestores.pendingRestart())
        } finally { screen.runOnIdle { owner.viewModelStore.clear() } }

        val restarted = AppRestoreStore(restoreRoot)
        assertEquals(location.generation, restarted.generation)
        val reopened = ThreadChatStore(restarted.threads(app.filesDir), "synthetic-new-process")
        assertEquals(after, reopened.load())
        assertEquals(recorded, events(reopened))
        assertArrayEquals(originalBytes, requireNotNull(restarted.previousBackup).readBytes())
        assertArrayEquals(originalBytes, original.readBytes())
    }
}
