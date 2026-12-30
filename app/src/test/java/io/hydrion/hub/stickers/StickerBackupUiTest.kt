package io.hydrion.hub.stickers

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Looper
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import io.hydrion.hub.MainActivity
import io.hydrion.hub.R
import io.hydrion.hub.model.HubViewModel
import io.hydrion.hub.ui.HydrionApp
import io.hydrion.hub.ui.stickers.StickerViewModel
import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(application = StickerDocuments::class, sdk = [35], qualifiers = "en-rUS-w393dp-h851dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@OptIn(ExperimentalTestApi::class)
class StickerBackupUiTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val app get() = ui.activity.application
    // A Robolectric worker can retain a previous Application in the default factory.
    // The settings page and the open sticker panel must observe the same test shelf.
    private val owner = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }
    private val models by lazy { ViewModelProvider(owner, ViewModelProvider.AndroidViewModelFactory(app)) }
    private val store by lazy { StickerStore(app) }
    private val read = Uri.parse("content://sticker-fixture/document/selected")
    private val write = Uri.parse("content://sticker-fixture/document/output")
    private val phrase = "synthetic caption 🫖"

    @After fun closeWorkspace() { ui.runOnUiThread { owner.viewModelStore.clear() } }

    // Gradle's short log shows only the exception class and source line.
    private class ExportPickerNotStarted(t: ComposeTimeoutException) : AssertionError(Intent.ACTION_CREATE_DOCUMENT, t)
    private class PanelNotRefreshed(t: ComposeTimeoutException) : AssertionError("Restored favorite and caption", t)

    private fun waitFor(done: () -> Boolean) = ui.waitUntil(20_000) {
        shadowOf(Looper.getMainLooper()).idle()
        done()
    }
    private fun label(id: Int) = ui.activity.getString(id)
    private fun visible(id: Int) = waitFor { ui.onAllNodesWithText(label(id)).fetchSemanticsNodes().isNotEmpty() }
    private fun tap(id: Int) = ui.onNodeWithText(label(id)).performScrollTo().performClick()
    private fun enter(query: String) {
        ui.runOnIdle {
            val workspace = models[HubViewModel::class.java]
            assertSame(app, workspace.getApplication<android.app.Application>())
            ui.activity.setContent { CompositionLocalProvider(LocalViewModelStoreOwner provides owner) { HydrionApp() } }
        }
        waitFor { ui.onAllNodesWithContentDescription(label(R.string.header_sidebar)).fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithContentDescription(label(R.string.header_sidebar)).performClick()
        ui.onNodeWithTag("drawer-settings").performClick()
        ui.onNode(hasContentDescription(label(R.string.settings_search)) and hasSetTextAction()).performTextInput(query)
        tap(R.string.backup_title)
        ui.onNodeWithText(label(R.string.app_backup_label)).assertExists()
        ui.onNodeWithText(label(R.string.backup_chat_label)).assertExists()
        tap(R.string.sticker_backup)
        visible(R.string.sticker_backup_scope)
    }

    private fun nextPicker(expected: String): Intent {
        val host = shadowOf(ui.activity)
        var intent: Intent? = null
        waitFor {
            intent = host.nextStartedActivityForResult?.intent
            intent != null
        }
        return checkNotNull(intent).also { assertEquals(expected, it.action) }
    }

    private fun pick(bytes: ByteArray) {
        tap(R.string.sticker_backup_preview)
        val open = nextPicker(Intent.ACTION_OPEN_DOCUMENT)
        ui.runOnIdle {
            shadowOf(app.contentResolver).registerInputStream(read, bytes.inputStream())
            shadowOf(ui.activity).receiveResult(open, Activity.RESULT_OK, Intent().setData(read))
        }
    }

    @Test fun previewSeparatesEqualTitlesAndNumberedEditionsWithOverlappingPrefixes() {
        val from = isolatedShelf(app)
        val library = StickerStore(from)
        val book = ChatStickerStore(from)
        val a = "1234abcd" + "a".repeat(56)
        val b = "1234abcd" + "b".repeat(56)
        val sample = parseTelegramSet(DEFAULT_STICKER_PROVIDER, "my_pack", packResponse(1).toString()).items.single().item
        val entries = listOf(a, b, a).mapIndexed { i, pack ->
            val data = backupImage(listOf(Color.RED, Color.GREEN, Color.BLUE)[i],
                android.graphics.Bitmap.CompressFormat.WEBP_LOSSLESS)
            library.install(sample.copy(pack = pack, key = io.hydrion.hub.timeline.digest(data),
                title = "Tea", number = 17), data, null)
        }
        book.addAll("synthetic", entries)
        val file = from.cacheDir.resolve("editions.zip")
        library.packLibrary(file,book)
        enter("sticker backup")
        pick(file.readBytes())
        visible(R.string.sticker_backup_confirm)
        ui.onNodeWithText(ui.activity.getString(R.string.sticker_backup_counts, 3, 3, 0, 0)).assertExists()
        ui.onAllNodesWithText("Tea").assertCountEquals(3)
        ui.onNodeWithText(label(R.string.sticker_backup_editions)).performScrollTo().assertIsDisplayed()
        for (id in listOf("1234abcda","1234abcdb","1234abcda/2")) {
            ui.onNodeWithText(ui.activity.getString(R.string.sticker_backup_pack_id,id))
                .performScrollTo().assertIsDisplayed()
        }
        ui.onNodeWithText(label(android.R.string.cancel)).performClick()
        waitFor { app.cacheDir.resolve("sticker-transfer").list().orEmpty().isEmpty() }
        assertTrue(store.load().isEmpty())
        assertFalse(stickerIndex(app).exists())
        println("PREVIEW titles=Tea*3 sources=2 editions=3 position=17 labels=1234abcda,1234abcdb,1234abcda/2 cancelled=true")
    }

    @Test fun exportUsesChosenZipAndExistingArtworkCannotBeOverwritten() {
        val item = store.importImage(backupImage(Color.GREEN))
        val notes = StickerNotes(app)
        notes.toggleFavorite(item.key)
        notes.setCaption(item.key, phrase)
        enter("sticker backup")
        tap(R.string.sticker_backup_export)
        val create = try { nextPicker(Intent.ACTION_CREATE_DOCUMENT) }
        catch (timeout: ComposeTimeoutException) { throw ExportPickerNotStarted(timeout) }
        assertEquals("application/zip", create.type)
        assertEquals("Oxidane-stickers-v1.zip", create.getStringExtra(Intent.EXTRA_TITLE))
        val output = ByteArrayOutputStream()
        ui.runOnIdle {
            shadowOf(app.contentResolver).registerOutputStream(write, output)
            shadowOf(ui.activity).receiveResult(create, Activity.RESULT_OK, Intent().setData(write))
        }
        visible(R.string.backup_saved)
        val zip = output.toByteArray()
        ZipInputStream(zip.inputStream()).use { assertTrue(it.nextEntry.name.contains(item.key)) }
        notes.setCaption(item.key, "keep the current note")
        pick(zip)
        visible(R.string.sticker_backup_conflict)
        ui.onNodeWithText(label(R.string.sticker_backup_confirm)).assertDoesNotExist()
        assertEquals(StickerNote("keep the current note", true), notes.get(item.key))
        assertEquals(listOf(item), store.load())
        println("EN drawer -> settings -> export -> picker -> preview collision, no confirm")
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h640dp-mdpi")
    fun cancelDoesNotInstallAndConfirmUsesOnlyThePreviewedCopyAndRefreshesThePanel() {
        val from = isolatedShelf(app)
        val source = StickerStore(from)
        val item = source.importImage(backupImage(Color.BLUE))
        StickerNotes(from).toggleFavorite(item.key)
        StickerNotes(from).setCaption(item.key, phrase)
        val file = from.cacheDir.resolve("synthetic.zip")
        source.packLibrary(file, ChatStickerStore(from))
        val existing = store.importImage(backupImage(Color.YELLOW))
        assertNotEquals(source.root.canonicalFile, store.root.canonicalFile)
        assertEquals(listOf(existing), store.load())
        val panel = ui.runOnIdle { models[StickerViewModel::class.java] }
        assertSame(app, panel.getApplication<android.app.Application>())
        assertEquals(store.root.canonicalFile, panel.store.root.canonicalFile)
        waitFor { !panel.loadingLibrary }
        assertEquals(setOf(existing.key), panel.saved.keys)
        enter("贴纸库备份")
        pick(file.readBytes())
        visible(R.string.sticker_backup_confirm)
        ui.onNodeWithText(ui.activity.getString(R.string.sticker_backup_counts, 1, 1, 1, 1)).assertExists()
        assertNull(store.find(item.key))
        ui.onNodeWithText(label(android.R.string.cancel)).performClick()
        waitFor { app.cacheDir.resolve("sticker-transfer").list().orEmpty().isEmpty() &&
            ui.onAllNodesWithText(label(R.string.sticker_backup)).fetchSemanticsNodes().size == 1 }
        assertEquals(listOf(existing), store.load())
        tap(R.string.sticker_backup)
        pick(file.readBytes())
        visible(R.string.sticker_backup_confirm)
        assertEquals(listOf(existing), store.load())
        shadowOf(app.contentResolver).registerInputStream(read, byteArrayOf(0).inputStream())
        ui.onNodeWithText(label(R.string.sticker_backup_confirm)).performClick()
        visible(R.string.sticker_backup_done)
        try { waitFor { item.key in panel.favorites && panel.caption(item.key) == phrase } }
        catch (timeout: ComposeTimeoutException) { throw PanelNotRefreshed(timeout) }
        assertEquals(setOf(existing, item), store.load().toSet())
        assertEquals(StickerNote(phrase, true), StickerNotes(app).get(item.key))
        assertTrue(ChatStickerStore(app).list("empty-chat").isEmpty())
        waitFor { app.cacheDir.resolve("sticker-transfer").list().orEmpty().isEmpty() }
        println("ZH 320dp drawer -> settings -> preview -> cancel -> preview -> confirm -> live panel, existing=1 new=1")
    }
}
