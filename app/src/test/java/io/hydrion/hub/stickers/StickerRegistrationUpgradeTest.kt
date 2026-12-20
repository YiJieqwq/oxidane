package io.hydrion.hub.stickers

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.graphics.Bitmap
import io.hydrion.hub.model.AppRestoreStore
import io.hydrion.hub.model.Conversation
import io.hydrion.hub.model.ConversationSession
import io.hydrion.hub.model.Draft
import io.hydrion.hub.model.FakeGenerationRepository
import io.hydrion.hub.model.Message
import io.hydrion.hub.model.Role
import io.hydrion.hub.model.SavedWorkspace
import io.hydrion.hub.model.StickerMessenger
import io.hydrion.hub.model.StickerSendFailure
import io.hydrion.hub.model.decodeWorkspace
import io.hydrion.hub.model.encodeWorkspace
import io.hydrion.hub.model.replayStickers
import io.hydrion.hub.provider.ModelCatalog
import io.hydrion.hub.timeline.digest
import io.hydrion.hub.timeline.query
import java.io.ByteArrayOutputStream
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
class StickerRegistrationUpgradeTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val library by lazy { StickerStore(app) }

    private fun raw(block: (SQLiteDatabase) -> Unit) {
        val stores = AppRestoreStore.current(app)
        val file = File(app.noBackupFilesDir, stores.preference("chat-stickers-v1") + ".db")
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use(block)
    }

    private fun install(number: Int, identity: String = "file-$number"): Sticker {
        val art = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
        val data = ByteArrayOutputStream()
        try {
            art.eraseColor(0xff338800.toInt() + number)
            check(art.compress(Bitmap.CompressFormat.PNG, 100, data))
        } finally { art.recycle() }
        val item = Sticker(digest(identity.toByteArray()), "pack", "Pack", number, "tag-$number",
            StickerFormat.Png, 32, 32, data.size())
        return library.install(item, data.toByteArray(), null)
    }

    // A and B share assets but not staging order. Simulate v3 assigning the first
    // three slots by insertion, while the installed manifests retain 3,1,2.
    private fun legacyBook(): ChatStickerStore {
        val book = ChatStickerStore(app)
        val installed = listOf(3, 1, 2).map { install(it) }
        book.addAll("A", installed)
        book.addAll("B", installed.reversed())
        raw { db ->
            db.execSQL("UPDATE sticker SET slot=-slot")
            installed.forEachIndexed { index, item ->
                db.execSQL("UPDATE sticker SET slot=? WHERE asset=?", arrayOf<Any>(index + 1, item.key))
            }
        }
        return book
    }

    private suspend fun ChatStickerStore.register(thread: String): String {
        val batch = list(thread)
        val saved = library.load().associateBy { it.key }
        val image = library.renderAtlas(batch, saved)
        return try {
            val page = LocalAtlas.encode(image, atlasLabels(batch, saved))
            appendPages(thread, batch, sequenceOf(page), enable = true).single()
        } finally { image.recycle() }
    }

    @Test fun upgradingV97ReturnsLocalPreviewsToStagingWithoutGrantingAccess() = runBlocking {
        val book = legacyBook()
        val entries = book.list("A")
        val saved = library.load().associateBy { it.key }
        val image = library.renderAtlas(entries, saved)
        val id = try {
            book.append("A", entries, LocalAtlas.encode(image, atlasLabels(entries, saved)))
        } finally { image.recycle() }
        raw { db ->
            db.execSQL("DROP TABLE sheet_grant")
            db.execSQL("DROP TABLE sticker_event")
            db.version = 2
        }
        val upgraded = ChatStickerStore(app)
        assertTrue(upgraded.enabledPages("A", 0).isEmpty())
        assertFalse(upgraded.isEnabled("A", setOf(id)))
        assertEquals(entries.map { it.id }, upgraded.list("A").map { it.id })
        assertTrue(upgraded.list("A").all { !it.enabled && it.sheet == null })
        assertThrows(IllegalStateException::class.java) { upgraded.page("A", id) }
        raw { db ->
            assertEquals(4, db.version)
            db.query("SELECT 1 FROM sheet").use { assertFalse(it.moveToFirst()) }
        }
    }

    @Test fun unusedPermutedSlotsCanBeReassignedWithinTheSameZone() {
        val old = legacyBook()
        val a = old.list("A")
        val b = old.list("B")
        raw { it.version = 3 }
        val cold = ChatStickerStore(app)
        assertEquals(a.map { it.id }, cold.list("A").map { it.id })
        assertEquals(b.map { it.id }, cold.list("B").map { it.id })
        assertEquals(listOf("01-003", "01-001", "01-002"), cold.list("A").map { it.code })
        assertEquals(cold.list("A").reversed(), cold.list("B"))
        assertTrue(cold.listEnabled("A").isEmpty())
    }

    @Test fun oldRegistrationsAreRevokedAndOnlyFreshPagesCanBeShared() = runBlocking {
        val old = legacyBook()
        val page = old.register("A")
        val grants = old.access("A").grants
        val previous = old.list("A")
        val local = library.find(previous.first().key)!!
        val notes = StickerNotes(app)
        notes.setCaption(local.key, "private caption")
        notes.toggleFavorite(local.key)
        val sticker = library.messageSticker(previous.first(), local)
        val user = Message(role = Role.User, text = "draft", stickers = listOf(sticker))
        val journal = replayStickers(listOf("first"), old.enabledPages("A", MAX_ATLAS_BYTES),
            emptyMap(), true, notes::caption)
        old.appendStickerEvents("A", "first", journal.additions, grants)
        raw { it.version = 3 }

        val cold = ChatStickerStore(app)
        assertFalse(cold.isEnabled("A", grants))
        assertTrue(cold.listEnabled("A").isEmpty())
        assertTrue(cold.list("A").all { it.sheet == null && !it.enabled })
        assertEquals(previous.map { it.id }, cold.list("A").map { it.id })
        assertEquals(listOf("02-003", "02-001", "02-002"), cold.list("A").map { it.code })
        assertEquals(cold.list("A").reversed(), cold.list("B"))
        assertEquals(StickerNote("private caption", true), StickerNotes(app).get(local.key))
        assertEquals(local, library.find(local.key))
        assertThrows(IllegalStateException::class.java) { cold.setEnabled("A", page, true) }
        val records = cold.stickerEvents("A", setOf("first"))
        val withdrawal = replayStickers(listOf("first", "now"), emptyList(), records, true, notes::caption)
        assertEquals(setOf("now"), withdrawal.parts.keys)
        val notice = withdrawal.parts.getValue("now").single()
        assertNull(notice.artwork)
        assertTrue(notice.text.contains("remove_stickers"))
        assertTrue(notice.text.contains("01-001"))
        assertFalse(notice.text.contains("private caption"))

        val fresh = cold.register("A")
        val reopened = ChatStickerStore(app)
        assertTrue(reopened.access("A").grants.getValue(fresh) > grants.getValue(page))
        assertTrue(reopened.enabledPages("A", MAX_ATLAS_BYTES, grants.values.toSet()).isEmpty())
        assertTrue(reopened.listEnabled("B").isEmpty())
        val replay = replayStickers(listOf("first", "now"), reopened.enabledPages("A", MAX_ATLAS_BYTES),
            records, true, notes::caption)
        val replacement = replay.parts.getValue("now").single { it.artwork != null }
        assertTrue(replacement.text.contains("02-003"))
        assertTrue(replacement.text.contains("private caption"))
        assertFalse(replacement.text.contains("01-001"))
        assertThrows(StickerSendFailure::class.java) {
            StickerMessenger(app, reopened).checkInput(reopened.access("A"), user, null, null)
        }
        assertEquals("01-001", sticker.code)
        val selected = library.messageSticker(reopened.listEnabled("A").first(), local)
        assertEquals(sticker.preview, selected.preview)
        StickerMessenger(app, reopened).checkInput(reopened.access("A"), user.copy(stickers = listOf(selected)), null, null)
    }

    @Test fun reRegisteringSameCodeCannotReviveALegacyDraft() = runBlocking {
        val thread = Conversation()
        val old = ChatStickerStore(app)
        val item = install(1)
        old.add(thread.id, item)
        old.register(thread.id)
        val sticker = library.messageSticker(old.listEnabled(thread.id).single(), item)
        assertEquals("01-001", sticker.code)
        val draft = Draft("keep me", stickers = listOf(sticker))
        val saved = encodeWorkspace(SavedWorkspace(unsent = thread, drafts = mapOf(thread.id to draft)))
        saved.getJSONObject("drafts").getJSONObject(thread.id).remove("stickerRegistrations")
        val first = old.access(thread.id).grants.values.single()
        raw { it.version = 3 }

        val session = ConversationSession(this, FakeGenerationRepository {}, {})
        session.restore(decodeWorkspace(saved))
        val before = session.state.value
        val book = ChatStickerStore(app)
        val messenger = StickerMessenger(app, book)
        fun checkDraft() = messenger.checkDraft(
            session.prepareSend("local", emptyMap(), null, null)!!, ModelCatalog(emptyList()))
        assertThrows(StickerSendFailure::class.java) { checkDraft() }
        book.register(thread.id)
        val same = book.listEnabled(thread.id).single()
        assertEquals(sticker.stickerId, same.id)
        assertEquals(sticker.code, same.code)
        assertTrue(book.access(thread.id).grants.values.single() > first)
        assertThrows(StickerSendFailure::class.java) { checkDraft() }
        assertEquals("keep me", before.draft.text)
        assertEquals(sticker.preview, before.draft.stickers.single().preview)
        assertEquals(before, session.state.value)
    }

    @Test fun migrationInterruptionRestoresOldBytesSlotsAndGrantsTogether() = runBlocking {
        val old = legacyBook()
        val id = old.register("A")
        val before = old.page("A", id)
        raw { db ->
            db.version = 3
            db.execSQL("""CREATE TRIGGER stop_migration BEFORE UPDATE OF slot ON sticker WHEN OLD.slot=2
                BEGIN SELECT RAISE(ABORT, 'Second update'); END""")
        }
        assertThrows(SQLiteException::class.java) { ChatStickerStore(app).list("B") }
        raw { db ->
            assertEquals(3, db.version)
            db.query("SELECT image,names FROM sheet JOIN sheet_grant g ON g.sheet=id WHERE id=?", id).use {
                assertTrue(it.moveToFirst())
                assertArrayEquals(before.artwork, it.getBlob(0))
                assertEquals(before.nameTable(), it.getString(1))
            }
            db.query("SELECT count(*) FROM sticker WHERE zone=1 AND slot>0").use {
                assertTrue(it.moveToFirst())
                assertEquals(3, it.getInt(0))
            }
            db.execSQL("DROP TRIGGER stop_migration")
        }
        val cold = ChatStickerStore(app)
        assertTrue(cold.listEnabled("A").isEmpty())
        assertEquals(listOf(3, 1, 2), cold.list("A").map { it.slot })
        raw { db ->
            assertEquals(4, db.version)
            db.query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
        }
    }

    @Test fun aDeletedLegacyOriginalGetsItsManifestNumberWhenRestored() {
        val old = legacyBook()
        val removed = old.list("A").first()
        old.forgetAsset(removed.key)
        library.remove(library.find(removed.key)!!)
        raw { it.version = 3 }
        val cold = ChatStickerStore(app)
        assertEquals(listOf(1, 2), cold.list("A").map { it.slot })
        cold.add("A", install(3))
        assertEquals(removed.id, cold.list("A").last().id)
        assertEquals(listOf(1, 2, 3), cold.list("A").map { it.slot })
        assertEquals(1, cold.list("A").distinctBy { it.zone }.size)
    }

    @Test fun reinstallingAnOrphanCannotResurrectAnOldSelectionOrChangeAnotherChatsSheet() = runBlocking {
        val old = legacyBook()
        val missing = old.list("A").first()
        // Simulate a missing file with a stale selection in two windows.
        library.remove(library.find(missing.key)!!)
        raw { it.version = 3 }
        val cold = ChatStickerStore(app)
        assertEquals(listOf(1, 2), cold.list("A").map { it.slot })
        val repaired = install(3)
        assertTrue(cold.list("A").none { it.key == missing.key })
        assertTrue(cold.list("B").none { it.key == missing.key })
        assertTrue(cold.toggle("A", repaired).added)
        val id = cold.register("A")
        val image = cold.page("A", id)
        cold.add("B", repaired)
        assertEquals(missing.id, cold.list("B").last().id)
        assertEquals("02-003", cold.list("B").last().code)
        val page = cold.enabledPages("A", MAX_ATLAS_BYTES).single()
        assertEquals(image.labels, page.atlas.labels)
        assertArrayEquals(image.artwork, page.atlas.artwork)
    }

    @Test fun reinstallationAtANewPositionKeepsTheUuidAndReservesOldCodes() {
        val book = ChatStickerStore(app)
        val original = install(32)
        book.add("A", original)
        val first = book.list("A").single()
        book.forgetAsset(original.key)
        library.remove(original)
        val moved = install(5, "file-32")
        val replacement = install(32, "replacement")
        book.addAll("A", listOf(moved, replacement))
        val entries = ChatStickerStore(app).list("A")
        assertEquals(first.id, entries.first().id)
        assertEquals(listOf("01-005", "02-032"), entries.map { it.code })
        assertNotEquals(first.code, entries.last().code)
    }

    @Test fun twoRevisionsOfTheSameNumberNeverStealEachOthersAddress() {
        val book = ChatStickerStore(app)
        val items = listOf(install(32), install(32, "replacement"), install(5), install(5, "also new"))
        book.addAll("T", items)
        val entries = book.list("T")
        assertEquals(listOf("01-032", "02-032", "01-005", "02-005"), entries.map { it.code })
        assertEquals(items.map { it.key }, entries.map { it.key })
        book.addAll("U", items.reversed())
        assertEquals(entries.reversed(), ChatStickerStore(app).list("U"))
    }
}
