package io.hydrion.hub.ui.messages

import androidx.compose.foundation.Image
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em

@Composable
internal fun RichBlock(fragment: RichFragment, block: MarkdownBlock, images: Map<Int, RichImage>, query: String, style: TextStyle,
    stickers: AssistantStickers = AssistantStickers.Empty) {
    when (fragment) {
        is RichFragment.Chart -> androidx.compose.runtime.key((block as MarkdownBlock.Code).value) { MessageChartCard(fragment.data) }
        is RichFragment.Diagram -> {
            val code = block as MarkdownBlock.Code
            val image = images[fragment.slot]
            if (image == null) CodeBlock(code, query, chat = true)
            else Image(image.bitmap, code.value, Modifier.fillMaxWidth().heightIn(max = 560.dp)
                .aspectRatio(image.width / image.height).testTag("rich-diagram"))
        }
        is RichFragment.Formula -> {
            val s = fragment.line.spans.singleOrNull()
            if (s?.display == true && (fragment.line.text.take(s.start) + fragment.line.text.drop(s.end)).isBlank()) {
                val image = images[s.slot]
                if (image == null) CodeBlock(MarkdownBlock.Code("LaTeX", fragment.line.text), query, chat = true)
                else Image(image.bitmap, fragment.line.text, Modifier.fillMaxWidth().heightIn(max = 400.dp)
                    .aspectRatio(image.width / image.height).testTag("rich-display-math"))
            } else RichLine(fragment.line, query, style, images, stickers,
                proseWeight = if (block is MarkdownBlock.Paragraph) LocalChatProseWeight.current else null)
        }
        is RichFragment.Table -> BoxWithConstraints(Modifier.fillMaxWidth().testTag("rich-math-table")) {
            val width = (maxWidth / fragment.rows.first().size).coerceAtLeast(80.dp)
            val marks = remember(fragment, block, stickers) {
                if (stickers.inline.isEmpty()) null else {
                    val source = (block as MarkdownBlock.Paragraph).value
                    var pos = 0
                    fragment.rows.map { row ->
                        row.map { cell ->
                            val start = source.indexOf(cell.text, pos)
                            if (start < 0) AssistantStickers.Empty else {
                                pos = start + cell.text.length
                                stickers.slice(start, cell.text.length)
                            }
                        }
                    }
                }
            }
            Column(Modifier.horizontalScroll(rememberScrollState())) {
                for ((rowIndex, row) in fragment.rows.withIndex()) {
                    Row {
                        for ((column, cell) in row.withIndex()) Box(Modifier.width(width).padding(horizontal = 6.dp, vertical = 4.dp)) {
                            RichLine(cell, query, if (rowIndex == 0) style.copy(fontWeight = LocalChatStrongWeight.current ?: FontWeight.SemiBold) else style,
                                images, marks?.get(rowIndex)?.get(column) ?: AssistantStickers.Empty)
                        }
                    }
                    HorizontalDivider(Modifier.width(width * row.size))
                }
            }
        }
    }
}

@Composable
private fun RichLine(line: MathLine, query: String, style: TextStyle, images: Map<Int, RichImage>, stickers: AssistantStickers,
    proseWeight: FontWeight? = null) {
    val inline = mutableMapOf<String, InlineTextContent>()
    inline.putAll(stickers.inline)
    val codeStyle = SpanStyle(fontSize = .86.em, fontWeight = style.fontWeight)
    val content = buildAnnotatedString {
        var pos = 0
        for (span in line.spans) {
            append(richText(line.text.substring(pos, span.start), query, true, codeStyle, stickers.slice(pos, span.start - pos)))
            val literal = line.text.substring(span.start, span.end)
            val image = images[span.slot]
            if (image == null || image.width > 400) {
                withStyle(SpanStyle(fontFamily = FontFamily.Monospace, fontWeight = style.fontWeight)) { append(literal) }
            } else {
                val id = span.slot.toString()
                inline[id] = InlineTextContent(Placeholder((image.width / 16).em, (image.height / 16).em,
                    PlaceholderVerticalAlign.TextCenter)) {
                    Image(image.bitmap, null, Modifier.fillMaxSize().testTag("rich-inline-math"))
                }
                appendInlineContent(id, literal)
            }
            pos = span.end
        }
        append(richText(line.text.substring(pos), query, true, codeStyle, stickers.slice(pos, line.text.length - pos)))
    }
    Text(content, style = style.copy(fontWeight = proseWeight ?: style.fontWeight), inlineContent = inline)
}
