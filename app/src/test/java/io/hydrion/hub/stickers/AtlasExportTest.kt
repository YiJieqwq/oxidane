package io.hydrion.hub.stickers

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Looper
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import io.hydrion.hub.MainActivity
import io.hydrion.hub.R
import io.hydrion.hub.timeline.digest
import io.hydrion.hub.ui.stickers.StickerDock
import io.hydrion.hub.ui.stickers.StickerPanel
import io.hydrion.hub.ui.stickers.StickerPreviewWindow
import io.hydrion.hub.ui.stickers.StickerTab
import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = StickerDocuments::class, sdk = [35], qualifiers = "en-rUS-w400dp-h869dp-night-xxhdpi")
@OptIn(ExperimentalTestApi::class)
class AtlasExportTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val owner = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }
    private val store by lazy { StickerStore(ui.activity) }
    private val book by lazy { ChatStickerStore(ui.activity) }
    private val thread = "private-thread-export"
    private val caption = "选中贴纸的注释🙂\nline two"
    private val previousCaption = "do-not-export-previous-caption"
    private val excludedCaption = "do-not-export-deselected-caption"
    private lateinit var library: Map<String, Sticker>
    private lateinit var original: List<ChatSticker>
    private lateinit var grants: Map<String, Long>

    @After fun close() = ui.runOnUiThread { owner.viewModelStore.clear() }

    private fun tag(name: String) = ui.onNodeWithTag(name, useUnmergedTree = true)
    private fun await(condition: () -> Boolean) = ui.waitUntil(15_000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }

    private fun artwork(rows: List<ChatSticker>, columns: Int): LocalAtlas = runBlocking {
        val image = store.renderAtlas(rows, library, columns)
        try {
            LocalAtlas.encode(image, atlasLabels(rows, library))
        } finally {
            image.recycle()
        }
    }

    private fun open(count: Int, restore: StateRestorationTester? = null): List<ChatSticker> {
        val items = List(count + 2) { i ->
            val bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(Color.rgb(14 + i * 6, 83, 158))
            val bytes = ByteArrayOutputStream().apply {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, this))
            }.toByteArray()
            bitmap.recycle()
            store.install(Sticker(digest(bytes), "private-pack", "测试贴纸", i + 1, "🙂",
                StickerFormat.Png, 32, 32, bytes.size), bytes, null)
        }
        library = items.associateBy { it.key }
        StickerNotes(ui.activity).apply {
            setCaption(items.first().key, previousCaption)
            setCaption(items[1].key, excludedCaption)
            setCaption(items.last().key, caption)
        }
        book.addAll(thread, items)
        // Include a previously registered cell in Select all. It must stay out of the new export.
        val first = book.list(thread).take(1)
        book.setEnabled(thread, book.append(thread, first, artwork(first, 1)), true)
        original = book.list(thread)
        grants = book.access(thread).grants
        val dock = StickerDock().apply { open(0.dp); tab = StickerTab.Chat }
        val panel: @Composable () -> Unit = {
            CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
                StickerPreviewWindow {
                    StickerPanel(dock, null, Modifier.fillMaxWidth().height(344.dp),
                        edit = { fail("Edited draft") }, insertSticker = { fail("Inserted sticker") },
                        thread = thread, isCurrent = { true })
                }
            }
        }
        if (restore == null) ui.runOnIdle { ui.activity.setContent(content = panel) }
        else {
            ui.runOnIdle { ui.activity.findViewById<android.view.ViewGroup>(android.R.id.content).removeAllViews() }
            restore.setContent(panel)
        }
        await { ui.onAllNodesWithTag("sticker-candidate-0", true).fetchSemanticsNodes().isNotEmpty() }
        tag("sticker-chat-multi").performClick()
        tag("sticker-chat-all").performClick()
        tag("sticker-candidate-1").performClick().assertIsNotSelected()
        tag("sticker-preview-atlas").performClick()
        await { ui.onAllNodesWithTag("sticker-atlas", true).fetchSemanticsNodes().isNotEmpty() }
        tag("sticker-save-preview").assertDoesNotExist()
        return original.drop(2)
    }

    private enum class Picker { Save, Cancel, ReadOnly, MissingData }

    private fun export(result: Picker = Picker.Save, whilePicking: () -> Unit = {}): ByteArray {
        tag("sticker-export-atlas").assertIsEnabled().performClick()
        val host = shadowOf(ui.activity)
        var request: Intent? = null
        await {
            request = host.nextStartedActivityForResult?.intent
            request != null
        }
        val create = requireNotNull(request)
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, create.action)
        assertTrue(create.hasCategory(Intent.CATEGORY_OPENABLE))
        assertEquals("application/zip", create.type)
        assertEquals("sticker-atlas.zip", create.getStringExtra(Intent.EXTRA_TITLE))
        whilePicking()
        val currentCaption = StickerNotes(ui.activity).caption(original.last().key)
        val uri = Uri.parse("content://sticker-fixture/document/" + if (result == Picker.ReadOnly) "selected" else "output")
        val bytes = ByteArrayOutputStream()
        ui.runOnIdle {
            shadowOf(ui.activity.contentResolver).registerOutputStream(uri, bytes)
            // Even a canceled result with a usable URI must never cause a write.
            host.receiveResult(create, if (result == Picker.Cancel) Activity.RESULT_CANCELED else Activity.RESULT_OK,
                if (result == Picker.MissingData) null else Intent().setData(uri))
        }
        if (result != Picker.Cancel) {
            val status = ui.activity.getString(if (result == Picker.Save) R.string.sticker_saved else R.string.sticker_save_failed)
            await { ui.onAllNodesWithText(status, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        }
        tag("sticker-export-atlas").assertIsEnabled()
        tag("sticker-enable").assertIsEnabled()
        assertEquals(original, book.list(thread))
        assertEquals(grants, book.access(thread).grants)
        assertEquals(currentCaption, StickerNotes(ui.activity).caption(original.last().key))
        return bytes.toByteArray()
    }

    private fun checkExport(
        bytes: ByteArray, batches: List<List<ChatSticker>>, columns: List<Int>,
        captions: Map<String, String> = mapOf(original.last().key to caption),
    ) {
        val files = mutableMapOf<String, ByteArray>()
        ZipInputStream(bytes.inputStream()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                assertNull(files.put(entry.name, zip.readBytes()))
            }
        }
        val text = requireNotNull(files.remove("atlas.json")).decodeToString(throwOnInvalidSequence = true)
        val privateValues = listOf(thread, previousCaption, excludedCaption, "private-pack", ui.activity.filesDir.path,
            ui.activity.noBackupFilesDir.path) + original.flatMap { listOf(it.key, it.id, it.packId) }
        val normalized = text.replace("\\/", "/")
        privateValues.forEach { assertFalse(normalized.contains(it)) }
        val pages = JSONObject(text).getJSONArray("pages")
        assertEquals(batches.size, pages.length())
        batches.forEachIndexed { i, batch ->
            val page = pages.getJSONObject(i)
            val name = "atlas-00${i + 1}.png"
            assertEquals(name, page.getString("image"))
            assertEquals(columns[i], page.getInt("columns"))
            assertArrayEquals(artwork(batch, columns[i]).artwork, requireNotNull(files.remove(name)))
            val stickers = page.getJSONArray("stickers")
            assertEquals(batch.size, stickers.length())
            batch.forEachIndexed { j, row ->
                val sticker = stickers.getJSONObject(j)
                assertEquals(row.code, sticker.getString("code"))
                assertEquals("测试贴纸", sticker.getString("name"))
                assertEquals("🙂", sticker.getString("emoji"))
                assertEquals(captions[row.key].orEmpty(), sticker.getString("caption"))
            }
        }
        assertTrue(files.isEmpty())
    }

    @Test fun cancelAndDeniedWriteCanRetryWithoutSavingOrRegisteringTheNewSheet() {
        val rows = open(17)
        tag("atlas-page").assertTextEquals("1 / 2")
        tag("atlas-grid-5").performClick()
        assertEquals(0, export(Picker.Cancel).size)
        assertEquals(0, export(Picker.ReadOnly).size)
        tag("atlas-grid-5").assertIsSelected()
        checkExport(export(), listOf(rows), listOf(5))
    }

    @Test fun resultOkWithoutDocumentReportsFailureAndAllowsRetry() {
        val rows = open(1)
        assertEquals(0, export(Picker.MissingData).size)
        checkExport(export(), listOf(rows), listOf(1))
    }

    @Test fun captionChangesFromAnotherWindowAreFrozenWhenThePickerOpens() {
        val rows = open(2)
        val other = StickerNotes(ui.activity)
        other.setCaption(rows.last().key, "")
        other.setCaption(rows.first().key, "Confirmed")
        val bytes = export {
            other.setCaption(rows.last().key, "New private note")
            other.setCaption(rows.first().key, "Edited during picker")
        }
        checkExport(bytes, listOf(rows), listOf(2), mapOf(rows.first().key to "Confirmed"))
        assertEquals("New private note", other.caption(rows.last().key))
        assertEquals("Edited during picker", other.caption(rows.first().key))
    }

    @Test fun restoringThePanelDuringThePickerKeepsManualGridAndOriginalRequest() {
        val restore = StateRestorationTester(ui)
        val rows = open(17, restore)
        tag("atlas-grid-5").performClick()
        val bytes = export {
            restore.emulateSavedInstanceStateRestore()
            await { ui.onAllNodesWithTag("sticker-atlas", true).fetchSemanticsNodes().isNotEmpty() }
            tag("atlas-grid-5").assertIsSelected()
            tag("sticker-export-atlas").assertIsNotEnabled()
        }
        tag("atlas-grid-5").assertIsSelected().assertIsEnabled()
        checkExport(bytes, listOf(rows), listOf(5))
    }

    @Test fun immediateExportOnLastPageKeepsPngsAndSelectedMetadataInTheSameOrder() {
        val rows = open(33)
        tag("atlas-next").performClick()
        tag("atlas-next").performClick()
        tag("atlas-grid-3").performClick()
        val bytes = export()
        tag("atlas-page").assertTextEquals("3 / 3")
        tag("atlas-grid-3").assertIsSelected()
        checkExport(bytes, rows.chunked(16), listOf(4, 4, 3))
    }
}
