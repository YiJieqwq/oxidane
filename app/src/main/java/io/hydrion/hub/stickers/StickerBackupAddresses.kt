package io.hydrion.hub.stickers

import android.database.sqlite.SQLiteDatabase
import io.hydrion.hub.timeline.query
import java.util.UUID

// An address is optional. Downloading a sticker does not allocate it a printable code.
// No thread, candidate, sheet, event or grant is part of this projection.
internal data class BackupPack(val uuid: String, val origin: String, val zone: Int)
internal data class BackupAddress(val uuid: String, val pack: BackupPack, val slot: Int)

internal fun SQLiteDatabase?.stickerBackupAddresses(keys: Set<String>): Map<String, BackupAddress> {
    if (this == null) return emptyMap()
    return query("""SELECT s.asset,s.uuid,p.uuid,p.origin,p.zone,s.slot
        FROM sticker s JOIN pack p ON p.zone=s.zone""").use { rows ->
        buildMap {
            while (rows.moveToNext()) {
                val key = rows.getString(0)
                if (key in keys) put(key, BackupAddress(rows.getString(1),
                    BackupPack(rows.getString(2), rows.getString(3), rows.getInt(4)), rows.getInt(5)))
            }
        }
    }
}

internal fun checkStickerIdentities(items: List<BackupSticker>) {
    val packs = hashMapOf<String, BackupPack>()
    val zones = hashMapOf<Int, BackupPack>()
    val origins = hashMapOf<String, BackupPack>()
    val ids = hashSetOf<String>()
    val codes = hashSetOf<Pair<Int, Int>>()
    require(items.map { it.item.key }.toSet().size == items.size)
    for ((item, _, _, _, address) in items) {
        if (address == null) continue
        val pack = address.pack
        require(UUID.fromString(pack.uuid).toString() == pack.uuid && pack.zone in 1 until Int.MAX_VALUE)
        require(UUID.fromString(address.uuid).toString() == address.uuid && ids.add(address.uuid))
        require(address.slot in 1 until Int.MAX_VALUE && codes.add(pack.zone to address.slot))
        require(packs.getOrPut(pack.uuid) { pack } == pack && zones.getOrPut(pack.zone) { pack } == pack &&
            origins.getOrPut(pack.origin) { pack } == pack)
        if (item.pack == LOCAL_STICKER_PACK) require(pack.origin == item.pack)
        else {
            require(address.slot == item.number)
            if (pack.origin != item.pack) {
                // A substituted file at a previously issued number can have a later pack edition.
                val edition = pack.origin.substringAfterLast('/').toInt()
                require(edition >= 2 && pack.origin == item.pack + "/" + edition)
            }
        }
    }
}

// An exact, unoccupied reservation left behind by local removal may be reused.
// Never displace another UUID, reuse a number for different art or revive a live choice.
internal fun SQLiteDatabase?.addressesFit(items: List<BackupSticker>): Boolean {
    if (this == null) return true
    for (entry in items) {
        val key = entry.item.key
        val wanted = entry.address
        if (wanted == null) {
            if (query("SELECT 1 FROM sticker WHERE asset=?", key).use { it.moveToFirst() }) return false
            continue
        }
        val p = wanted.pack
        query("SELECT uuid,origin,zone FROM pack WHERE uuid=? OR origin=? OR zone=?",
            p.uuid, p.origin, p.zone).use { rows ->
            while (rows.moveToNext()) {
                if (BackupPack(rows.getString(0), rows.getString(1), rows.getInt(2)) != p) return false
            }
        }
        query("""SELECT asset,uuid,zone,slot,EXISTS(SELECT 1 FROM candidate c WHERE c.sticker=s.uuid)
            FROM sticker s WHERE asset=? OR uuid=? OR (zone=? AND slot=?)""",
            key, wanted.uuid, p.zone, wanted.slot).use { rows ->
            while (rows.moveToNext()) {
                if (rows.getString(0) != key || rows.getString(1) != wanted.uuid ||
                    rows.getInt(2) != p.zone || rows.getInt(3) != wanted.slot || rows.getInt(4) != 0) return false
            }
        }
    }
    return true
}

internal fun SQLiteDatabase.installStickerAddresses(entries: List<BackupSticker>) {
    if (!addressesFit(entries)) throw StickerBackupConflict()
    for (entry in entries) {
        val a = entry.address ?: continue
        val p = a.pack
        execSQL("""INSERT INTO pack(uuid,origin,zone) SELECT ?,?,?
            WHERE NOT EXISTS(SELECT 1 FROM pack WHERE uuid=?)""", arrayOf<Any>(p.uuid, p.origin, p.zone, p.uuid))
        execSQL("""INSERT INTO sticker(uuid,asset,zone,slot) SELECT ?,?,?,?
            WHERE NOT EXISTS(SELECT 1 FROM sticker WHERE uuid=?)""",
            arrayOf<Any>(a.uuid, entry.item.key, p.zone, a.slot, a.uuid))
    }
}
