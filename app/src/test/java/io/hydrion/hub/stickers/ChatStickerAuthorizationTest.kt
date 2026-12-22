package io.hydrion.hub.stickers

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.graphics.Bitmap
import io.hydrion.hub.model.AppRestoreStore
import io.hydrion.hub.model.Conversation
import io.hydrion.hub.model.HistoryChanges
import io.hydrion.hub.model.Message
import io.hydrion.hub.model.Role
import io.hydrion.hub.model.SavedWorkspace
import io.hydrion.hub.model.ThreadChatStore
import io.hydrion.hub.model.ThreadTransfer
import io.hydrion.hub.timeline.digest
import io.hydrion.hub.timeline.query
import java.io.File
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
class ChatStickerAuthorizationTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val stores get() = AppRestoreStore.current(app)
    private val allItems = List(33) { i ->
        Sticker(digest("item-$i".toByteArray()), "pack-${i % 2}", "Shared title", i + 1,
            "tag-$i", StickerFormat.Png, 32, 32, 1)
    }
    private val items = allItems.take(5)
    private val library = allItems.associateBy { it.key }

    private fun <T> raw(block: (SQLiteDatabase) -> T): T {
        val file = File(app.noBackupFilesDir, stores.preference("chat-stickers-v1") + ".db")
        return SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use(block)
    }

    private fun atlas(cells: List<ChatSticker>): LocalAtlas {
        val image = Bitmap.createBitmap(1024, 1024, Bitmap.Config.ARGB_8888)
        return try {
            image.eraseColor(0xff123400.toInt() + cells.first().slot)
            LocalAtlas.encode(image, atlasLabels(cells, library))
        } finally { image.recycle() }
    }

    private fun ChatStickerStore.save(thread: String, cells: List<ChatSticker>): String =
        append(thread, cells, atlas(cells))

    @Test fun repeatedTapUsesCommittedStateAndNeverDisablesAnUnconfirmedOrReplacedSheet() {
        val book = ChatStickerStore(app)
        val item = items.first()
        assertTrue(book.toggle("T", item).added)
        assertFalse(book.toggle("T", item).added)
        assertTrue(book.list("T").isEmpty())
        assertTrue(book.toggle("T", item).added)
        val prior = book.save("T", book.list("T"))
        book.setEnabled("T", prior, true)
        val confirm = checkNotNull(book.toggle("T", item).confirm)
        assertEquals(prior, confirm.sheet)
        assertTrue(book.listEnabled("T").isNotEmpty())
        book.removePage("T", prior)
        val current = book.save("T", book.list("T"))
        book.setEnabled("T", current, true)
        book.removeSticker("T", item.key, confirmedSheet = confirm.sheet)
        assertEquals(current, book.listEnabled("T").single().sheet)
        book.removeSticker("T", item.key, confirmedSheet = current)
        assertTrue(book.list("T").isEmpty())
    }

    @Test fun onlyCommittedCandidateAndGrantChangesReportSuccess() {
        val book = ChatStickerStore(app)
        val item = items.first()
        val added = book.toggle("T", item)
        assertTrue(added.added && !added.removed)
        val removed = book.toggle("T", item)
        assertTrue(removed.removed && !removed.added)
        assertFalse(book.removeSticker("T", item.key))

        book.addAll("T", items.take(3))
        val cells = book.list("T")
        val page = book.save("T", cells.take(1))
        assertTrue(book.setEnabled("T", page, true))
        assertFalse(book.setEnabled("T", page, true))
        val pending = book.toggle("T", item)
        assertEquals(page, pending.confirm?.sheet)
        assertFalse(pending.added || pending.removed)
        assertFalse(book.removeSticker("T", item.key, confirmedSheet = "obsolete"))
        assertTrue(book.setEnabled("T", page, false))
        assertFalse(book.setEnabled("T", page, false))

        val ids = cells.map { it.id }.toSet()
        assertTrue(book.remove("T", ids))
        assertFalse(book.remove("T", ids))
        assertTrue(book.removeSticker("T", item.key, confirmedSheet = page))
        assertTrue(book.list("T").isEmpty())
    }

    @Test fun batchUsesStableKeysAndRollsBackAllTablesOnTheSecondInsert() {
        val book = ChatStickerStore(app)
        assertEquals(0, book.addAll("T", emptyList()))
        raw { db ->
            db.execSQL("""CREATE TRIGGER stop_batch BEFORE INSERT ON candidate
                WHEN (SELECT count(*) FROM candidate)=1 BEGIN SELECT RAISE(ABORT, 'Second entry'); END""")
        }
        assertThrows(SQLiteException::class.java) { book.addAll("T", items) }
        raw { db ->
            for (table in listOf("pack", "sticker", "candidate")) {
                db.query("SELECT 1 FROM $table").use { assertFalse(it.moveToFirst()) }
            }
            db.execSQL("DROP TRIGGER stop_batch")
        }
        assertEquals(5, book.addAll("T", items.take(1) + items + items.reversed()))
        assertEquals(0, book.addAll("T", items.map { it.copy(number = 99) }))
        val entries = book.list("T")
        assertEquals(items.map { it.key }, entries.map { it.key })
        assertEquals(listOf("01-001", "02-002", "01-003", "02-004", "01-005"), entries.map { it.code })
        assertEquals(5, book.addAll("U", items.reversed()))
        assertEquals(entries.reversed(), book.list("U"))
        assertTrue(entries.none { it.enabled })
        assertTrue(book.listEnabled("T").isEmpty())
    }

    @Test fun grantsAreAtomicInActivationOrderAndBoundedByTotalOriginalPngBytes() {
        val book = ChatStickerStore(app)
        book.addAll("T", items)
        book.addAll("U", items)
        val cells = book.list("T")
        val a = book.save("T", cells.take(2).reversed())
        val b = book.save("T", cells.drop(2).take(2))
        val c = book.save("T", cells.takeLast(1))
        val other = book.save("U", book.list("U"))
        assertFalse(book.isEnabled("T", emptySet()))
        assertThrows(IllegalStateException::class.java) { book.setEnabled("T", listOf(b, other), true) }
        assertTrue(book.listEnabled("T").isEmpty())
        book.setEnabled("T", listOf(b, a, b), true)
        book.setEnabled("T", c, true)
        book.setEnabled("T", b, true)
        assertTrue(book.isEnabled("T", setOf(a, c)))
        assertFalse(book.isEnabled("U", setOf(a)))
        assertFalse(book.isEnabled("T", setOf(a, other)))
        assertThrows(IllegalStateException::class.java) { book.setEnabled("T", listOf(b, other), false) }
        val order = listOf(b, a, c)
        val bytes = order.sumOf { book.page("T", it).artwork.size }
        assertThrows(IllegalStateException::class.java) { book.enabledPages("T", bytes - 1) }
        val reopened = ChatStickerStore(app)
        val pages = reopened.enabledPages("T", bytes)
        val grants = pages.associate { it.id to it.grant }
        assertTrue(pages.zipWithNext().all { (x, y) -> x.grant < y.grant })
        assertTrue(reopened.matchesGrants("T", grants))
        assertTrue(reopened.isEnabled("T", grants - b))
        assertFalse(reopened.matchesGrants("T", grants - b))
        assertEquals(order, pages.map { it.id })
        assertEquals(pages.flatMap { it.entries }, reopened.listEnabled("T"))
        assertEquals(listOf(2, 3, 1, 0, 4).map { items[it].key }, reopened.listEnabled("T").map { it.key })
        assertTrue(reopened.list("T").all { it.enabled })
        assertTrue(reopened.list("U").none { it.enabled })
        reopened.setEnabled("T", b, true)
        assertTrue(book.matchesGrants("T", grants))
        reopened.setEnabled("T", b, false)
        assertFalse(book.isEnabled("T", setOf(a, b)))
        reopened.setEnabled("T", b, true)
        assertFalse(book.isEnabled("T", grants))
        assertFalse(book.matchesGrants("T", grants))
        assertTrue(book.isEnabled("T", grants.keys))
        assertEquals(listOf(a, c, b), book.enabledPages("T", bytes).map { it.id })
    }

    @Test fun explicitSaveAndEnableRollsBackPagesAndGrantsTogether() =
        checkAtomicEnable(items, 3)

    @Test fun largeBatchRollsBackPagesAndGrantsTogetherWhenTheSecondGrantFails() =
        checkAtomicEnable(allItems, 16)

    private fun checkAtomicEnable(selected: List<Sticker>, pageSize: Int) {
        val book = ChatStickerStore(app)
        book.addAll("T", selected)
        val batch = book.list("T").reversed()
        val pages = batch.chunked(pageSize).map(::atlas)
        assertThrows(IllegalArgumentException::class.java) {
            book.appendPages("T", batch + batch.first(), pages.asSequence() + atlas(batch.take(1)), enable = true)
        }
        assertThrows(IllegalArgumentException::class.java) {
            book.appendPages("T", emptyList(), emptySequence(), enable = true)
        }
        raw { db ->
            db.execSQL("""CREATE TRIGGER refuse_grant BEFORE INSERT ON sheet_grant
                WHEN (SELECT count(*) FROM sheet_grant)=1 BEGIN SELECT RAISE(ABORT, 'Second grant'); END""")
        }
        assertThrows(SQLiteException::class.java) {
            book.appendPages("T", batch, pages.asSequence(), enable = true)
        }
        assertEquals(batch, book.list("T").reversed())
        assertTrue(book.matchesGrants("T", emptyMap()))
        raw { db ->
            db.query("SELECT 1 FROM sheet").use { assertFalse(it.moveToFirst()) }
            db.execSQL("DROP TRIGGER refuse_grant")
        }
        val ids = book.appendPages("T", batch, pages.asSequence(), enable = true)
        val granted = ChatStickerStore(app).enabledPages("T", MAX_ATLAS_BYTES)
        assertEquals(ids, granted.map { it.id })
        assertEquals(batch, granted.flatMap { it.entries }.map {
            it.copy(sheet = null, enabled = false)
        })
        pages.zip(granted).forEach { (expected, actual) ->
            assertArrayEquals(expected.artwork, actual.atlas.artwork)
            assertEquals(expected.labels, actual.atlas.labels)
        }
    }

    @Test fun eventsAreScopedDeduplicatedAndSavedOnlyForTheExactActivationSnapshot() {
        val book = ChatStickerStore(app)
        assertTrue(book.stickerEvents("T", setOf("a")).isEmpty())
        book.appendStickerEvents("T", "a", emptyList(), emptyMap())
        assertTrue(book.matchesGrants("T", emptyMap()))
        assertFalse(File(app.noBackupFilesDir, stores.preference("chat-stickers-v1") + ".db").exists())
        book.addAll("T", items)
        val id = book.save("T", book.list("T"))
        book.setEnabled("T", id, true)
        val grants = book.enabledPages("T", MAX_ATLAS_BYTES).associate { it.id to it.grant }
        val added = """{"page":"$id"}"""
        val updated = """{"code":"01-001","note":"updated"}"""
        val removed = """{"removed":"$id"}"""
        raw { db ->
            db.execSQL("""CREATE TRIGGER stop_events BEFORE INSERT ON sticker_event
                WHEN (SELECT count(*) FROM sticker_event)=1 BEGIN SELECT RAISE(ABORT, 'Second event'); END""")
        }
        assertThrows(SQLiteException::class.java) {
            book.appendStickerEvents("T", "a", listOf(added, updated), grants)
        }
        assertTrue(book.stickerEvents("T", setOf("a")).isEmpty())
        raw { db -> db.execSQL("DROP TRIGGER stop_events") }
        book.appendStickerEvents("T", "a", listOf(added, updated, added), grants)
        book.appendStickerEvents("T", "a", listOf(added, updated), grants)
        book.appendStickerEvents("T", "b", listOf(added), grants)
        assertThrows(IllegalStateException::class.java) {
            book.appendStickerEvents("T", "a", listOf(removed), emptyMap())
        }
        book.setEnabled("T", id, false)
        book.setEnabled("T", id, true)
        assertThrows(IllegalStateException::class.java) {
            book.appendStickerEvents("T", "stale", listOf(added), grants)
        }
        book.removePage("T", id)
        assertTrue(book.matchesGrants("T", emptyMap()))
        book.appendStickerEvents("T", "a", listOf(removed), emptyMap())
        assertThrows(IllegalArgumentException::class.java) {
            book.appendStickerEvents("T", "a", listOf("""{"note":"${"例".repeat(22_000)}"}"""), emptyMap())
        }
        val cold = ChatStickerStore(app)
        val anchors = (0..1200).mapTo(linkedSetOf("a")) { "unused-$it" } + listOf("b", "stale")
        assertEquals(mapOf("a" to listOf(added, updated, removed), "b" to listOf(added)), cold.stickerEvents("T", anchors))
        assertEquals(mapOf("b" to listOf(added)), cold.stickerEvents("T", setOf("b")))
        assertTrue(cold.stickerEvents("U", anchors).isEmpty())
        cold.appendStickerEvents("U", "a", listOf(updated), emptyMap())
        cold.forgetThreads(setOf("T"))
        assertTrue(cold.stickerEvents("T", anchors).isEmpty())
        assertEquals(mapOf("a" to listOf(updated)), cold.stickerEvents("U", anchors))
    }

    @Test fun bulkRemovalRevokesOnlyTouchedPagesAndParksUnselectedSiblingsInThisChat() {
        val book = ChatStickerStore(app)
        val batch = allItems.take(7)
        book.addAll("T", batch)
        book.addAll("U", batch)
        val cells = book.list("T")
        val active = book.save("T", cells.take(3).reversed())
        val local = book.save("T", cells.subList(3, 5))
        val kept = book.save("T", listOf(cells[5]))
        val other = book.save("U", book.list("U").take(3))
        book.setEnabled("T", listOf(active, kept), true)
        book.setEnabled("U", other, true)
        val otherBefore = book.list("U")
        val grant = book.access("T").grants.getValue(kept)
        val sealed = book.page("T", kept)
        val shown = book.list("T", inPageOrder = true)
        assertEquals(listOf(active, active, active, local, local, kept, null), shown.map { it.sheet })
        assertTrue(book.removeSelection("T", listOf(shown[0], shown[3], shown[6], shown[2])))

        val cold = ChatStickerStore(app)
        assertEquals(listOf(cells[1], cells[4], shown[5]), cold.list("T"))
        assertEquals(mapOf(kept to grant), cold.access("T").grants)
        assertArrayEquals(sealed.artwork, cold.page("T", kept).artwork)
        for (id in listOf(active, local)) assertThrows(IllegalStateException::class.java) { cold.page("T", id) }
        assertEquals(otherBefore, cold.list("U"))
        assertTrue(cold.isEnabled("U", setOf(other)))
    }

    @Test fun staleOrForeignRemovalDoesNotTouchEvenTheUnchangedRows() {
        val book = ChatStickerStore(app)
        val peer = ChatStickerStore(app)
        book.addAll("T", items)
        book.addAll("U", items)
        fun reject(rows: List<ChatSticker>) {
            val before = peer.list("T")
            val grants = peer.access("T").grants
            assertFalse(book.removeSelection("T", rows))
            assertEquals(before, peer.list("T"))
            assertEquals(grants, peer.access("T").grants)
        }
        val pending = book.list("T")
        val other = book.list("U")
        assertEquals(pending, other)
        reject(emptyList())
        reject(listOf(pending.first(), pending.first()))
        reject(listOf(pending.first(), other.last()))
        reject(listOf(pending.first(), pending.last().copy()))
        val pair = listOf(pending.last(), pending.first())
        val sheet = peer.save("T", pending.take(2))
        reject(pair)
        val local = listOf(pending.last(), book.list("T").first())
        peer.setEnabled("T", sheet, true)
        reject(local)
        val granted = listOf(pending.last(), book.list("T").first())
        peer.setEnabled("T", sheet, false)
        reject(granted)
        peer.setEnabled("T", sheet, true)
        reject(granted)
        val renewed = listOf(pending.last(), book.list("T").first())
        peer.removePage("T", sheet)
        val replacement = peer.save("T", pending.take(2))
        peer.setEnabled("T", replacement, true)
        reject(renewed)
        val latest = listOf(pending.last(), book.list("T").first())
        peer.remove("T", setOf(pending.last().id))
        reject(latest)
        assertEquals(other, book.list("U"))
    }

    @Test fun aPeerReaddingTheOnlyStickerCannotInheritAnOldRemovalOrRegistration() {
        val window = ChatStickerStore(app)
        val peer = ChatStickerStore(app)
        val item = items.first()
        window.add("T", item)
        val selected = window.list("T")
        assertTrue(peer.toggle("T", item).removed)
        assertTrue(peer.toggle("T", item).added)
        val replacement = peer.list("T")
        assertEquals(selected, replacement) // Same public sticker, pack and code.
        assertFalse(window.removeSelection("T", selected))
        assertThrows(IllegalArgumentException::class.java) {
            window.appendPages("T", selected, sequenceOf(atlas(selected)), enable = true)
        }
        assertTrue(window.access("T").grants.isEmpty())
        assertEquals(replacement, window.list("T"))
        assertTrue(ChatStickerStore(app).removeSelection("T", replacement))
        assertTrue(peer.list("T").isEmpty())
    }

    @Test fun aReaddedTailRejectsTheWholeOldBatchBeforeRevokingAnyGrant() {
        val window = ChatStickerStore(app)
        val peer = ChatStickerStore(app)
        window.addAll("T", items)
        val sheet = window.save("T", window.list("T").take(2))
        window.setEnabled("T", sheet, true)
        val before = window.access("T").grants
        val selected = window.list("T")
        assertTrue(peer.removeSelection("T", peer.list("T").takeLast(2)))
        assertEquals(2, peer.addAll("T", items.takeLast(2)))
        val replacement = peer.list("T")
        assertEquals(selected, replacement)
        assertFalse(window.removeSelection("T", selected))
        assertEquals(replacement, window.list("T"))
        assertEquals(before, window.access("T").grants)
        assertTrue(window.removeSelection("T", selected.subList(2, 3)))
        assertTrue(window.removeSelection("T", replacement.takeLast(2)))
        assertEquals(selected.take(2), peer.list("T"))
    }

    @Test fun aSheetConfirmationCannotRevokeANewerGrantOfTheSamePage() {
        val window = ChatStickerStore(app)
        val peer = ChatStickerStore(app)
        val item = items.first()
        window.add("T", item)
        val sheet = window.save("T", window.list("T"))
        window.setEnabled("T", sheet, true)
        val pending = checkNotNull(window.toggle("T", item).confirm)
        peer.setEnabled("T", sheet, false)
        peer.setEnabled("T", sheet, true)
        assertFalse(window.removeSelection("T", listOf(pending)))
        assertTrue(peer.isEnabled("T", setOf(sheet)))
        val fresh = checkNotNull(window.toggle("T", item).confirm)
        assertTrue(window.removeSelection("T", listOf(fresh)))
        assertTrue(peer.list("T").isEmpty())
    }

    // Recreate the v105 table, including its ordinary INTEGER PRIMARY KEY.
    private fun restoreV4Table() {
        raw { db ->
            db.execSQL("ALTER TABLE candidate RENAME TO original")
            db.execSQL("""CREATE TABLE candidate(seq INTEGER PRIMARY KEY, thread TEXT NOT NULL,
                sticker TEXT NOT NULL REFERENCES sticker(uuid), UNIQUE(thread,sticker))""")
            db.execSQL("ALTER TABLE candidate ADD COLUMN sheet TEXT REFERENCES sheet(id) ON DELETE SET NULL")
            db.execSQL("INSERT INTO candidate(seq,thread,sticker,sheet) SELECT seq,thread,sticker,sheet FROM original")
            db.execSQL("DROP TABLE original")
            db.execSQL("CREATE INDEX candidate_sheet ON candidate(sheet)")
            db.version = 4
        }
    }

    @Test fun v4UpgradeKeepsExistingRowsPagesGrantsAndEventsButNeverReusesTheLastRow() {
        val original = ChatStickerStore(app)
        original.addAll("T", items)
        original.addAll("U", items)
        val sheet = original.save("T", original.list("T").take(2).reversed())
        original.setEnabled("T", sheet, true)
        val grants = original.access("T").grants
        val page = original.page("T", sheet)
        val old = original.list("T")
        val other = original.list("U")
        original.appendStickerEvents("T", "a", listOf("event"), grants)
        restoreV4Table()
        val current = ChatStickerStore(app)
        assertEquals(old, current.list("T"))
        assertEquals(other, current.list("U"))
        assertEquals(grants, current.access("T").grants)
        assertEquals(mapOf("a" to listOf("event")), current.stickerEvents("T", setOf("a")))
        assertArrayEquals(page.artwork, current.page("T", sheet).artwork)
        assertEquals(page.nameTable(), current.page("T", sheet).nameTable())
        val selected = current.list("U")
        assertTrue(current.removeSelection("U", selected.takeLast(1)))
        val reopened = ChatStickerStore(app)
        reopened.add("U", items.last())
        assertFalse(current.removeSelection("U", selected))
        assertEquals(other, current.list("U"))
        assertTrue(reopened.removeSelection("T", old.take(1)))
        assertNull(current.list("T").first().sheet)
        assertTrue(current.access("T").grants.isEmpty())
        raw { db ->
            assertEquals(5, db.version)
            db.query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
        }
    }

    @Test fun v4UpgradeRollsBackTheTableSwapAndCanRetryAfterAnIndexConflict() {
        val original = ChatStickerStore(app)
        original.addAll("T", items)
        val sheet = original.save("T", original.list("T").take(2))
        original.setEnabled("T", sheet, true)
        val grants = original.access("T").grants
        val page = original.page("T", sheet)
        val old = original.list("T")
        restoreV4Table()
        fun rows(db: SQLiteDatabase) =
            db.query("SELECT seq,thread,sticker,sheet FROM candidate ORDER BY seq").use { cursor ->
                buildList {
                    while (cursor.moveToNext()) add(List(4) { if (cursor.isNull(it)) null else cursor.getString(it) })
                }
            }
        val before = raw { db ->
            // Fail only after copying rows, dropping the original table and renaming its replacement.
            db.execSQL("DROP INDEX candidate_sheet")
            db.execSQL("CREATE INDEX candidate_sheet ON sticker(asset)")
            rows(db)
        }
        assertThrows(SQLiteException::class.java) { ChatStickerStore(app).list("T") }
        raw { db ->
            assertEquals(4, db.version)
            assertEquals(before, rows(db))
            db.query("SELECT sql FROM sqlite_master WHERE name='candidate'").use {
                assertTrue(it.moveToFirst())
                assertFalse(it.getString(0).contains("AUTOINCREMENT", ignoreCase = true))
            }
            db.query("SELECT seq FROM sheet_grant WHERE sheet=?", sheet).use {
                assertTrue(it.moveToFirst())
                assertEquals(grants.getValue(sheet), it.getLong(0))
            }
            db.query("SELECT image,names FROM sheet WHERE id=?", sheet).use {
                assertTrue(it.moveToFirst())
                assertArrayEquals(page.artwork, it.getBlob(0))
                assertEquals(page.nameTable(), it.getString(1))
            }
            db.execSQL("DROP INDEX candidate_sheet")
            db.execSQL("CREATE INDEX candidate_sheet ON candidate(sheet)")
        }
        val retried = ChatStickerStore(app)
        assertEquals(old, retried.list("T"))
        assertEquals(grants, retried.access("T").grants)
        assertArrayEquals(page.artwork, retried.page("T", sheet).artwork)
        assertTrue(retried.removeSelection("T", old.takeLast(1)))
        raw { assertEquals(5, it.version) }
    }

    @Test fun bulkRemovalAcceptsMoreThanOneBindWindowAndRejectsAPendingRowReplacedAtANewPosition() {
        val book = ChatStickerStore(app)
        val many = List(1001) { index ->
            items.first().copy(key = digest("many-$index".toByteArray()), number = index + 1)
        }
        assertEquals(many.size, book.addAll("T", many))
        val old = book.list("T")
        assertTrue(book.remove("T", setOf(old.first().id)))
        book.add("T", many.first())
        val current = book.list("T")
        assertEquals(old.first(), current.last())
        assertFalse(book.removeSelection("T", old))
        assertEquals(current, book.list("T"))
        assertTrue(book.removeSelection("T", current))
        assertTrue(book.list("T").isEmpty())
    }

    @Test fun failedBulkRemovalRollsBackDeletedCandidatesPagesAndGrants() {
        val book = ChatStickerStore(app)
        book.addAll("T", items)
        val id = book.save("T", book.list("T").take(2))
        book.setEnabled("T", id, true)
        val rows = book.list("T")
        val grants = book.access("T").grants
        val original = book.page("T", id)
        raw { db ->
            db.execSQL("""CREATE TRIGGER refuse_delete BEFORE DELETE ON candidate
                WHEN (SELECT count(*) FROM candidate)=4 BEGIN SELECT RAISE(ABORT, 'Second deletion'); END""")
        }
        assertThrows(SQLiteException::class.java) { book.removeSelection("T", listOf(rows[0], rows[3])) }
        val cold = ChatStickerStore(app)
        assertEquals(rows, cold.list("T"))
        assertEquals(grants, cold.access("T").grants)
        assertArrayEquals(original.artwork, cold.page("T", id).artwork)
    }

    @Test fun removingOneCellRevokesItsEntirePageOnlyHereAndRestoresSiblingsAsPending() {
        val book = ChatStickerStore(app)
        book.addAll("T", items)
        book.addAll("U", items)
        val cells = book.list("T")
        val first = book.save("T", cells.take(3))
        val kept = book.save("T", cells.drop(3))
        val other = book.save("U", book.list("U").take(3))
        book.setEnabled("T", listOf(first, kept), true)
        book.setEnabled("U", other, true)
        val current = book.page("T", kept)
        val untouched = book.list("U")
        book.removeSticker("T", items[1].key)
        val cold = ChatStickerStore(app)
        assertFalse(cold.isEnabled("T", setOf(first)))
        assertThrows(IllegalStateException::class.java) { cold.page("T", first) }
        assertThrows(IllegalStateException::class.java) { cold.setEnabled("T", first, true) }
        assertEquals(listOf(cells[0], cells[2]), cold.list("T").filter { it.sheet == null })
        val remaining = cold.enabledPages("T", MAX_ATLAS_BYTES).single()
        assertEquals(kept, remaining.id)
        assertArrayEquals(current.artwork, remaining.atlas.artwork)
        assertEquals(untouched, cold.list("U"))
        assertTrue(cold.isEnabled("U", setOf(other)))
        cold.add("T", items[1])
        assertEquals(cells[1], cold.list("T").last())
        cold.removeSticker("T", items[1].key)
        assertTrue(cold.list("T").none { it.key == items[1].key })
        cold.forgetAsset(items[2].key)
        assertTrue(cold.listEnabled("U").isEmpty())
        assertTrue(cold.list("U").none { it.key == items[2].key || it.sheet != null })
        assertTrue(cold.isEnabled("T", setOf(kept)))
    }

    @Test fun incompleteOrForeignMembershipAndDamagedPngCannotBeShared() {
        val book = ChatStickerStore(app)
        book.addAll("T", items)
        val cells = book.list("T")
        val id = book.save("T", cells.take(2))
        book.setEnabled("T", id, true)
        raw { db -> db.execSQL("UPDATE candidate SET sheet=NULL WHERE sticker=?", arrayOf(cells[0].id)) }
        assertFalse(book.isEnabled("T", setOf(id)))
        assertThrows(IllegalStateException::class.java) { book.enabledPages("T", MAX_ATLAS_BYTES) }
        assertThrows(IllegalStateException::class.java) { book.listEnabled("T") }
        book.setEnabled("T", id, false)
        assertThrows(IllegalStateException::class.java) { book.setEnabled("T", id, true) }
        raw { db ->
            db.execSQL("UPDATE candidate SET sheet=?,thread='foreign' WHERE sticker=?", arrayOf(id, cells[0].id))
        }
        assertThrows(IllegalStateException::class.java) { book.setEnabled("T", id, true) }
        val intact = book.save("T", cells.drop(2))
        book.setEnabled("T", intact, true)
        raw { db -> db.execSQL("UPDATE sheet SET image=zeroblob(length(image)) WHERE id=?", arrayOf(intact)) }
        assertThrows(IllegalStateException::class.java) { book.enabledPages("T", MAX_ATLAS_BYTES) }
    }

    @Test fun orphanedGrantCannotFollowADeletedThreadIntoAnIdenticalReimport() = runBlocking {
        val root = stores.threads(app.filesDir)
        val owner = ThreadChatStore(root)
        val chat = Conversation(id = "T", messages = listOf(Message(role = Role.User, text = "Synthetic")))
        assertTrue(owner.write(HistoryChanges().full(SavedWorkspace(history = listOf(chat)))))
        val first = ChatStickerStore(app, editor = owner)
        first.addAll("T", items)
        val id = first.save("T", first.list("T"))
        first.setEnabled("T", id, true)
        val oldGrants = first.enabledPages("T", MAX_ATLAS_BYTES).associate { it.id to it.grant }
        val oldSelection = first.list("T")
        first.appendStickerEvents("T", "a", listOf("""{"old":true}"""), oldGrants)
        val peer = ThreadChatStore(root)
        peer.load()
        val transfer = ThreadTransfer(app, peer)
        val archive = File(app.cacheDir, "sticker-owner.zip")
        transfer.export("T", archive.path)
        assertTrue(peer.write(HistoryChanges().full(SavedWorkspace())))
        // Leave the old grant physically present as if best-effort cleanup had failed.
        assertFalse(first.isEnabled("T", setOf(id)))
        assertEquals("T", transfer.importThread(archive.path).first.id)
        assertFalse(first.isEnabled("T", setOf(id)))
        assertFalse(first.matchesGrants("T", emptyMap()))
        assertThrows(IllegalStateException::class.java) { first.enabledPages("T", MAX_ATLAS_BYTES) }
        assertThrows(IllegalStateException::class.java) { first.stickerEvents("T", setOf("a")) }
        assertThrows(IllegalStateException::class.java) {
            first.appendStickerEvents("T", "a", listOf("""{"old":true}"""), oldGrants)
        }
        assertThrows(IllegalStateException::class.java) { first.setEnabled("T", id, true) }
        assertThrows(IllegalStateException::class.java) { first.removeSticker("T", items.first().key) }
        val restored = ChatStickerStore(app, editor = peer)
        assertTrue(restored.listEnabled("T").isEmpty())
        assertTrue(restored.stickerEvents("T", setOf("a")).isEmpty())
        restored.appendStickerEvents("T", "a", listOf("""{"new":true}"""), emptyMap())
        assertThrows(IllegalStateException::class.java) { restored.setEnabled("T", id, true) }
        restored.addAll("T", items)
        val replacement = restored.save("T", restored.list("T"))
        restored.setEnabled("T", replacement, true)
        assertFalse(first.removeSelection("T", oldSelection))
        assertFalse(restored.removeSelection("T", oldSelection))
        assertFalse(first.isEnabled("T", setOf(replacement)))
        assertFalse(restored.isEnabled("T", setOf(id)))
        restored.forgetThreads(setOf("T"))
        assertTrue(restored.isEnabled("T", setOf(replacement)))
        assertEquals(listOf("""{"new":true}"""), restored.stickerEvents("T", setOf("a"))["a"])
        raw { db ->
            db.query("SELECT body FROM sticker_event").use { rows ->
                assertTrue(rows.moveToFirst())
                assertEquals("""{"new":true}""", rows.getString(0))
                assertFalse(rows.moveToNext())
            }
            db.query("SELECT sheet FROM sheet_grant").use { rows ->
                assertTrue(rows.moveToFirst())
                assertEquals(replacement, rows.getString(0))
                assertFalse(rows.moveToNext())
            }
        }
    }
}
