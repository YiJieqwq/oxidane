package io.hydrion.hub.stickers

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseCorruptException
import io.hydrion.hub.model.AppRestoreStore
import io.hydrion.hub.model.StickerCleanup
import io.hydrion.hub.model.ThreadChatStore
import io.hydrion.hub.model.transaction
import io.hydrion.hub.timeline.digest
import io.hydrion.hub.timeline.query
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.UUID

private const val MAX_STICKER_EVENT_BYTES = 64 * 1024

internal fun stickerIndex(context: Context) = File(context.noBackupFilesDir,
    AppRestoreStore.current(context).preference("chat-stickers-v1") + ".db")

// SQLite may leave a header or just Android's locale table after the very first rollback.
// Never use a version alone as permission to initialize a pre-existing database.
private fun SQLiteDatabase.emptyStickerIndex(): Boolean {
    if (version != 0) return false
    return query("SELECT type,name FROM sqlite_master").use { rows ->
        !rows.moveToFirst() || (rows.count == 1 && rows.getString(0) == "table" &&
            rows.getString(1) == "android_metadata" &&
            query("PRAGMA table_info(android_metadata)").use { columns ->
                columns.count == 1 && columns.moveToFirst() && columns.getString(1) == "locale" &&
                    columns.getString(2).equals("TEXT", ignoreCase = true)
            })
    }
}

internal data class ChatSticker(
    val id: String, val packId: String, val key: String, val zone: Int, val slot: Int,
    val sheet: String? = null, val enabled: Boolean = false,
) {
    val code get() = zone.toString().padStart(2, '0') + "-" + slot.toString().padStart(3, '0')

    // A sticker keeps its identity across chats. Only an original shelf row can
    // confirm bulk removal. Keep this evidence out of equality, copy and toString.
    private data class Source(val owner: String, val row: Long, val grant: Long)
    private var source: Source? = null

    internal fun observedIn(owner: String, row: Long, grant: Long) = apply {
        check(source == null)
        source = Source(owner, row, grant)
    }

    internal fun matchesRow(current: ChatSticker?) =
        current != null && this == current && source != null && source == current.source

    // Used for saved selections only. The library UUID alone survives removal and re-staging.
    internal val selectionKey: String get() = with(checkNotNull(source)) { "$id:$row:${sheet.orEmpty()}:$grant" }
}

/** The PNG and table stay in their saved order. Local asset keys are for resolving codes only. */
internal data class EnabledAtlas(
    val id: String, val atlas: LocalAtlas, val entries: List<ChatSticker>, val grant: Long,
)

internal class StickerAccess(
    val grants: Map<String, Long> = emptyMap(),
    val entries: List<ChatSticker> = emptyList(),
    val inlineBytes: Long = 0,
)

/**
 * Local library keys identify files, UUIDs identify entries, and only the short code
 * appears on an atlas. Numbered packs use their installed manifest positions.
 *
 * A candidate belongs to a single conversation. Removing it never recycles an address
 * or deletes a library file. A restored workspace starts with no inherited choices.
 */
internal class ChatStickerStore(
    context: Context,
    private val legacy: Boolean = false,
    editor: ThreadChatStore? = null,
) {
    private val library = StickerStore(context)
    private val stores = AppRestoreStore.current(context)
    private val file = stickerIndex(context)
    private val catalog = if (legacy) null else editor ?: ThreadChatStore(stores.threads(context.filesDir))

    private fun prefix(thread: String) = digest((if (legacy) "legacy/$thread" else "chat/$thread").toByteArray())
    private fun address(prefix: String, scope: String) = if (scope.isEmpty()) prefix else "$prefix/$scope"

    private fun <T> change(thread: String, block: SQLiteDatabase.(String) -> T): T {
        val prefix = prefix(thread)
        val store = catalog ?: return change { block(prefix) }
        return store.withStickerScope(thread) { scope ->
            change { block(address(prefix, scope)) }
        }
    }

    // Export/preview must not create or upgrade the address book, or open any conversation.
    internal fun <T> readAddresses(block: (SQLiteDatabase?) -> T): T {
        if (Files.notExists(file.toPath(), NOFOLLOW_LINKS)) return block(null)
        require(Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS))
        if (file.length() == 0L && listOf("-journal", "-wal", "-shm").all {
            Files.notExists(File(file.path + it).toPath(), NOFOLLOW_LINKS)
        }) return block(null)
        return SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY) {
            throw SQLiteDatabaseCorruptException("Invalid sticker index")
        }.use { db ->
            if (db.emptyStickerIndex()) block(null)
            else { check(db.version == 5); block(db) }
        }
    }

    // Commit the schema and a single, uncommitted batch receipt before any directory moves.
    // The receipt identifies the local attempt only. No sticker or chat row is allocated here.
    internal fun prepareRestore(receipt: String) {
        check(!stores.pendingRestart())
        check(Files.notExists(file.toPath(), NOFOLLOW_LINKS) || Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS))
        change(restoring = true) {
            execSQL("""CREATE TABLE IF NOT EXISTS sticker_import(
                singleton INTEGER PRIMARY KEY CHECK(singleton=1), receipt TEXT NOT NULL,
                committed INTEGER NOT NULL CHECK(committed IN (0,1)))""")
            execSQL("INSERT OR IGNORE INTO sticker_import VALUES(1,?,0)", arrayOf(receipt))
            execSQL("UPDATE sticker_import SET receipt=?,committed=0 WHERE singleton=1", arrayOf(receipt))
        }
    }

    internal fun restoreAddresses(entries: List<BackupSticker>, receipt: String, publish: () -> Unit) {
        check(!stores.pendingRestart())
        change(restoring = true) {
            installStickerAddresses(entries)
            publish()
            compileStatement("UPDATE sticker_import SET committed=1 WHERE receipt=? AND committed=0").use {
                it.bindString(1, receipt)
                check(it.executeUpdateDelete() == 1)
            }
        }
    }

    private fun <T> change(restoring: Boolean = false, block: SQLiteDatabase.() -> T): T =
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.CREATE_IF_NECESSARY) {
            throw SQLiteDatabaseCorruptException("Invalid sticker index")
        }.use { db ->
            db.setForeignKeyConstraintsEnabled(true)
            db.transaction {
                if (restoring) check(db.version == 5 || db.emptyStickerIndex())
                if (db.version == 0) {
                    db.execSQL("""CREATE TABLE pack(zone INTEGER PRIMARY KEY, uuid TEXT NOT NULL UNIQUE,
                        origin TEXT NOT NULL UNIQUE)""")
                    db.execSQL("""CREATE TABLE sticker(uuid TEXT PRIMARY KEY NOT NULL, asset TEXT NOT NULL UNIQUE,
                        zone INTEGER NOT NULL REFERENCES pack(zone), slot INTEGER NOT NULL, UNIQUE(zone,slot))""")
                    db.execSQL("""CREATE TABLE candidate(seq INTEGER PRIMARY KEY, thread TEXT NOT NULL,
                        sticker TEXT NOT NULL REFERENCES sticker(uuid), UNIQUE(thread,sticker))""")
                    db.version = 1
                }
                if (db.version == 1) {
                    db.execSQL("""CREATE TABLE sheet(id TEXT PRIMARY KEY NOT NULL, thread TEXT NOT NULL,
                        image BLOB NOT NULL, names TEXT NOT NULL, sha TEXT NOT NULL)""")
                    db.execSQL("ALTER TABLE candidate ADD COLUMN sheet TEXT REFERENCES sheet(id) ON DELETE SET NULL")
                    db.execSQL("CREATE INDEX sheet_thread ON sheet(thread)")
                    db.execSQL("CREATE INDEX candidate_sheet ON candidate(sheet)")
                    db.version = 2
                }
                if (db.version == 2) {
                    // A v97 preview was never permission to share.
                    db.execSQL("""CREATE TABLE sheet_grant(seq INTEGER PRIMARY KEY AUTOINCREMENT,
                        sheet TEXT NOT NULL UNIQUE REFERENCES sheet(id) ON DELETE CASCADE)""")
                    // A revocation is itself a history event. These small references outlive
                    // individual pages, but never their owning conversation instance.
                    db.execSQL("""CREATE TABLE sticker_event(seq INTEGER PRIMARY KEY,
                        thread TEXT NOT NULL, anchor TEXT NOT NULL, body TEXT NOT NULL, UNIQUE(thread,anchor,body))""")
                    db.version = 3
                }
                if (db.version == 3) {
                    db.resetLegacyAtlases(library)
                    db.version = 4
                }
                if (db.version == 4) {
                    // A plain ROWID can be reused as soon as the last candidate is removed.
                    // Keep every live row number and page reference, then never reuse one.
                    db.execSQL("""CREATE TABLE next_candidate(seq INTEGER PRIMARY KEY AUTOINCREMENT,
                        thread TEXT NOT NULL, sticker TEXT NOT NULL REFERENCES sticker(uuid),
                        sheet TEXT REFERENCES sheet(id) ON DELETE SET NULL, UNIQUE(thread,sticker))""")
                    db.execSQL("""INSERT INTO next_candidate(seq,thread,sticker,sheet)
                        SELECT seq,thread,sticker,sheet FROM candidate""")
                    db.execSQL("DROP TABLE candidate")
                    db.execSQL("ALTER TABLE next_candidate RENAME TO candidate")
                    db.execSQL("CREATE INDEX candidate_sheet ON candidate(sheet)")
                    db.version = 5
                }
                check(db.version == 5)
                db.block()
            }
        }

    fun add(thread: String, item: Sticker) {
        addAll(thread, listOf(item))
    }

    fun addAll(thread: String, items: List<Sticker>): Int = change(thread) { address ->
        require(thread.isNotBlank())
        stage(address, items).size
    }

    /** Auto-select only this transaction's inserts. A later read by asset alone
     * could pick up another window's replacement before the staging tab opens. */
    fun stageNew(thread: String, items: List<Sticker>): List<ChatSticker> = change(thread) { address ->
        require(thread.isNotBlank())
        val added = stage(address, items).toHashSet()
        if (added.isEmpty()) emptyList() else entries(address).filter { it.key in added }
    }

    // Read the committed row under the same transaction as the change. Two rapid
    // taps may arrive before the panel has observed the result of the first.
    fun toggle(thread: String, item: Sticker): ToggleResult = change(thread) { address ->
        require(thread.isNotBlank())
        val current = query("""SELECT s.uuid,p.uuid,s.asset,s.zone,s.slot,c.sheet,coalesce(g.seq,0),c.seq
            FROM candidate c JOIN sticker s ON s.uuid=c.sticker JOIN pack p ON p.zone=s.zone
            LEFT JOIN sheet_grant g ON g.sheet=c.sheet WHERE c.thread=? AND s.asset=?""",
            address, item.key).use { if (it.moveToFirst()) it.observedEntry(address) else null }
        when {
            current == null -> ToggleResult(added = stage(address, listOf(item)).isNotEmpty())
            current.sheet != null -> ToggleResult(confirm = current)
            else -> ToggleResult(removed = delete("candidate", "thread=? AND sticker=? AND sheet IS NULL",
                arrayOf(address, current.id)) > 0)
        }
    }

    class ToggleResult(val added: Boolean = false, val removed: Boolean = false, val confirm: ChatSticker? = null)

    private fun SQLiteDatabase.stage(address: String, items: List<Sticker>): List<String> =
        compileStatement("""INSERT OR IGNORE INTO candidate(thread,sticker)
            SELECT ?,uuid FROM sticker WHERE asset=?""").use { insert ->
            insert.bindString(1, address)
            items.distinctBy { it.key }.mapNotNull { item ->
                ensureStickerAddress(item)
                insert.bindString(2, item.key)
                item.key.takeIf { insert.executeInsert() != -1L }
            }
        }

    private fun Cursor.entry(enabled: Boolean) = ChatSticker(getString(0), getString(1), getString(2),
        getInt(3), getInt(4), getString(5), enabled)

    private fun Cursor.observedEntry(address: String): ChatSticker {
        val grant = getLong(6)
        return entry(grant != 0L).observedIn(address, getLong(7), grant)
    }

    private fun SQLiteDatabase.entries(address: String): List<ChatSticker> =
        query("""SELECT s.uuid,p.uuid,s.asset,s.zone,s.slot,c.sheet,coalesce(g.seq,0),c.seq FROM candidate c
            JOIN sticker s ON c.sticker=s.uuid JOIN pack p ON p.zone=s.zone
            LEFT JOIN sheet a ON a.id=c.sheet AND a.thread=c.thread LEFT JOIN sheet_grant g ON g.sheet=a.id
            WHERE c.thread=? ORDER BY c.seq""", address).use { rows ->
            buildList { while (rows.moveToNext()) add(rows.observedEntry(address)) }
        }

    fun list(thread: String, inPageOrder: Boolean = false): List<ChatSticker> {
        if (!file.exists()) return emptyList()
        return change(thread) { address ->
            val items = entries(address)
            if (!inPageOrder || items.none { it.sheet != null }) return@change items
            // Keep the pending slots where the user left them. Within each saved preview
            // follow its existing name table without decoding or modifying its bitmap.
            val byCode = items.associateBy { it.code }
            val orders = mutableMapOf<String, Iterator<StickerLabel>>()
            query("SELECT id,names FROM sheet WHERE thread=?", address).use { rows ->
                while (rows.moveToNext()) {
                    orders[rows.getString(0)] = LocalAtlas.decodeNames(rows.getString(1)).iterator()
                }
            }
            items.map { item ->
                if (item.sheet == null) item else {
                    val label = orders.getValue(item.sheet).next()
                    byCode.getValue(label.code).also { check(it.sheet == item.sheet) }
                }
            }
        }
    }

    fun append(thread: String, batch: List<ChatSticker>, atlas: LocalAtlas): String =
        appendPages(thread, batch, sequenceOf(atlas)).single()

    /** A preview stays local unless the user explicitly chose to enable this batch.
     * Every page and any requested grants commit under the same conversation binding. */
    fun appendPages(
        thread: String, batch: List<ChatSticker>, pages: Sequence<LocalAtlas>, enable: Boolean = false,
    ): List<String> =
        change(thread) { address ->
            require(batch.isNotEmpty())
            // Consume each exact pending entry once. This also rejects stale or
            // repeated selections across page boundaries before the first write.
            val pending = entries(address).associateByTo(hashMapOf()) { it.id }
            require(batch.all { it.sheet == null && it.matchesRow(pending.remove(it.id)) })
            val remaining = batch.iterator()
            val ids = pages.map { page ->
                val id = UUID.randomUUID().toString()
                execSQL("INSERT INTO sheet(id,thread,image,names,sha) VALUES(?,?,?,?,?)",
                    arrayOf(id, address, page.artwork, page.nameTable(), digest(page.artwork)))
                for (label in page.labels) {
                    val entry = remaining.next()
                    require(entry.code == label.code)
                    execSQL("UPDATE candidate SET sheet=? WHERE thread=? AND sticker=?", arrayOf(id, address, entry.id))
                }
                if (enable) execSQL("INSERT INTO sheet_grant(sheet) VALUES(?)", arrayOf(id))
                id
            }.toList()
            require(!remaining.hasNext())
            ids
        }

    private data class Sheet(
        val id: String, val length: Int, val labels: List<StickerLabel>, val sha: String, val grant: Long,
    )

    private fun Cursor.sheet(grant: Long = 0): Sheet {
        val labels = LocalAtlas.decodeNames(getString(2))
        check(labels.distinctBy { it.code }.size == labels.size)
        return Sheet(getString(0), getInt(1), labels, getString(3), grant)
    }

    private fun SQLiteDatabase.ownedSheet(address: String, id: String): Sheet =
        query("SELECT id,length(image),names,sha FROM sheet WHERE thread=? AND id=?", address, id).use { row ->
            check(row.moveToFirst())
            row.sheet()
        }

    private fun SQLiteDatabase.granted(address: String): List<Sheet> =
        query("""SELECT a.id,length(a.image),a.names,a.sha,g.seq FROM sheet a JOIN sheet_grant g ON g.sheet=a.id
            WHERE a.thread=? ORDER BY g.seq""", address).use { rows ->
            buildList { while (rows.moveToNext()) add(rows.sheet(rows.getLong(4))) }
        }

    // Verify the entire immutable page, including cells beyond the requested code. A partly
    // detached image would otherwise still expose the missing cells in its original PNG.
    private fun SQLiteDatabase.members(address: String, sheet: Sheet): List<ChatSticker> {
        val byCode = query("""SELECT s.uuid,p.uuid,s.asset,s.zone,s.slot,c.sheet,c.thread FROM candidate c
            JOIN sticker s ON c.sticker=s.uuid JOIN pack p ON p.zone=s.zone
            WHERE c.sheet=?""", sheet.id).use { rows ->
            buildMap {
                while (rows.moveToNext()) {
                    check(rows.getString(6) == address)
                    val entry = rows.entry(enabled = true)
                    put(entry.code, entry)
                }
            }
        }
        check(byCode.size == sheet.labels.size)
        return sheet.labels.map { checkNotNull(byCode[it.code]) }
    }

    private fun SQLiteDatabase.readPage(address: String, sheet: Sheet): LocalAtlas {
        // Even one detailed PNG can exceed a device's CursorWindow. Never query the whole blob.
        check(sheet.length in 1..MAX_ATLAS_BYTES)
        val data = ByteArray(sheet.length)
        val chunkSize = 256 * 1024
        for (start in data.indices step chunkSize) {
            query("SELECT substr(image,?,?) FROM sheet WHERE thread=? AND id=?", start + 1, chunkSize,
                address, sheet.id).use { row ->
                check(row.moveToFirst())
                row.getBlob(0).copyInto(data, start)
            }
        }
        check(digest(data) == sheet.sha)
        return LocalAtlas(data, sheet.labels)
    }

    fun page(thread: String, id: String): LocalAtlas = change(thread) { address ->
        readPage(address, ownedSheet(address, id))
    }

    fun setEnabled(thread: String, id: String, enabled: Boolean) = setEnabled(thread, listOf(id), enabled)

    fun setEnabled(thread: String, ids: Collection<String>, enabled: Boolean) = change(thread) { address ->
        var changed = false
        for (id in ids.distinct()) {
            val sheet = ownedSheet(address, id)
            if (enabled) {
                members(address, sheet)
                compileStatement("INSERT OR IGNORE INTO sheet_grant(sheet) VALUES(?)").use {
                    it.bindString(1, id)
                    if (it.executeInsert() != -1L) changed = true
                }
            } else if (delete("sheet_grant", "sheet=?", arrayOf(id)) > 0) changed = true
        }
        changed
    }

    /** Check message ownership and the encoded image budget before consuming a draft. */
    fun access(thread: String, replay: Set<Long>? = null): StickerAccess {
        if (!file.exists()) return StickerAccess()
        return change(thread) { address ->
            val pages = granted(address).filter { replay == null || it.grant in replay }
            StickerAccess(pages.associate { it.id to it.grant }, pages.flatMap { members(address, it) },
                pages.sumOf { 22L + (it.length + 2L) / 3 * 4 })
        }
    }

    /** Resolve codes without loading image blobs, in explicit grant order then printed order. */
    fun listEnabled(thread: String): List<ChatSticker> {
        if (!file.exists()) return emptyList()
        return change(thread) { address -> granted(address).flatMap { members(address, it) } }
    }

    /** Materialise one consistent snapshot or fail before allocating any over-budget artwork. */
    fun enabledPages(thread: String, maxBytes: Int, replay: Set<Long>? = null): List<EnabledAtlas> {
        require(maxBytes >= 0)
        if (!file.exists()) return emptyList()
        return change(thread) { address ->
            val pages = granted(address).filter { replay == null || it.grant in replay }
            check(pages.sumOf { it.length.toLong() } <= maxBytes) { "Sticker pages exceed the image budget" }
            pages.map { sheet ->
                val entries = members(address, sheet)
                EnabledAtlas(sheet.id, readPage(address, sheet), entries, sheet.grant)
            }
        }
    }

    /** Revalidate the requested subset. A stale editor or an unreadable store grants nothing. */
    fun isEnabled(thread: String, ids: Set<String>): Boolean = checkGrants(thread, ids, null, exact = false)

    /** Disabling and explicitly enabling the same page again starts a new grant. */
    fun isEnabled(thread: String, grants: Map<String, Long>): Boolean =
        checkGrants(thread, grants.keys, grants, exact = false)

    fun matchesGrants(thread: String, grants: Map<String, Long>): Boolean =
        checkGrants(thread, grants.keys, grants, exact = true)

    private fun SQLiteDatabase.grantsMatch(
        address: String, ids: Set<String>, grants: Map<String, Long>?, exact: Boolean,
    ): Boolean {
        val pages = granted(address)
        if (exact && pages.size != ids.size) return false
        val requested = pages.filter { it.id in ids }
        if (requested.size != ids.size) return false
        for (page in requested) {
            if (grants != null && grants[page.id] != page.grant) return false
            members(address, page)
        }
        return true
    }

    private fun checkGrants(thread: String, ids: Set<String>, grants: Map<String, Long>?, exact: Boolean): Boolean {
        if (ids.isEmpty() && !exact) return false
        if (!file.exists()) return ids.isEmpty()
        return try {
            change(thread) { address -> grantsMatch(address, ids, grants, exact) }
        } catch (_: Exception) {
            false
        }
    }

    fun stickerEvents(thread: String, anchors: Set<String>): Map<String, List<String>> {
        if (anchors.isEmpty() || !file.exists()) return emptyMap()
        return change(thread) { address ->
            val events = linkedMapOf<String, MutableList<String>>()
            // Leave room for the owner parameter on Android builds limited to 999 binds.
            for (batch in anchors.chunked(500)) {
                val params = batch.joinToString(",") { "?" }
                query("""SELECT anchor,body FROM sticker_event WHERE thread=? AND anchor IN ($params)
                    ORDER BY seq""", address, *batch.toTypedArray()).use { rows ->
                    while (rows.moveToNext()) events.getOrPut(rows.getString(0)) { mutableListOf() }.add(rows.getString(1))
                }
            }
            events
        }
    }

    /** Commit only references produced for the exact active grants. An empty grant set
     * is meaningful when a page was removed. Never persist media or provider secrets here. */
    fun appendStickerEvents(thread: String, anchor: String, events: List<String>, grants: Map<String, Long>) {
        if (events.isEmpty()) return
        require(anchor.isNotBlank())
        require(events.all { it.isNotBlank() && it.toByteArray().size <= MAX_STICKER_EVENT_BYTES })
        change(thread) { address ->
            check(grantsMatch(address, grants.keys, grants, exact = true)) { "Sticker grants changed" }
            events.forEach { body ->
                execSQL("INSERT OR IGNORE INTO sticker_event(thread,anchor,body) VALUES(?,?,?)",
                    arrayOf(address, anchor, body))
            }
        }
    }

    fun removePage(thread: String, id: String) = change(thread) { address ->
        delete("sheet", "thread=? AND id=?", arrayOf(address, id)) > 0
    }

    fun remove(thread: String, ids: Set<String>) = change(thread) { address ->
        ids.sumOf { delete("candidate", "thread=? AND sticker=? AND sheet IS NULL", arrayOf(address, it)) } > 0
    }

    /** Pass the original [list] rows the user confirmed, including their saved pages.
     * Revoking an immutable page parks all its unselected members as pending. */
    fun removeSelection(thread: String, entries: List<ChatSticker>): Boolean {
        if (entries.isEmpty() || !file.exists()) return false
        val selected = entries.toList()
        return try {
            change(thread) { address ->
                val current = this.entries(address).associateByTo(hashMapOf()) { it.id }
                if (!selected.all { it.matchesRow(current.remove(it.id)) }) return@change false
                val pages = selected.mapNotNullTo(linkedSetOf()) { it.sheet }
                // Check all siblings before allowing ON DELETE SET NULL to affect them.
                for (id in pages) members(address, ownedSheet(address, id))
                for (id in pages) check(delete("sheet", "thread=? AND id=?", arrayOf(address, id)) == 1)
                compileStatement("DELETE FROM candidate WHERE thread=? AND sticker=? AND sheet IS NULL").use { remove ->
                    remove.bindString(1, address)
                    for (item in selected) {
                        remove.bindString(2, item.id)
                        check(remove.executeUpdateDelete() == 1)
                    }
                }
                true
            }
        } catch (_: IllegalStateException) {
            // Lost ownership, broken membership or a mismatched write rolls back the whole selection.
            false
        }
    }

    fun removeSticker(thread: String, key: String, confirmedSheet: String? = null) = change(thread) { address ->
        if (confirmedSheet != null) {
            val same = query("""SELECT 1 FROM candidate c JOIN sticker s ON s.uuid=c.sticker
                WHERE c.thread=? AND s.asset=? AND c.sheet=?""", address, key, confirmedSheet).use { it.moveToFirst() }
            if (!same) return@change false
        }
        // Removing the page cascades its grant and parks its other cells as pending.
        execSQL("""DELETE FROM sheet WHERE thread=? AND id=(SELECT c.sheet FROM candidate c
            JOIN sticker s ON s.uuid=c.sticker WHERE c.thread=? AND s.asset=?)""", arrayOf(address, address, key))
        delete("candidate", "thread=? AND sticker=(SELECT uuid FROM sticker WHERE asset=?)",
            arrayOf(address, key)) > 0
    }

    fun forgetAsset(key: String) {
        if (!file.exists()) return
        change {
            // Deleting an original also removes its local composites. Restore the other
            // cells as pending, without renumbering them or recomposing a sealed page.
            execSQL("""DELETE FROM sheet WHERE id IN
                (SELECT c.sheet FROM candidate c JOIN sticker s ON s.uuid=c.sticker WHERE s.asset=?)""", arrayOf(key))
            execSQL("DELETE FROM candidate WHERE sticker=(SELECT uuid FROM sticker WHERE asset=?)", arrayOf(key))
        }
    }

    // Cleaning up is best effort. A failed DELETE does not authorize a future
    // reader, and a late cleanup must never remove a newly imported owner's data.
    fun forgetThreads(ids: Set<String>) {
        if (ids.isEmpty()) return
        fun purge(eligible: Map<String, StickerCleanup>) {
            if (!file.exists()) return
            change {
                for ((thread, target) in eligible) {
                    val prefix = prefix(thread)
                    val (where, args) = when (target) {
                        is StickerCleanup.Only -> "thread=?" to arrayOf(address(prefix, target.scope))
                        is StickerCleanup.ExceptLive -> "(thread=? OR thread GLOB ?) AND thread<>?" to
                            arrayOf(prefix, "$prefix/*", address(prefix, target.scope))
                    }
                    execSQL("DELETE FROM candidate WHERE $where", args)
                    execSQL("DELETE FROM sheet WHERE $where", args)
                    execSQL("DELETE FROM sticker_event WHERE $where", args)
                }
            }
        }
        if (catalog == null) purge(ids.associateWith { StickerCleanup.Only("") }) else catalog.cleanStickerScopes(ids, ::purge)
    }
}
