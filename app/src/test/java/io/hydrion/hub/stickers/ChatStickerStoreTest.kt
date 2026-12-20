package io.hydrion.hub.stickers

import android.graphics.Bitmap
import android.graphics.Color
import io.hydrion.hub.timeline.digest
import java.io.ByteArrayOutputStream
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class ChatStickerStoreTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val store get() = StickerStore(app)

    private fun save(i: Int, pack: String = LOCAL_STICKER_PACK): Sticker {
        val data = ByteArrayOutputStream().also { output ->
            val bitmap = Bitmap.createBitmap(28, 20, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(color(i))
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
            bitmap.recycle()
        }.toByteArray()
        if (pack == LOCAL_STICKER_PACK) return store.importImage(data)
        return store.install(Sticker(digest(data), pack, "Collection", i, "", StickerFormat.Png, 28, 20, data.size), data, null)
    }

    private fun color(i: Int) = Color.rgb((32 + i * 9) % 256, 35 + i, 173)

    @Test fun addressesSurviveReorderingDroppingAndRestartWithoutLeakingBetweenChats() {
        val book = ChatStickerStore(app)
        val a = save(0)
        val b = save(1)
        val c = save(2, "another")
        book.add("A", a)
        book.add("A", a.copy(number = 874))
        book.add("A", b)
        book.add("A", c)
        val first = ChatStickerStore(app).list("A")
        assertEquals(listOf("01-001", "01-002", "02-002"), first.map { it.code })
        assertEquals(3, first.map { UUID.fromString(it.id) }.toSet().size)
        assertEquals(2, first.map { UUID.fromString(it.packId) }.toSet().size)
        assertTrue(book.list("B").isEmpty())
        assertTrue(ChatStickerStore(app, legacy = true).list("A").isEmpty())
        book.add("B", b)
        assertEquals(first[1], book.list("B").single())
        book.remove("A", setOf(first[0].id, first[1].id))
        assertEquals(listOf(first[2]), book.list("A"))
        assertEquals(first[1], book.list("B").single())
        assertEquals(3, store.load().size)
        book.add("A", save(3))
        assertEquals("01-003", book.list("A").last().code)
        book.add("A", a)
        assertEquals(first[0], book.list("A").last())
        book.forgetAsset(b.key)
        assertTrue(book.list("B").isEmpty())
        book.add("B", b)
        assertEquals(first[1], ChatStickerStore(app).list("B").single())
    }

    @Test fun atlasHasOnlySelectedArtWithNumberedCellsAndNoImplicitOverflow() = runBlocking {
        val book = ChatStickerStore(app)
        repeat(17) { book.add("A", save(it, if (it % 2 == 0) LOCAL_STICKER_PACK else "other")) }
        val records = book.list("A")
        val saved = store.load().associateBy { it.key }
        val selection = records.take(16).reversed()
        val page = store.renderAtlas(selection, saved)
        assertEquals(1024, page.width)
        assertEquals(page.width, page.height)
        for (i in 0..15) {
            val x = i % 4 * 256
            val y = i / 4 * 256
            assertEquals(color(15 - i), page.getPixel(x + 128, y + 110))
            assertTrue((210..243).any { dy ->
                (24..232).any { dx -> Color.red(page.getPixel(x + dx, y + dy)) > 200 }
            })
        }
        val partial = store.renderAtlas(records.takeLast(1), saved)
        assertEquals(color(16), partial.getPixel(128, 110))
        assertEquals(partial.getPixel(0, 0), partial.getPixel(384, 110))
        assertEquals(partial.getPixel(0, 0), partial.getPixel(896, 896))
        assertTrue(runCatching { store.renderAtlas(emptyList(), saved) }.isFailure)
        assertTrue(runCatching { store.renderAtlas(records, saved) }.isFailure)
        assertTrue(runCatching { store.renderAtlas(records.take(1) + records.first(), saved) }.isFailure)
        assertTrue(runCatching { store.renderAtlas(selection, saved - records.first().key) }.isFailure)
        assertEquals(records, book.list("A"))
        assertEquals(saved, store.load().associateBy { it.key })
    }

    @Test fun pagesAreExplicitLocalAndAppendOnlyEvenAcrossThreadsAndRestarts() = runBlocking {
        val book = ChatStickerStore(app)
        val items = List(17) { save(it, if (it < 5) "animals" else "friends") }
        items.forEach { book.add("A", it) }
        book.add("B", items[0])
        val first = book.list("A")
        val library = items.associateBy { it.key }
        suspend fun sheet(entries: List<ChatSticker>): LocalAtlas = LocalAtlas.encode(
            store.renderAtlas(entries, library), atlasLabels(entries, library))
        val selection = first.take(16).reversed()
        val original = sheet(selection)
        val firstId = book.append("A", selection, original)
        val after = book.list("A")
        assertEquals(16, after.count { it.sheet == firstId })
        assertEquals(selection.map { it.code }, book.list("A", inPageOrder = true).take(16).map { it.code })
        assertNull(after.last().sheet)
        assertNull(book.list("B").single().sheet)
        assertTrue(runCatching { book.page("B", firstId) }.isFailure)
        assertTrue(runCatching { book.append("B", selection, original) }.isFailure)
        assertTrue(runCatching { book.append("A", selection, original) }.isFailure)
        assertTrue(runCatching { book.append("A", selection.reversed(), original) }.isFailure)
        val next = first.takeLast(1)
        val secondId = book.append("A", next, sheet(next))
        val restored = ChatStickerStore(app)
        restored.removePage("B", firstId)
        restored.remove("A", setOf(selection.first().id))
        val sealed = restored.page("A", firstId)
        assertArrayEquals(original.artwork, sealed.artwork)
        assertEquals(original.labels, sealed.labels)
        assertEquals(selection.map { it.code }, sealed.labels.map { it.code })
        assertEquals(next.single().code, restored.page("A", secondId).labels.single().code)
        assertEquals(17, restored.list("A").size)
        val onB = restored.list("B")
        val thirdId = restored.append("B", onB, sheet(onB))
        restored.removePage("A", firstId)
        assertEquals(after.take(16).map { it.copy(sheet = null) }, restored.list("A").take(16))
        assertEquals(secondId, restored.list("A").last().sheet)
        assertTrue(runCatching { restored.page("A", firstId) }.isFailure)
        assertEquals(thirdId, restored.list("B").single().sheet)
        val replaced = restored.append("A", selection, original)
        restored.forgetAsset(items[2].key)
        assertTrue(runCatching { restored.page("A", replaced) }.isFailure)
        assertEquals(15, restored.list("A").count { it.sheet == null })
        assertEquals(secondId, restored.list("A").last().sheet)
        restored.forgetThreads(setOf("A"))
        assertTrue(restored.list("A").isEmpty())
        assertTrue(runCatching { restored.page("A", secondId) }.isFailure)
        assertEquals(thirdId, restored.list("B").single().sheet)
    }

    @Test fun autoLayoutTrimsTheLastPageAndManualChoicesKeepEveryStickerInOrder() {
        val available = List(65) { ChatSticker("id$it", "pack", "key$it", 1, it + 1) }
        val layouts = mapOf(
            1 to listOf(1), 2 to listOf(2), 4 to listOf(2), 5 to listOf(3),
            9 to listOf(3), 10 to listOf(4), 16 to listOf(4), 17 to listOf(4, 1),
            18 to listOf(4, 2), 20 to listOf(4, 2), 21 to listOf(4, 3), 25 to listOf(4, 3),
            26 to listOf(4, 4), 32 to listOf(4, 4), 33 to listOf(4, 4, 1),
            65 to listOf(4, 4, 4, 4, 1),
        )
        for ((count, expected) in layouts) {
            val selected = available.take(count)
            val auto = arrangeAtlas(selected)
            assertEquals(expected, auto.map { it.columns })
            assertEquals(selected.chunked(16), auto.map { it.entries })
            for (size in 1..5) {
                val pages = arrangeAtlas(selected, listOf(size))
                assertEquals(size, pages.first().columns)
                assertEquals(selected, pages.flatMap { it.entries })
                assertTrue(pages.all { it.entries.size in 1..it.columns * it.columns })
            }
        }
        val mixed = arrangeAtlas(available, listOf(5, 0, 5))
        assertEquals(listOf(25, 16, 24), mixed.map { it.entries.size })
        assertEquals(available, mixed.flatMap { it.entries })
        val all = available.take(25)
        val manual = arrangeAtlas(all, listOf(0, 2, 1))
        assertEquals(listOf(4, 2, 1, 2), manual.map { it.columns })
        assertEquals(listOf(16, 4, 1, 4), manual.map { it.entries.size })
        assertEquals(all, manual.flatMap { it.entries })
        assertEquals(1, arrangeAtlas(all, listOf(5)).size)
        assertTrue(runCatching { arrangeAtlas(all, listOf(6)) }.isFailure)
        assertTrue(runCatching { arrangeAtlas(emptyList()) }.isFailure)
        assertTrue(runCatching { arrangeAtlas(available + available.first()) }.isFailure)
        assertTrue(runCatching { arrangeAtlas(listOf(all.first(), all.first())) }.isFailure)
    }

    @Test fun twoFullAutomaticPagesStayLocalAndKeepTheirExactOrderUntilEnabled() = runBlocking {
        val book = ChatStickerStore(app)
        val items = List(32) { save(it, if (it % 2 == 0) LOCAL_STICKER_PACK else "other") }
        val library = items.associateBy { it.key }
        book.addAll("A", items)
        val batch = book.list("A").reversed()
        val plan = arrangeAtlas(batch)
        assertEquals(listOf(16, 16), plan.map { it.entries.size })
        assertEquals(listOf(25, 7), arrangeAtlas(batch, listOf(5)).map { it.entries.size })
        assertTrue(runCatching { store.renderAtlas(batch.take(26), library, 5) }.isFailure)
        val image = store.renderAtlas(plan.last().entries, library)
        try {
            store.withAtlasPages(plan, library, plan.lastIndex, image) { pages ->
                val ids = book.appendPages("A", batch, pages)
                val cold = ChatStickerStore(app)
                assertEquals(2, ids.distinct().size)
                assertTrue(cold.enabledPages("A", 0).isEmpty())
                assertTrue(cold.access("A").entries.isEmpty())
                val saved = ids.map { cold.page("A", it) }
                assertEquals(atlasLabels(batch, library), saved.flatMap { it.labels })
                assertThrows(IllegalArgumentException::class.java) {
                    LocalAtlas(saved.first().artwork, atlasLabels(batch.take(26), library))
                }
                assertTrue(cold.setEnabled("A", ids, true))
                assertEquals(batch.map { it.id }, cold.listEnabled("A").map { it.id })
                assertTrue(cold.listEnabled("B").isEmpty())
                val second = cold.access("A").grants.getValue(ids.last())
                val replay = cold.enabledPages("A", saved.last().artwork.size, setOf(second)).single()
                assertEquals(ids.last(), replay.id)
                assertArrayEquals(saved.last().artwork, replay.atlas.artwork)
                assertEquals(batch.drop(16).map { it.id }, replay.entries.map { it.id })
            }
        } finally {
            image.recycle()
        }
    }

    @Test fun everyGridKeepsEvenMarginsOriginalOrderAndReadableLabelsAfterReopen() = runBlocking {
        val book = ChatStickerStore(app)
        val items = List(25) { save(it, if (it % 2 == 0) LOCAL_STICKER_PACK else "other") }
        val saved = items.associateBy { it.key }
        for (columns in 1..5) {
            val thread = "chat-$columns"
            val count = columns * columns
            items.take(count).forEach { book.add(thread, it) }
            val batch = book.list(thread).reversed()
            val picture = store.renderAtlas(batch, saved, columns)
            val side = if (columns == 5) 1280 else 1024
            assertEquals(side, picture.width)
            assertEquals(side, picture.height)
            val cell = listOf(1024, 512, 340, 256, 256)[columns - 1]
            val margin = if (columns == 3) 2 else 0
            assertEquals(side, cell * columns + 2 * margin)
            for (i in batch.indices) {
                val x = margin + (i % columns) * cell + cell / 2
                val y = margin + (i / columns) * cell
                assertEquals(color(count - 1 - i), picture.getPixel(x, y + cell * 110 / 256))
                assertTrue((cell * 210 / 256..cell * 243 / 256).any { dy ->
                    (x - cell / 3..x + cell / 3).any { dx -> Color.red(picture.getPixel(dx, y + dy)) > 200 }
                })
            }
            val encoded = LocalAtlas.encode(picture, atlasLabels(batch, saved))
            picture.recycle()
            val id = book.append(thread, batch, encoded)
            val reopened = ChatStickerStore(app).page(thread, id)
            assertArrayEquals(encoded.artwork, reopened.artwork)
            assertEquals(batch.map { it.code }, reopened.labels.map { it.code })
            val decoded = stickerBitmap(reopened.artwork, MAX_ATLAS_SIDE)
            assertEquals(side, decoded.width)
            decoded.recycle()
        }
    }

    @Test fun partialBatchFailureRollsBackEveryPageAndRetryKeepsPreviousArtwork() = runBlocking {
        checkStagedPages(listOf(3, 2), listOf(9, 4, 5))
    }

    @Test fun automaticThirdPageFailureRollsBackBothFullPagesAndReleasesTemporaryStorage() = runBlocking {
        checkStagedPages(emptyList(), listOf(16, 16, 1))
    }

    private suspend fun checkStagedPages(choices: List<Int>, counts: List<Int>) {
        val book = ChatStickerStore(app)
        val items = List(counts.sum() + 1) { save(it) }
        book.addAll("A", items)
        val saved = items.associateBy { it.key }
        val batch = book.list("A")
        val old = batch.take(1)
        val oldImage = store.renderAtlas(old, saved, 4)
        val oldPage = LocalAtlas.encode(oldImage, atlasLabels(old, saved))
        oldImage.recycle()
        val first = book.append("A", old, oldPage)
        val next = batch.drop(1).reversed()
        val plan = arrangeAtlas(next, choices)
        assertEquals(counts, plan.map { it.entries.size })
        val labels = plan.map { atlasLabels(it.entries, saved) }
        val current = store.renderAtlas(plan[1].entries, saved, plan[1].columns)
        val before = book.list("A")
        val failed = runCatching {
            store.withAtlasPages(plan, saved, 1, current) { pages ->
                book.appendPages("A", next, pages.mapIndexed { i, page ->
                    if (i == 2) throw java.io.IOException("last page failed")
                    page
                })
            }
        }
        assertTrue(failed.exceptionOrNull() is java.io.IOException)
        assertTrue(app.cacheDir.listFiles().orEmpty().none { it.name.startsWith("atlas-") })
        assertEquals(before, ChatStickerStore(app).list("A"))
        assertArrayEquals(oldPage.artwork, book.page("A", first).artwork)
        store.withAtlasPages(plan, saved, 1, current) { pages ->
            val ids = book.appendPages("A", next, pages)
            assertEquals(3, ids.distinct().size)
            val cold = ChatStickerStore(app)
            assertEquals(labels, ids.map { cold.page("A", it).labels })
            assertTrue(ids.all { runCatching { cold.page("B", it) }.isFailure })
            assertArrayEquals(oldPage.artwork, cold.page("A", first).artwork)
            assertFalse(current.isRecycled)
            assertArrayEquals(LocalAtlas.encode(current, labels[1]).artwork, cold.page("A", ids[1]).artwork)
            cold.removePage("A", ids[1])
            assertEquals(plan[1].entries.toSet(), cold.list("A").filter { it.sheet == null }.toSet())
        }
        current.recycle()
        assertTrue(app.cacheDir.listFiles().orEmpty().none { it.name.startsWith("atlas-") })
    }

    @Test fun denseLocalArtworkLargerThanACursorWindowCanBeReadBack() {
        val book = ChatStickerStore(app)
        val item = save(9)
        book.add("A", item)
        val rng = kotlin.random.Random(55)
        val image = Bitmap.createBitmap(1024, 1024, Bitmap.Config.ARGB_8888)
        image.setPixels(IntArray(1024 * 1024) { rng.nextInt() or 0xff000000.toInt() }, 0, 1024, 0, 0, 1024, 1024)
        val entries = book.list("A")
        val original = LocalAtlas.encode(image, atlasLabels(entries, mapOf(item.key to item)))
        image.recycle()
        assertTrue(original.artwork.size > 2 * 1024 * 1024)
        val saved = book.append("A", entries, original)
        assertArrayEquals(original.artwork, ChatStickerStore(app).page("A", saved).artwork)
    }
}
