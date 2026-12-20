package io.hydrion.hub.model

import org.commonmark.node.AbstractVisitor
import org.commonmark.node.Image
import org.commonmark.node.Link
import org.commonmark.node.Text
import org.commonmark.parser.IncludeSourceSpans
import org.commonmark.parser.Parser

/** Plain text for the provider, clipboard and text-only shares. No private image or library address. */
internal fun Message.stickerInputText(): String {
    if (role != Role.User || stickers.isEmpty()) return text
    val codes = stickers.joinToString(" ") { "[sticker:" + it.code + "]" }
    return if (text.isBlank()) codes else text + "\n" + codes
}

private val stickerMarkdown = Parser.builder().includeSourceSpans(IncludeSourceSpans.BLOCKS_AND_INLINES).build()
private val stickerMarker = Regex("""\[sticker:([0-9]{2,10}-[0-9]{3,10})]""")

internal data class StickerToken(val start: Int, val code: String)

internal fun stickerCodesIn(text: String): List<String> = stickerTokensIn(text).map { it.code }

/** Only literal prose markers count. Keep UTF-16 positions in the unmodified reply, including any Steps. */
internal fun stickerTokensIn(text: String): List<StickerToken> {
    if ("[sticker:" !in text) return emptyList()
    val tokens = mutableListOf<StickerToken>()
    stickerMarkdown.parse(text).accept(object : AbstractVisitor() {
        override fun visit(link: Link) = Unit
        override fun visit(image: Image) = Unit

        override fun visit(node: Text) {
            for (span in node.sourceSpans) {
                val raw = text.substring(span.inputIndex, span.inputIndex + span.length)
                for (match in stickerMarker.findAll(raw)) {
                    val start = span.inputIndex + match.range.first
                    var back = start
                    while (back > 0 && text[back - 1] == '\\') back--
                    if ((start - back) % 2 == 0) tokens += StickerToken(start, match.groupValues[1])
                }
            }
        }
    })
    return tokens
}
