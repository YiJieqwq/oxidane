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
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import io.hydrion.hub.R
import io.hydrion.hub.timeline.PlainChatFixture
import io.hydrion.hub.timeline.digest
import io.hydrion.hub.timeline.EventHead
import io.hydrion.hub.timeline.FactKind
import io.hydrion.hub.timeline.head
import io.hydrion.hub.timeline.query
import io.hydrion.hub.timeline.string
import io.hydrion.hub.provider.ChatProtocol
import io.hydrion.hub.provider.ModelProfile
import io.hydrion.hub.ui.composer.QuestionPeer
import io.hydrion.hub.provider.Provider
import io.hydrion.hub.provider.ProviderModel
import io.hydrion.hub.ui.openConversationTimeline
import io.hydrion.hub.ui.settings.BackupSettings
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipFile
import org.robolectric.shadows.ShadowContentResolver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.util.ReflectionHelpers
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

    private data class RecordedImport(
        val archive: ByteArray, val chat: Conversation, val facts: List<Pair<EventHead, String>>,
        val asset: ByteArray, val attachment: Attachment,
    )

    private fun importFacts(store: ThreadChatStore, id: String) = store.database(id).use { db ->
        db.query("SELECT * FROM evt ORDER BY seq").use { rows ->
            buildList { while (rows.moveToNext()) add(rows.head() to requireNotNull(rows.string("data"))) }
        }
    }

    private fun enableImportFixtureTool(vm: HubViewModel) = screen.runOnIdle {
        val model = ProviderModel("fixture-model", "Fixture", profile = ModelProfile(abilities = setOf("tools"), budget = 3))
        vm.providers.save(Provider("fixture", Mode.Chat, "Fixture", ChatProtocol.ResponsesHttp.label,
            "https://questions-a.invalid/v1", listOf(model)), "synthetic", model.id)
        vm.setManualPanelTool(vm.state.value.current.assistantId, ManualPanelTool.AskUser, true)
    }

    private fun recordImportFixture(): RecordedImport {
        fun until(ready: () -> Boolean) = screen.waitUntil(20_000) {
            shadowOf(Looper.getMainLooper()).idle()
            ready()
        }
        val source = isolatedApp()
        val peer = QuestionPeer()
        val author = attach(source, null, peer.transport)
        val incoming = author.state.value.current.id
        enableImportFixtureTool(author)
        screen.onNodeWithContentDescription("消息输入框").performClick().performTextReplacement("Import fixture")
        screen.onNodeWithContentDescription("发送消息").performClick()
        until { author.questions.pending.value.isNotEmpty() }
        screen.onNode(hasText("Blue") and hasClickAction() and hasAnyAncestor(hasTestTag("ask-form"))).performClick()
        screen.onNodeWithTag("ask-submit").performScrollTo().performClick()
        until { author.state.value.current.messages.lastOrNull()?.text == "Finished Import fixture" && !author.state.value.isGenerating }
        assertEquals(2, peer.sent.size)
        val incomingBytes = "Only in the imported draft".encodeToByteArray()
        val input = File(source.filesDir, "restored-attachments/thread-fixture.asset")
        check(input.parentFile!!.isDirectory || input.parentFile!!.mkdirs())
        input.writeBytes(incomingBytes)
        val draftFile = Attachment("portable-input", "sample.txt",
            "content://${source.packageName}.images/restored/${input.name}", mimeType = "text/plain")
        screen.runOnIdle { author.setDraft("Packed draft"); author.addAttachment(draftFile) }
        val from = ThreadChatStore(requireNotNull(author.threadStore).root)
        until { from.load().drafts[incoming]?.attachments == listOf(draftFile) &&
            importFacts(from, incoming).any { it.first.kind == FactKind.ENTITY_END && it.first.parent == it.first.generation } }
        val sourceChat = runBlocking { requireNotNull(from.readChat(incoming)) }
        assertEquals(ToolCallState.Completed, sourceChat.messages.last().toolCalls.single().state)
        val sourceFacts = importFacts(from, incoming)
        assertEquals(2, sourceFacts.count { it.first.kind == FactKind.REQUEST })
        val writes = sourceFacts.filter { it.first.kind == FactKind.REQUEST_WRITTEN }
        assertEquals(listOf(emptySet<Int>(), setOf(0)), writes.map { (head, data) -> JSONObject(data).writtenToolSlots(head.kind) })
        val ends = sourceFacts.map { it.first }.filter { it.kind == FactKind.ENTITY_END }
        assertEquals(writes.map { it.first.parent } + writes.first().first.generation, ends.map { it.parent })
        val archive = File.createTempFile("history-", ".zip", source.cacheDir)
        runBlocking { ThreadTransfer(source, from).export(incoming, archive) }
        val bytes = archive.readBytes()
        screen.runOnIdle { owner.viewModelStore.clear() }
        return RecordedImport(bytes, sourceChat, sourceFacts, incomingBytes, draftFile)
    }

    @Test fun settingsImportRollsBackAttachmentsAndNeverReplaysRecordedToolsOnReopen() {
        val recorded = recordImportFixture()
        val incoming = recorded.chat.id
        val app = screen.activity.application
        requireNotNull(app.contentResolver.acquireContentProviderClient(app.packageName + ".images")).close()
        val media = File(app.filesDir, "restored-attachments").apply { mkdirs() }
        val keptBytes = "Existing attachment".encodeToByteArray()
        val keptFile = File.createTempFile("thread-", ".asset", media).apply { writeBytes(keptBytes) }
        val keptUri = Uri.parse("content://${app.packageName}.images/restored/${keptFile.name}")
        val kept = Attachment("kept-id", "original.txt", keptUri.toString(), mimeType = "text/plain")
        val original = Conversation(title = "Original", messages = listOf(Message(role = Role.User, text = "Keep me", attachments = listOf(kept))))
        val originalDraft = Draft("Keep draft", listOf(kept))
        val root = AppRestoreStore.current(app).threads(app.filesDir)
        val installed = ThreadChatStore(root)
        check(installed.write(HistoryChanges().full(SavedWorkspace(history = listOf(original), drafts = mapOf(original.id to originalDraft)))))
        fun names() = requireNotNull(media.list()).toSet()
        val before = names()
        fun read(uri: Uri) = app.contentResolver.openInputStream(uri)!!.use { it.readBytes() }
        val connections = AtomicInteger()
        val questions = AtomicInteger()
        val offline = ResponsesTransport { connections.incrementAndGet(); error("Import or reopen attempted a request") }
        fun open(): HubViewModel {
            val vm = attach(app, null, offline)
            vm.viewModelScope.launch(Dispatchers.Unconfined) {
                vm.questions.pending.collect { if (it.isNotEmpty()) questions.incrementAndGet() }
            }
            return vm
        }
        fun reopen(): HubViewModel {
            screen.runOnIdle { owner.viewModelStore.clear() }
            return open()
        }
        fun assertKept(vm: HubViewModel) {
            val saved = ThreadChatStore(requireNotNull(vm.threadStore).root).load()
            assertEquals(original, saved.history.single { it.id == original.id })
            assertEquals(originalDraft, saved.drafts[original.id])
            assertArrayEquals(keptBytes, read(keptUri))
        }

        var vm = open()
        enableImportFixtureTool(vm)
        screen.runOnIdle { settings = true }
        assertKept(vm)
        val interrupted = requireNotNull(vm.threadStore)
        val attemptedAsset = AtomicReference<File>()
        val attempts = AtomicInteger()
        val failBeforeCommit: () -> Unit = {
            // publishImported has copied the rows, registered the file owner, and updated the catalog
            // in its still-open transaction. The attachment has a new private name by this point.
            attemptedAsset.set(File(media, (names() - before).single()))
            check(attemptedAsset.get().readBytes().contentEquals(recorded.asset))
            attempts.incrementAndGet()
            throw IOException("Synthetic pre-commit failure")
        }
        // Settings owns this store. Arm its existing constructor fault hook only on this test instance.
        ReflectionHelpers.setField(interrupted, "beforeThreadImportCommit", failBeforeCommit)
        importDocument(recorded.archive)
        waitFor(R.string.thread_import_failed)
        assertEquals(1, attempts.get())
        assertEquals(listOf(original.id), vm.state.value.history.map { it.id })
        screen.onNodeWithText("OK").performClick()
        vm = reopen()
        val afterFailure = requireNotNull(vm.threadStore)
        assertNotSame(interrupted, afterFailure)
        assertKept(vm)
        assertEquals(listOf(original.id), runBlocking { afterFailure.threadIds() })
        assertNull(runBlocking { afterFailure.readChat(incoming) })
        assertNull(runBlocking { afterFailure.openRecordedThread(incoming) })
        assertEquals(before, names())
        val failedFile = attemptedAsset.get()
        assertFalse(failedFile.exists())
        assertThrows(java.io.FileNotFoundException::class.java) {
            read(keptUri.buildUpon().path("/restored/" + failedFile.name).build())
        }
        afterFailure.database(original.id).use { db ->
            assertFalse(db.query("SELECT 1 FROM hub.s_saved_part WHERE thread_id=? LIMIT 1", incoming).use { it.moveToFirst() })
        }
        assertEquals(0, connections.get())
        assertEquals(0, questions.get())

        importDocument(recorded.archive)
        waitFor(R.string.thread_import_done)
        screen.onNodeWithText("OK").performClick()
        repeat(2) {
            vm = reopen()
            val disk = requireNotNull(vm.threadStore)
            assertKept(vm)
            assertEquals(listOf(original.id, incoming).sorted(), runBlocking { disk.threadIds() }.sorted())
            screen.runOnIdle { settings = false; vm.openConversation(incoming) }
            val shown = vm.state.value
            val reply = recorded.chat.messages.last()
            screen.onNodeWithTag("message-timeline").performScrollToKey(reply.id)
            screen.onNode(hasText(reply.text) and hasAnyAncestor(hasTestTag("message-turn-${reply.id}")),
                useUnmergedTree = true).assertIsDisplayed()
            // The portable archive omits the provider-specific request budget.
            assertEquals(recorded.chat.messages.map { it.copy(parameters = it.parameters - "request_budget") }, shown.current.messages)
            assertEquals(recorded.facts, importFacts(disk, incoming))
            val restored = shown.draft.attachments.single()
            assertEquals(Draft("Packed draft", listOf(recorded.attachment.copy(uri = restored.uri))), shown.draft)
            val local = Uri.parse(restored.uri)
            assertEquals(before + requireNotNull(local.lastPathSegment), names())
            assertArrayEquals(recorded.asset, read(local))
            assertEquals(0, connections.get())
            assertEquals(0, questions.get())
        }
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
