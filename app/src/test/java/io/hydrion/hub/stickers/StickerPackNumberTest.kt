package io.hydrion.hub.stickers

import android.graphics.Bitmap
import android.graphics.Color
import io.hydrion.hub.model.Message
import io.hydrion.hub.model.Role
import io.hydrion.hub.model.StickerMessenger
import io.hydrion.hub.model.StickerTurn
import io.hydrion.hub.ui.messages.AssistantStickers
import java.io.ByteArrayOutputStream
import kotlin.io.encoding.Base64
import kotlin.math.abs
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@Config(sdk = [35])
class StickerPackNumberTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val library by lazy { StickerStore(app) }

    // Numbering comes from the parsed manifest, even when only a few originals are installed.
    private fun pack(name: String): List<Sticker> {
        val response = packResponse(32).put("name", name)
        val items = response.getJSONArray("stickers")
        repeat(items.length()) { index ->
            items.getJSONObject(index).put("isVideo", false).put("isAnimated", false)
                .put("width", 32).put("height", 32).put("emoji", "tag-${index + 1}")
        }
        return parseTelegramSet(DEFAULT_STICKER_PROVIDER, name, response.toString()).items.map { it.item }
    }

    private fun color(number: Int) = Color.rgb((number * 71) % 240 + 8, 133, 165)

    private fun image(number: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
        return try {
            bitmap.eraseColor(color(number))
            val bytes = ByteArrayOutputStream()
            check(bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSLESS, 100, bytes))
            bytes.toByteArray()
        } finally { bitmap.recycle() }
    }

    private fun install(item: Sticker) = library.install(item, image(item.number), null)

    @Test fun twoChatsKeepThePackNumbersWhileTheirSheetsFollowSelectionOrder() = runBlocking {
        val items = pack("First").map(::install)
        val numbers = (1..32).toList()
        assertEquals(numbers, items.map { it.number })
        val order = (1..29).toList() + listOf(31, 32, 30)
        val book = ChatStickerStore(app)
        assertEquals(32, book.addAll("A", order.map { items[it - 1] }))
        val reopened = ChatStickerStore(app)
        assertEquals(32, reopened.addAll("B", items))
        val a = reopened.list("A")
        val b = reopened.list("B")
        assertEquals(order, a.map { it.slot })
        assertEquals(numbers, b.map { it.slot })
        assertEquals(order.map { b[it - 1] }, a)

        val saved = library.load().associateBy { it.key }
        suspend fun register(thread: String, cells: List<ChatSticker>, expected: List<Int>): Map<Int, IntArray> {
            val plan = arrangeAtlas(cells)
            val preview = library.renderAtlas(plan.last().entries, saved, plan.last().columns)
            try {
                library.withAtlasPages(plan, saved, plan.lastIndex, preview) { pages ->
                    reopened.appendPages(thread, cells, pages, enable = true)
                }
            } finally { preview.recycle() }
            val pages = ChatStickerStore(app).enabledPages(thread, MAX_ATLAS_BYTES * 2)
            assertEquals(listOf(16, 16), pages.map { it.entries.size })
            assertEquals(expected.map { items[it - 1].key }, pages.flatMap { it.entries }.map { it.key })
            val labels = mutableMapOf<Int, IntArray>()
            pages.forEachIndexed { page, sheet ->
                val png = stickerBitmap(sheet.atlas.artwork, MAX_ATLAS_SIDE)
                try {
                    assertEquals(1024, png.width)
                    assertEquals(1024, png.height)
                    sheet.atlas.labels.forEachIndexed { cell, label ->
                        val n = expected[16 * page + cell]
                        val item = items[n - 1]
                        val code = "01-" + n.toString().padStart(3, '0')
                        assertEquals(StickerLabel(code, item.title, item.emoji), label)
                        val x = cell % 4 * 256
                        val y = cell / 4 * 256
                        assertEquals(color(n), png.getPixel(x + 128, y + 109))
                        val ink = IntArray(224 * 40)
                        png.getPixels(ink, 0, 224, x + 16, y + 207, 224, 40)
                        assertTrue(ink.any { Color.red(it) > 220 })
                        labels[n] = ink
                    }
                } finally { png.recycle() }
            }
            return labels
        }
        val first = register("A", a, order)
        assertTrue(reopened.listEnabled("B").isEmpty())
        val second = register("B", b, numbers)
        // The last three stickers occupy different cells, but each printed number follows its art.
        assertFalse(first.getValue(30).contentEquals(first.getValue(31)))
        for (n in 30..32) assertArrayEquals(first.getValue(n), second.getValue(n))

        val cold = ChatStickerStore(app)
        val turn = StickerTurn(app, cold, "A", true, cold.access("A").grants, StickerMessenger(app, cold)::checkInput)
        turn.prepare(listOf(Message(role = Role.User, text = "Local test")))
        val text = "[sticker:01-032] [sticker:01-030] [sticker:01-031] [sticker:01-033]"
        val reply = turn.decorate(flowOf(Message(role = Role.Assistant, text = text))).single()
        assertEquals(text, reply.text)
        val requested = listOf(32, 30, 31)
        assertEquals(requested.map { b[it - 1].id }, reply.stickers.map { it.stickerId })
        assertEquals(setOf("01-032", "01-030", "01-031"), AssistantStickers.bind(text, reply.stickers).inline.keys)
        reply.stickers.forEachIndexed { index, sticker ->
            val art = stickerBitmap(Base64.decode(sticker.preview), 320)
            try {
                // Message snapshots use lossy WebP. Adjacent source numbers differ by at least 71 red levels.
                val red = Color.red(art.getPixel(art.width / 2, art.height / 2))
                assertTrue(abs(red - Color.red(color(requested[index]))) <= 8)
            } finally { art.recycle() }
        }
    }

    @Test fun sparseDownloadsKeepTheirGapsAcrossPacksAndReinstallation() {
        val first = pack("First")
        val second = pack("Second")
        val items = listOf(first[31], second[4], first[4], second[31]).map(::install)
        assertEquals(4, library.load().size)
        val book = ChatStickerStore(app)
        assertTrue(book.toggle("A", items.first()).added)
        assertEquals(3, book.addAll("A", items.drop(1)))
        val original = book.list("A")
        assertEquals(listOf("01-032", "02-005", "01-005", "02-032"), original.map { it.code })
        assertEquals(2, original.distinctBy { it.packId }.size)
        assertTrue(book.toggle("A", items.first()).removed)
        book.forgetAsset(items.first().key)
        library.remove(items.first())
        val cold = ChatStickerStore(app)
        assertTrue(cold.toggle("A", install(first[31])).added)
        assertEquals(original.drop(1) + original.first(), cold.list("A"))
    }

    @Test fun unnumberedLocalImagesStillReceiveStableSequentialSlots() {
        val images = List(3) { library.importImage(image(it + 1)) }
        assertTrue(images.all { it.number == 0 })
        val book = ChatStickerStore(app)
        book.addAll("A", listOf(images[2], images[0]))
        val original = book.list("A")
        assertEquals(listOf("01-001", "01-002"), original.map { it.code })
        assertTrue(book.toggle("A", images[2]).removed)
        val cold = ChatStickerStore(app)
        cold.addAll("A", listOf(images[1], images[2]))
        assertEquals(listOf("01-002", "01-003", "01-001"), cold.list("A").map { it.code })
        assertEquals(original.first(), cold.list("A").last())
    }
}
