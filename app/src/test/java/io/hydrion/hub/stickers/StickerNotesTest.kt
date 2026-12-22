package io.hydrion.hub.stickers

import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Looper
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewModelScope
import io.hydrion.hub.R
import io.hydrion.hub.model.Attachment
import io.hydrion.hub.timeline.digest
import io.hydrion.hub.ui.stickers.StickerViewModel
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StickerNotesTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val owner = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }
    private val note = "  自定义 🍵\nsecond line\n\nend  "

    private fun png(color: Int) = ByteArrayOutputStream().also { stream ->
        val image = Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888)
        image.eraseColor(color)
        check(image.compress(Bitmap.CompressFormat.PNG, 100, stream))
        image.recycle()
    }.toByteArray()

    private fun until(done: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!done()) {
            if (System.nanoTime() >= deadline) fail("Sticker library did not settle")
            shadowOf(Looper.getMainLooper()).idle()
            Thread.yield()
        }
    }

    private fun open(): StickerViewModel {
        val factory = ViewModelProvider.AndroidViewModelFactory(app)
        return ViewModelProvider(owner, factory)[StickerViewModel::class.java].also { vm ->
            until { !vm.loadingLibrary }
        }
    }

    @After fun release() = owner.viewModelStore.clear()

    @Test fun privateNotesKeepMultilineTextOutOfOriginalsAndExportsAndFollowDeletion() {
        val store = StickerStore(app)
        val bytes = png(Color.RED)
        val item = store.importImage(bytes)
        val other = store.importImage(png(Color.BLUE))
        val directory = requireNotNull(store.original(item).parentFile)
        val installed = directory.lastModified()
        val metadata = directory.resolve("item.json").readBytes()
        val first = StickerNotes(app)
        val second = StickerNotes(app)
        assertEquals(StickerNote(), first.get(item.key))
        first.setCaption(item.key, note)
        second.toggleFavorite(item.key)
        assertEquals(StickerNote(note, true), StickerNotes(app).get(item.key))
        assertEquals(StickerNote(), second.get(other.key))
        assertEquals(installed, directory.lastModified())
        assertArrayEquals(metadata, directory.resolve("item.json").readBytes())
        val output = ByteArrayOutputStream()
        store.writeOriginals(listOf(item), output, archive = false)
        assertArrayEquals(bytes, output.toByteArray())
        output.reset()
        store.writeOriginals(listOf(item), output, archive = true)
        ZipInputStream(output.toByteArray().inputStream()).use { zip ->
            assertEquals("001.png", zip.nextEntry.name)
            assertArrayEquals(bytes, zip.readBytes())
            assertEquals("stickers.json", zip.nextEntry.name)
            val manifest = zip.readBytes().decodeToString()
            assertFalse(manifest.contains("自定义"))
            assertFalse(manifest.contains("favorite"))
            assertFalse(manifest.contains("caption"))
            assertNull(zip.nextEntry)
        }
        first.setCaption(item.key, "")
        assertEquals(StickerNote("", true), second.get(item.key))
        second.setCaption(item.key, note)
        store.remove(item)
        assertTrue(runCatching { first.setCaption(item.key, "late") }.isFailure)
        assertFalse(directory.exists())
        assertEquals(item, store.importImage(bytes))
        assertEquals(StickerNote(), StickerNotes(app).get(item.key))
        assertTrue(runCatching { first.toggleFavorite("../other") }.isFailure)
    }

    @Test fun quickIndependentEditsSurviveReopeningAndDeletingThroughTheLibrary() {
        val item = StickerStore(app).importImage(png(Color.GREEN))
        val key = item.key
        val vm = open()
        vm.toggleFavorite(key)
        vm.setCaption(key, note)
        until { key in vm.favorites && vm.caption(key) == note }
        assertEquals(note, StickerNotes(app).caption(key))
        owner.viewModelStore.clear()
        val next = open()
        assertEquals(setOf(key), next.favorites)
        assertEquals(note, next.caption(key))
        next.setCaption(key, "")
        until { next.caption(key).isEmpty() }
        assertEquals(StickerNote("", true), StickerNotes(app).get(key))
        next.toggleFavorite(key)
        until { next.favorites.isEmpty() }
        next.setCaption(key, note)
        next.toggleFavorite(key)
        until { next.caption(key) == note && key in next.favorites }
        next.remove(listOf(item))
        until { key !in next.saved }
        assertEquals("", next.caption(key))
        assertTrue(next.favorites.isEmpty())
        assertEquals(StickerNote(), StickerNotes(app).get(key))
    }

    @Test fun favoriteOnlyReportsChangesAfterTheNoteIsCommitted() {
        val store = StickerStore(app)
        val item = store.importImage(png(Color.RED))
        val vm = open()
        val changes = mutableListOf<Boolean>()
        // Prevent the temporary note from being renamed over its destination.
        val blocked = requireNotNull(store.original(item).parentFile).resolve("note.json")
        assertTrue(blocked.mkdir())
        vm.toggleFavorite(item.key) { changes += it }
        until { vm.notice == app.getString(R.string.sticker_library_note_failed) }
        assertTrue(changes.isEmpty())
        assertFalse(item.key in vm.favorites)
        assertTrue(blocked.delete())
        vm.toggleFavorite(item.key) { changes += it }
        until { item.key in vm.favorites }
        vm.toggleFavorite(item.key) { changes += it }
        until { item.key !in vm.favorites }
        assertEquals(listOf(true, false), changes)
    }

    @Test fun ordinaryImageAttachmentUsesOnlyOriginalBytesAndFileMetadata() {
        requireNotNull(app.contentResolver.acquireContentProviderClient("${app.packageName}.images")).close()
        val bytes = png(Color.BLUE)
        val item = StickerStore(app).importImage(bytes)
        StickerNotes(app).apply {
            setCaption(item.key, note)
            toggleFavorite(item.key)
        }
        val vm = open()
        var attached: Attachment? = null
        vm.viewModelScope.launch { vm.store.attach(item) { attached = it; true } }
        until { attached != null }
        val file = requireNotNull(attached)
        assertEquals(Attachment(item.attachmentId, item.filename, uri = file.uri, mimeType = item.format.mime), file)
        val copy = requireNotNull(app.contentResolver.openInputStream(Uri.parse(requireNotNull(file.uri))))
        assertArrayEquals(bytes, copy.use { it.readBytes() })
    }

    @Test fun askingToRemoveASavedStickerDoesNotReportARemoval() {
        val bytes = png(Color.GREEN)
        val item = StickerStore(app).importImage(bytes)
        val vm = open()
        val chat = ChatStickerStore(app)
        chat.add("T", item)
        val cells = chat.list("T")
        val page = chat.append("T", cells, LocalAtlas(bytes, atlasLabels(cells, vm.saved)))
        val changes = mutableListOf<Boolean>()
        var confirmation: ChatSticker? = null
        vm.toggleCandidate("T", item, { changes += it }) { confirmation = it }
        until { confirmation != null || changes.isNotEmpty() }
        assertEquals(page, confirmation?.sheet)
        assertTrue(changes.isEmpty())
        assertEquals(confirmation, chat.list("T").single())
    }

    @Test fun anOldWindowCannotStageAReinstalledOriginalUnderItsPreviousPackNumber() {
        val store = StickerStore(app)
        val bytes = png(Color.BLUE)
        val original = store.install(Sticker(digest(bytes), "pack", "Sample", 32, "",
            StickerFormat.Png, 24, 24, bytes.size), bytes, null)
        val other = store.importImage(png(Color.GREEN))
        val stale = open()
        val book = ChatStickerStore(app)
        book.forgetAsset(original.key)
        store.remove(original)
        val fresh = store.install(original.copy(number = 5), bytes, null)
        // Same key, file type and size, different installed position.
        assertEquals(original, stale.saved[original.key])
        var changed = false
        stale.toggleCandidate("T", original, { changed = true }) { changed = true }
        until { changed || stale.notice != null }
        assertFalse(changed)
        assertTrue(book.list("T").isEmpty())
        stale.dismissNotice()
        stale.addCandidate("T", original) { changed = true }
        until { changed || stale.notice != null }
        assertFalse(changed)
        assertTrue(book.list("T").isEmpty())
        var finished = false
        stale.addCandidates("T", listOf(other, original), { true }) { changed = it != null; finished = true }
        until { finished }
        assertFalse(changed)
        assertTrue(book.list("T").isEmpty())
        owner.viewModelStore.clear()
        val current = open()
        current.addCandidate("T", fresh) { changed = true }
        until { changed || current.notice != null }
        assertTrue(changed)
        assertEquals("01-005", book.list("T").single().code)
    }

    @Test fun batchChecksBindingAndOriginalsAndReportsOnlyNewItems() {
        val store = StickerStore(app)
        val a = store.importImage(png(Color.RED))
        val b = store.importImage(png(Color.BLUE))
        val c = store.importImage(png(Color.GREEN))
        val vm = open()
        val chat = ChatStickerStore(app)
        fun submit(thread: String, items: List<Sticker>, current: Boolean = true): List<String>? {
            var done = false
            var result: List<String>? = null
            vm.addCandidates(thread, items, { current }) { rows ->
                result = rows?.map { it.key }
                done = true
            }
            until { done }
            return result
        }
        assertNull(submit("stale", listOf(a, b), current = false))
        assertTrue(chat.list("stale").isEmpty())
        chat.add("current", a)
        assertEquals(listOf(b.key), submit("current", listOf(a, b, b)))
        assertEquals(listOf(a.key, b.key), chat.list("current").map { it.key })
        assertEquals(app.resources.getQuantityString(R.plurals.sticker_library_batch_added, 1, 1), vm.notice)
        assertEquals(emptyList<String>(), submit("current", listOf(a, b)))
        assertEquals(app.getString(R.string.sticker_library_batch_already_added), vm.notice)
        assertEquals(2, chat.list("current").size)
        store.remove(c)
        assertNull(submit("other", listOf(a, c)))
        assertTrue(chat.list("other").isEmpty())
        assertEquals(app.getString(R.string.sticker_library_batch_failed), vm.notice)
    }
}
