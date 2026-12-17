package io.hydrion.hub.ui.messages

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.*
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.hydrion.hub.R
import io.hydrion.hub.ui.LocalThreadPageSearch
import io.hydrion.hub.ui.pageSearchTarget
import io.hydrion.hub.ui.theme.HubShapes

private fun AnnotatedString.Builder.markMatches(query: String, highlight: Color) {
    if (query.isBlank()) return
    val value = toString()
    var index = 0
    while (index < value.length) {
        val match = value.indexOf(query, index, ignoreCase = true)
        if (match < 0) break
        index = match + query.length
        addStyle(SpanStyle(background = highlight), match, index)
    }
}

@Composable
internal fun highlighted(value: String, query: String): AnnotatedString {
    val tint = MaterialTheme.colorScheme.primary.copy(alpha = .32f)
    return remember(value, query, tint) {
        buildAnnotatedString { append(value); markMatches(query, tint) }
    }
}

@Composable
internal fun richText(value: String, query: String, chat: Boolean, inlineCode: SpanStyle = SpanStyle(fontSize = if (chat) .86.em else TextUnit.Unspecified)): AnnotatedString {
    val colors = MaterialTheme.colorScheme
    val style = LocalMessageStyle.current.renderPalette.assistant
    val strong = LocalChatStrongWeight.current ?: FontWeight.Bold
    return remember(value, query, colors, style, chat, inlineCode, strong) {
        buildAnnotatedString {
            var start = 0
            for (match in inlineMarkdown.findAll(value)) {
                append(value.substring(start, match.range.first))
                val token = match.value
                val label = match.inlineLabel()
                when {
                    token.startsWith('`') -> withStyle(inlineCode.copy(
                        fontFamily = FontFamily.Monospace,
                        background = style.background.messageColor(), color = style.text.messageColor()
                    )) { append(label) }
                    token.startsWith("**") || token.startsWith("__") ->
                        withStyle(SpanStyle(fontWeight = strong)) { append(label) }
                    token.startsWith("~~") -> withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) {
                        append(label)
                    }
                    token.startsWith('[') -> {
                        val end = token.indexOf("](")
                        val url = token.substring(end + 2, token.length - 1)
                        appendChatLink(label, url, colors.primary)
                    }
                    else -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                        append(label)
                    }
                }
                start = match.range.last + 1
            }
            append(value.substring(start))
            markMatches(query, colors.primary.copy(alpha = .32f))
        }
    }
}

private val listLine = Regex("""^(\s*)(•|[0-9]{1,6}[.)])\s+(.+)""")

internal fun AnnotatedString.Builder.appendChatLink(label: String, url: String, color: Color) {
    withLink(LinkAnnotation.Url(url)) {
        withStyle(SpanStyle(color = color, textDecoration = TextDecoration.Underline)) { append(label) }
    }
}

@Composable
private fun Paragraph(value: String, query: String, style: TextStyle, chat: Boolean, inlineCode: SpanStyle) {
    val lines = remember(value) { value.lines().map { it to listLine.matchEntire(it) } }
    val markerLength = lines.maxOfOrNull { it.second?.groupValues?.get(2)?.length ?: 0 } ?: 0
    if (markerLength == 0) {
        Text(richText(value, query, chat, inlineCode), style = style)
        return
    }
    val gutter = with(LocalDensity.current) { (markerLength * 9).sp.toDp() } + 7.dp
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        lines.forEach { (line, match) ->
            if (match == null) {
                Text(richText(line, query, chat, inlineCode), style = style)
            } else {
                val indent = (match.groupValues[1].length.coerceAtMost(12) * 5).dp
                Row(Modifier.fillMaxWidth().padding(start = indent)) {
                    Text(match.groupValues[2], Modifier.width(gutter), style = style)
                    Text(richText(match.groupValues[3], query, chat, inlineCode), Modifier.weight(1f), style = style)
                }
            }
        }
    }
}

private val headingScales = floatArrayOf(1.45f, 1.27f, 1.13f, 1f, .94f, .88f)
private val headingLeads = floatArrayOf(1.3f, 1.35f, 1.4f, 1.45f, 1.45f, 1.45f)

@Composable
internal fun MarkdownBody(value: String, query: String, modifier: Modifier, body: TextStyle = MaterialTheme.typography.bodyLarge, chat: Boolean = false,
    fragments: Map<Int, RichFragment> = emptyMap(), images: Map<Int, RichImage> = emptyMap(), pageItem: String? = null,
    prose: TextStyle = body) {
    val parsed = remember(value) { markdownBlocks(value) }
    val search = LocalThreadPageSearch.current?.takeIf { pageItem != null && it.current?.id == pageItem }
    val needle = search?.needle ?: query
    val match = remember(parsed, search, needle) {
        if (search == null) -1 else {
            val firstLine = needle.lineSequence().first()
            parsed.indexOfFirst { it.visibleText()?.contains(firstLine, ignoreCase = true) == true }.coerceAtLeast(0)
        }
    }
    SelectionContainer {
        Column(modifier, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            parsed.forEachIndexed { index, block ->
                if (index == match && pageItem != null) Box(Modifier.fillMaxWidth().pageSearchTarget(pageItem)) {
                    MarkdownPart(block, fragments[index], images, needle, prose, body, chat)
                } else MarkdownPart(block, fragments[index], images, query, prose, body, chat)
            }
        }
    }
}

@Composable
private fun MarkdownPart(block: MarkdownBlock, rich: RichFragment?, images: Map<Int, RichImage>, query: String,
    prose: TextStyle, body: TextStyle, chat: Boolean) {
    when (block) {
        is MarkdownBlock.Paragraph -> if (rich == null) Paragraph(block.value, query, prose, chat,
            SpanStyle(fontSize = when {
                !chat -> TextUnit.Unspecified
                prose.fontSize == body.fontSize -> .86.em
                else -> body.fontSize * .86f
            }, fontWeight = body.fontWeight))
            else RichBlock(rich, block, images, query, body)
        is MarkdownBlock.Heading -> {
            val style = if (chat) body.copy(fontSize = body.fontSize * headingScales[block.level - 1],
                lineHeight = headingLeads[block.level - 1].em) else if (block.level < 3)
                MaterialTheme.typography.titleLarge else MaterialTheme.typography.titleMedium
            val weight = LocalChatStrongWeight.current ?: if (!chat) FontWeight.SemiBold else if (block.level <= 3) FontWeight.Medium else FontWeight.Normal
            if (rich == null) Text(richText(block.value, query, chat), style = style, fontWeight = weight)
            else RichBlock(rich, block, images, query, style.copy(fontWeight = weight))
        }
        is MarkdownBlock.Quote -> Row(Modifier.height(IntrinsicSize.Min)) {
            Spacer(Modifier.width(3.dp).fillMaxHeight().background(LocalMessageStyle.current.renderPalette.assistant.border.messageColor()))
            if (rich == null) Text(richText(block.value, query, chat), Modifier.padding(start = 12.dp), color = LocalContentColor.current, style = body)
            else Box(Modifier.padding(start = 12.dp)) { RichBlock(rich, block, images, query, body) }
        }
        is MarkdownBlock.Code -> if (rich == null) CodeBlock(block, query, chat) else RichBlock(rich, block, images, query, body)
        MarkdownBlock.Rule -> HorizontalDivider()
    }
}

@Composable
internal fun CodeBlock(block: MarkdownBlock.Code, query: String, chat: Boolean,
    code: AnnotatedString = highlighted(block.value, query), labelColor: Color = Color.Unspecified) {
    val copyText = rememberPlainTextCopier(R.string.turn_code_copied)
    val palette = LocalMessageStyle.current.renderPalette.assistant
    Column(Modifier.fillMaxWidth().clip(HubShapes.Small).background(palette.background.messageColor())) {
        Row(Modifier.fillMaxWidth().background(palette.border.messageColor().copy(alpha = .35f)).padding(start = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(highlighted(block.language.ifEmpty { stringResource(R.string.turn_code_label) }, query), Modifier.weight(1f), color = labelColor,
                style = if (chat) MaterialTheme.typography.labelMedium.copy(fontSize = 12.sp, letterSpacing = 0.sp) else MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            IconButton(onClick = { copyText(block.value) }) {
                Icon(Icons.Outlined.ContentCopy, stringResource(R.string.turn_copy_code), Modifier.size(16.dp))
            }
        }
        Text(code, Modifier.horizontalScroll(rememberScrollState()).padding(14.dp),
            style = if (chat) MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 19.5.sp,
                letterSpacing = 0.sp) else MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
    }
}
