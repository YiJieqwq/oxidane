package io.hydrion.hub.stickers

import android.database.sqlite.SQLiteDatabase
import io.hydrion.hub.timeline.query
import java.util.UUID

// A provider's position is part of the installed manifest. It doesn't depend on which files
// were downloaded, in what order they were staged, or their eventual position on a page.
private val Sticker.packSlot: Int? get() = number.takeIf { pack != LOCAL_STICKER_PACK && it > 0 }

private data class Address(val zone: Long, val slot: Int)

private fun SQLiteDatabase.nextAddress(item: Sticker): Address {
    val slot = item.packSlot
    var edition = 1
    while (true) {
        // A provider can replace a file at an occupied number. Keep both numbers intact:
        // a different revision gets another zone instead of stealing an old address.
        val origin = if (edition == 1) item.pack else item.pack + "/" + edition
        val zone = query("SELECT zone FROM pack WHERE origin=?", origin).use {
            if (it.moveToFirst()) it.getLong(0) else null
        } ?: compileStatement("INSERT INTO pack(uuid,origin) VALUES(?,?)").use {
            it.bindString(1, UUID.randomUUID().toString())
            it.bindString(2, origin)
            it.executeInsert().also { id -> check(id > 0) }
        }
        if (slot == null) {
            // Personally added images have no source number.
            val next = query("SELECT coalesce(max(slot),0)+1 FROM sticker WHERE zone=?", zone).use {
                check(it.moveToFirst())
                it.getInt(0)
            }
            return Address(zone, next)
        }
        if (!query("SELECT 1 FROM sticker WHERE zone=? AND slot=?", zone, slot).use { it.moveToFirst() }) {
            return Address(zone, slot)
        }
        edition++
    }
}

private const val RETIRED = "retired/"

private fun SQLiteDatabase.assign(item: Sticker, address: Address) {
    execSQL("UPDATE sticker SET zone=?,slot=? WHERE asset=?", arrayOf<Any>(address.zone, address.slot, item.key))
}

internal fun SQLiteDatabase.ensureStickerAddress(item: Sticker) {
    val existing = query("""SELECT p.origin,s.zone,s.slot FROM sticker s JOIN pack p ON p.zone=s.zone
        WHERE s.asset=?""", item.key).use { row ->
        if (!row.moveToFirst()) null else row.getString(0) to Address(row.getLong(1), row.getInt(2))
    }
    if (existing == null) {
        val address = nextAddress(item)
        execSQL("INSERT INTO sticker(uuid,asset,zone,slot) VALUES(?,?,?,?)",
            arrayOf<Any>(UUID.randomUUID().toString(), item.key, address.zone, address.slot))
        return
    }
    val (origin, old) = existing
    if (origin.startsWith(RETIRED)) {
        // A v3 original missing during migration has been downloaded again.
        assign(item, nextAddress(item))
        return
    }
    if (item.packSlot == null || item.packSlot == old.slot) return
    // A later edition can put a reinstalled file at a different position. Only a
    // file with no surviving shelf rows may move. A stale selection cannot remap a page.
    if (query("""SELECT 1 FROM candidate c JOIN sticker s ON c.sticker=s.uuid
        WHERE s.asset=? LIMIT 1""", item.key).use { it.moveToFirst() }) return
    assign(item, nextAddress(item))
    // Keep its old code occupied without retaining artwork or granting access.
    val reservation = UUID.randomUUID().toString()
    execSQL("INSERT INTO sticker(uuid,asset,zone,slot) VALUES(?,?,?,?)",
        arrayOf<Any>(reservation, RETIRED + reservation, old.zone, old.slot))
}

/** Run once inside the same transaction as the schema version change. */
internal fun SQLiteDatabase.resetLegacyAtlases(library: StickerStore) {
    // Delete the obsolete PNGs and grants, not the selection, its order, or the grant
    // sequence. The event journal must still be able to withdraw an old catalog.
    execSQL("DELETE FROM sheet")
    val issued = query("SELECT 1 FROM sqlite_sequence WHERE name='sheet_grant' AND seq>0").use { it.moveToFirst() }
    val packs = query("SELECT zone,origin FROM pack WHERE origin<>? ORDER BY zone", LOCAL_STICKER_PACK).use { rows ->
        buildList { while (rows.moveToNext()) add(rows.getLong(0) to rows.getString(1)) }
    }
    for ((zone, origin) in packs) {
        val previous = query("SELECT asset,slot FROM sticker WHERE zone=? ORDER BY slot", zone).use { rows ->
            buildList { while (rows.moveToNext()) add(rows.getString(0) to rows.getInt(1)) }
        }
        val installed = previous.mapNotNull { (key, _) ->
            library.find(key)?.takeIf { it.pack == origin && it.packSlot != null }
        }
        val complete = installed.size == previous.size
        if (complete && installed.indices.all { installed[it].number == previous[it].second }) continue
        if (issued || !complete) {
            // Never give a code already seen by a model to a different file. Leave
            // any absent originals in this reserved zone until they are reinstalled.
            execSQL("UPDATE pack SET origin=? || uuid WHERE zone=?", arrayOf<Any>(RETIRED, zone))
        } else {
            // A purely local permutation can reuse the zone. Free all positive slots
            // before moving the first sticker, including for cycles such as 32,30,31.
            execSQL("UPDATE sticker SET slot=-slot WHERE zone=?", arrayOf<Any>(zone))
        }
        for (item in installed) assign(item, nextAddress(item))
        if (!complete) {
            // Only missing originals are still in this retired zone. Do not let a
            // later repair silently put an obsolete code back on a printable page.
            execSQL("""DELETE FROM candidate WHERE sticker IN
                (SELECT uuid FROM sticker WHERE zone=?)""", arrayOf(zone))
        }
    }
}
