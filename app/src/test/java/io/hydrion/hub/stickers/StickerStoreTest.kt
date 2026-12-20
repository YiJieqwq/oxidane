package io.hydrion.hub.stickers

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import io.hydrion.hub.ui.stickers.editEmoji
import io.hydrion.hub.ui.stickers.readEmoji
import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StickerStoreTest {
    private val app get() = RuntimeEnvironment.getApplication()

    private fun png(color: Int) = ByteArrayOutputStream().also { buffer ->
        val bitmap = Bitmap.createBitmap(53, 42, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(color)
        assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, buffer))
    }.toByteArray()

    @Test fun localCollectionIsPersistentAndDistinctAndExportPreservesTheOriginalBytes() {
        val store = StickerStore(app)
        val a = png(Color.GREEN)
        val b = png(Color.RED)
        val first = store.importImage(a)
        val second = store.importImage(b)
        assertEquals(first, store.importImage(a))
        val files = listOf(first, second)
        assertEquals(files.toSet(), StickerStore(app).load().toSet())
        assertEquals(Color.GREEN, store.thumbnail(first, 53).getPixel(2, 4))
        val bytes = ByteArrayOutputStream()
        store.writeOriginals(listOf(first), bytes, archive = false)
        assertArrayEquals(a, bytes.toByteArray())
        bytes.reset()
        store.writeOriginals(files, bytes, archive = true)
        ZipInputStream(bytes.toByteArray().inputStream()).use { zip ->
            for ((name, blob) in listOf("001.png" to a, "002.png" to b)) {
                assertEquals(name, zip.nextEntry.name)
                assertArrayEquals(blob, zip.readBytes())
            }
            assertEquals("stickers.json", zip.nextEntry.name)
            val list = JSONArray(zip.readBytes().toString(Charsets.UTF_8))
            assertEquals(2, list.length())
            assertEquals("001.png", list.getJSONObject(0).getString("file"))
            assertNull(zip.nextEntry)
        }
        store.remove(second)
        assertEquals(listOf(first), StickerStore(app).load())
    }

    @Test fun archiveSizesUseWrittenBytesEvenIfTheProviderOmitsFileSize() {
        val store = StickerStore(app)
        val bytes = png(Color.GREEN)
        val saved = store.importImage(bytes)
        fun manifest(item: Sticker): String {
            val output = ByteArrayOutputStream()
            store.writeOriginals(listOf(item), output, archive = true)
            return ZipInputStream(output.toByteArray().inputStream()).use { zip ->
                assertEquals("001.png", zip.nextEntry.name)
                assertArrayEquals(bytes, zip.readBytes())
                assertEquals("stickers.json", zip.nextEntry.name)
                zip.readBytes().toString(Charsets.UTF_8)
            }
        }
        val fromPreview = manifest(saved.copy(size = 0))
        assertEquals(bytes.size, JSONArray(fromPreview).getJSONObject(0).getInt("size"))
        assertEquals(manifest(saved), fromPreview)
    }

    @Test fun importingAgainRepairsAMissingOriginalWithoutReplacingOtherStickers() {
        val store = StickerStore(app)
        val bytes = png(Color.RED)
        val repaired = store.importImage(bytes)
        val other = store.importImage(png(Color.BLUE))
        assertTrue(store.original(repaired).delete())
        assertEquals(listOf(other), store.load())
        assertEquals(repaired, store.importImage(bytes))
        assertArrayEquals(bytes, store.original(repaired).readBytes())
        assertEquals(setOf(repaired, other), store.load().toSet())
    }

    @Test fun aGifIsALocalStickerWithAnUnchangedOriginal() {
        val bytes = android.util.Base64.decode("R0lGODlhAQABAIAAAAAAAP///ywAAAAAAQABAAACAUwAOw==", 0)
        val store = StickerStore(app)
        val item = store.importImage(bytes)
        assertEquals(LOCAL_STICKER_PACK, item.pack)
        assertEquals(StickerFormat.Gif, item.format)
        assertArrayEquals(bytes, store.original(item).readBytes())
    }

    @Test @Config(application = StickerDocuments::class)
    fun documentResultsNeedTheCorrectTemporaryGrant() {
        val store = StickerStore(app)
        val read = android.net.Uri.parse("content://sticker-fixture/document/selected")
        val write = android.net.Uri.parse("content://sticker-fixture/document/output")
        val item = store.importImage(png(Color.RED))
        assertTrue(runCatching { store.importImage(write) }.exceptionOrNull() is SecurityException)
        assertTrue(runCatching { store.export(listOf(item), read, false) }.exceptionOrNull() is SecurityException)
        for (uri in listOf("content://sticker-fixture/tree/selected", "file:///selected",
            "content://${app.packageName}.images/document/selected")) {
            assertTrue(runCatching { store.importImage(android.net.Uri.parse(uri)) }.exceptionOrNull() is IllegalArgumentException)
        }
        assertEquals(listOf(item), store.load())
    }

    @Test fun failedMediaNeverLeavesAnInstalledItem() {
        val store = StickerStore(app)
        val item = parseTelegramSet(DEFAULT_STICKER_PROVIDER, "my_pack", packResponse().toString()).items.first().item
        val bad = "<html>failure</html>".toByteArray()
        assertTrue(runCatching { store.install(item, bad, null) }.isFailure)
        assertTrue(runCatching { store.install(item, png(Color.BLUE), null) }.isFailure)
        assertTrue(runCatching { store.importImage(bad) }.isFailure)
        assertTrue(runCatching { store.original(item.copy(key = "../data")) }.isFailure)
        assertTrue(store.load().isEmpty())
    }

    @Test fun searchFindsEnglishChineseAndToneVariants() {
        val catalog = readEmoji(app)
        assertEquals(1906, catalog.size)
        assertEquals(1875, catalog.sumOf { it.variants.size })
        assertEquals(9, catalog.map { it.group }.distinct().size)
        assertTrue(catalog.single { it.emoji == "🐼" }.matches(listOf("熊猫", "Panda")))
        assertTrue(catalog.single { it.emoji == "👍" }.matches(listOf("👍🏽")))
    }

    @Test fun editingHonorsSelectionsAndWholeGraphemes() {
        val sequences = listOf("😂", "👩🏽‍💻", "🇨🇳", "👨‍👩‍👧‍👦", "❤️", "1️⃣", "e\u0301")
        sequences.forEach { emoji ->
            val before = TextFieldValue("xOLDy", TextRange(4, 1), TextRange(1, 4))
            val after = before.editEmoji(emoji)
            assertEquals("x${emoji}y", after.text)
            assertNull(after.composition)
            assertEquals(TextRange(emoji.length + 1), after.selection)
            assertEquals(TextFieldValue("xy", TextRange(1)), after.editEmoji(""))
        }
        assertEquals(TextFieldValue("start"), TextFieldValue("start").editEmoji(""))
    }
}

class StickerDocuments : android.app.Application() {
    override fun checkUriPermission(uri: android.net.Uri, pid: Int, uid: Int, modeFlags: Int): Int {
        if (uri.authority != "sticker-fixture") return super.checkUriPermission(uri, pid, uid, modeFlags)
        val allowed = when (uri.lastPathSegment) {
            "selected", "moving" -> android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
            "output" -> android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            else -> 0
        }
        return if (allowed == modeFlags) android.content.pm.PackageManager.PERMISSION_GRANTED
            else android.content.pm.PackageManager.PERMISSION_DENIED
    }
}
