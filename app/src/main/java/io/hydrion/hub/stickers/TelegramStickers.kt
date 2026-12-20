package io.hydrion.hub.stickers

import io.hydrion.hub.timeline.digest
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject

internal const val DEFAULT_STICKER_PROVIDER = "https://stickerapi.sbs"
internal const val LOCAL_STICKER_PACK = "local"
internal const val MAX_STICKER_BYTES = 8 * 1024 * 1024
private val packName = Regex("[A-Za-z0-9_]{1,64}")
private val telegramFile = Regex("[A-Za-z0-9_-]{1,512}")

internal fun telegramSetName(input: String): String? = runCatching {
    val text = input.trim()
    if (packName.matches(text)) return text
    val uri = URI(if ("://" !in text) "https://$text" else text)
    if (uri.userInfo != null || uri.port != -1 || text.length > 1024) return null
    val name = when {
        uri.scheme.equals("tg", true) && uri.host.equals("addstickers", true) && uri.rawPath.isEmpty() ->
            uri.rawQuery?.split('&')?.singleOrNull { it.startsWith("set=") }?.removePrefix("set=")
        uri.scheme.lowercase() in setOf("http", "https") && uri.host?.lowercase() in setOf("t.me", "telegram.me") ->
            Regex("/addstickers/([A-Za-z0-9_]{1,64})/?").matchEntire(uri.rawPath)?.groupValues?.get(1)
        else -> null
    }
    name?.takeIf(packName::matches)
}.getOrNull()

/** A provider is an HTTPS origin. Never replay a pasted URL or provider-supplied download URL. */
internal fun stickerOrigin(input: String): String? = runCatching {
    val text = input.trim()
    val uri = URI(if ("://" in text) text else "https://$text")
    require(text.length <= 255 && uri.scheme.equals("https", true) && !uri.host.isNullOrEmpty())
    require(uri.userInfo == null && uri.rawPath in setOf("", "/") && uri.query == null && uri.fragment == null)
    uri.toString().toHttpUrl().toString().removeSuffix("/")
}.getOrNull()

internal enum class StickerFormat(val extension: String, val mime: String) {
    WebP("webp", "image/webp"), Video("webm", "video/webm"), Animated("tgs", "application/x-tgsticker"),
    Png("png", "image/png"), Jpeg("jpg", "image/jpeg"), Gif("gif", "image/gif");

    val usePoster get() = this == Video || this == Animated
    val hasPlaybackPreview get() = this == Video || this == Gif
}

internal data class Sticker(
    val key: String,
    val pack: String,
    val title: String,
    val number: Int,
    val emoji: String,
    val format: StickerFormat,
    val width: Int,
    val height: Int,
    val size: Int,
) {
    val attachmentId get() = "sticker-$key"
    val filename: String get() = "sticker-" + (if (number > 0) number.toString().padStart(3, '0') else key.take(8)) +
        "." + format.extension
}

internal data class TelegramSticker(val item: Sticker, val fileId: String, val thumbnailId: String?)
internal data class TelegramSet(val origin: String, val name: String, val title: String, val items: List<TelegramSticker>)

internal fun parseTelegramSet(origin: String, name: String, body: String): TelegramSet {
    require(stickerOrigin(origin) == origin && packName.matches(name))
    val data = JSONObject(body)
    require(data.getString("source") == "telegram" && name.equals(data.getString("name"), ignoreCase = true))
    val pack = digest("$origin/${name.lowercase()}".toByteArray())
    val title = data.optString("title").trim().takeIf { it.isNotBlank() && it.length <= 160 } ?: name
    val array = data.getJSONArray("stickers")
    require(array.length() in 1..200 && data.getInt("count") == array.length())
    val items = List(array.length()) { index ->
        val obj = array.getJSONObject(index)
        val file = obj.getString("fileId")
        val unique = obj.getString("fileUniqueId")
        val thumb = if (obj.isNull("thumbnailFileId")) null else obj.getString("thumbnailFileId")
        require(telegramFile.matches(file) && telegramFile.matches(unique) && (thumb == null || telegramFile.matches(thumb)))
        val format = when {
            obj.optBoolean("isVideo") -> StickerFormat.Video
            obj.optBoolean("isAnimated") -> StickerFormat.Animated
            else -> StickerFormat.WebP
        }
        val key = digest("$pack/$unique".toByteArray())
        val bytes = obj.optLong("fileSize", 0L)
        require(bytes in 0L..MAX_STICKER_BYTES.toLong())
        val width = obj.getInt("width")
        val height = obj.getInt("height")
        require(width in 1..4096 && height in 1..4096)
        val emoji = if (obj.isNull("emoji")) "" else obj.getString("emoji").take(64)
        TelegramSticker(Sticker(key, pack, title, index + 1, emoji, format, width, height, bytes.toInt()), file, thumb)
    }
    require(items.distinctBy { it.item.key }.size == items.size)
    return TelegramSet(origin, name, title, items)
}

internal fun InputStream.readStickerBytes(limit: Int): ByteArray {
    val buffer = ByteArray(16 * 1024)
    val result = ByteArrayOutputStream()
    while (true) {
        val count = read(buffer)
        if (count < 0) break
        if (result.size() + count > limit) throw IOException("Sticker too large")
        result.write(buffer, 0, count)
    }
    if (result.size() == 0) throw IOException("Empty sticker")
    return result.toByteArray()
}

internal class StickerHttpException(val status: Int) : IOException("Sticker HTTP $status")

/** This client has no chat middleware, credentials, cookies, logging or cross-origin redirects. */
internal class TelegramStickers(client: OkHttpClient? = null) {
    private val http by lazy {
        (client ?: OkHttpClient()).newBuilder()
            .followRedirects(false).followSslRedirects(false)
            .connectTimeout(10, TimeUnit.SECONDS).callTimeout(30, TimeUnit.SECONDS).build()
    }

    suspend fun fetch(origin: String, name: String): TelegramSet {
        require(stickerOrigin(origin) == origin && packName.matches(name))
        val url = "$origin/api/telegram/stickers/$name".toHttpUrl()
        return parseTelegramSet(origin, name, get(url, 1024 * 1024).toString(Charsets.UTF_8))
    }

    suspend fun media(origin: String, file: TelegramSticker, preview: Boolean): ByteArray {
        // A missing preview must never promote a thumbnail request to a full download.
        val id = if (preview) requireNotNull(file.thumbnailId) else file.fileId
        require(stickerOrigin(origin) == origin && telegramFile.matches(id))
        val action = if (preview) "preview" else "download"
        val limit = if (preview) 1024 * 1024 else MAX_STICKER_BYTES
        val bytes = get("$origin/api/telegram/file/$id/$action".toHttpUrl(), limit)
        if (!preview && file.item.size != 0 && file.item.size != bytes.size) throw IOException("Incomplete sticker")
        return bytes
    }

    private suspend fun get(url: HttpUrl, limit: Int): ByteArray = suspendCancellableCoroutine { continuation ->
        val call = http.newCall(Request.Builder().url(url).build())
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(e)

            override fun onResponse(call: Call, response: Response) {
                try {
                    val bytes = response.use {
                        if (!it.isSuccessful) throw StickerHttpException(it.code)
                        val body = it.body ?: throw IOException("Missing sticker body")
                        if (body.contentLength() > limit) throw IOException("Sticker too large")
                        body.byteStream().readStickerBytes(limit)
                    }
                    continuation.resume(bytes)
                } catch (failure: IOException) {
                    continuation.resumeWithException(failure)
                }
            }
        })
    }
}
