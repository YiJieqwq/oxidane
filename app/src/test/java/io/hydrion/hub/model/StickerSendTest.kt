package io.hydrion.hub.model

import android.graphics.Bitmap
import io.hydrion.hub.provider.ChatProtocol
import io.hydrion.hub.provider.LocalModelRequest
import io.hydrion.hub.provider.ModelCatalog
import io.hydrion.hub.provider.ModelProfile
import io.hydrion.hub.provider.Provider
import io.hydrion.hub.provider.ProviderModel
import io.hydrion.hub.provider.responsesImageBudget
import io.hydrion.hub.provider.responsesImageLimit
import io.hydrion.hub.stickers.ChatStickerStore
import io.hydrion.hub.stickers.LocalAtlas
import io.hydrion.hub.stickers.Sticker
import io.hydrion.hub.stickers.StickerFormat
import io.hydrion.hub.stickers.StickerNotes
import io.hydrion.hub.stickers.StickerStore
import io.hydrion.hub.stickers.atlasLabels
import io.hydrion.hub.stickers.draftSticker
import io.hydrion.hub.stickers.messageSticker
import io.hydrion.hub.timeline.digest
import java.io.ByteArrayOutputStream
import kotlin.io.encoding.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.SQLiteMode

/** No real account, HTTP client or sticker pack. Capture the final production request in memory. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@Config(sdk = [35])
class StickerSendTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val library by lazy { StickerStore(app) }
    private val notes by lazy { StickerNotes(app) }
    private val book by lazy { ChatStickerStore(app) }
    private val messenger by lazy { StickerMessenger(app, book) }
    private val model = ProviderModel("vision", "Vision", profile = ModelProfile(
        input = setOf("text", "image"), externalId = "synthetic-model"))

    private fun png(side: Int, shade: Int): Bitmap = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888).apply {
        eraseColor(0xff204050.toInt() + shade)
    }

    private fun asset(i: Int): Sticker {
        val bitmap = png(40, i)
        val bytes = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        bitmap.recycle()
        return library.install(Sticker(digest(bytes), "local-id-$i", "Pack $i", i, "😊",
            StickerFormat.Png, 40, 40, bytes.size), bytes, null)
    }

    private fun page(thread: String, items: List<Sticker>, enable: Boolean = true): String {
        book.addAll(thread, items)
        val saved = items.associateBy { it.key }
        val cells = book.list(thread).filter { it.key in saved }
        val image = png(1024, items.first().number)
        val atlas = try { LocalAtlas.encode(image, atlasLabels(cells, saved)) } finally { image.recycle() }
        return book.appendPages(thread, cells, sequenceOf(atlas), enable).single()
    }

    private val captured = mutableListOf<LocalModelRequest>()
    private var output = "Understood"
    private val files = mutableListOf<Attachment>()

    private fun provider(protocol: ChatProtocol, target: ProviderModel = model) = Provider(protocol.name,
        Mode.Chat, protocol.name, protocol.label, "https://api.openai.com/v1", listOf(target))

    private fun repo(provider: Provider) = ChatGenerationRepository({ ModelCatalog(listOf(provider)) }, { "fixture" },
        { attachments, _ ->
            files += attachments
            attachments.associateWith { checkNotNull(it.uri) }
        }) { _, request, answer ->
        captured += request
        flowOf(answer.copy(status = Generation.Generating, text = output.take(8)),
            answer.copy(status = Generation.Completed, text = output))
    }

    private fun user(text: String, vararg stickers: MessageSticker) = Message(role = Role.User, text = text,
        stickers = stickers.toList())

    private suspend fun send(thread: String, history: List<Message>, protocol: ChatProtocol = ChatProtocol.ResponsesHttp,
        target: ProviderModel = model, fresh: Boolean = true, expected: Map<String, Long>? = null): Message {
        val provider = provider(protocol, target)
        val reply = history.last().pendingReply({ 1L }) { null }.copy(
            remoteModel = RemoteModel(provider.id, target.id), parameters = mapOf(
                CHAT_PROTOCOL_PARAMETER to protocol.name, "model" to "synthetic-model"))
        val request = SessionRequest(Conversation(id = thread, messages = history + reply),
            reply, history, !fresh, null, fresh)
        return withContext(checkNotNull(messenger.turn(request, expected))) {
            repo(provider).generate(Mode.Chat, reply, !fresh, history).last()
        }
    }

    private fun wire(): JSONArray = captured.last().body.let { it.optJSONArray("messages") ?: it.getJSONArray("input") }
    private fun parts(i: Int) = wire().getJSONObject(i).getJSONArray("content")
    private fun image(i: Int, index: Int = 1): ByteArray {
        val content = parts(i).getJSONObject(index)
        val value = content.optJSONObject("image_url")?.getString("url") ?: content.getString("image_url")
        assertTrue(value.startsWith("data:image/png;base64,"))
        return Base64.decode(value.substringAfter(','))
    }
    private fun imageCount(): Int {
        val rows = wire()
        return (0 until rows.length()).sumOf { row ->
            val content = rows.getJSONObject(row).optJSONArray("content") ?: return@sumOf 0
            (0 until content.length()).count { i ->
                content.getJSONObject(i).getString("type") in setOf("input_image", "image_url")
            }
        }
    }
    private fun tag(sticker: MessageSticker) = "[sticker:" + sticker.code + "]"
    private fun entry(thread: String, item: Sticker) =
        library.messageSticker(book.listEnabled(thread).single { it.key == item.key }, item)

    @Test fun aStickerPromptUsesAPlainCodeEvenWhenItsAtlasIsNoLongerInTheLibrary() {
        val sticker = asset(7)
        page("T", listOf(sticker))
        val prompt = user("", entry("T", sticker))
        val answer = prompt.pendingReply({ 1L }) { null }.copy(text = "OK", status = Generation.Completed)
        book.forgetAsset(sticker.key)
        library.remove(sticker)
        fun preview(modality: String): PreviewScope {
            val route = model.copy(profile = model.profile.copy(input = setOf(modality)))
            return nextContextPreview(listOf(prompt, answer), emptyMap(), null, null,
                route to provider(ChatProtocol.ResponsesHttp, route), false).scope
        }
        assertEquals(PreviewScope.InvalidHistory, preview("image"))
        assertEquals(PreviewScope.LocalHistory, preview("text"))
    }

    @Test fun separateAttachmentAndStickerUseTheirOwnPartsAndOnlyOneCodePerLaterChoice() = runBlocking {
        val picture = asset(55)
        val bytes = library.original(picture).readBytes()
        val file = Attachment("photo", "photo.png", uri = "data:image/png;base64," + Base64.encode(bytes),
            mimeType = "image/png")
        for (protocol in ChatProtocol.entries) {
            files.clear()
            val thread = protocol.name
            val sticker = asset(protocol.ordinal + 1)
            val sheet = page(thread, listOf(sticker))
            val pick = entry(thread, sticker)
            val first = user("look", pick).copy(attachments = listOf(file))
            val answer = send(thread, listOf(first), protocol)
            assertEquals(listOf(file), files)
            assertEquals(2, imageCount())
            assertEquals("look\n" + tag(pick), parts(0).getJSONObject(0).getString("text"))
            assertArrayEquals(bytes, image(0))
            assertArrayEquals(book.page(thread, sheet).artwork, image(0, 2))
            assertTrue("stickers" in parts(0).getJSONObject(3).getString("text"))
            files.clear()
            send(thread, listOf(first, answer, user("", pick)), protocol)
            assertEquals(listOf(file), files)
            assertEquals(tag(pick), wire().getJSONObject(2).getString("content"))
            assertEquals(2, imageCount())
            assertArrayEquals(bytes, image(0))
            assertArrayEquals(book.page(thread, sheet).artwork, image(0, 2))
        }
    }

    @Test fun atlasAndAttachmentsShareBothRequestLimitsAndDoNotPublishAnOversizedTurn() = runBlocking {
        val sticker = asset(3)
        page("T", listOf(sticker))
        val provider = provider(ChatProtocol.ResponsesHttp)
        val limit = provider.responsesImageLimit
        val bytes = library.original(sticker).readBytes()
        // Reuse one small string to exercise the total-byte boundary without a giant bitmap.
        val small = "data:image/png;base64," + Base64.encode(bytes)
        val larger = "data:image/png;base64," + "AAAA".repeat(responsesImageBudget() / (limit - 1) / 4 + 1)
        for ((n, source) in listOf(limit to small, limit - 1 to larger)) {
            val file = Attachment("one", "one.png", uri = source, mimeType = "image/png")
            val prompt = user("limit").copy(attachments = List(n) { file })
            try {
                send("T", listOf(prompt))
                fail("Combined limit missed")
            } catch (expected: StickerSendFailure) {
                assertTrue(expected.beforeFirstRequest)
                assertEquals(app.getString(io.hydrion.hub.R.string.sticker_too_large), expected.message)
            }
            assertTrue(captured.isEmpty())
            assertTrue(book.stickerEvents("T", setOf(prompt.id)).isEmpty())
        }
    }

    @Test fun stagedFavoritesAndSavedSheetsGrantNothingIncludingAfterRestart() = runBlocking {
        val sticker = asset(1)
        notes.setCaption(sticker.key, "not authorized")
        notes.toggleFavorite(sticker.key)
        book.add("A", sticker)
        send("A", listOf(user("first")))
        assertEquals("first", wire().getJSONObject(0).getString("content"))
        page("A", listOf(sticker), enable = false)
        send("A", listOf(user("saved")))
        assertEquals("saved", wire().getJSONObject(0).getString("content"))
        assertTrue(ChatStickerStore(app).listEnabled("A").isEmpty())
        page("B", listOf(sticker))
        send("A", listOf(user("separate")))
        assertEquals("separate", wire().getJSONObject(0).getString("content"))
        assertTrue(captured.none { "not authorized" in it.body.toString() })
        assertTrue(files.isEmpty())
    }

    @Test fun allProtocolsUseOneFixedPageThenOnlyTheCodeAndKeepFilesOutOfTheStickerPath() = runBlocking {
        for (protocol in ChatProtocol.entries) {
            val thread = protocol.name
            val sticker = asset(protocol.ordinal + 1)
            val sheet = page(thread, listOf(sticker))
            notes.setCaption(sticker.key, "这是一张注释\n\"quoted\"")
            val item = entry(thread, sticker)
            val first = user("begin")
            output = "Hello " + tag(item)
            val reply = send(thread, listOf(first), protocol)
            assertEquals(listOf(item.code), reply.stickers.map { it.code })
            assertEquals(output, reply.text)
            assertEquals(3, parts(0).length())
            assertEquals(1, imageCount())
            assertArrayEquals(book.page(thread, sheet).artwork, image(0))
            val table = JSONObject(parts(0).getJSONObject(2).getString("text").substringAfter('\n'))
                .getJSONArray("stickers").getJSONObject(0)
            assertEquals(item.code, table.getString("code"))
            assertEquals(sticker.title, table.getString("pack"))
            assertEquals(sticker.emoji, table.getString("emoji"))
            assertEquals(notes.caption(sticker.key), table.getString("caption"))
            val old = wire().getJSONObject(0).toString()
            send(thread, listOf(first, reply, user("", item)), protocol)
            assertEquals(old, wire().getJSONObject(0).toString())
            assertEquals(tag(item), wire().getJSONObject(2).getString("content"))
            assertEquals(1, imageCount())
            val content = wire().toString()
            for (privateData in listOf(sticker.key, sticker.pack, item.id, item.stickerId, sheet, item.preview))
                assertFalse(content.contains(privateData))
            assertTrue(files.isEmpty())
        }
    }

    @Test fun appendingEditingAndTrimmingOnlyRestoresMissingPagesAtTheNewPrompt() = runBlocking {
        val primary = asset(1)
        val second = asset(2)
        val a = page("T", listOf(primary))
        notes.setCaption(primary.key, "original")
        val one = user("one")
        val r1 = send("T", listOf(one))
        val original = parts(0).toString()
        val b = page("T", listOf(second))
        val two = user("two")
        val r2 = send("T", listOf(one, r1, two))
        assertEquals(original, parts(0).toString())
        assertArrayEquals(book.page("T", b).artwork, image(2))
        val newer = parts(2).toString()
        notes.setCaption(primary.key, "new")
        val three = user("three")
        val r3 = send("T", listOf(one, r1, two, r2, three))
        assertEquals(2, imageCount())
        assertEquals(original, parts(0).toString())
        assertEquals(newer, parts(2).toString())
        assertEquals(2, parts(4).length())
        assertTrue("sticker_caption_updates" in parts(4).toString())
        assertTrue("new" in parts(4).toString())
        val four = user("four")
        val prior = listOf(two, r2, three, r3, four)
        val r4 = send("T", prior)
        assertEquals(2, imageCount())
        assertEquals(newer, parts(0).toString())
        assertEquals("three", wire().getJSONObject(2).getString("content"))
        assertArrayEquals(book.page("T", a).artwork, image(4))
        assertTrue("new" in parts(4).toString())
        val refreshed = parts(4).toString()
        notes.setCaption(primary.key, "")
        val last = user("last")
        val reply = send("T", prior + r4 + last)
        assertEquals(refreshed, parts(4).toString())
        assertTrue("sticker_caption_updates" in parts(6).toString())
        assertEquals("", JSONObject(parts(6).getJSONObject(1).getString("text"))
            .getJSONObject("sticker_caption_updates").getString("01-001"))
        send("T", prior + r4 + last + reply + user("still here"))
        assertEquals(2, imageCount())
        assertEquals("still here", wire().getJSONObject(8).getString("content"))
    }

    @Test fun expandingTheWindowAfterARefreshPreservesJustOnePngAndAnyLaterCaptionDelta() = runBlocking {
        val item = asset(1)
        page("T", listOf(item))
        notes.setCaption(item.key, "first label")
        val first = user("before cut")
        val reply = send("T", listOf(first))
        val initial = parts(0).toString()
        notes.setCaption(item.key, "after cut")
        val refresh = user("cut")
        val after = send("T", listOf(refresh))
        assertTrue("after cut" in parts(0).toString())
        send("T", listOf(first, reply, refresh, after, user("restore")))
        assertEquals(1, imageCount())
        assertEquals(initial, parts(0).toString())
        assertTrue("sticker_caption_updates" in parts(2).toString())
        assertTrue("after cut" in parts(2).toString())
        assertEquals("restore", wire().getJSONObject(4).getString("content"))
    }

    @Test fun wideningPastAReenableNeverRevokesTheReplacementCode() = runBlocking {
        val item = asset(1)
        val sheet = page("T", listOf(item))
        notes.setCaption(item.key, "earlier label")
        val one = user("before cut")
        val r1 = send("T", listOf(one))
        book.setEnabled("T", sheet, false)
        book.setEnabled("T", sheet, true)
        notes.setCaption(item.key, "current label")
        val pick = entry("T", item)
        output = tag(pick)
        val two = user("after cut")
        val r2 = send("T", listOf(two))
        val pageContent = parts(0).toString()
        val three = user("", pick)
        val restored = listOf(one, r1, two, r2, three)
        val r3 = send("T", restored)
        assertEquals(1, imageCount())
        assertFalse("earlier label" in wire().toString())
        assertEquals(pageContent, parts(2).toString())
        assertEquals(pick.code, r3.stickers.single().code)
        assertFalse("The active code must not be withdrawn after the replacement table",
            "remove_stickers" in wire().toString())
        assertEquals(tag(pick), wire().getJSONObject(4).getString("content"))
        val four = user("next")
        val r4 = send("T", restored + r3 + four)
        assertEquals(1, imageCount())
        assertFalse("remove_stickers" in wire().toString())
        // A subsequent real withdrawal must not materialize a second copy on the old slot.
        book.setEnabled("T", sheet, false)
        send("T", restored + r3 + four + r4 + user("withdraw"))
        assertEquals(0, imageCount())
        assertEquals(tag(pick), wire().getJSONObject(4).getString("content"))
        assertEquals(1, Regex("remove_stickers").findAll(wire().toString()).count())
        assertTrue("remove_stickers" in parts(8).toString())
    }

    @Test fun wideningPastAPartialRebuildWithdrawsOnlyTheAbsentSibling() = runBlocking {
        val a = asset(1)
        val b = asset(2)
        val pair = page("T", listOf(a, b))
        val keep = entry("T", a)
        val drop = entry("T", b)
        val one = user("old")
        val r1 = send("T", listOf(one))
        book.removeSticker("T", b.key, pair)
        val replacement = page("T", listOf(a))
        val two = user("rebuilt")
        val r2 = send("T", listOf(two))
        val three = user("widened")
        val restored = listOf(one, r1, two, r2, three)
        val r3 = send("T", restored)
        fun verifyWithdrawal() {
            assertEquals(1, imageCount())
            assertTrue(keep.code in parts(2).toString())
            assertFalse(drop.code in parts(2).toString())
            val delta = JSONObject(parts(4).getJSONObject(1).getString("text")).getJSONArray("remove_stickers")
            assertEquals(listOf(drop.code), (0 until delta.length()).map(delta::getString))
        }
        verifyWithdrawal()
        val firstDelta = parts(4).toString()
        val four = user("again")
        val r4 = send("T", restored + r3 + four)
        verifyWithdrawal()
        assertEquals("again", wire().getJSONObject(6).getString("content"))
        book.setEnabled("T", replacement, false)
        send("T", restored + r3 + four + r4 + user("withdraw remaining"))
        assertEquals(firstDelta, parts(4).toString())
        val delta = JSONObject(parts(8).getJSONObject(1).getString("text")).getJSONArray("remove_stickers")
        assertEquals(listOf(keep.code), (0 until delta.length()).map(delta::getString))
    }

    @Test fun restoringTwoRetiredGrantsOnlyWithdrawsTheirSharedCodeOncePerTurn() = runBlocking {
        val item = asset(1)
        val sheet = page("T", listOf(item))
        val pick = entry("T", item)
        val first = user("first grant")
        val r1 = send("T", listOf(first))
        book.setEnabled("T", sheet, false)
        book.setEnabled("T", sheet, true)
        val second = user("a new window")
        val r2 = send("T", listOf(second))
        book.setEnabled("T", sheet, false)
        val third = user("restored")
        val all = listOf(first, r1, second, r2, third)
        val r3 = send("T", all)
        fun verifyOnlyOneWithdrawal() {
            assertEquals(0, imageCount())
            assertEquals(2, parts(4).length())
            val removed = JSONObject(parts(4).getJSONObject(1).getString("text")).getJSONArray("remove_stickers")
            assertEquals(listOf(pick.code), (0 until removed.length()).map(removed::getString))
        }
        verifyOnlyOneWithdrawal()
        send("T", all + r3 + user("next"))
        verifyOnlyOneWithdrawal()
        assertEquals("next", wire().getJSONObject(6).getString("content"))
    }

    @Test fun removingAPageRevokesItsBytesAndOnlyAppendsOneRemoval() = runBlocking {
        val a = asset(1)
        val sheet = page("T", listOf(a))
        notes.setCaption(a.key, "private label")
        val pick = entry("T", a)
        val original = user("", pick)
        output = tag(pick)
        val old = send("T", listOf(original))
        assertEquals(1, old.stickers.size)
        book.setEnabled("T", sheet, false)
        val next = user("next")
        val answer = send("T", listOf(original, old, next))
        assertTrue(answer.stickers.isEmpty())
        assertEquals(tag(pick), wire().getJSONObject(0).getString("content"))
        assertEquals(0, imageCount())
        assertFalse("private label" in wire().toString())
        assertTrue("remove_stickers" in parts(2).toString())
        send("T", listOf(original, old, next, answer, user("next time")))
        assertEquals("next time", wire().getJSONObject(4).getString("content"))
        book.forgetAsset(a.key)
        library.remove(a)
        assertEquals(old.stickers, readMessage(writeMessage(old)).stickers)
        assertEquals(original.stickers, readMessage(writeMessage(original)).stickers)
    }

    @Test fun unsupportedVisionInactiveDraftAndSwappedGrantsNeverReachTheTransport() = runBlocking {
        val item = asset(3)
        val page = page("T", listOf(item))
        val pick = entry("T", item)
        suspend fun rejected(block: suspend () -> Unit) {
            try {
                block()
                fail("Dispatch must fail before calling transport")
            } catch (_: StickerSendFailure) { }
            assertTrue(captured.isEmpty())
        }
        rejected { send("T", listOf(user("no vision")), target = model.copy(profile = model.profile.copy(input = setOf("text")))) }
        rejected { send("other", listOf(user("", pick))) }
        val oldGrants = book.access("T").grants
        book.setEnabled("T", page, false)
        rejected { send("T", listOf(user("", pick))) }
        book.setEnabled("T", page, true)
        rejected { send("T", listOf(user("stale")), expected = oldGrants) }
        rejected { send("T", listOf(user("", pick.copy(code = "44-888")))) }
    }

    @Test fun editKeepsOnlyTheOriginalSlotGrantsAndLeavesOtherChatsAndNewPagesOut() = runBlocking {
        val a = asset(1)
        val original = page("T", listOf(a))
        val pick = entry("T", a)
        val first = user("one", pick)
        output = tag(pick)
        val answer = send("T", listOf(first))
        val addressed = parts(0).getJSONObject(2).toString()
        page("T", listOf(asset(2)))
        notes.setCaption(a.key, "future annotation")
        val conversation = Conversation(id = "T", messages = listOf(first, answer))
        val changed = conversation.appendEdit(first, "edited", 123L).messages.first()
        assertEquals(first.id, changed.id)
        assertNotEquals(first.sourceId, changed.sourceId)
        val retry = send("T", listOf(changed), fresh = false)
        assertEquals(listOf(pick.stickerId), retry.stickers.map { it.stickerId })
        assertEquals(1, imageCount())
        assertArrayEquals(book.page("T", original).artwork, image(0))
        assertEquals(addressed, parts(0).getJSONObject(2).toString())
        assertFalse("future annotation" in wire().toString())
        assertEquals("edited\n" + tag(pick), parts(0).getJSONObject(0).getString("text"))
        assertTrue(send("other", listOf(changed), fresh = false).stickers.isEmpty())
        assertEquals(0, imageCount())
        send("T", listOf(changed, retry, user("next")))
        assertEquals(2, imageCount())
        assertArrayEquals(book.page("T", original).artwork, image(0))
        assertTrue("future annotation" in parts(2).toString())
        book.setEnabled("T", original, false)
        assertTrue(send("T", listOf(changed), fresh = false).stickers.isEmpty())
        assertEquals(0, imageCount())
    }

    @Test fun retrySkipsNewGrantsAndNeverResurrectsAnExcludedFailedAnchor() = runBlocking {
        val prior = user("before")
        val first = asset(1)
        page("T", listOf(first))
        send("T", listOf(prior), fresh = false)
        assertEquals(0, imageCount())
        send("T", listOf(prior), target = model.copy(profile = model.profile.copy(input = setOf("text"))), fresh = false)
        assertEquals(0, imageCount())
        val failed = send("T", listOf(prior)).copy(status = Generation.Error)
        assertEquals(1, imageCount())
        val next = user("after")
        send("T", listOf(prior, failed, next))
        assertEquals(1, wire().length())
        assertEquals("after", parts(0).getJSONObject(0).getString("text"))
        assertEquals(1, imageCount())
        val fixed = parts(0).toString()
        page("T", listOf(asset(2)))
        send("T", listOf(next), fresh = false)
        assertEquals(fixed, parts(0).toString())
        assertEquals(1, imageCount())
    }

    @Test fun validProseMarkersAreResolvedButExamplesAndUnknownCodesRemainText() = runBlocking {
        val a = asset(3)
        val b = asset(4)
        page("T", listOf(a, b))
        val one = entry("T", a)
        val two = entry("T", b)
        output = "Say " + tag(one) + " " + tag(one) + " \u0060" + tag(two) + "\u0060 [sticker:99-999]"
        val reply = send("T", listOf(user("hi")))
        assertEquals(output, reply.text)
        assertEquals(listOf(one.code), reply.stickers.map { it.code })
        assertNotEquals(one.id, reply.stickers.single().id)
        assertEquals(one.stickerId, reply.stickers.single().stickerId)
    }

    @Test fun onlyTheReSelectedOccurrenceCanUseAReEnabledPage() = runBlocking {
        val session = ConversationSession(this, FakeGenerationRepository {}, {}, stickers = { messenger })
        val id = session.state.value.current.id
        val a = asset(1)
        val sheet = page(id, listOf(a))
        fun select(): MessageSticker {
            val access = book.access(id)
            return library.draftSticker(access, access.entries.single { it.key == a.key }, a)
        }
        fun validate() = messenger.checkDraft(
            session.prepareSend("local", emptyMap(), null, null)!!, ModelCatalog(emptyList()))
        session.setDraft("leave this alone")
        val old = select()
        session.addSticker(old)
        page(id, listOf(asset(2)))
        notes.setCaption(a.key, "changed caption")
        assertEquals(2, validate().size)
        book.setEnabled(id, sheet, false)
        book.setEnabled(id, sheet, true)
        val stale = session.state.value
        session.send("local", emptyMap(), null, null)
        assertEquals(stale, session.state.value)
        assertThrows(StickerSendFailure::class.java) { validate() }
        val fresh = select()
        assertNotEquals(old.draftRegistration, fresh.draftRegistration)
        assertEquals(old.snapshot(), fresh.snapshot().copy(id = old.id))
        session.addSticker(fresh)
        assertThrows(StickerSendFailure::class.java) { validate() }
        assertEquals(listOf(old, fresh), session.state.value.draft.stickers)
        session.removeSticker(old.id)
        assertEquals(book.access(id).grants, validate())
        assertEquals("leave this alone", session.state.value.draft.text)
        assertTrue(session.state.value.current.messages.isEmpty())
    }

    @Test fun localStickerOnlyTurnEchoesARealStickerAndDoesNotConsumeTheFirstRemotePage() = runBlocking {
        val scope: CoroutineScope = this
        val session = ConversationSession(scope, repo(provider(ChatProtocol.ResponsesHttp)), {}, stickers = { messenger })
        val id = session.state.value.current.id
        val a = asset(1)
        page(id, listOf(a))
        val access = book.access(id)
        val choice = library.draftSticker(access, access.entries.single(), a)
        session.addSticker(choice)
        val prepared = checkNotNull(session.prepareSend("Local", mapOf("speed" to "Fast"), null, null))
        assertTrue(session.acceptChecked(prepared, true, messenger.checkDraft(prepared, ModelCatalog(emptyList()))))
        val end = withTimeout(5_000) { session.state.first { !it.isGenerating } }
        val rows = end.current.messages
        assertEquals(2, rows.size)
        assertTrue(rows.all { it.attachments.isEmpty() })
        assertTrue(end.draft.stickers.isEmpty())
        assertEquals(tag(choice), rows.last().text)
        assertEquals(choice.code, rows.last().stickers.single().code)
        assertTrue(captured.isEmpty())
        assertTrue(book.stickerEvents(id, setOf(rows.first().id)).isEmpty())
        send(id, rows + user("online"))
        assertEquals(tag(choice), wire().getJSONObject(0).getString("content"))
        assertEquals(1, imageCount())
        assertEquals(3, parts(2).length())
    }
}
