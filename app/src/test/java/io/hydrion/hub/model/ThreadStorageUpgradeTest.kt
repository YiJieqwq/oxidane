package io.hydrion.hub.model

import android.database.sqlite.SQLiteDatabase
import io.hydrion.hub.timeline.ThreadDirectory
import io.hydrion.hub.timeline.TimelineSettings
import io.hydrion.hub.timeline.digest
import io.hydrion.hub.timeline.query
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class ThreadStorageUpgradeTest {
    @get:Rule val files = TemporaryFolder()

    private val mediaHashes = mapOf(
        "alpha" to "f5d5eace4943a50e1f5fb6ea54c6c51cd2d89a59d456b464f49d100876d7fcf9",
        "beta" to "333839f060d53a63bfbee7bc0ab3e0719caee03f08e5e0a422fe657f23d513b4",
    )

    private fun oldFolder(root: File, id: String) = File(root, digest(id.toByteArray()))
    private fun threadRecord(chat: Conversation) = writeConversation(chat.copy(messages = emptyList(), versions = emptyMap()))
    private fun draftRecord(id: String, draft: Draft) =
        encodeWorkspace(SavedWorkspace(drafts = mapOf(id to draft))).getJSONObject("drafts")

    /** Construct v65's published files directly. Both threads deliberately reuse every event and source ID. */
    private fun legacy(root: File): SavedWorkspace {
        val history = mediaHashes.keys.map { id ->
            val original = Message(id = "slot", role = Role.User, text = "original in $id", sourceId = "original", createdAt = 10)
            val chosen = original.copy(text = "chosen in $id", sourceId = "chosen", sourceCreatedAt = 12)
            val reply = Message(id = "reply", role = Role.Assistant, text = "reply in $id", createdAt = 15, replyTo = "slot")
            val chat = Conversation(id = id, title = "v65 $id", updatedAt = 18, messages = listOf(chosen, reply),
                versions = mapOf("slot" to MessageVersions(1, listOf(original))))
            val dir = ThreadDirectory.create(root, id, TimelineSettings("default", "provider-$id", "model-1"), oldFolder(root,id).name)
            val revision = dir.register(TimelineSettings("default", "provider-$id", "model-2"))
            val media = dir.registerAsset("fixture media for $id".byteInputStream())
            assertEquals(mediaHashes.getValue(id), media.hash)
            openDb(File(dir.root, "timeline.db"), readOnly = false).use { db -> db.transaction {
                db.installChatTables()
                db.writeJson("thread", threadRecord(chat))
                db.writeJson("draft", draftRecord(id, Draft("v65 draft $id")))
                for ((row, position, version) in listOf(Triple(original, 0, 0), Triple(chosen, 0, 1), Triple(reply, 1, 0))) {
                    db.execSQL("INSERT INTO chat_revision VALUES(?,?,?,?,?,?)",
                        arrayOf<Any>(row.sourceId, row.id, position, version, if (row == original) 0 else 1, "turn:slot"))
                    db.writeJson("body:" + row.sourceId, writeMessage(row))
                }
                fun event(seq: Int, eid: String, kind: String, parent: String?, body: String = "{}",
                    source: String? = null, gen: String? = null) {
                    db.execSQL("""INSERT INTO evt(seq,eid,kind,turn,gen,parent,subject,ordinal,observed,origin,data)
                        VALUES(?,?,?,'turn:slot',?,?,?,?,?,'CLIENT',?)""",
                        arrayOf<Any?>(seq, eid, kind, gen, parent, source, if (kind == "TURN") 1 else null, 1000 + seq, body))
                }
                event(2, "turn:slot", "TURN", null)
                event(4, "source:original", "INPUT", "turn:slot", source = "original")
                event(5, "source:retired", "INPUT", "turn:slot", """{"deleted":true}""", source = "retired")
                val deletedHash = "0".repeat(64)
                event(6, "retired-media", "ASSET", "source:retired", JSONObject().put("hash",deletedHash).put("size",123).toString())
                event(7, "source:chosen", "INPUT", "turn:slot", source = "chosen")
                event(8, "media", "ASSET", "source:chosen", JSONObject().put("hash",media.hash).put("size",media.size).toString())
                event(10, "source:reply", "GENERATION", "turn:slot", source = "reply", gen = "source:reply")
                event(11, "attempt", "ATTEMPT", "source:reply", gen = "source:reply")
                event(14, "request", "REQUEST", "source:reply", """{"delivery":"local"}""", gen = "source:reply")
                val slices = JSONArray().put(JSONObject().put("event","media").put("asset",media.hash))
                    .put(JSONObject().put("event","retired-media").put("asset",deletedHash))
                val dispatch = JSONObject().put("settings",dir.initialSettings).put("attempt","attempt")
                    .put("inputCount",2).put("inputDigest",digest(slices.toString().toByteArray()))
                event(15, "dispatch", "DISPATCH", "request", dispatch.toString(), gen = "source:reply")
                event(16, "end:reply", "ENTITY_END", "source:reply", """{"outcome":"COMPLETED"}""", gen = "source:reply")
                event(23, "delete:retired", "VERSION_DELETED", "source:retired", source = "retired")
                event(29, "settings", "SETTINGS_CHANGED", "turn:slot", JSONObject().put("revision",revision).toString())
                for (source in listOf("original", "chosen", "reply", "retired"))
                    db.execSQL("INSERT INTO chat_source VALUES(?,?,?)", arrayOf<Any>(source, "source:$source", if (source == "retired") 1 else 0))
                db.execSQL("INSERT INTO chat_input_ref VALUES('request',0,'chosen')")
                db.execSQL("INSERT INTO sent_ref(dispatch,pos,event_id,asset_hash) VALUES('dispatch',0,'media',?)", arrayOf(media.hash))
                db.execSQL("INSERT INTO sent_ref(dispatch,pos,event_id,asset_hash) VALUES('dispatch',1,'retired-media',?)", arrayOf(deletedHash))
                val wire = "wire text for $id".toByteArray()
                val hash = digest(wire)
                db.execSQL("INSERT INTO text_body VALUES(?)", arrayOf(hash))
                db.execSQL("INSERT INTO text_chunk VALUES(?,0,?)", arrayOf(hash, wire))
                if (id == "alpha") {
                    db.installForkIndex()
                    db.execSQL("INSERT INTO chat_fork_turn VALUES(1,'turn:slot')")
                    db.execSQL("INSERT INTO chat_fork_source VALUES('chosen')")
                }
            } }
            chat
        }
        val saved = SavedWorkspace(history = history, drafts = history.associate { it.id to Draft("v65 draft " + it.id) },
            lastThreads = mapOf("default" to "beta"))
        val entries = history.map { JSONObject().put("id", it.id).put("collection", "history") }
        val settings = encodeWorkspace(saved.copy(history = emptyList(), drafts = emptyMap()))
        File(root, "index.json").writeText(JSONObject().put("threads", JSONArray(entries)).put("settings", settings).toString())
        return saved
    }

    private fun fingerprints(root: File) = root.walkTopDown().onEnter { it.name != "shared-v1" }
        .filter(File::isFile).associate { it.relativeTo(root).path to digest(it.readBytes()) }

    private fun SQLiteDatabase.column(sql: String): List<String> = query(sql).use { row ->
        buildList { while (row.moveToNext()) add(row.getString(0)) }
    }

    private enum class RemainingOwner { None, LiveEvent, Draft }

    /** Preserve the legacy event and frozen dispatch layout. Only synthetic attachment ownership varies. */
    private suspend fun transferWithRetiredAsset(owner: RemainingOwner, presentInOldAssets: Boolean) {
        val app = RuntimeEnvironment.getApplication()
        val id = "alpha"
        val oldRoot = files.newFolder()
        val old = legacy(oldRoot)
        val folder = oldFolder(oldRoot, id)
        val live = "fixture media for $id".toByteArray()
        val retired = if (owner == RemainingOwner.LiveEvent) live else "fixture bytes from removed revision".toByteArray()
        val liveHash = digest(live)
        val retiredHash = digest(retired)
        val oldBlob = File(folder, "assets/$retiredHash")
        if (presentInOldAssets) oldBlob.writeBytes(retired)
        val originalDraft = old.drafts.getValue(id)
        fun facts(db: SQLiteDatabase) = listOf(
            "SELECT seq,eid,kind,parent,subject,observed,data FROM evt ORDER BY seq",
            "SELECT dispatch,pos,event_id,text_hash,asset_hash FROM sent_ref ORDER BY dispatch,pos",
            "SELECT source,event,deleted FROM chat_source ORDER BY source",
            "SELECT request,position,source FROM chat_input_ref ORDER BY request,position",
        ).map { sql ->
            db.query(sql).use { c -> buildList {
                while (c.moveToNext()) add(List(c.columnCount) { n -> if (c.isNull(n)) null else c.getString(n) })
            } }
        }
        val before = openDb(File(folder, "timeline.db"), false).use { db ->
            db.transaction {
                val asset = JSONObject().put("hash", retiredHash).put("size", retired.size)
                db.execSQL("UPDATE evt SET data=? WHERE eid='retired-media'", arrayOf(asset.toString()))
                db.execSQL("UPDATE sent_ref SET asset_hash=? WHERE pos=1", arrayOf(retiredHash))
                // The original upgrade fixture intentionally stores an unreferenced text body.
                // This package fixture gives it a real dispatch slice so attachment ownership is tested in isolation.
                val wire = digest("wire text for $id".toByteArray())
                db.execSQL("INSERT INTO sent_ref(dispatch,pos,event_id,text_hash) VALUES('dispatch',2,'source:chosen',?)",
                    arrayOf(wire))
                val slices = JSONArray().put(JSONObject().put("event","media").put("asset",liveHash))
                    .put(JSONObject().put("event","retired-media").put("asset",retiredHash))
                    .put(JSONObject().put("event","source:chosen").put("text",wire))
                val dispatch = JSONObject(db.column("SELECT data FROM evt WHERE eid='dispatch'").single())
                    .put("inputCount", 3).put("inputDigest", digest(slices.toString().toByteArray()))
                db.execSQL("UPDATE evt SET data=? WHERE eid='dispatch'", arrayOf(dispatch.toString()))
                if (owner == RemainingOwner.Draft) {
                    val camera = File(app.filesDir, "camera-attachments").apply { check(isDirectory || mkdirs()) }
                    val photo = File.createTempFile("Photo-", ".jpg", camera).apply { writeBytes(retired) }
                    val uri = "content://" + app.packageName + ".images/camera/" + photo.name
                    val draft = originalDraft.copy(attachments = listOf(Attachment("live-draft", "photo", uri)))
                    db.execSQL("DELETE FROM saved_part WHERE owner='draft'")
                    db.writeJson("draft", draftRecord(id, draft))
                }
                facts(db)
            }
        }
        val migrated = ThreadChatStore(oldRoot)
        val archive = File(files.newFolder(), "thread.hydrion")
        ThreadTransfer(app, migrated).export(id, archive)
        assertEquals(presentInOldAssets, oldBlob.isFile)
        assertEquals(before, migrated.database(id).use(::facts))
        val entries = ZipFile(archive).use { zip ->
            zip.entries().asSequence().associate { it.name to zip.getInputStream(it).use { input -> input.readBytes() } }
        }
        val retained = if (owner == RemainingOwner.None) setOf(liveHash) else setOf(liveHash, retiredHash)
        assertEquals(retained, entries.keys.filter { it.startsWith("assets/") }.map { it.removePrefix("assets/") }.toSet())
        assertArrayEquals(live, entries.getValue("assets/$liveHash"))
        if (owner != RemainingOwner.None) assertArrayEquals(retired, entries.getValue("assets/$retiredHash"))
        else assertTrue(entries.values.none { it.toString(Charsets.ISO_8859_1).contains(retired.decodeToString()) })

        val target = files.newFolder()
        if (owner == RemainingOwner.Draft) {
            requireNotNull(app.contentResolver.acquireContentProviderClient(app.packageName + ".images")).close()
        }
        ThreadTransfer(app, ThreadChatStore(target)).importThread(archive)
        val reopen = ThreadChatStore(target)
        val published = reopen.load()
        assertEquals(listOf(old.history.first { it.id == id }), published.history)
        val returnedDraft = published.drafts.getValue(id)
        assertEquals(originalDraft.text, returnedDraft.text)
        if (owner == RemainingOwner.Draft) {
            val att = returnedDraft.attachments.single()
            assertEquals("live-draft", att.id)
            assertArrayEquals(retired, File(app.filesDir, "restored-attachments/" + att.uri!!.substringAfterLast('/')).readBytes())
        } else assertTrue(returnedDraft.attachments.isEmpty())
        reopen.database(id).use { db ->
            assertEquals(before, facts(db))
            assertNull(db.readOptionalJson("body:retired"))
            assertEquals(listOf("source:retired"), db.column("SELECT parent FROM evt WHERE eid='delete:retired'"))
            assertEquals(listOf(retiredHash), db.column("SELECT asset_hash FROM sent_ref WHERE event_id='retired-media'"))
        }
        requireNotNull(reopen.snapshot(id)).use { assertEquals(29L, it.at) }
        requireNotNull(reopen.snapshot(id, 7L)).use { snap ->
            assertEquals(listOf("turn:slot"), snap.older(Long.MAX_VALUE, 4).map { it.id })
        }
        if (owner == RemainingOwner.None && presentInOldAssets) {
            rejectedAssetPackage(entries) { rows -> rows["assets/$retiredHash"] = retired }
            rejectedAssetPackage(entries) { rows ->
                val raw = rows.getValue("rows/sent_ref").toString(Charsets.ISO_8859_1)
                assertEquals(1, raw.windowed(retiredHash.length).count { it == retiredHash })
                rows["rows/sent_ref"] = raw.replace(retiredHash, liveHash).toByteArray(Charsets.ISO_8859_1)
            }
        }
    }

    private suspend fun rejectedAssetPackage(entries: Map<String,ByteArray>, change: (MutableMap<String,ByteArray>) -> Unit) {
        val altered = entries.toMutableMap()
        val manifest = JSONObject(altered.remove("manifest.json")!!.decodeToString())
        change(altered)
        val sums = JSONObject().also { obj -> altered.forEach { (name, bytes) -> obj.put(name, digest(bytes)) } }
        altered["manifest.json"] = manifest.put("sha256", sums).toString().toByteArray()
        val file = File(files.newFolder(), "repacked.hydrion")
        ZipOutputStream(file.outputStream()).use { out ->
            altered.forEach { (name, bytes) -> out.putNextEntry(ZipEntry(name)); out.write(bytes); out.closeEntry() }
        }
        val root = files.newFolder()
        val failure = runCatching { ThreadTransfer(RuntimeEnvironment.getApplication(), ThreadChatStore(root)).importThread(file) }
        assertTrue("A repacked attachment outside recorded live ownership must not publish", failure.isFailure)
        assertTrue(ThreadChatStore(root).load().history.isEmpty())
    }

    @Test fun tombstonedAssetPresentInOldStoreIsExcludedFromTransfer() = runBlocking {
        transferWithRetiredAsset(RemainingOwner.None, presentInOldAssets = true)
    }

    @Test fun tombstonedAssetMissingInOldStoreKeepsItsReceiptsAcrossTransfer() = runBlocking {
        transferWithRetiredAsset(RemainingOwner.None, presentInOldAssets = false)
    }

    @Test fun liveEventSharingATombstonedAssetPreservesItsBytes() = runBlocking {
        transferWithRetiredAsset(RemainingOwner.LiveEvent, presentInOldAssets = true)
    }

    @Test fun draftSharingATombstonedAssetPreservesItsBytes() = runBlocking {
        transferWithRetiredAsset(RemainingOwner.Draft, presentInOldAssets = false)
    }

    private fun checkFacts(store: ThreadChatStore, id: String) {
        store.database(id).use { db ->
            assertEquals(listOf(2, 4, 5, 6, 7, 8, 10, 11, 14, 15, 16, 23, 29), db.column("SELECT seq FROM evt ORDER BY seq").map(String::toInt))
            assertEquals(listOf("source:retired"), db.column("SELECT parent FROM evt WHERE eid='delete:retired' AND kind='VERSION_DELETED'"))
            assertEquals(listOf("retired"), db.column("SELECT source FROM chat_source WHERE deleted=1"))
            assertEquals(listOf("chosen"), db.column("SELECT source FROM chat_input_ref WHERE request='request'"))
            assertEquals(listOf("source:reply"), db.column("SELECT parent FROM evt WHERE kind='ENTITY_END'"))
            val asset = JSONObject(db.column("SELECT data FROM evt WHERE eid='media'").single())
            assertEquals(mediaHashes.getValue(id), asset.getString("hash"))
            assertEquals(listOf(mediaHashes.getValue(id), "0".repeat(64)), db.column("SELECT asset_hash FROM sent_ref ORDER BY pos"))
            assertEquals(id == "alpha", db.hasForkIndex())
            if (id == "alpha") assertEquals(listOf("chosen"), db.column("SELECT source FROM chat_fork_source"))
            db.query("SELECT hash,bytes FROM text_chunk").use { row ->
                assertTrue(row.moveToFirst())
                val wire = "wire text for $id".toByteArray()
                assertEquals(digest(wire), row.getString(0))
                assertArrayEquals(wire, row.getBlob(1))
                assertFalse(row.moveToNext())
            }
            assertNull(db.readOptionalJson("body:retired"))
        }
        requireNotNull(store.snapshot(id, 7)).use { at ->
            assertEquals(7L, at.at)
            assertEquals("turn:slot", at.firstId)
            val turns = runBlocking { at.older(Long.MAX_VALUE, 4) }
            assertEquals(listOf(2L), turns.map { it.seq })
        }
        requireNotNull(store.snapshot(id)).use { assertEquals(29L, it.at) }
    }

    private fun checkFiles(root: File, oldRoot: File) {
        val shared = File(root, "shared-v1")
        assertTrue(File(shared, "threads.sqlite").isFile)
        assertEquals(listOf("threads.sqlite"), shared.walk().filter { it.isFile && it.extension in setOf("db","sqlite") }.map { it.name }.toList())
        val owners = File(shared,"files").listFiles().orEmpty().associateBy { JSONObject(File(it,"manifest.json").readText()).getString("thread") }
        assertEquals(mediaHashes.keys, owners.keys)
        for ((id, hash) in mediaHashes) {
            val original = oldFolder(oldRoot,id)
            val target = owners.getValue(id)
            assertArrayEquals(File(original,"manifest.json").readBytes(), File(target,"manifest.json").readBytes())
            val settings = File(original,"settings").listFiles().orEmpty()
            assertEquals(2, settings.size)
            assertEquals(settings.map { it.name }.toSet(), File(target,"settings").list().orEmpty().toSet())
            for (file in settings) assertArrayEquals(file.readBytes(), File(target,"settings/" + file.name).readBytes())
            assertArrayEquals("fixture media for $id".toByteArray(), File(target,"assets/$hash").readBytes())
        }
    }

    @Test fun migratesOnlyIntoSharedGenerationAndRetainsLocalIdsVersionsFilesAndWatermarks() {
        val root = files.newFolder("v65")
        val expected = legacy(root)
        val original = fingerprints(root)
        val store = ThreadChatStore(root, "fixture-first")
        assertEquals(expected, store.load())
        mediaHashes.keys.forEach { checkFacts(store, it) }
        checkFiles(root, root)
        assertEquals(original, fingerprints(root))

        val edited = expected.copy(history = expected.history.map { if (it.id == "alpha") it.copy(title = "shared-only edit") else it })
        assertTrue(store.write(HistoryChanges().full(edited)))
        assertEquals(original, fingerprints(root))
        // A fresh root has neither the in-process publication cache nor the v65 inputs.
        val cold = files.newFolder("cold")
        File(root,"shared-v1").copyRecursively(File(cold,"shared-v1"))
        val reopened = ThreadChatStore(cold, "fixture-second")
        assertEquals(edited, reopened.load())
        mediaHashes.keys.forEach { checkFacts(reopened, it) }
        checkFiles(cold, root)
        assertEquals(original, fingerprints(root))
    }

    private fun decided(root: File, chat: Conversation, draft: Draft): File {
        val txn = "12345678-0000-4000-8000-000000000065"
        val index = JSONObject(File(root,"index.json").readText())
        val delta = JSONObject().put("transaction", txn).put("thread", threadRecord(chat))
            .put("draft", draftRecord(chat.id,draft)).put("removed", JSONArray()).put("changes", JSONArray()).put("observed", 2400)
        val file = File(oldFolder(root,chat.id),"next-$txn.json").apply { writeText(delta.toString()) }
        File(root,"commit.json").writeText(JSONObject().put("transaction", txn).put("index", index)
            .put("writes", JSONArray(listOf(chat.id))).put("removed",JSONArray()).toString())
        return file
    }

    @Test fun decidedLegacyJournalIsAppliedOnlyToSharedCopy() {
        val root = files.newFolder("decided")
        val initial = legacy(root)
        val updated = initial.history.first().copy(title = "already decided")
        val draft = Draft("decided draft")
        decided(root, updated, draft)
        val original = fingerprints(root)
        val expected = initial.copy(history = listOf(updated) + initial.history.drop(1), drafts = initial.drafts + (updated.id to draft))
        assertEquals(expected, ThreadChatStore(root, "fixture-first").load())
        assertEquals(expected, ThreadChatStore(root, "fixture-second").load())
        openDb(File(oldFolder(root, updated.id),"timeline.db")).use {
            assertEquals(initial.history.first(), it.readChat(updated.id).first)
            assertNull(it.readOptionalJson("applied"))
        }
        assertEquals(original, fingerprints(root))
    }

    @Test fun firstDecidedWriteNeedsNoPreviousCatalogOrChatTables() {
        val root = files.newFolder("decided-first")
        val message = Message(id = "first-row", role = Role.User, text = "first saved contents", createdAt = 11)
        val chat = Conversation(id = "first-thread", messages = listOf(message), updatedAt = 12)
        val dir = ThreadDirectory.create(root, chat.id, TimelineSettings("default",null,null), oldFolder(root,chat.id).name)
        val nonce = "12345678-0000-4000-8000-000000000065"
        val row = JSONObject().put("source", message.sourceId).put("slot", message.id).put("position", 0)
            .put("version", 0).put("selected", 1).put("turn", message.chatTurnId()).put("body", writeMessage(message))
        val delta = JSONObject().put("transaction",nonce).put("thread",threadRecord(chat)).put("changes",JSONArray().put(row))
            .put("removed",JSONArray()).put("observed",13)
        File(dir.root,"next-$nonce.json").writeText(delta.toString())
        val index = JSONObject().put("settings",encodeWorkspace(SavedWorkspace())).put("threads",
            JSONArray().put(JSONObject().put("id",chat.id).put("collection","history")))
        File(root,"commit.json").writeText(JSONObject().put("transaction",nonce).put("writes",JSONArray().put(chat.id))
            .put("removed",JSONArray()).put("index",index).toString())
        val original = fingerprints(root)
        assertEquals(SavedWorkspace(history = listOf(chat)), ThreadChatStore(root).load())
        assertEquals(original, fingerprints(root))
    }

    @Test fun catalogMembershipMustAgreeWithPublishedDecision() {
        for (damage in listOf("omitted", "new-without-write", "foreign-write", "removed-live", "duplicate", "null-id")) {
            val root = files.newFolder(damage)
            val expected = legacy(root)
            decided(root, expected.history.first(), Draft("pending"))
            val file = File(root,"commit.json")
            val journal = JSONObject(file.readText())
            val target = journal.getJSONObject("index")
            val firstOnly = JSONArray().put(target.getJSONArray("threads").getJSONObject(0))
            when (damage) {
                "omitted" -> target.put("threads",firstOnly) // old beta disappeared without a removal
                "new-without-write" -> {
                    val old = File(root,"index.json")
                    old.writeText(JSONObject(old.readText()).put("threads",firstOnly).toString())
                }
                "foreign-write" -> journal.getJSONArray("writes").put("unknown")
                "removed-live" -> journal.getJSONArray("removed").put("beta")
                "duplicate" -> journal.getJSONArray("writes").put("alpha")
                "null-id" -> journal.getJSONArray("writes").put(JSONObject.NULL)
            }
            file.writeText(journal.toString())
            val damaged = fingerprints(root)
            assertTrue("must refuse $damage", runCatching { ThreadChatStore(root).load() }.isFailure)
            assertFalse("must not publish $damage", File(root,"shared-v1").exists())
            assertEquals("retain $damage files", damaged, fingerprints(root))
        }
    }

    @Test fun corruptOrMissingPublishedDataFailsBeforePublishingSharedStore() {
        for (damage in listOf("index", "thread", "body", "asset", "missing-asset", "settings", "receipt", "dispatch", "journal")) {
            val root = files.newFolder("damaged-$damage")
            val expected = legacy(root)
            val folder = oldFolder(root,"beta")
            when (damage) {
                "index" -> File(root,"index.json").writeText("{")
                "thread" -> assertTrue(File(folder,"timeline.db").delete())
                "body" -> openDb(File(folder,"timeline.db"), readOnly = false).use {
                    it.execSQL("DELETE FROM saved_part WHERE owner='body:chosen'")
                }
                "asset" -> File(folder,"assets/" + mediaHashes.getValue("beta")).writeText("damaged bytes")
                "missing-asset" -> assertTrue(File(folder,"assets/" + mediaHashes.getValue("beta")).delete())
                "settings" -> {
                    val initial = ThreadDirectory.read(folder, "beta").initialSettings
                    assertTrue(File(folder,"settings").listFiles().orEmpty().single { it.name != "$initial.json" }.delete())
                }
                "receipt" -> openDb(File(folder,"timeline.db"), readOnly = false).use {
                    it.execSQL("UPDATE sent_ref SET asset_hash=? WHERE pos=0", arrayOf("9".repeat(64)))
                }
                "dispatch" -> openDb(File(folder,"timeline.db"), readOnly = false).use {
                    val data = JSONObject(it.column("SELECT data FROM evt WHERE eid='dispatch'").single()).put("settings","9".repeat(64))
                    it.execSQL("UPDATE evt SET data=? WHERE eid='dispatch'", arrayOf(data.toString()))
                }
                "journal" -> assertTrue(decided(root, expected.history.last(), Draft("pending")).delete())
            }
            val damaged = fingerprints(root)
            assertTrue("must refuse $damage", runCatching { ThreadChatStore(root).load() }.isFailure)
            assertFalse("must not publish $damage", File(root,"shared-v1").exists())
            assertEquals("retain $damage sources", damaged, fingerprints(root))
        }
    }
}
