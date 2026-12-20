package io.hydrion.hub.stickers

import android.graphics.Bitmap
import android.os.Build
import android.util.Base64
import androidx.core.graphics.scale
import io.hydrion.hub.model.MessageSticker
import java.io.ByteArrayOutputStream
import java.util.UUID

// Both values come from one read of the current conversation. Disabling and
// re-enabling the very same page gives it another grant, even if the image never changes.
internal fun StickerAccess.registration(id: String, code: String): String? {
    val sheet = entries.singleOrNull { it.id == id && it.code == code }?.sheet ?: return null
    val grant = grants[sheet] ?: return null
    return "$sheet:$grant"
}

/** Only a tap on a registered sticker can create a fresh draft selection. */
internal fun StickerStore.draftSticker(access: StickerAccess, entry: ChatSticker, item: Sticker): MessageSticker {
    check(entry.enabled && entry in access.entries)
    return messageSticker(entry, item, checkNotNull(access.registration(entry.id, entry.code)))
}

/** Local history owns a small transparent still, never a URI or a capability to the library.
 * Only the short code is used by the provider adapter. */
internal fun StickerStore.messageSticker(entry: ChatSticker, item: Sticker): MessageSticker =
    messageSticker(entry, item, null)

private fun StickerStore.messageSticker(entry: ChatSticker, item: Sticker, registration: String?): MessageSticker {
    require(entry.enabled && entry.sheet != null && entry.key == item.key)
    val source = thumbnail(item, 320)
    try {
        val scale = minOf(1f, 320f / maxOf(source.width, source.height))
        val pixels = if (scale >= 1f) source else source.scale(
            maxOf(1, (source.width * scale).toInt()), maxOf(1, (source.height * scale).toInt()), true)
        try {
            @Suppress("DEPRECATION")
            val format = if (Build.VERSION.SDK_INT >= 30) Bitmap.CompressFormat.WEBP_LOSSY else Bitmap.CompressFormat.WEBP
            val output = ByteArrayOutputStream()
            for (quality in listOf(90, 75, 52)) {
                output.reset()
                check(pixels.compress(format, quality, output))
                if (output.size() <= 96 * 1024) break
            }
            check(output.size() in 1..96 * 1024)
            val emoji = item.emoji.takeIf { it.length <= 64 &&
                it.none { c -> c.isISOControl() || c == '/' || c == '\\' || c == ':' } }.orEmpty()
            return MessageSticker(UUID.randomUUID().toString(), entry.id, entry.code, emoji,
                Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP), registration)
        } finally {
            if (pixels !== source) pixels.recycle()
        }
    } finally {
        source.recycle()
    }
}
