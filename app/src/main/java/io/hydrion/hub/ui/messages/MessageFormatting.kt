package io.hydrion.hub.ui.messages

import io.hydrion.hub.model.Message
import io.hydrion.hub.model.Role
import kotlin.math.max
import kotlin.math.roundToInt

internal sealed interface MarkdownBlock {
    data class Paragraph(val value: String) : MarkdownBlock
    data class Heading(val value: String, val level: Int) : MarkdownBlock
    data class Quote(val value: String) : MarkdownBlock
    data class Code(val language: String, val value: String, val closed: Boolean = true) : MarkdownBlock
    data object Rule : MarkdownBlock
}

private val heading = Regex("""^(#{1,6})\s+(.+)""")
private val bullet = Regex("""^(\s*)[-*+]\s+""")

private val openingFence = Regex("""([ \t]*)(`{3,}|~{3,})(.*)""")
private val closingFence = Regex("""([ \t]*)(`{3,}|~{3,})[ \t]*""")
private fun String.isFenceMargin() = length <= 3 && '\t' !in this

private fun String.withoutFenceIndent(width: Int): String {
    var index = 0
    while (index < width && index < length) {
        when (this[index]) {
            ' ' -> index++
            '\t' -> return " ".repeat(4 - width) + substring(index + 1)
            else -> break
        }
    }
    return substring(index)
}

internal fun markdownBlocks(markdown: String): List<MarkdownBlock> = markdownBlocks(markdown, null)

internal fun markdownBlocks(markdown: String,
    onProse: ((block: Int, firstLine: Int, text: String) -> Unit)?): List<MarkdownBlock> = buildList {
    val lines = markdown.lines()
    val paragraph = mutableListOf<String>()
    var paragraphStart = 0
    fun flush() {
        if (paragraph.isNotEmpty()) {
            val text = paragraph.joinToString("\n")
            onProse?.invoke(size, paragraphStart, text)
            add(MarkdownBlock.Paragraph(text))
        }
        paragraph.clear()
    }
    var pos = 0
    while (pos < lines.size) {
        val line = lines[pos++]
        val trimmed = line.trimStart()
        val title = heading.matchEntire(trimmed)
        val fence = openingFence.matchEntire(line)?.takeUnless {
            val (_, marker, info) = it.destructured
            marker.first() == '`' && '`' in info
        }
        when {
            fence != null -> {
                flush()
                val (margin, marker, info) = fence.destructured
                // Deeper fences can occur in existing list messages. Keep their literal indentation.
                val indent = if (margin.isFenceMargin()) margin.length else 0
                val code = mutableListOf<String>()
                var closed = false
                while (pos < lines.size) {
                    val bodyLine = lines[pos++]
                    val end = closingFence.matchEntire(bodyLine)
                    if (end != null) {
                        val (endMargin, endMarker) = end.destructured
                        if ((endMargin.isFenceMargin() || endMargin == margin) && endMarker.startsWith(marker)) {
                            closed = true
                            break
                        }
                    }
                    code += bodyLine.withoutFenceIndent(indent)
                }
                val language = info.trimStart().takeWhile { !it.isWhitespace() }
                add(MarkdownBlock.Code(language, code.joinToString("\n"), closed))
            }
            title != null -> {
                flush()
                onProse?.invoke(size, pos - 1, title.groupValues[2])
                add(MarkdownBlock.Heading(title.groupValues[2], title.groupValues[1].length))
            }
            trimmed.startsWith(">") -> {
                flush()
                val quote = mutableListOf(trimmed.drop(1).trimStart())
                while (pos < lines.size && lines[pos].trimStart().startsWith(">")) {
                    quote += lines[pos++].trimStart().drop(1).trimStart()
                }
                val text = quote.joinToString("\n")
                onProse?.invoke(size, pos - quote.size, text)
                add(MarkdownBlock.Quote(text))
            }
            trimmed in listOf("---", "***", "___") -> { flush(); add(MarkdownBlock.Rule) }
            line.isBlank() -> flush()
            else -> {
                if (paragraph.isEmpty()) paragraphStart = pos - 1
                paragraph += bullet.replaceFirst(line, "$1• ")
            }
        }
    }
    flush()
}

internal val inlineMarkdown = Regex("""(`[^`\n]+`|\*\*[^*]+\*\*|__[^_]+__|\*[^*\n]+\*|_[^_\n]+_|~~[^~\n]+~~|\[[^\]\n]+]\(https?://[^\s)]+\))""")

internal fun MatchResult.inlineLabel(): String = when {
    value.startsWith('[') -> value.substring(1, value.indexOf("]("))
    value.startsWith("**") || value.startsWith("__") || value.startsWith("~~") -> value.substring(2, value.length - 2)
    else -> value.substring(1, value.lastIndex)
}

internal fun Message.searchableBody(): String = if (role == Role.User || text.isEmpty()) text else replyPlainText(text)

internal fun MarkdownBlock.visibleText(): String? {
    fun inlineText(source: String) = inlineMarkdown.replace(source) { it.inlineLabel() }
    return when (this) {
        is MarkdownBlock.Paragraph -> inlineText(value)
        is MarkdownBlock.Heading -> inlineText(value)
        is MarkdownBlock.Quote -> inlineText(value)
        is MarkdownBlock.Code -> if (language.isEmpty()) value else "$language\n$value"
        MarkdownBlock.Rule -> null
    }
}

internal fun replyPlainText(text: String): String = markdownBlocks(text).mapNotNull { it.visibleText() }.joinToString("\n")

internal fun Message.containsVisibleBody(needle: String) = searchableBody().contains(needle, ignoreCase = true) ||
    (imageKeys.isNotEmpty() && prompt.contains(needle, ignoreCase = true))

internal data class Extent(val width: Int, val height: Int)
private val sizePattern = Regex("""\s*(\d{1,5})\s*[xX×]\s*(\d{1,5})\s*""")
private val ratioPattern = Regex("""\s*(\d{1,5})\s*:\s*(\d{1,5})\s*""")

// Custom models may declare only one of these capabilities. The ratio, if declared,
// determines the output shape; the selected size supplies its longest edge.
internal fun outputSize(parameters: Map<String, String>): Extent {
    val size = sizePattern.matchEntire(parameters["size"].orEmpty())
    val width = size?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it > 0 } ?: 1024
    val height = size?.groupValues?.get(2)?.toIntOrNull()?.takeIf { it > 0 } ?: 1024
    val ratio = ratioPattern.matchEntire(parameters["aspect"].orEmpty()) ?: return Extent(width, height)
    val rw = ratio.groupValues[1].toInt()
    val rh = ratio.groupValues[2].toInt()
    if (rw == 0 || rh == 0) return Extent(width, height)
    val edge = max(width, height)
    return if (rw >= rh) Extent(edge, (edge.toDouble() * rh / rw).roundToInt().coerceAtLeast(1))
    else Extent((edge.toDouble() * rw / rh).roundToInt().coerceAtLeast(1), edge)
}

