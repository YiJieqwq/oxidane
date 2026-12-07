package io.hydrion.hub.model

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.PackageManager
import android.database.MatrixCursor
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Looper
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.lifecycle.viewmodel.compose.viewModel
import io.hydrion.hub.R
import io.hydrion.hub.timeline.PlainChatFixture
import io.hydrion.hub.timeline.digest
import io.hydrion.hub.provider.Provider
import io.hydrion.hub.provider.ProviderModel
import io.hydrion.hub.ui.openConversationTimeline
import io.hydrion.hub.ui.settings.BackupSettings
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.util.zip.ZipFile
import org.robolectric.shadows.ShadowContentResolver
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@Config(sdk = [35], qualifiers = "en-rUS-w393dp-h851dp-night-mdpi")
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class ThreadDocumentFlowTest : PlainChatFixture() {
    private var settings by mutableStateOf(false)
    private val uri = Uri.parse("content://document-fixture/single.zip")
    @Composable override fun AppContent() {
        if (settings) BackupSettings(viewModel(), {}) else super.AppContent()
    }

    @After fun close() = screen.runOnIdle { owner.viewModelStore.clear() }

    private fun waitFor(label: Int) {
        val text = screen.activity.getString(label)
        screen.waitUntil(20_000) {
            shadowOf(Looper.getMainLooper()).idle()
            screen.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun nextIntent(): Intent {
        val host = shadowOf(screen.activity)
        var result: Intent? = null
        screen.waitUntil(20_000) {
            shadowOf(Looper.getMainLooper()).idle()
            result = host.nextStartedActivityForResult?.intent
            result != null
        }
        return requireNotNull(result)
    }

    private fun importDocument(bytes: ByteArray) {
        screen.onNodeWithText("Import thread").performScrollTo().performClick()
        val host = shadowOf(screen.activity)
        val intent = requireNotNull(host.nextStartedActivityForResult).intent
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, intent.action)
        screen.runOnIdle {
            shadowOf(screen.activity.contentResolver).registerInputStream(uri, bytes.inputStream())
            host.receiveResult(intent, Activity.RESULT_OK, Intent().setData(uri))
        }
    }

    @Test fun timelineDiskAndSettingsTransferOneThreadWhilePreservingTheCurrentDraft() {
        val source = isolatedApp()
        val selected = Conversation(title = "Local simulation", messages = listOf(Message(role = Role.User, text = "Hello")))
        val unrelated = Conversation(title = "Other history", messages = listOf(Message(role = Role.User, text = "Other")))
        val history = ThreadChatStore(AppRestoreStore.current(source).threads(source.filesDir))
        assertTrue(history.write(HistoryChanges().full(SavedWorkspace(history = listOf(selected, unrelated)))))
        val vm = attach(source, null, ResponsesTransport { error("Navigation must be offline") })
        screen.runOnIdle { vm.openConversation(selected.id); vm.setDraft("Saved draft") }
        screen.openConversationTimeline()
        fun exportTo(output: OutputStream) {
            screen.onNodeWithContentDescription("Thread data management").performClick()
            screen.onNodeWithText("Export current thread").performClick()
            val host = shadowOf(screen.activity)
            val create = nextIntent()
            assertEquals(Intent.ACTION_CREATE_DOCUMENT, create.action)
            screen.runOnIdle {
                shadowOf(screen.activity.contentResolver).registerOutputStream(uri, output)
                host.receiveResult(create, Activity.RESULT_OK, Intent().setData(uri))
            }
        }
        // A document provider can stop accepting bytes after creation; this prefix is not a backup.
        val partial = ByteArrayOutputStream()
        exportTo(object : OutputStream() {
            override fun write(value: Int) {
                if (partial.size() >= 16) throw IOException("Synthetic provider interrupted")
                partial.write(value)
            }
        })
        waitFor(R.string.thread_export_failed)
        assertEquals(16, partial.size())
        screen.onNodeWithText("OK").performClick()
        val output = ByteArrayOutputStream()
        exportTo(output)
        waitFor(R.string.thread_export_done)
        assertTrue(output.size() > 0)

        val target = isolatedApp()
        screen.runOnIdle { owner.viewModelStore.clear() }
        val targetVm = attach(target, null, ResponsesTransport { error("Import must be offline") })
        val parked = screen.runOnIdle {
            targetVm.setDraft("Keep typing")
            settings = true
            targetVm.state.value.current.id
        }
        importDocument(partial.toByteArray())
        waitFor(R.string.thread_import_failed)
        assertTrue(targetVm.state.value.history.isEmpty())
        screen.onNodeWithText("OK").performClick()
        importDocument(output.toByteArray())
        waitFor(R.string.thread_import_done)
        screen.runOnIdle {
            assertEquals(parked, targetVm.state.value.current.id)
            assertEquals("Keep typing", targetVm.state.value.draft.text)
            assertEquals(listOf(selected.id), targetVm.state.value.history.map { it.id })
            assertEquals("Saved draft", targetVm.backupSnapshot().drafts[selected.id]?.text)
        }
        screen.onNodeWithText("OK").performClick()
        importDocument(output.toByteArray())
        waitFor(R.string.thread_import_conflict)
        assertEquals(listOf(selected.id), targetVm.state.value.history.map { it.id })
    }

    @Test fun pickedFileSurvivesRevokedGrantColdOpenAndPortableExport() {
        val base = screen.activity.application
        // Initialize this simulated installation's manifest provider before it creates a URI for a picked file.
        requireNotNull(base.contentResolver.acquireContentProviderClient(base.packageName + ".images")).close()
        val selected = Uri.parse("content://pick-fixture/openable/one")
        var granted = true
        var opens = 0
        val app = object : Application() {
            init { attachBaseContext(base) }
            override fun checkUriPermission(uri: Uri, pid: Int, uid: Int, modeFlags: Int): Int =
                if (uri == selected && granted && modeFlags == Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED
        }
        val bytes = ByteArray(69) { (it % 26 + 65).toByte() }
        val original = File.createTempFile("source-", ".txt", base.cacheDir).apply { writeBytes(bytes) }
        val provider = object : ContentProvider() {
            override fun onCreate() = true
            override fun getType(uri: Uri) = "text/plain"
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                selectionArgs: Array<out String>?, sortOrder: String?) =
                MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)).apply {
                    addRow(arrayOf<Any>("beacon-66.txt", bytes.size))
                }
            override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
                check(uri == selected && granted && mode == "r")
                opens++
                return ParcelFileDescriptor.open(original, ParcelFileDescriptor.MODE_READ_ONLY)
            }
            override fun insert(uri: Uri, values: ContentValues?): Uri? = error("read-only fixture")
            override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = error("read-only fixture")
            override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = error("read-only fixture")
        }
        provider.attachInfo(base, android.content.pm.ProviderInfo().apply { authority = selected.authority })
        ShadowContentResolver.registerProviderInternal(selected.authority!!, provider)
        val offline = ResponsesTransport { error("The local chat must remain offline") }
        val vm = attach(app, null, offline)
        screen.runOnIdle {
            val model = ProviderModel("local-chat", "Local fixture")
            vm.providers.save(Provider("demo-chat", Mode.Chat, "Fixture", "local",
                "https://fixture.invalid", listOf(model)), "", model.id)
        }
        screen.onNodeWithContentDescription("消息输入框").performClick().performTextReplacement("Picked document")
        screen.onNodeWithTag("chat-composer-attach").performClick()
        screen.onNodeWithText("Upload file").performClick()
        val select = nextIntent()
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, select.action)
        screen.runOnIdle {
            shadowOf(screen.activity).receiveResult(select, Activity.RESULT_OK,
                Intent().setData(selected).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        }
        screen.waitUntil(15_000) {
            shadowOf(Looper.getMainLooper()).idle()
            vm.state.value.draft.attachments.singleOrNull()?.name == "beacon-66.txt"
        }
        screen.onNodeWithContentDescription("发送消息").performClick()
        screen.waitUntil(20_000) {
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(150))
            vm.threadStore!!.load().history.singleOrNull()?.messages?.lastOrNull()?.status == Generation.Completed
        }
        val store = requireNotNull(vm.threadStore)
        val before = store.load()
        val chat = before.history.single()
        val attachment = chat.messages.first().attachments.single()
        assertEquals("text/plain", attachment.mimeType)
        granted = false
        screen.runOnIdle { owner.viewModelStore.clear() }
        val fresh = attach(app, null, offline)
        screen.runOnIdle { fresh.openConversation(chat.id) }
        screen.openConversationTimeline()
        screen.onNodeWithContentDescription("Thread data management").performClick()
        screen.onNodeWithText("Export current thread").performClick()
        val create = nextIntent()
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, create.action)
        val copied = ByteArrayOutputStream()
        screen.runOnIdle {
            shadowOf(screen.activity.contentResolver).registerOutputStream(uri, copied)
            shadowOf(screen.activity).receiveResult(create, Activity.RESULT_OK, Intent().setData(uri))
        }
        screen.waitUntil(20_000) {
            shadowOf(Looper.getMainLooper()).idle()
            listOf(R.string.thread_export_done, R.string.thread_transfer_missing_asset, R.string.thread_transfer_asset_source,
                R.string.thread_transfer_asset_permission, R.string.thread_export_failed).any { label ->
                screen.onAllNodesWithText(base.getString(label)).fetchSemanticsNodes().isNotEmpty()
            }
        }
        assertTrue("A thread with a selected file must export after the external read grant expires",
            screen.onAllNodesWithText(base.getString(R.string.thread_export_done)).fetchSemanticsNodes().isNotEmpty())
        val zip = File.createTempFile("thread-roundtrip-", ".zip", base.cacheDir).apply { writeBytes(copied.toByteArray()) }
        ZipFile(zip).use { z ->
            assertEquals(listOf("assets/" + digest(bytes)), z.entries().asSequence().map { it.name }.filter { it.startsWith("assets/") }.toList())
            assertArrayEquals(bytes, z.getInputStream(z.getEntry("assets/" + digest(bytes))).use { it.readBytes() })
        }
        val destination = ThreadChatStore(Files.createTempDirectory(base.cacheDir.toPath(), "fresh-").toFile())
        runBlocking { ThreadTransfer(app, destination).importThread(zip) }
        val restored = destination.load().history.single()
        assertEquals(chat.id, restored.id)
        val restoredFile = restored.messages.first().attachments.single()
        assertEquals(attachment.name, restoredFile.name)
        assertEquals(attachment.mimeType, restoredFile.mimeType)
        assertArrayEquals(bytes, app.contentResolver.openInputStream(Uri.parse(restoredFile.uri))!!.use { it.readBytes() })
        assertEquals(before, fresh.threadStore!!.load())
        assertArrayEquals(bytes, original.readBytes())
        assertEquals(1, opens)
    }

    @Test fun pickerRejectsUngrantableAndWorkspaceReferencesWithoutReadingThem() {
        val base = screen.activity.application
        val requested = mutableListOf<Uri>()
        val app = object : Application() {
            init { attachBaseContext(base) }
            override fun checkUriPermission(uri: Uri, pid: Int, uid: Int, modeFlags: Int): Int {
                requested += uri
                return PackageManager.PERMISSION_DENIED
            }
        }
        val vm = attach(app, null, ResponsesTransport { error("Offline fixture") })
        screen.runOnIdle { vm.setDraft("Retain draft") }
        val denied = Uri.parse("content://pick-fixture/ungranted")
        val directory = File(app.filesDir, "restored-attachments")
        val before = directory.list().orEmpty().toSet()
        screen.onNodeWithTag("chat-composer-attach").performClick()
        screen.onNodeWithText("Upload file").performClick()
        val select = nextIntent()
        val items = android.content.ClipData.newRawUri("synthetic", denied).apply {
            addItem(android.content.ClipData.Item(Uri.parse("content://pick-fixture/tree/root")))
            addItem(android.content.ClipData.Item(Uri.parse("content://pick-fixture/document/root/children")))
            addItem(android.content.ClipData.Item(Uri.parse("file:///workspace/project/note.txt")))
        }
        screen.runOnIdle {
            shadowOf(screen.activity).receiveResult(select, Activity.RESULT_OK, Intent().apply { clipData = items })
        }
        waitFor(R.string.chat_pick_unreadable)
        assertEquals(listOf(denied), requested)
        assertEquals(before, directory.list().orEmpty().toSet())
        assertEquals(Draft("Retain draft"), vm.state.value.draft)
    }

    @Test fun missingHistoricalAttachmentStopsBeforeCreatingAnExternalDocument() {
        val app = isolatedApp()
        val stale = "content://missing-fixture/individual"
        val chat = Conversation(messages = listOf(Message(role = Role.User, text = "Saved",
            attachments = listOf(Attachment(stale, "saved.txt", stale)))))
        val expected = SavedWorkspace(history = listOf(chat))
        val store = ThreadChatStore(AppRestoreStore.current(app).threads(app.filesDir))
        assertTrue(store.write(HistoryChanges().full(expected)))
        val vm = attach(app, null, ResponsesTransport { error("Offline fixture") })
        screen.runOnIdle { vm.openConversation(chat.id) }
        screen.openConversationTimeline()
        screen.onNodeWithContentDescription("Thread data management").performClick()
        screen.onNodeWithText("Export current thread").performClick()
        waitFor(R.string.thread_transfer_asset_source)
        assertNull(shadowOf(screen.activity).nextStartedActivityForResult)
        assertEquals(expected.history, store.load().history)
    }

    @Test fun settingsRejectsAnUnknownAssistantBeforePublishingTheThread() {
        val source = isolatedApp()
        val assistant = LocalAssistant(newId(), "Only in source")
        val chat = Conversation(assistantId = assistant.id, title = "Private history",
            messages = listOf(Message(role = Role.User, text = "Fixture")))
        val store = ThreadChatStore(AppRestoreStore.current(source).threads(source.filesDir))
        assertTrue(store.write(HistoryChanges().full(SavedWorkspace(history = listOf(chat),
            assistants = listOf(assistant), selectedAssistant = assistant.id))))
        val directory = Files.createTempDirectory(source.cacheDir.toPath(), "test-export").toFile()
        val bytes = try {
            val file = File(directory, "complete.zip")
            runBlocking { ThreadTransfer(source, store).export(chat.id, file) }
            file.readBytes()
        } finally { directory.deleteRecursively() }
        val target = isolatedApp()
        settings = true
        val vm = attach(target, null, ResponsesTransport { error("Unexpected IO") })
        importDocument(bytes)
        waitFor(R.string.thread_import_missing_agent)
        assertTrue(vm.state.value.history.isEmpty())
        assertTrue(requireNotNull(vm.threadStore).load().history.isEmpty())
    }
}
