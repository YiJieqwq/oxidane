package io.hydrion.hub.stickers

import android.content.Context
import android.content.ContextWrapper
import android.database.sqlite.SQLiteConstraintException
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import io.hydrion.hub.timeline.digest
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.SQLiteMode

internal fun backupImage(color: Int, type: Bitmap.CompressFormat = Bitmap.CompressFormat.PNG): ByteArray {
    val image = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
    return try {
        image.eraseColor(color)
        ByteArrayOutputStream().also { check(image.compress(type, 100, it)) }.toByteArray()
    } finally { image.recycle() }
}

internal fun isolatedShelf(app: Context): Context = object : ContextWrapper(app) {
    private val base = Files.createTempDirectory(app.cacheDir.toPath(), "fixture-").toFile()
    override fun getNoBackupFilesDir() = base.resolve("private").apply { mkdirs() }
    override fun getCacheDir() = base.resolve("cache").apply { mkdirs() }
    override fun getFilesDir() = base.resolve("files").apply { mkdirs() }
    override fun getApplicationContext(): Context = this
}

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@Config(application = StickerDocuments::class, sdk = [35])
class StickerBackupTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val source by lazy { isolatedShelf(app) }
    private val target by lazy { isolatedShelf(app) }
    private val library by lazy { StickerStore(source) }
    private val installed by lazy { StickerStore(target) }
    private val sender by lazy { ChatStickerStore(source) }
    private val receiver by lazy { ChatStickerStore(target) }
    private val backups by lazy { StickerBackup(target, receiver) }
    private val read = Uri.parse("content://sticker-fixture/document/selected")
    private val write = Uri.parse("content://sticker-fixture/document/output")
    private val red by lazy { backupImage(Color.RED) }
    private val blue by lazy { backupImage(Color.BLUE) }
    private val cover by lazy { backupImage(Color.CYAN, Bitmap.CompressFormat.WEBP_LOSSLESS) }
    private val note = "  名称 🍂\nsecond line\n  "
    private val pack by lazy {
        val info = packResponse(4).put("title", "合成茶点 🍵")
        parseTelegramSet(DEFAULT_STICKER_PROVIDER, "my_pack", info.toString()).items.map { it.item }
    }

    private fun export(): ByteArray {
        val token = UUID.randomUUID().toString()
        val store = StickerBackup(source, sender)
        try {
            store.prepareExport(token)
            val out = ByteArrayOutputStream()
            shadowOf(app.contentResolver).registerOutputStream(write, out)
            store.export(token, write)
            return out.toByteArray()
        } finally { store.discard(token) }
    }

    private fun preview(data: ByteArray, uri: Uri = read): StickerBackupPreview {
        shadowOf(app.contentResolver).registerInputStream(uri, data.inputStream())
        return backups.preview(UUID.randomUUID().toString(), uri)
    }

    private fun entries(data: ByteArray): Map<String, ByteArray> = ZipInputStream(data.inputStream()).use { zip ->
        buildMap {
            while (true) {
                val member = zip.nextEntry ?: break
                put(member.name, zip.readBytes())
            }
        }
    }

    private fun modify(data: ByteArray, edit: MutableMap<String, ByteArray>.() -> Unit): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for ((name, bytes) in entries(data).toMutableMap().apply(edit)) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun changedManifest(data: ByteArray, edit: (JSONObject) -> Unit) = modify(data) {
        val json = JSONObject(getValue("library.json").decodeToString())
        edit(json)
        val bytes = json.toString().toByteArray()
        put("library.json", bytes)
        put("library.sha256", digest(bytes).toByteArray())
    }

    @Test fun mixedShelfRoundTripKeepsNamesMediaNotesAndAssignedIdsButNoChatAccess() {
        val local = library.importImage(red)
        val jpg = library.importImage(backupImage(Color.BLUE, Bitmap.CompressFormat.JPEG))
        val gif = library.importImage(android.util.Base64.decode("R0lGODlhAQABAIAAAAAAAP///ywAAAAAAQABAAACAUwAOw==", 0))
        val webp = library.install(pack[3], cover, null)
        val videoBytes = checkNotNull(javaClass.getResourceAsStream("/stickers/alpha.webm")).use { it.readBytes() }
        val video = library.install(pack[1].copy(width = 96, height = 96), videoBytes, cover)
        val tgs = ByteArrayOutputStream().also { out ->
            GZIPOutputStream(out).use { it.write("""{"layers":[]}""".toByteArray()) }
        }.toByteArray()
        val animated = library.install(pack[2], tgs, cover)
        val order = listOf(jpg, video, local, webp, gif, animated)
        order.forEachIndexed { i, item -> check(library.original(item).parentFile!!.setLastModified(1_700_000_000_000L - i * 1000L)) }
        val notes = StickerNotes(source)
        notes.setCaption(local.key, note)
        notes.toggleFavorite(local.key)
        notes.toggleFavorite(animated.key)
        notes.setCaption(webp.key, "🍊".repeat(320))
        val numbered = listOf(video, local, webp, jpg)
        sender.addAll("source-private-chat", numbered)
        val before = sender.list("source-private-chat")
        sender.appendPages("source-private-chat", before,
            sequenceOf(LocalAtlas(red, atlasLabels(before, library.load().associateBy { it.key }))), enable = true)
        val live = sender.list("source-private-chat")
        assertTrue(live.all { it.enabled })
        val zip = export()
        val files = entries(zip)
        assertEquals(10, files.size)
        val manifest = files.getValue("library.json").decodeToString()
        listOf("source-private-chat", "sheet", "grant", "thread", "https://", "fileId", "original_0",
            "thumbnailFileId", "candidate", live.first().sheet!!).forEach { assertFalse(manifest.contains(it)) }
        val inspected = preview(zip)
        assertEquals(2, inspected.packs.size)
        assertEquals(2, inspected.favorites)
        assertEquals(2, inspected.captions)
        assertEquals(order, inspected.manifest.entries.map { it.item })
        assertFalse(inspected.conflict)
        assertTrue(installed.load().isEmpty())
        assertFalse(target.noBackupFilesDir.resolve("chat-stickers-v1.db").exists())
        backups.restore(inspected)
        backups.discard(inspected.token)
        assertEquals(order, StickerStore(target).load())
        for (item in order) {
            assertArrayEquals(library.original(item).readBytes(), installed.original(item).readBytes())
            assertEquals(notes.get(item.key), StickerNotes(target).get(item.key))
            if (item.format.usePoster) assertArrayEquals(cover, installed.original(item).parentFile!!.resolve("poster.webp").readBytes())
        }
        val cold = ChatStickerStore(target)
        assertTrue(cold.list("source-private-chat").isEmpty())
        assertTrue(cold.access("source-private-chat").grants.isEmpty())
        assertEquals(live, sender.list("source-private-chat"))
        cold.addAll("another", numbered.reversed())
        assertEquals(before.reversed(), cold.list("another"))
        assertTrue(cold.list("another").none { it.enabled || it.sheet != null })
        println("MIXED originals=6 posters=2 packs=2 captions=2 favorites=2 issuedIds=4 grantsRestored=0")
    }

    @Test fun sameKeyOrChangedDestinationBlocksWholeArchiveAndKeepsPersonalNotes() {
        val shared = library.importImage(red)
        library.importImage(blue)
        StickerNotes(source).toggleFavorite(shared.key)
        val other = installed.importImage(backupImage(Color.GREEN))
        val data = export()
        val ready = preview(data)
        assertFalse(ready.conflict)
        installed.importImage(red)
        StickerNotes(target).setCaption(shared.key, note)
        assertThrows(StickerBackupConflict::class.java) { backups.restore(ready) }
        val blocked = preview(data)
        assertTrue(blocked.conflict)
        assertThrows(StickerBackupConflict::class.java) { backups.restore(blocked) }
        assertEquals(StickerNote(note, false), StickerNotes(target).get(shared.key))
        assertEquals(setOf(other, shared), installed.load().toSet())
        assertArrayEquals(red, installed.original(shared).readBytes())
    }

    @Test fun addressCollisionWithoutSharedArtworkIsRejectedAndRecheckedAtCommit() {
        val item = library.importImage(red)
        sender.add("source", item)
        val unrelated = installed.importImage(blue)
        val bytes = export()
        val inspected = preview(bytes)
        assertFalse(inspected.conflict)
        receiver.add("dest", unrelated)
        val prior = receiver.list("dest")
        assertThrows(StickerBackupConflict::class.java) { backups.restore(inspected) }
        assertTrue(preview(bytes).conflict)
        assertEquals(prior, receiver.list("dest"))
        assertEquals(listOf(unrelated), installed.load())
        assertEquals(1, receiver.readAddresses { it.stickerBackupAddresses(setOf(item.key, unrelated.key)) }.size)
    }

    @Test fun onlyVacatedIdenticalReservationsCanBeReusedAndNeverRestoreChatMembership() {
        val item = library.importImage(red)
        val nextEdition = library.install(pack.last(), cover, null)
        val previousEdition = library.install(nextEdition.copy(key = digest("previous".toByteArray())), cover, null)
        sender.addAll("sender", listOf(item, previousEdition, nextEdition))
        val before = sender.list("sender")
        assertNotEquals(before[1].code, before[2].code)
        val data = export()
        backups.restore(preview(data))
        receiver.addAll("recipient", listOf(item, previousEdition, nextEdition))
        assertEquals(before, receiver.list("recipient"))
        // A lost original alone must not reactivate an entry still registered in a chat.
        for (entry in installed.load()) installed.remove(entry)
        assertTrue(preview(data).conflict)
        assertEquals(before, receiver.list("recipient"))
        for (entry in before) receiver.forgetAsset(entry.key)
        val clean = preview(data)
        assertFalse(clean.conflict)
        backups.restore(clean)
        assertTrue(receiver.list("recipient").isEmpty())
        assertTrue(receiver.list("sender").isEmpty())
        receiver.addAll("new", listOf(nextEdition, previousEdition, item))
        assertEquals(before.reversed(), receiver.list("new"))
        println("RESERVATION same-number-editions=2 live=blocked vacant=restored restoredCandidates=0")
    }

    @Test fun commitFailureWithdrawsOnlyNewDirectoriesAndPreservesLocalNotesAndCodes() {
        val fresh = listOf(library.importImage(red), library.importImage(blue))
        sender.addAll("source", fresh)
        val data = export()
        val existing = installed.importImage(backupImage(Color.GREEN))
        StickerNotes(target).setCaption(existing.key, note)
        // Allocate the empty address book using the ordinary schema, then add a fixture-only
        // constraint checked by SQLite only at COMMIT, after both originals have been staged.
        receiver.addAll("create", emptyList())
        val db = target.noBackupFilesDir.resolve("chat-stickers-v1.db")
        SQLiteDatabase.openDatabase(db.path, null, SQLiteDatabase.OPEN_READWRITE).use {
            it.execSQL("""CREATE TABLE fixture_check(id TEXT REFERENCES sticker(uuid)
                DEFERRABLE INITIALLY DEFERRED)""")
            it.execSQL("""CREATE TRIGGER fixture_delay AFTER INSERT ON sticker BEGIN
                INSERT INTO fixture_check VALUES('unavailable'); END""")
        }
        val ready = preview(data)
        assertFalse(ready.conflict)
        val revision = StickerBackup.revision.value
        assertThrows(SQLiteConstraintException::class.java) { backups.restore(ready) }
        assertEquals(revision, StickerBackup.revision.value)
        assertEquals(listOf(existing), installed.load())
        assertEquals(setOf(existing.key), installed.root.list().orEmpty().toSet())
        assertEquals(StickerNote(note, false), StickerNotes(target).get(existing.key))
        assertTrue(target.noBackupFilesDir.list().orEmpty().none { it.startsWith(".sticker-import-") })
        receiver.readAddresses { db ->
            assertTrue(checkNotNull(db).stickerBackupAddresses(fresh.map { it.key }.toSet()).isEmpty())
            db.rawQuery("SELECT COUNT(*) FROM pack", null).use { check(it.moveToFirst()); assertEquals(0, it.getInt(0)) }
        }
        println("ROLLBACK deferred SQLite constraint, newOriginals=0 newCodes=0 retainedLocal=1")
    }

    @Test fun malformedOrIncompleteArchiveNeverOffersAPartialRestore() {
        val a = library.importImage(red)
        val b = library.install(pack[1], checkNotNull(javaClass.getResourceAsStream("/stickers/alpha.webm")).use { it.readBytes() }, cover)
        sender.addAll("source", listOf(a, b))
        val data = export()
        val existing = installed.importImage(blue)
        val bad = listOf(
            data.copyOf(data.size - 18),
            modify(data) { remove(keys.first { it.endsWith("poster.webp") }) },
            modify(data) { remove(keys.first { it.endsWith(".png") }) },
            modify(data) { put(keys.first { it.endsWith(".png") }, blue) },
            modify(data) { put("unexpected.txt", red) },
            modify(data) { put("library.sha256", "0".repeat(64).toByteArray()) },
            changedManifest(data) { it.put("version", 2) },
            changedManifest(data) { it.put("format", "chat") },
            changedManifest(data) { it.put("other", "not sticker metadata") },
            changedManifest(data) { it.getJSONArray("items").getJSONObject(0).remove("favorite") },
            changedManifest(data) { it.getJSONArray("items").getJSONObject(0).put("favorite", "true") },
            changedManifest(data) { it.getJSONArray("items").getJSONObject(0).put("caption", "🌻".repeat(321)) },
            changedManifest(data) { it.getJSONArray("items").getJSONObject(0).put("key", "../invalid") },
            changedManifest(data) { it.getJSONArray("items").getJSONObject(0).put("name", "different") },
            changedManifest(data) { val rows = it.getJSONArray("items"); rows.put(1, rows.getJSONObject(0)) },
            changedManifest(data) {
                val rows = it.getJSONArray("items")
                rows.getJSONObject(0).getJSONObject("address").put("id", rows.getJSONObject(1).getJSONObject("address").getString("id"))
            },
        )
        for ((i, bytes) in bad.withIndex()) {
            assertThrows("change $i", Exception::class.java) { preview(bytes) }
            assertEquals(listOf(existing), installed.load())
        }
        assertFalse(target.noBackupFilesDir.resolve("chat-stickers-v1.db").exists())
        println("INCOMPLETE rejected=" + bad.size + " retained=1")
    }

    @Test fun privateSnapshotSwapAndMissingOrUnreadableLocalDataStopBeforeCommit() {
        assertThrows(EmptyStickerShelf::class.java) { export() }
        val item = library.importImage(red)
        val first = preview(export())
        library.importImage(blue)
        val file = target.cacheDir.resolve("sticker-transfer/" + first.token + ".zip")
        file.writeBytes(export())
        assertThrows(IllegalArgumentException::class.java) { backups.restore(first) }
        assertTrue(installed.load().isEmpty())
        val folder = library.original(item).parentFile!!
        folder.resolve("note.json").writeText("not json")
        assertThrows(Exception::class.java) { export() }
        check(folder.resolve("note.json").delete())
        check(library.original(item).delete())
        assertThrows(Exception::class.java) { export() }
    }

    @Test fun onlyExplicitlyGrantedDocumentsAreAcceptedAndPackSharingRemainsSeparate() {
        val local = library.importImage(red)
        StickerNotes(source).setCaption(local.key, note)
        StickerNotes(source).toggleFavorite(local.key)
        val data = export()
        assertThrows(SecurityException::class.java) { preview(data, write) }
        val token = UUID.randomUUID().toString()
        val backup = StickerBackup(source, sender)
        backup.prepareExport(token)
        assertThrows(SecurityException::class.java) { backup.export(token, read) }
        backup.discard(token)
        val shared = ByteArrayOutputStream().also { library.writeOriginals(listOf(local), it, true) }.toByteArray()
        assertThrows(Exception::class.java) { preview(shared) }
        val json = entries(shared).getValue("stickers.json").decodeToString()
        assertFalse(json.contains("favorite") || json.contains("caption") || json.contains(local.key))
        assertTrue(installed.load().isEmpty())
    }
}
