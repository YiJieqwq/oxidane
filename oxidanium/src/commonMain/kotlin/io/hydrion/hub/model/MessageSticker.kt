package io.hydrion.hub.model

import kotlin.io.encoding.Base64

private val stickerUuid = Regex("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
private val stickerCode = Regex("[0-9]{2,10}-[0-9]{3,10}")

/** A single occurrence. Its local snapshot survives library removal, but grants no access to the original. */
data class MessageSticker(
    val id: String,
    val stickerId: String,
    val code: String,
    val emoji: String,
    val preview: String,
    // Present only on an explicit draft selection. A snapshot cannot authorize a new send.
    val draftRegistration: String? = null,
) {
    init {
        require(stickerUuid.matches(id) && stickerUuid.matches(stickerId))
        require(stickerCode.matches(code))
        require(emoji.length <= 64 && emoji.none { it.isISOControl() || it == '/' || it == '\\' || it == ':' })
        require(preview.length in 28..131_072 && preview.length % 4 == 0)
        // Check the WebP envelope once at creation/import. Copying a streaming message reuses this object.
        val bytes = Base64.decode(preview)
        require(bytes.decodeToString(0, 4) == "RIFF" && bytes.decodeToString(8, 12) == "WEBP")
        val size = (0..3).sumOf { (bytes[it + 4].toInt() and 255) shl (8 * it) }
        require(size == bytes.size - 8)
        require(bytes.decodeToString(12, 16) in listOf("VP8 ", "VP8L", "VP8X"))
    }

    fun snapshot(): MessageSticker = if (draftRegistration == null) this else copy(draftRegistration = null)

    override fun toString() = "MessageSticker(code=$code)"
}
