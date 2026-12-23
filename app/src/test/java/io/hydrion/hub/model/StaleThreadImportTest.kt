package io.hydrion.hub.model

import android.app.Activity
import android.app.Application
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.os.Looper
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import io.hydrion.hub.R
import io.hydrion.hub.provider.ChatProtocol
import io.hydrion.hub.provider.Provider
import io.hydrion.hub.provider.ProviderModel
import io.hydrion.hub.stickers.Sticker
import io.hydrion.hub.stickers.StickerNotes
import io.hydrion.hub.stickers.StickerStore
import io.hydrion.hub.timeline.PlainChatFixture
import io.hydrion.hub.timeline.digest
import io.hydrion.hub.timeline.query
import io.hydrion.hub.ui.settings.BackupSettings
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipFile
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.SQLiteMode

@Config(sdk = [35], qualifiers = "en-rUS-w393dp-h851dp-night-mdpi")
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class StaleThreadImportTest : PlainChatFixture() {
    private val peer = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }
    private val calls = AtomicInteger()
    private val offline: ChatStream = { _, _, _ -> calls.incrementAndGet(); error("Transfer must stay offline") }
    private var settings by mutableStateOf(false)

    @Composable override fun AppContent() {
        if (settings) BackupSettings(viewModel(), {}) else super.AppContent()
    }

    @After fun close() = screen.runOnIdle { peer.viewModelStore.clear(); owner.viewModelStore.clear() }

    private val oldBytes = "Original thread attachment".encodeToByteArray()
    private val newBytes = "Imported thread attachment".encodeToByteArray()
    private val s = Conversation(id = "untouched-S", title = "S", messages = listOf(Message(role = Role.User, text = "Independent thread")))
    private val t = "stale-T"

    private fun seed(app: Application, withAttachment: Boolean = true): File {
        val root = Files.createTempDirectory(app.cacheDir.toPath(), "fixture-").toFile()
        val source = object : ContextWrapper(app) { override fun getFilesDir() = root }
        val attachment = Attachment("fixed-file", "Photo.jpg",
            "content://" + app.packageName + ".images/camera/Photo-fixture.jpg", mimeType = "image/jpeg")
        val thread = Conversation(id = t, title = "T", messages = listOf(Message(id = "same-user-slot",
            role = Role.User, text = "Identical text", attachments = if (withAttachment) listOf(attachment) else emptyList())))
        fun cameraBytes(dir: File, bytes: ByteArray) {
            val camera = File(dir, "camera-attachments")
            check(camera.isDirectory || camera.mkdirs())
            File(camera, "Photo-fixture.jpg").writeBytes(bytes)
        }
        if (withAttachment) {
            cameraBytes(app.filesDir, oldBytes)
            cameraBytes(root, newBytes)
        }
        val installed = ThreadChatStore(AppRestoreStore.current(app).threads(app.filesDir))
        check(installed.write(HistoryChanges().full(SavedWorkspace(history = listOf(thread, s),
            drafts = mapOf(t to Draft("Old draft"))))))
        val separate = ThreadChatStore(File(root, "source-store"))
        check(separate.write(HistoryChanges().full(SavedWorkspace(history = listOf(thread),
            drafts = mapOf(t to Draft("Imported draft"))))))
        val file = File(root, "new-thread.zip")
        runBlocking { ThreadTransfer(source, separate).export(t, file) }
        return file
    }

    private fun openedBytes(app: Application, chat: Conversation) = app.contentResolver
        .openInputStream(Uri.parse(requireNotNull(chat.messages.single().attachments.single().uri)))!!.use { it.readBytes() }

    @OptIn(ExperimentalTestApi::class)
    private fun until(label: String, condition: () -> Boolean) = screen.waitUntil(label, 20_000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }

    // Pump the UI looper while the normal ViewModel method suspends on its storage transaction.
    private fun <T> perform(vm: HubViewModel, label: String, operation: suspend () -> T): T {
        val task = screen.runOnIdle { vm.viewModelScope.async { operation() } }
        until(label) { task.isCompleted }
        return runBlocking { task.await() }
    }

    private fun importFromSettings(file: File) {
        val host = shadowOf(screen.activity)
        screen.runOnIdle { settings = true }
        screen.onNodeWithText("Import thread").performScrollTo().performClick()
        val pick = requireNotNull(host.nextStartedActivityForResult).intent
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, pick.action)
        val uri = Uri.parse("content://synthetic-document/replacement.zip")
        screen.runOnIdle {
            shadowOf(screen.activity.contentResolver).registerInputStream(uri, file.readBytes().inputStream())
            host.receiveResult(pick, Activity.RESULT_OK, Intent().setData(uri))
        }
        val done = screen.activity.getString(R.string.thread_import_done)
        val conflict = screen.activity.getString(R.string.thread_import_conflict)
        val failed = screen.activity.getString(R.string.thread_import_failed)
        until("Completion of Settings thread import") {
            listOf(done, conflict, failed).any { screen.onAllNodesWithText(it).fetchSemanticsNodes().isNotEmpty() }
        }
        screen.onNodeWithText(done).assertExists()
        screen.onNodeWithText("OK").performClick()
        screen.runOnIdle { settings = false }
    }

    private fun verifyExport(file: File, id: String, bytes: ByteArray?) = ZipFile(file).use { zip ->
        val manifest = JSONObject(zip.getInputStream(zip.getEntry("manifest.json")).bufferedReader().use { it.readText() })
        assertEquals(id, manifest.getString("thread"))
        val assets = zip.entries().asSequence().map { it.name }.filter { it.startsWith("assets/") }.toList()
        if (bytes == null) assertTrue(assets.isEmpty()) else {
            assertEquals(listOf("assets/" + digest(bytes)), assets)
            assertArrayEquals(bytes, zip.getInputStream(zip.getEntry(assets.single())).use { it.readBytes() })
        }
    }

    private fun replacementSticker() = io.hydrion.hub.stickers.Sticker(
        digest(oldBytes), digest(newBytes), "Animals", 1, "", io.hydrion.hub.stickers.StickerFormat.Png, 32, 32, 1,
    )

    // Isolate the two reported failure paths with real SQLite, the normal editor writer,
    // the Settings document picker and a freshly opened editor. No sticker service calls.
    private fun previewOf(vm: HubViewModel, id: String, item: Sticker = replacementSticker()):
        Pair<String, io.hydrion.hub.stickers.LocalAtlas> {
        val shelf = vm.chatStickers
        shelf.add(id, item)
        val batch = shelf.list(id)
        val bitmap = android.graphics.Bitmap.createBitmap(1024, 1024, android.graphics.Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(0xff304050.toInt())
        val page = try {
            io.hydrion.hub.stickers.LocalAtlas.encode(bitmap,
                io.hydrion.hub.stickers.atlasLabels(batch, mapOf(item.key to item)))
        } finally { bitmap.recycle() }
        val pageId = shelf.append(id, batch, page)
        check(shelf.page(id, pageId).artwork.contentEquals(page.artwork))
        return pageId to page
    }

    private fun assertPreview(vm: HubViewModel, id: String, saved: Pair<String, io.hydrion.hub.stickers.LocalAtlas>) {
        val (pageId, page) = saved
        assertEquals(pageId, vm.chatStickers.list(id).singleOrNull()?.sheet)
        val read = vm.chatStickers.page(id, pageId)
        assertArrayEquals(page.artwork, read.artwork)
        assertEquals(page.nameTable(), read.nameTable())
    }

    private fun deleteAndDrain(vm: HubViewModel, rejected: Boolean = false, bulk: Boolean = true) {
        val mutex = historyWriter(vm)
        val job = requireNotNull(vm.viewModelScope.coroutineContext[kotlinx.coroutines.Job])
        lockHistoryWriter(mutex)
        val cleanup = try {
            screen.runOnIdle {
                val before = job.children.toSet()
                if (bulk) vm.deleteConversations(setOf(t)) else vm.deleteConversation(t)
                assertTrue(vm.state.value.history.none { it.id == t })
                (job.children.toSet() - before)
            }
        } finally { mutex.unlock() }
        if (rejected) {
            val failed = screen.activity.getString(R.string.chat_timeline_save_failed)
            until("Main store rejected stale deletion") { vm.notice.value == failed }
        } else {
            until("Main store committed deletion") { vm.threadStore!!.snapshot(t)?.use { false } ?: true }
        }
        until("Queued cleanup finished") { cleanup.all { it.isCompleted } && !mutex.isLocked }
    }

    @Test fun stickerReviewRejectedDeletionKeepsTheOriginalAtlas() {
        val app = isolatedApp()
        val archive = seed(app, withAttachment = false)
        val a = attach(app, null, owner, offline)
        screen.runOnIdle { a.openConversation(s.id) }
        val original = previewOf(a, t)
        val instance = requireNotNull(a.threadStore!!.editorInstance(t))
        val b = attach(app, null, peer, offline)
        screen.runOnIdle { b.openConversation(t); b.setDraft("B newer draft") }
        perform(b, "Persist B's draft") { b.exportThread(t, File(archive.parentFile, "B.zip")) }
        assertPreview(b, t, original)
        deleteAndDrain(a, rejected = true)
        screen.runOnIdle { owner.viewModelStore.clear(); peer.viewModelStore.clear() }
        val cold = attach(app, null, owner, offline)
        screen.runOnIdle { cold.openConversation(t) }
        assertEquals(instance, cold.threadStore!!.editorInstance(t))
        assertEquals("B newer draft", cold.state.value.draft.text)
        assertEquals(0, calls.get())
        println("REJECTED sameInstance=true persistedDraft=true savedPages=" +
            cold.chatStickers.list(t).count { it.sheet != null })
        assertPreview(cold, t, original)
    }

    private fun localCatalog(app: Application) = File(app.noBackupFilesDir,
        AppRestoreStore.current(app).preference("chat-stickers-v1") + ".db")

    private fun rawPageCount(app: Application, pageId: String): Int =
        android.database.sqlite.SQLiteDatabase.openDatabase(localCatalog(app).path, null, 0).use { db ->
            db.query("SELECT count(*) FROM sheet WHERE id=?", pageId).use { it.moveToFirst(); it.getInt(0) }
        }

    private fun cleanupFault(app: Application, block: Boolean) {
        val file = localCatalog(app)
        check(file.isFile)
        android.database.sqlite.SQLiteDatabase.openDatabase(file.path, null, 0).use { db ->
            for (table in listOf("candidate", "sheet")) {
                if (block) db.execSQL("CREATE TRIGGER refuse_$table BEFORE DELETE ON $table " +
                    "BEGIN SELECT RAISE(ABORT, 'Injected sticker cleanup failure'); END")
                else db.execSQL("DROP TRIGGER refuse_$table")
            }
        }
    }

    private fun probeStickerReimport(inject: Boolean) {
        val app = isolatedApp()
        val archive = seed(app, withAttachment = false)
        val vm = attach(app, null, owner, offline)
        screen.runOnIdle { vm.openConversation(s.id) }
        val original = previewOf(vm, t)
        val kept = previewOf(vm, s.id)
        val instance = requireNotNull(vm.threadStore!!.editorInstance(t))
        if (inject) cleanupFault(app, true)
        try {
            val failure = app.getString(R.string.sticker_cleanup_failed)
            deleteAndDrain(vm, bulk = false)
            assertEquals(if (inject) 1 else 0, rawPageCount(app, original.first))
            if (inject) assertEquals(failure, vm.notice.value)
            screen.runOnIdle { vm.clearNotice() }
            importFromSettings(archive)
            assertEquals(if (inject) 1 else 0, rawPageCount(app, original.first))
            if (inject) assertEquals(failure, vm.notice.value)
        } finally {
            if (inject) cleanupFault(app, false)
        }
        screen.runOnIdle { owner.viewModelStore.clear() }
        val cold = attach(app, null, owner, offline)
        screen.runOnIdle { cold.openConversation(t) }
        val replacement = requireNotNull(cold.threadStore!!.editorInstance(t))
        assertNotEquals(instance, replacement)
        assertEquals("Imported draft", cold.state.value.draft.text)
        assertPreview(cold, s.id, kept)
        val old = runCatching { cold.chatStickers.page(t, original.first) }.getOrNull()
        val entries = cold.chatStickers.list(t)
        val sameImage = old != null && old.artwork.contentEquals(original.second.artwork)
        val sameNames = old != null && old.nameTable() == original.second.nameTable()
        println("REIMPORT fault=$inject newInstance=true originalEntries=${entries.size} " +
            "sameImage=$sameImage sameNames=$sameNames")
        assertEquals(0, calls.get())
        assertTrue("Foreign sticker page is accessible after Settings reimport", entries.isEmpty() && old == null)
        val updated = previewOf(cold, t)
        assertNotEquals(original.first, updated.first)
        assertPreview(cold, t, updated)
        assertPreview(cold, s.id, kept)
    }

    @Test fun stickerReviewFailedCleanupCannotLeakAnAtlasThroughSettings() = probeStickerReimport(true)

    @Test fun stickerReviewNormalCleanupCannotLeakAnAtlasThroughSettings() = probeStickerReimport(false)

    @Test fun stickerPreviewFollowsTheSameOpenEditorThroughEmptyAndRestoredDrafts() {
        val app = isolatedApp()
        val vm = attach(app, null, owner, offline)
        val store = requireNotNull(vm.threadStore)
        val id = vm.state.value.current.id
        assertNull(store.editorInstance(id))
        val page = previewOf(vm, id)
        screen.runOnIdle { vm.setDraft("first") }
        until("First durable draft") { store.editorInstance(id) != null }
        val first = store.editorInstance(id)
        assertPreview(vm, id, page)
        screen.runOnIdle { vm.setDraft("") }
        until("Empty editor no longer has a catalog row") { store.editorInstance(id) == null }
        assertPreview(vm, id, page)
        screen.runOnIdle { vm.setDraft("second") }
        until("Record this editor again") { store.editorInstance(id) != null }
        assertNotEquals(first, store.editorInstance(id))
        screen.runOnIdle { owner.viewModelStore.clear() }
        val reopened = attach(app, null, owner, offline)
        assertEquals(id, reopened.state.value.current.id)
        assertEquals("second", reopened.state.value.draft.text)
        assertPreview(reopened, id, page)
        assertEquals(0, calls.get())
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun newChatFromFreshDraftDoesNotReviveItsTextOrPreviewOnRestart() =
        closeFreshDraft(peerEdit = false)

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun newChatFromFreshDraftPreservesAPeersNewerTextAndPreview() =
        closeFreshDraft(peerEdit = true)

    private fun closeFreshDraft(peerEdit: Boolean) {
        val app = isolatedApp()
        val disk = ThreadChatStore(AppRestoreStore.current(app).threads(app.filesDir))
        val keptDraft = Draft("Keep this history draft")
        check(disk.write(HistoryChanges().full(SavedWorkspace(history = listOf(s), drafts = mapOf(s.id to keptDraft)))))
        val vm = attach(app, null, owner, offline)
        val store = requireNotNull(vm.threadStore)
        val id = vm.state.value.current.id
        screen.runOnIdle { vm.setDraft("Fresh unsent text") }
        until("First unsent draft committed") { store.lastEditorDrafts[id]?.text == "Fresh unsent text" }

        // The same favorite is present on two independently saved pages. Neither is inserted in the draft.
        val original = ByteArrayOutputStream().also { out ->
            val bitmap = android.graphics.Bitmap.createBitmap(12, 12, android.graphics.Bitmap.Config.ARGB_8888)
            try { check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)) }
            finally { bitmap.recycle() }
        }.toByteArray()
        val library = StickerStore(app)
        val item = library.importImage(original)
        val notes = StickerNotes(app)
        if (!notes.get(item.key).favorite) notes.toggleFavorite(item.key)
        val fresh = previewOf(vm, id, item)
        val kept = previewOf(vm, s.id, item)
        if (peerEdit) {
            val other = ThreadChatStore(store.root)
            val seen = other.load()
            val update = seen.copy(drafts = seen.drafts + (id to Draft("Newer text")))
            check(other.writeChat(HistoryChanges().full(update)) is ChatWriteResult.Committed)
        }

        val revision = store.revision.value
        val writer = historyWriter(vm)
        val scope = requireNotNull(vm.viewModelScope.coroutineContext[kotlinx.coroutines.Job])
        val previous = scope.children.toSet()
        lockHistoryWriter(writer)
        val cleanup = try {
            newChatFromHeader()
            assertNotEquals(id, vm.state.value.current.id)
            assertEquals(Draft(), vm.state.value.draft)
            scope.children.toSet() - previous
        } finally { writer.unlock() }
        until("New chat persisted and cleanup finished") {
            store.revision.value > revision && cleanup.all { it.isCompleted } && !writer.isLocked
        }
        screen.runOnIdle { owner.viewModelStore.clear() }
        val cold = attach(app, null, owner, offline)
        if (peerEdit) {
            assertEquals(id, cold.state.value.current.id)
            assertEquals("Newer text", cold.state.value.draft.text)
            assertPreview(cold, id, fresh)
        } else {
            assertNotEquals(id, cold.state.value.current.id)
            assertEquals(Draft(), cold.state.value.draft)
            assertNull(disk.load().unsent)
            assertEquals(0, rawPageCount(app, fresh.first))
        }
        assertPreview(cold, s.id, kept)
        assertEquals(keptDraft, disk.load().drafts[s.id])
        assertArrayEquals(original, library.original(item).readBytes())
        assertTrue(StickerNotes(app).get(item.key).favorite)
        assertEquals(0, calls.get())
    }

    @Test fun detachedStickerCleanupAfterOwnerClearsPreservesTheParkedPreview() =
        closeDetachedDraft(ownerClearsFirst = true)

    @Test fun detachedStickerCleanupBeforeOwnerClearsPreservesTheParkedPreview() =
        closeDetachedDraft(ownerClearsFirst = false)

    @Test fun detachedStickerCleanupOnlyRemovesTheClosingEditorsOwnPreview() =
        closeDetachedDraft(ownerClearsFirst = true, addPrivatePage = true)

    private fun closeDetachedDraft(ownerClearsFirst: Boolean, addPrivatePage: Boolean = false) {
        val app = isolatedApp()
        val disk = ThreadChatStore(AppRestoreStore.current(app).threads(app.filesDir))
        val assistant = LocalAssistant(newId(), "Other")
        val pending = Conversation(assistantId = assistant.id)
        val id = pending.id
        check(disk.write(HistoryChanges().full(SavedWorkspace(
            assistants = listOf(LocalAssistant.Default, assistant), otherUnsent = listOf(pending),
            drafts = mapOf(id to Draft("shared"))))))
        val a = attach(app, null, owner, offline)
        val b = attach(app, null, peer, offline)
        val first = requireNotNull(a.threadStore)
        val second = requireNotNull(b.threadStore)
        val initial = requireNotNull(first.editorInstance(id))
        val saved = previewOf(a, id)
        for (vm in listOf(a, b)) {
            val store = requireNotNull(vm.threadStore)
            val revision = store.revision.value
            screen.runOnIdle { vm.selectAssistant(assistant.id) }
            until("Open the parked draft") { store.revision.value > revision && !historyWriter(vm).isLocked }
            assertEquals(id, vm.state.value.current.id)
            assertEquals("shared", vm.state.value.draft.text)
            assertPreview(vm, id, saved)
        }
        screen.runOnIdle { a.setDraft("newer") }
        until("A committed its edit") { first.lastEditorDrafts[id]?.text == "newer" }
        screen.runOnIdle { b.setDraft("") }
        until("B lost its binding after the conflict") { second.editorInstance(id) == null }
        assertEquals(initial, first.editorInstance(id))
        assertEquals("newer", disk.load().drafts[id]?.text)

        fun clearOwner() {
            screen.runOnIdle { a.setDraft("") }
            until("A parked its preview without a catalog row") { first.editorInstance(id) == null }
            assertEquals(id, a.state.value.current.id)
            assertPreview(a, id, saved)
        }
        if (ownerClearsFirst) clearOwner()
        val privatePage = if (addPrivatePage) {
            assertTrue(b.chatStickers.list(id).isEmpty())
            previewOf(b, id).first.also {
                assertNotEquals(saved.first, it)
                assertEquals(1, rawPageCount(app, it))
                assertPreview(a, id, saved)
            }
        } else null
        assertEquals(1, rawPageCount(app, saved.first))
        val lock = historyWriter(b)
        val scope = requireNotNull(b.viewModelScope.coroutineContext[kotlinx.coroutines.Job])
        val revision: Long
        lockHistoryWriter(lock)
        val cleanup = try {
            val previous = scope.children.toSet()
            revision = second.revision.value
            newChatFromHeader()
            assertNotEquals(id, b.state.value.current.id)
            scope.children.toSet() - previous
        } finally { lock.unlock() }
        until("B finished New conversation and the cleanup request") {
            second.revision.value > revision && cleanup.all { it.isCompleted } && !lock.isLocked
        }
        val after = rawPageCount(app, saved.first)
        if (privatePage != null) {
            assertEquals(0, rawPageCount(app, privatePage))
            b.chatStickers.forgetThreads(setOf(id)) // A duplicate cleanup must not gain authority.
        }
        if (!ownerClearsFirst) clearOwner()
        screen.runOnIdle { a.setDraft("resumed") }
        until("A saved the draft again") { first.editorInstance(id) != null }
        assertNotEquals(initial, first.editorInstance(id))
        screen.runOnIdle { owner.viewModelStore.clear(); peer.viewModelStore.clear() }
        val cold = attach(app, null, owner, offline)
        screen.runOnIdle { cold.selectAssistant(assistant.id) }
        assertEquals(id, cold.state.value.current.id)
        assertEquals("resumed", cold.state.value.draft.text)
        assertEquals(0, calls.get())
        println("DETACHED ownerClearsFirst=$ownerClearsFirst privatePage=$addPrivatePage original=1 afterNew=$after " +
            "reopened=${rawPageCount(app, saved.first)} draftRestored=true calls=0")
        assertEquals(1, after)
        assertPreview(cold, id, saved)
    }

    @Test fun staleWindowCannotClearPreviewFromAnotherStillOpenEmptyEditor() {
        val app = isolatedApp()
        val a = attach(app, null, owner, offline)
        val first = requireNotNull(a.threadStore)
        val id = a.state.value.current.id
        screen.runOnIdle { a.setDraft("shared pending text") }
        until("First editor publishes a pending row") { first.editorInstance(id) != null }
        val original = requireNotNull(first.editorInstance(id))
        val page = previewOf(a, id)
        val b = attach(app, null, peer, offline)
        val second = requireNotNull(b.threadStore)
        assertEquals(id, b.state.value.current.id)
        assertEquals(original, second.editorInstance(id))
        assertPreview(b, id, page)
        screen.runOnIdle { a.setDraft("") }
        until("The live editor clears the last text") { first.editorInstance(id) == null }
        assertEquals(id, a.state.value.current.id)
        assertPreview(a, id, page)

        val lock = historyWriter(b)
        val scope = requireNotNull(b.viewModelScope.coroutineContext[kotlinx.coroutines.Job])
        val revision: Long
        lockHistoryWriter(lock)
        val cleanup = try {
            revision = second.revision.value
            screen.runOnIdle {
                val prior = scope.children.toSet()
                b.newConversation()
                assertNotEquals(id, b.state.value.current.id)
                scope.children.toSet() - prior
            }
        } finally { lock.unlock() }
        until("Stale editor and the cleanup request finish") {
            second.revision.value > revision && cleanup.all { it.isCompleted } && !lock.isLocked
        }
        val kept = a.chatStickers.list(id).count { it.sheet == page.first }
        println("PENDING currentEditorStillOpen=true peerMovedAway=true keptPages=$kept")
        assertPreview(a, id, page)
        screen.runOnIdle { a.setDraft("same editor again") }
        until("The live editor publishes another row") { first.editorInstance(id) != null }
        assertNotEquals(original, first.editorInstance(id))
        assertPreview(a, id, page)
        assertEquals(0, calls.get())
    }

    @Test fun mergingAChatBackupDoesNotInheritAnOrphanedStickerList() {
        val app = isolatedApp()
        seed(app, withAttachment = false)
        val vm = attach(app, null, owner, offline)
        val book = io.hydrion.hub.stickers.ChatStickerStore(app)
        val incoming = Conversation(title = "Imported",
            messages = listOf(Message(role = Role.User, text = "Hello")))
        book.add(s.id, replacementSticker())
        book.add(incoming.id, replacementSticker())
        val kept = book.list(s.id).single()
        val work = vm.backups.workDirectory()
        val zip = runBlocking { vm.backups.export(work, SavedWorkspace(history = listOf(incoming))) }
        val preview = runBlocking { zip.inputStream().use { vm.backups.inspect(work, it, application = false) } }
        perform(vm, "Apply backup") { vm.applyBackup(preview) }
        assertTrue(vm.state.value.history.any { it.id == incoming.id })
        assertTrue("A merged conversation needs its own choices", book.list(incoming.id).isEmpty())
        assertEquals(listOf(kept), book.list(s.id))
        book.add(incoming.id, replacementSticker())
        perform(vm, "Undo backup") { vm.undoBackup() }
        assertTrue(book.list(incoming.id).isEmpty())
        assertEquals(listOf(kept), book.list(s.id))
        assertEquals(0, calls.get())
    }

    @Test fun aStaleEditorCannotDeleteANewThreadsStickerList() {
        val app = isolatedApp()
        val archive = seed(app, withAttachment = false)
        val a = attach(app, null, owner, offline)
        screen.runOnIdle { a.openConversation(t) }
        val b = attach(app, null, peer, offline)
        screen.runOnIdle { b.openConversation(s.id); b.deleteConversation(t) }
        until("Peer deletion committed") { b.threadStore!!.snapshot(t)?.use { false } ?: true }
        perform(b, "Reimport with the same ID") { b.importThread(archive) }
        val book = io.hydrion.hub.stickers.ChatStickerStore(app)
        book.add(t, replacementSticker())
        book.add(s.id, replacementSticker())
        val replacement = book.list(t).single()
        assertThrows(IllegalStateException::class.java) { a.chatStickers.list(t) }
        assertThrows(IllegalStateException::class.java) { a.chatStickers.add(t, replacementSticker()) }
        assertEquals(listOf(replacement), b.chatStickers.list(t))
        // The stale window deletes both its own ordinary thread and an old incarnation.
        // Waiting on the ordinary one confirms that the background cleanup has finished.
        screen.runOnIdle { a.deleteConversations(setOf(t, s.id)) }
        until("Active owner cleanup finished") { book.list(s.id).isEmpty() }
        assertEquals(listOf(replacement), book.list(t))
        assertEquals(0, calls.get())
    }

    @Test fun deletingOrReimportingAThreadCannotTransferItsStickerChoices() {
        val app = screen.activity.application
        val archive = seed(app, withAttachment = false)
        val vm = attach(app, null, owner, offline)
        val book = io.hydrion.hub.stickers.ChatStickerStore(app)
        val item = replacementSticker()
        screen.runOnIdle { vm.openConversation(s.id) }
        book.add(t, item)
        book.add(s.id, item)
        screen.runOnIdle { vm.deleteConversation(t) }
        until("Discard old local choices") {
            vm.threadStore!!.snapshot(t)?.use { false } ?: book.list(t).isEmpty()
        }
        val kept = book.list(s.id).single()
        book.add(t, item) // Simulate an old window still holding the deleted thread.
        perform(vm, "Reimport with the original ID") { vm.importThread(archive) }
        assertTrue(book.list(t).isEmpty())
        assertEquals(listOf(kept), book.list(s.id))
        assertEquals(0, calls.get())
    }

    @Test fun reimportKeepsNewFilesAndDraft() {
        val app = screen.activity.application
        val file = seed(app)
        val a = attach(app, null, owner, offline)
        screen.runOnIdle { a.openConversation(t) }
        assertArrayEquals(oldBytes, openedBytes(app, a.state.value.current))
        val b = attach(app, null, peer, offline)
        screen.runOnIdle { b.openConversation(s.id); b.deleteConversation(t) }
        until("Peer deletion committed") { b.threadStore!!.snapshot(t)?.use { false } ?: true }
        assertSame(a, attach(app, null, owner, offline))

        // The current editor remains reserved even after its row disappears from shared storage.
        assertThrows(ThreadIdConflict::class.java) { perform(a, "Reject current editor") { a.importThread(file) } }
        screen.runOnIdle { a.openConversation(s.id); a.setDraft("Independent S draft") }
        assertEquals(1, a.state.value.history.count { it.id == t })
        importFromSettings(file)
        val now = a.state.value
        assertEquals(s.id, now.current.id)
        assertEquals("Independent S draft", now.draft.text)
        assertEquals(listOf(t, s.id).sorted(), now.history.map { it.id }.sorted())
        screen.runOnIdle { a.openConversation(t) }
        assertEquals("Imported draft", a.state.value.draft.text)
        assertEquals("Identical text", a.state.value.current.messages.single().text)
        assertArrayEquals(newBytes, openedBytes(app, a.state.value.current))
        screen.runOnIdle { a.setDraft("Edited replacement draft") }

        for ((id, bytes) in listOf(s.id to null, t to newBytes)) {
            val output = File(file.parentFile, "$id-export.zip")
            perform(a, "Export $id") { a.exportThread(id, output) }
            verifyExport(output, id, bytes)
        }
        screen.runOnIdle { owner.viewModelStore.clear(); peer.viewModelStore.clear() }
        val reopened = attach(app, null, owner, offline)
        assertEquals(listOf(t, s.id).sorted(), reopened.state.value.history.map { it.id }.sorted())
        screen.runOnIdle { reopened.openConversation(s.id) }
        assertEquals("Independent S draft", reopened.state.value.draft.text)
        screen.runOnIdle { reopened.openConversation(t) }
        assertEquals("Edited replacement draft", reopened.state.value.draft.text)
        assertArrayEquals(newBytes, openedBytes(app, reopened.state.value.current))
        assertEquals(0, calls.get())
    }

    @Test fun reimportRetiresPendingDispatch() {
        val app = isolatedApp()
        val file = seed(app, withAttachment = false)
        val entered = CompletableDeferred<ChatDispatch>()
        val release = CompletableDeferred<Unit>()
        val ended = CompletableDeferred<Unit>()
        val writes = AtomicInteger()
        val waiting: ChatStream = { protocol, _, reply ->
            check(protocol == ChatProtocol.ResponsesHttp)
            flow {
                val dispatch = checkNotNull(currentCoroutineContext()[ChatDispatch])
                try {
                    check(entered.complete(dispatch))
                    release.await()
                    val request = dispatch.beforeWrite()
                    writes.incrementAndGet()
                    dispatch.written(request)
                    emit(reply.copy(status = Generation.Completed, text = "Old response"))
                } finally {
                    ended.complete(Unit)
                }
            }
        }
        val a = attach(app, null, owner, waiting)
        val model = ProviderModel("fixture-model", "Fixture")
        val provider = Provider("fixture", Mode.Chat, "Local fixture", ChatProtocol.ResponsesHttp.label,
            "https://fixture.invalid/v1", listOf(model))
        try {
            screen.runOnIdle {
                a.providers.save(provider, "fixture-key", model.id)
                a.openConversation(t)
                a.setDraft("Old pending request")
                a.send("Fixture", remoteModel = RemoteModel(provider.id, model.id))
            }
            until("Original generation reached the pre-write gate") { entered.isCompleted }
            val oldReply = a.state.value.current.messages.last().sourceId
            screen.runOnIdle { a.openConversation(s.id) }
            val b = attach(app, null, peer, offline)
            screen.runOnIdle { b.openConversation(s.id); b.deleteConversation(t) }
            until("Peer deletion committed") { b.threadStore!!.snapshot(t)?.use { false } ?: true }
            assertEquals(t, perform(a, "Import replacement") { a.importThread(file) })
            release.complete(Unit)
            until("Old generation stopped") { ended.isCompleted }

            // A delayed callback still holds its original dispatch even after A adopted the new editor.
            val dispatch = runBlocking { entered.await() }
            assertThrows(IllegalStateException::class.java) {
                perform(a, "Reject late write") { dispatch.beforeWrite() }
            }
            assertEquals(0, writes.get())
            assertEquals(0, calls.get())
            screen.runOnIdle { a.openConversation(t) }
            assertEquals(listOf("Identical text"), a.state.value.current.messages.map { it.text })
            assertEquals("Imported draft", a.state.value.draft.text)
            a.threadStore!!.database(t).use { db ->
                val (chat, draft) = db.readChat(t)
                assertEquals(a.state.value.current.messages, chat.messages)
                assertEquals("Imported draft", draft?.text)
                db.query("SELECT 1 FROM evt WHERE gen=?", "source:$oldReply").use { assertFalse(it.moveToFirst()) }
            }
        } finally {
            release.complete(Unit)
        }
    }

    @Test fun peerFinishesBeforeImportingWindowSaves() {
        val app = isolatedApp()
        val file = seed(app, withAttachment = false)
        val a = attach(app, null, owner, offline)
        screen.runOnIdle { a.openConversation(s.id) }
        val previous = attach(app, null, peer, offline)
        screen.runOnIdle { previous.openConversation(s.id); previous.deleteConversation(t) }
        until("Previous copy removed") { previous.threadStore!!.snapshot(t)?.use { false } ?: true }
        screen.runOnIdle { peer.viewModelStore.clear() }

        val exportS = File(file.parentFile, "S.zip")
        perform(a, "Flush S before the import") { a.exportThread(s.id, exportS) }
        val mutex = HubViewModel::class.java.getDeclaredField("historyLock").run {
            isAccessible = true
            get(a) as Mutex
        }
        val held = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        // Enter the same suspending command as the Settings picker. Before the UI looper can
        // resume it from IO and enqueue its first save, queue a waiter on this window's mutex.
        val imported = screen.runOnIdle {
            val command = a.viewModelScope.async(start = CoroutineStart.UNDISPATCHED) { a.importThread(file) }
            check(!command.isCompleted && mutex.isLocked)
            a.viewModelScope.async(start = CoroutineStart.UNDISPATCHED) {
                mutex.withLock { held.complete(Unit); release.await() }
            }
            command
        }
        val body = ByteArrayOutputStream()
        val connections = AtomicInteger()
        val wire = ResponsesTransport { url ->
            connections.incrementAndGet()
            object : HttpURLConnection(url) {
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy() = false
                override fun getOutputStream() = body
                override fun getResponseCode() = 200
                override fun getContentType() = "text/event-stream"
                override fun getInputStream() = frames("Peer answer", complete = true).byteInputStream()
            }
        }
        try {
            until("Import committed with A's writer held") { imported.isCompleted && held.isCompleted }
            assertEquals(t, runBlocking { imported.await() })
            assertEquals(s.id, a.state.value.current.id)
            val b = attach(app, null, peer) { protocol, prepared, reply ->
                check(protocol == ChatProtocol.ResponsesHttp)
                wire.stream(prepared, reply)
            }
            val model = ProviderModel("test-model", "Fixture")
            screen.runOnIdle {
                b.openConversation(t)
                b.providers.save(Provider("fixture", Mode.Chat, "Fixture", ChatProtocol.ResponsesHttp.label,
                    "https://fixture.invalid/v1", listOf(model)), "fixture-key", model.id)
            }
            assertEquals("Imported draft", b.state.value.draft.text)
            screen.onNodeWithContentDescription("消息输入框").performClick().performTextReplacement("Peer question")
            screen.onNodeWithContentDescription("发送消息").assertIsEnabled().performClick()
            until("B received the complete response") {
                b.state.value.current.messages.lastOrNull()?.let { it.status == Generation.Completed && it.text == "Peer answer" } == true
            }
            assertTrue(body.toString(Charsets.UTF_8.name()).contains("Peer question"))
            screen.runOnIdle { b.setDraft("Peer draft") }
            val exportT = File(file.parentFile, "T.zip")
            perform(b, "B exports its completed turn and draft") { b.exportThread(t, exportT) }
            verifyExport(exportT, t, null)
            val store = requireNotNull(b.threadStore)
            val original = peerRound(store)
            release.complete(Unit)
            perform(a, "A exports its unrelated thread after the queued save") { a.exportThread(s.id, exportS) }
            verifyExport(exportS, s.id, null)
            assertEquals(original, peerRound(store))
            screen.runOnIdle { owner.viewModelStore.clear(); peer.viewModelStore.clear() }
            val cold = attach(app, null, owner, offline)
            screen.runOnIdle { cold.openConversation(t) }
            assertEquals(original.first, cold.state.value.current.messages.map { it.sourceId })
            assertEquals("Peer draft", cold.state.value.draft.text)
            assertEquals(original, peerRound(requireNotNull(cold.threadStore)))
            assertEquals(1, connections.get())
            assertEquals(0, calls.get())
        } finally {
            release.complete(Unit)
        }
    }

    private fun peerRound(store: ThreadChatStore): Pair<List<String>, List<String>> = store.database(t).use { db ->
        val (chat, draft) = db.readChat(t)
        assertEquals(listOf("Identical text", "Peer question", "Peer answer"), chat.messages.map { it.text })
        assertEquals(Generation.Completed, chat.messages.last().status)
        assertEquals("Peer draft", draft?.text)
        db.query("SELECT 1 FROM chat_source WHERE deleted=1").use { assertFalse(it.moveToFirst()) }
        db.query("SELECT 1 FROM evt WHERE kind='VERSION_DELETED'").use { assertFalse(it.moveToFirst()) }
        val generation = "source:" + chat.messages.last().sourceId
        val ids = db.query("""SELECT eid,kind,gen,parent,data FROM evt
            WHERE kind IN ('REQUEST','REQUEST_WRITTEN','ENTITY_END') ORDER BY seq""").use { rows ->
            buildList<String> {
                for ((index, kind) in listOf("REQUEST", "REQUEST_WRITTEN", "ENTITY_END", "ENTITY_END").withIndex()) {
                    assertTrue(rows.moveToNext())
                    assertEquals(kind, rows.getString(1))
                    assertEquals(generation, rows.getString(2))
                    assertEquals(if (index in 1..2) first() else generation, rows.getString(3))
                    if (kind == "ENTITY_END") assertEquals("COMPLETED", JSONObject(rows.getString(4)).getString("outcome"))
                    add(rows.getString(0))
                }
                assertFalse(rows.moveToNext())
            }
        }
        chat.messages.map { it.sourceId } to ids
    }
}
