package io.hydrion.hub.ui.messages

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.unit.em
import io.hydrion.hub.model.Message
import io.hydrion.hub.model.MessageSticker
import io.hydrion.hub.model.StickerToken
import io.hydrion.hub.model.isActive
import io.hydrion.hub.model.stickerTokensIn

@Composable
internal fun rememberAssistantStickers(message: Message): AssistantStickers {
    if (message.stickers.isEmpty()) return AssistantStickers.Empty
    val text = message.text
    val streaming = message.status.isActive
    // New prose after a complete marker need not reparse the reply on each delta. Closing
    // code/link delimiters can change its meaning. Always reconcile the whole final text.
    val prefix = if (streaming) text.take(text.indexOfLast { it == ']' || it == '`' || it == ')' || it == '>' } + 1) else text
    return remember(prefix, message.stickers, streaming, prefix.length == text.length) {
        AssistantStickers.bind(text, message.stickers)
    }
}

/** A view over the original ranges. Never rewrite message text, search targets or Step offsets. */
internal class AssistantStickers private constructor(
    private val tokens: List<StickerToken>,
    val inline: Map<String, InlineTextContent>
) {
    companion object {
        val Empty = AssistantStickers(emptyList(), emptyMap())

        fun bind(text: String, snapshots: List<MessageSticker>): AssistantStickers {
            if (snapshots.isEmpty()) return Empty
            val byCode = snapshots.groupBy { it.code }
            val tokens = stickerTokensIn(text).asSequence().filter { byCode[it.code]?.size == 1 }.take(25).toList()
            if (tokens.isEmpty()) return Empty
            val size = if (tokens.size == 1 && text.trim() == tokens.single().literal) 7.em else 4.em
            val placeholder = Placeholder(size, size, PlaceholderVerticalAlign.TextCenter)
            val inline = tokens.map { it.code }.distinct().associateWith { code ->
                val item = byCode.getValue(code).single()
                InlineTextContent(placeholder) { DisableSelection { MessageStickerArt(item, Modifier.fillMaxSize()) } }
            }
            return AssistantStickers(tokens, inline)
        }
    }

    fun slice(start: Int, length: Int): AssistantStickers {
        if (tokens.isEmpty()) return Empty
        val selected = tokens.mapNotNull {
            if (it.start >= start && it.start + it.literal.length <= start + length) it.copy(start = it.start - start) else null
        }
        return if (selected.isEmpty()) Empty else AssistantStickers(selected, inline)
    }

    /** Headings, quotes and bullets change line prefixes only. Measure source ranges from each line end. */
    fun blocks(source: String): Pair<List<MarkdownBlock>, Map<Int, AssistantStickers>> {
        if (tokens.isEmpty()) return markdownBlocks(source) to emptyMap()
        val ends = Regex("\r\n?|\n").findAll(source).map { it.range.first }.toList() + source.length
        val byLine = tokens.groupBy { -ends.binarySearch(it.start) - 1 }
        val runs = mutableMapOf<Int, AssistantStickers>()
        val blocks = markdownBlocks(source) { index, firstLine, text ->
            val selected = mutableListOf<StickerToken>()
            var offset = 0
            text.lineSequence().forEachIndexed { n, line ->
                val lineIndex = firstLine + n
                offset += line.length
                for (token in byLine[lineIndex].orEmpty()) {
                    selected += token.copy(start = offset - (ends[lineIndex] - token.start))
                }
                offset++
            }
            if (selected.isNotEmpty()) runs[index] = AssistantStickers(selected, inline)
        }
        return blocks to runs
    }

    fun appendTo(builder: AnnotatedString.Builder, text: String, sourceStart: Int) {
        var cursor = 0
        for (token in tokens) {
            val offset = token.start - sourceStart
            if (offset < cursor || offset >= text.length || !text.startsWith(token.literal, offset)) continue
            builder.append(text.substring(cursor, offset))
            builder.appendInlineContent(token.code, token.literal)
            cursor = offset + token.literal.length
        }
        builder.append(if (cursor == 0) text else text.substring(cursor))
    }
}

private val StickerToken.literal get() = "[sticker:$code]"
