package io.hydrion.hub.stickers

import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import io.hydrion.hub.R
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.zip.ZipInputStream
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = StickerDocuments::class, sdk = [35])
class StickerAtlasExportTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val store by lazy { StickerStore(app) }
    private val target get() = Uri.parse("content://sticker-fixture/document/output")
    private val localName get() = app.getString(R.string.sticker_local)

    private fun save(color: Int): Sticker {
        val bitmap = Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(color)
        val bytes = ByteArrayOutputStream()
        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, bytes))
        bitmap.recycle()
        return store.importImage(bytes.toByteArray())
    }

    @Test @Config(qualifiers = "zh-rCN")
    fun manualImageUsesPreviewNameWithoutReplacingNamedPacks() = runBlocking {
        val local = save(Color.RED)
        assertTrue(local.title.isBlank())
        val named = save(Color.BLUE).copy(pack = "imported", title = "Collection")
        val library = listOf(local, named).associateBy { it.key }
        val plan = arrangeAtlas(listOf(ChatSticker("a", "local", local.key, 1, 1),
            ChatSticker("b", "imported", named.key, 2, 1)))
        val image = store.renderAtlas(plan.single().entries, library, plan.single().columns)
        val output = ByteArrayOutputStream()
        shadowOf(app.contentResolver).registerOutputStream(target, output)
        try {
            store.exportAtlas(target, plan, library, 0, image, emptyMap(), localName)
        } finally {
            image.recycle()
        }
        ZipInputStream(output.toByteArray().inputStream()).use { zip ->
            assertEquals("atlas-001.png", zip.nextEntry.name)
            assertEquals("atlas.json", zip.nextEntry.name)
            val page = JSONObject(zip.readBytes().toString(Charsets.UTF_8)).getJSONArray("pages").getJSONObject(0)
            val rows = page.getJSONArray("stickers")
            assertEquals(localName, rows.getJSONObject(0).getString("name"))
            assertEquals(named.title, rows.getJSONObject(1).getString("name"))
        }
    }

    @Test fun missingLastPageLeavesDestinationUntouchedAndReleasesSpillFile() = runBlocking {
        val items = listOf(save(Color.RED), save(Color.GREEN), save(Color.BLUE))
        val library = items.associateBy { it.key }
        val plan = arrangeAtlas(items.mapIndexed { i, item ->
            ChatSticker("id$i", "pack", item.key, 1, i + 1)
        }, listOf(1, 1, 1))
        val image = store.renderAtlas(plan[1].entries, library, 1)
        val output = object : ByteArrayOutputStream() {
            var closed = false
            override fun close() { closed = true }
        }
        shadowOf(app.contentResolver).registerOutputStream(target, output)
        try {
            store.remove(items.last())
            val failed = runCatching { store.exportAtlas(target, plan, library, 1, image, emptyMap(), localName) }
            assertTrue(failed.exceptionOrNull() is IOException)
            assertFalse(output.closed)
            assertEquals(0, output.size())
            assertTrue(app.cacheDir.listFiles().orEmpty().none { it.name.startsWith("atlas-") })
            assertFalse(image.isRecycled)

            save(Color.BLUE)
            store.exportAtlas(target, plan, library, 1, image, emptyMap(), localName)
            assertTrue(output.closed)
            assertTrue(output.size() > 0)
            assertTrue(app.cacheDir.listFiles().orEmpty().none { it.name.startsWith("atlas-") })
        } finally {
            image.recycle()
        }
    }

    @Test fun providerFailureAtCloseIsNotSuccess() = runBlocking {
        val item = save(Color.RED)
        val library = mapOf(item.key to item)
        val plan = arrangeAtlas(listOf(ChatSticker("id", "pack", item.key, 1, 1)))
        val image = store.renderAtlas(plan.first().entries, library, 1)
        val output = object : ByteArrayOutputStream() {
            override fun close() { throw IOException("Write rejected") }
        }
        shadowOf(app.contentResolver).registerOutputStream(target, output)
        try {
            val failed = runCatching { store.exportAtlas(target, plan, library, 0, image, emptyMap(), localName) }
            assertTrue(output.size() > 0)
            assertTrue(failed.exceptionOrNull() is IOException)
            assertFalse(image.isRecycled)
        } finally {
            image.recycle()
        }
    }
}
