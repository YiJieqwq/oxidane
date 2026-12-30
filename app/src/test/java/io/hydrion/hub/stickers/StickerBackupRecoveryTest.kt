package io.hydrion.hub.stickers

import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import java.io.File
import java.nio.file.Files
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@Config(application = StickerDocuments::class, sdk = [35])
class StickerBackupRecoveryTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val to by lazy { isolatedShelf(app) }
    private val book by lazy { ChatStickerStore(to) }
    private val target by lazy { StickerStore(to) }
    private val db get() = stickerIndex(to)
    private val incoming by lazy {
        val from = isolatedShelf(app)
        val library = StickerStore(from)
        val sender = ChatStickerStore(from)
        // Reserve a different source zone so the recipient can keep its own first pack.
        val first = library.importImage(backupImage(Color.YELLOW))
        sender.add("seed", first)
        sender.forgetAsset(first.key)
        library.remove(first)
        val items = parseTelegramSet(DEFAULT_STICKER_PROVIDER, "my_pack", packResponse(4).toString()).items
        val added = listOf(0, 3).map { index ->
            library.install(items[index].item, backupImage(if (index==0) Color.RED else Color.BLUE,
                Bitmap.CompressFormat.WEBP_LOSSLESS), null)
        }
        added.forEach { StickerNotes(from).toggleFavorite(it.key) }
        sender.addAll("synthetic", added)
        File(from.cacheDir,"source.zip").also { library.packLibrary(it,sender) }
    }

    private fun preview(): StickerBackupPreview {
        val uri = Uri.parse("content://sticker-fixture/document/selected")
        shadowOf(app.contentResolver).registerInputStream(uri, incoming.readBytes().inputStream())
        return StickerBackup(to, ChatStickerStore(to)).preview(UUID.randomUUID().toString(), uri)
    }

    private class Interrupted : RuntimeException()

    // Stop between real publication steps. Do not run StickerBackup.restore's in-memory
    // cleanup. Close the SQLite transaction, discard the publisher and reopen from disk.
    private fun stopAfter(moved: Int, committed: Boolean = false): List<BackupSticker> {
        val fresh = StickerStore(to)
        val stage = Files.createTempDirectory(to.noBackupFilesDir.toPath(), ".sticker-import-").toFile()
        val entries = fresh.unpackLibrary(incoming, stage=stage).entries
        check(entries.size == 2 && entries.all { it.address != null })
        synchronized(stickerShelfLock) {
            val publication = fresh.publication
            val id = publication.begin(stage, entries, book)
            check(book.readAddresses { it?.version } == 5)
            try {
                book.restoreAddresses(entries, id) {
                    entries.take(moved).forEach { publication.moveOriginal(it.item.key) }
                    if (!committed) throw Interrupted()
                    check(moved == entries.size)
                }
                check(committed)
            } catch (_: Interrupted) { check(!committed) }
            check(publication.active)
        }
        return entries
    }

    @Test fun firstRollbackLeavesAnInitializedEmptyIndexAndAUsablePreview() {
        val zero = preview()
        assertFalse(zero.conflict)
        assertFalse(db.exists())
        val entries = stopAfter(0)
        val cold = ChatStickerStore(to)
        cold.readAddresses {
            assertEquals(5, checkNotNull(it).version)
            assertTrue(it.stickerBackupAddresses(entries.map { row -> row.item.key }.toSet()).isEmpty())
        }
        val retry = preview()
        assertFalse(retry.conflict)
        assertTrue(target.load().isEmpty())
        StickerBackup(to, cold).restore(retry)
        assertEquals(entries.map { it.item }, StickerStore(to).load())
        assertTrue(preview().conflict)
        println("FRESH version=5 afterRollback=0 newPreview=available confirmed=2 repeated=blocked")
    }

    @Test fun emptyVersionZeroCanRecoverButUnrecognizedDatabasesArePreserved() {
        assertTrue(db.createNewFile())
        assertFalse(preview().conflict)
        assertEquals(0L, db.length())
        SQLiteDatabase.openDatabase(db.path, null, SQLiteDatabase.OPEN_READWRITE).use {
            it.beginTransaction()
            try {
                it.execSQL("CREATE TABLE provisional(value TEXT)")
                it.version = 5
            } finally { it.endTransaction() } // intentional rollback
            assertEquals(0, it.version)
            it.rawQuery("SELECT name FROM sqlite_master",null).use { c ->
                assertEquals(1,c.count)
                assertTrue(c.moveToFirst())
                assertEquals("android_metadata",c.getString(0))
            }
        }
        println("ANDROID legacy-rollback length=" + db.length() + " version=0 tables=[android_metadata]")
        assertFalse(preview().conflict)
        SQLiteDatabase.openDatabase(db.path, null, SQLiteDatabase.OPEN_READWRITE).use {
            it.execSQL("CREATE TABLE other(value TEXT)")
            it.execSQL("INSERT INTO other VALUES('keep')")
        }
        for (version in listOf(0, 3, 6)) {
            SQLiteDatabase.openDatabase(db.path,null,SQLiteDatabase.OPEN_READWRITE).use { it.version=version }
            assertThrows(IllegalStateException::class.java) { preview() }
            assertThrows(IllegalStateException::class.java) { book.prepareRestore("a".repeat(64)) }
            SQLiteDatabase.openDatabase(db.path,null,SQLiteDatabase.OPEN_READONLY).use { sql ->
                assertEquals(version, sql.version)
                sql.rawQuery("SELECT value FROM other",null).use { c -> assertTrue(c.moveToFirst()); assertEquals("keep",c.getString(0)) }
            }
        }
        assertTrue(target.load().isEmpty())
        println("LEGACY zeroByte=preview noWrite=true unrecognized=0,3,6 kept=3")
    }

    @Test fun interruptedFirstMoveIsHiddenAndColdWithdrawalProtectsExistingStickers() {
        val green = backupImage(Color.GREEN)
        val kept = target.importImage(green)
        StickerNotes(to).setCaption(kept.key, "retained")
        book.add("kept",kept)
        val before = book.list("kept")
        val entries = stopAfter(1)
        val key = entries.first().item.key
        val dir = target.root.resolve(key)
        assertTrue(dir.isDirectory)
        assertFalse(dir.resolve("item.json").exists())
        assertEquals(StickerNote(), StickerNotes(to).get(key))
        val keys = entries.map { it.item.key }.toSet()
        assertTrue(ChatStickerStore(to).readAddresses { it.stickerBackupAddresses(keys) }.isEmpty())
        // An unexpected extra file makes ownership uncertain. Do not reclaim it.
        val obstruction = dir.resolve("unrelated")
        obstruction.writeText("do not remove")
        assertEquals(listOf(kept), StickerStore(to).load())
        assertTrue(target.publication.active)
        assertEquals("do not remove", obstruction.readText())
        assertThrows(IllegalStateException::class.java) { preview() }
        assertTrue(obstruction.delete()) // remove only this fixture's sentinel
        val cold = StickerStore(to)
        assertEquals(listOf(kept), cold.load())
        assertFalse(dir.exists())
        assertFalse(cold.publication.active)
        assertFalse(preview().conflict)
        assertEquals(before, ChatStickerStore(to).list("kept"))
        assertArrayEquals(green, cold.original(kept).readBytes())
        assertEquals("retained", StickerNotes(to).caption(kept.key))
        println("INTERRUPTED moved=1/2 newCodes=0 uncertain=preserved coldVisible=1 oldCodeAndNote=retained retry=available")
    }

    @Test fun committedBatchIsCompletedOnColdReadWithoutReallocatingOrRestaging() {
        val entries=stopAfter(2,committed=true)
        assertTrue(entries.all { !target.root.resolve(it.item.key).resolve("item.json").exists() })
        val cold = StickerStore(to)
        assertEquals(entries.first().item,cold.find(entries.first().item.key))
        assertEquals(entries.map { it.item },cold.load())
        assertFalse(cold.publication.active)
        assertTrue(entries.all { StickerNotes(to).get(it.item.key).favorite })
        val reopened=ChatStickerStore(to)
        assertEquals(entries.associate { it.item.key to it.address },
            reopened.readAddresses { it.stickerBackupAddresses(entries.map { entry -> entry.item.key }.toSet()) })
        assertTrue(reopened.list("synthetic").isEmpty())
        assertTrue(preview().conflict)
        println("POSTCOMMIT installed=2 ids=2 favorites=2 stagedInChat=0 repeated=blocked")
    }

    @Test fun alreadyRenamedMetadataIsVerifiedBeforeRestoringOrderAfterInterruption() {
        val entries = stopAfter(2, committed = true)
        val rows = entries.map { target.root.resolve(it.item.key) }
        val times = to.noBackupFilesDir.resolve(".sticker-publish-v1/plan").readLines()
            .drop(1).map { it.split(' ')[1].toLong() }
        for (dir in rows) {
            val marker = checkNotNull(dir.listFiles()).single { it.name.startsWith(".item-") }
            Files.move(marker.toPath(), dir.resolve("item.json").toPath())
        }
        check(rows[0].setLastModified(times[0]))
        val later = times[0] + 2_000L
        check(rows[1].setLastModified(later))
        // Replacing a file after the rename must not grant ownership of the changed directory.
        val note = rows[1].resolve("note.json")
        val saved = note.readBytes()
        note.writeText("""{"caption":"preserve","favorite":true}""")
        assertThrows(IllegalStateException::class.java) { StickerStore(to).publication.settle() }
        assertEquals(later, rows[1].lastModified())
        assertEquals("preserve", StickerNotes(to).caption(entries[1].item.key))
        assertTrue(target.publication.active)
        note.writeBytes(saved) // undo the synthetic alteration only
        assertEquals(entries.map { it.item }, StickerStore(to).load())
        assertEquals(times, rows.map { it.lastModified() })
        assertFalse(target.publication.active)
        println("ORDER afterRename=interrupted alteredFolder=untouched verifiedOrder=restored")
    }

    private fun marker(dir: File) = checkNotNull(dir.listFiles()).single { it.name.startsWith(".item-") }

    @Test fun committedBatchWithEqualLengthReplacementKeepsBothOriginalsPrivate() =
        blockedBeforeRename(missing = false)

    @Test fun committedBatchWithMissingOriginalKeepsBothOriginalsPrivate() =
        blockedBeforeRename(missing = true)

    private fun blockedBeforeRename(missing: Boolean) {
        val kept = target.importImage(backupImage(Color.GREEN))
        val entries = stopAfter(2, committed = true)
        val dirs = entries.map { target.root.resolve(it.item.key) }
        val markers = dirs.map(::marker)
        val art = target.original(entries.last().item)
        val initial = art.readBytes()
        val held = File(to.cacheDir, "held.webp")
        val replacement = if (missing) null else {
            sequenceOf(Color.RED, Color.BLUE, Color.GREEN, Color.CYAN, Color.YELLOW, Color.MAGENTA)
                .map { backupImage(it, Bitmap.CompressFormat.WEBP_LOSSLESS) }
                .first { it.size == initial.size && !it.contentEquals(initial) }
                .also { target.validateMedia(entries.last().item, it, null) }
        }
        if (replacement == null) Files.move(art.toPath(), held.toPath()) else art.writeBytes(replacement)
        val cold = StickerStore(to)
        val refused = runCatching { cold.publication.settle() }.isFailure
        val visible = cold.load()
        println("P2-1 missing=$missing initial=${initial.size} injected=${replacement?.size} " +
            "refused=$refused markers=${markers.count { it.isFile }} newVisible=${visible.size - 1} " +
            "pending=${cold.publication.active}")
        assertTrue(refused)
        assertTrue(cold.publication.active)
        assertEquals(listOf(kept), visible)
        assertTrue(entries.all { cold.find(it.item.key) == null })
        assertTrue(markers.all { it.isFile })
        assertTrue(dirs.none { it.resolve("item.json").exists() })
        assertTrue(runCatching { preview() }.isFailure)
        // Restore only the synthetic fault. No second import or new address allocation.
        if (replacement == null) {
            assertFalse(art.exists())
            Files.move(held.toPath(), art.toPath())
        } else {
            assertArrayEquals(replacement, art.readBytes())
            art.writeBytes(initial)
        }
        assertEquals(entries.map { it.item }, StickerStore(to).load().filterNot { it == kept })
        assertFalse(cold.publication.active)
        assertArrayEquals(initial, art.readBytes())
    }

    @Test fun partialPublicationCannotExposeOrEditNotesUntilTheBatchCompletes() {
        val bytes = backupImage(Color.GREEN)
        val kept = target.importImage(bytes)
        book.add("kept", kept)
        val before = book.list("kept")
        val notes = StickerNotes(to)
        notes.setCaption(kept.key, "retained")
        val entries = stopAfter(2, committed = true)
        val key = entries.first().item.key
        val first = target.root.resolve(key)
        val note = first.resolve("note.json")
        val originalNote = note.readBytes()
        Files.move(marker(first).toPath(), first.resolve("item.json").toPath())
        val second = marker(target.root.resolve(entries.last().item.key))
        val held = File(to.cacheDir, "held-marker")
        Files.move(second.toPath(), held.toPath())

        val cold = StickerStore(to)
        val visible = cold.load()
        val found = cold.find(key)
        val favoriteRejected = runCatching { notes.toggleFavorite(key) }.isFailure
        val captionRejected = runCatching { StickerNotes(to).setCaption(key, "blocked") }.isFailure
        val unchanged = note.isFile && note.readBytes().contentEquals(originalNote)
        val paused = cold.publication.active
        assertEquals(kept, cold.find(kept.key))
        assertEquals("retained", notes.caption(kept.key))
        assertArrayEquals(bytes, cold.original(kept).readBytes())
        assertEquals(before, ChatStickerStore(to).list("kept"))

        Files.move(held.toPath(), second.toPath())
        val resumed = StickerStore(to).load()
        println("P2-2 newVisible=${visible.size - 1} found=${found != null} " +
            "favoriteRejected=$favoriteRejected captionRejected=$captionRejected unchanged=$unchanged " +
            "old=retained paused=$paused afterResume=${resumed.size - 1} pending=${cold.publication.active}")
        assertEquals(listOf(kept), visible)
        assertNull(found)
        assertTrue(paused && favoriteRejected && captionRejected && unchanged)
        assertFalse(cold.publication.active)
        assertEquals(entries.map { it.item }, resumed.filterNot { it == kept })
        assertArrayEquals(originalNote, note.readBytes())
        assertTrue(entries.all { notes.get(it.item.key).favorite })
        assertEquals(before, ChatStickerStore(to).list("kept"))
        assertFalse(notes.toggleFavorite(key).favorite)
        assertEquals("after", notes.setCaption(key, "after").caption)
        assertTrue(notes.get(entries.last().item.key).favorite)
    }
}
