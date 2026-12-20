package io.hydrion.hub.stickers

import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

internal fun packResponse(count: Int = 2): JSONObject = JSONObject().put("source", "telegram").put("name", "My_pack")
    .put("title", "Sample stickers").put("count", count)
    .put("stickers", JSONArray().apply {
        repeat(count) {
            put(JSONObject().put("fileId", "original_$it").put("fileUniqueId", "fixed_$it")
                .put("emoji", "🙂").put("thumbnailFileId", "thumb_$it").put("height", 512).put("width", 512)
                .put("isVideo", it == 1).put("isAnimated", it == 2)
                .put("preview", "https://other.invalid/redirect").put("download", "//other.invalid/unsafe"))
        }
    })

class TelegramStickersTest {
    @Test fun setLinksAreIdentifiersNotNetworkTargets() {
        listOf("My_pack", " https://t.me/addstickers/My_pack?ref=shared ", "t.me/addstickers/My_pack",
            "https://telegram.me/addstickers/My_pack/", "tg://addstickers?set=My_pack")
            .forEach { assertEquals(it, "My_pack", telegramSetName(it)) }
        listOf("", "https://t.me.somewhere.invalid/addstickers/a", "https://other@t.me/addstickers/a",
            "file:///addstickers/a", "https://t.me/addstickers/..%2Fname", "tg://addstickers?set=a&set=b",
            "https://t.me/addemoji/a", "a".repeat(65)).forEach { assertNull(it, telegramSetName(it)) }
        assertEquals("https://example.org", stickerOrigin("example.org/"))
        listOf("https://me@site.example.com", "http://example.org", "https://example.org/api",
            "https://example.org?token=hidden", "file:///tmp").forEach { assertNull(it, stickerOrigin(it)) }
    }

    @Test fun identifiersStayStableAcrossRefetchesAndDoNotCollapseRepeatedEmoji() {
        val data = packResponse(3)
        fun parse() = parseTelegramSet(DEFAULT_STICKER_PROVIDER, "my_pack", data.toString())
        val pack = parse()
        assertEquals(listOf(StickerFormat.WebP, StickerFormat.Video, StickerFormat.Animated), pack.items.map { it.item.format })
        assertEquals(3, pack.items.distinctBy { it.item.key }.size)
        data.getJSONArray("stickers").getJSONObject(0).put("fileId", "refreshed")
        assertEquals(pack.items.first().item.key, parse().items.first().item.key)
        data.put("count", 100)
        assertThrows(IllegalArgumentException::class.java) { parse() }
        data.put("count", 3).getJSONArray("stickers").getJSONObject(0).put("fileId", "../private")
        assertThrows(IllegalArgumentException::class.java) { parse() }
    }

    @Test fun tgsUsesAStillPosterWhileVideoAndGifKeepTheirPlaybackPreviews() {
        assertTrue(StickerFormat.Animated.usePoster)
        assertFalse(StickerFormat.Animated.hasPlaybackPreview)
        assertTrue(StickerFormat.Video.hasPlaybackPreview)
        assertTrue(StickerFormat.Gif.hasPlaybackPreview)
    }

    @Test fun onlyExpectedOriginAndPathsReceiveRequestsAndRedirectsAreNotFollowed() = runBlocking {
        val calls = AtomicInteger(0)
        val client = OkHttpClient.Builder().addInterceptor {
            val request = it.request()
            assertEquals("stickerapi.sbs", request.url.host)
            assertNull(request.header("Authorization"))
            assertNull(request.header("Cookie"))
            assertNull(request.url.query)
            val pos = calls.incrementAndGet()
            val path = listOf("/api/telegram/stickers/My_pack", "/api/telegram/file/thumb_0/preview",
                "/api/telegram/file/original_0/download", "/api/telegram/file/redirect/download")[pos - 1]
            assertEquals(path, request.url.encodedPath)
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).header("Location", "https://other.invalid")
                .message("mock").code(if (pos == 4) 302 else 200)
                .body((if (pos == 1) packResponse().toString() else "file").toResponseBody()).build()
        }.build()
        val api = TelegramStickers(client)
        val set = api.fetch(DEFAULT_STICKER_PROVIDER, "My_pack")
        val item = set.items.first()
        assertEquals(4, api.media(set.origin, item, true).size)
        assertEquals(4, api.media(set.origin, item, false).size)
        val error = runCatching { api.media(set.origin, item.copy(fileId = "redirect"), false) }.exceptionOrNull()
        assertEquals(302, (error as StickerHttpException).status)
        assertEquals(4, calls.get())
    }

    @Test fun oversizedOrEmptyBodiesCannotBeUsedAsFiles() {
        assertThrows(IOException::class.java) { ByteArray(100).inputStream().readStickerBytes(99) }
        assertThrows(IOException::class.java) { ByteArray(0).inputStream().readStickerBytes(99) }
        assertEquals(100, ByteArray(100).inputStream().readStickerBytes(100).size)
    }
}
