package io.hydrion.hub.ui.messages

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

private val linePrefix = Regex("""^(?:(?:>|[-+*]|[0-9]+[.)])\s+)+""")
private val heading = Regex("""^(?:#{1,6}\s.*|\*\*.+\*\*|__.+__)$""")
private val leadingLabel = Regex("""^(?:\*\*[^*]+\*\*|__[^_]+__)\s*[:：]\s*""")
private val shortSentenceEnd = Regex("""[。！？…；!?;]|\.(?:\s|$)""")

/** Use a closed line for a live title, so an unfinished sentence stays in the preview. */
internal fun thoughtSummary(text: String, running: Boolean): String? {
    val limit = 2000
    val window = if (!running) text.take(limit) else {
        val tail = if (text.length > limit) text.takeLast(limit).substringAfter('\n', "") else text
        tail.substringBeforeLast('\n', "")
    }
    var fence: Char? = null
    var latest: String? = null
    for (line in window.lineSequence()) {
        val content = line.trim().removePrefix(">").trimStart().replaceFirst(linePrefix, "")
        if (content.startsWith("```") || content.startsWith("~~~")) {
            if (fence == null) fence = content[0] else if (fence == content[0]) fence = null
            continue
        }
        if (fence != null || content.isEmpty() || heading.matches(content)) continue
        val plain = content.replaceFirst(leadingLabel, "").replace("**", "").replace("__", "")
            .replace("~~", "").replace("`", "").replace("*", "")
        val sentence = plain.take(shortSentenceEnd.find(plain)?.range?.first ?: plain.length).trim()
        if (sentence.none(Char::isLetterOrDigit)) continue
        latest = if (sentence.codePointCount(0, sentence.length) <= 24) sentence
            else sentence.take(sentence.offsetByCodePoints(0, 24)).trimEnd() + "…"
        if (!running) return latest
    }
    return latest
}

@Composable
internal fun ChatThoughtContent(text: String, query: String, slot: Int, full: Boolean) {
    val width = Modifier.fillMaxWidth()
    val frame = if (full) width.testTag("step-thought-full:$slot") else {
        val scroll = rememberScrollState()
        width.testTag("step-thought-preview:$slot").heightIn(max = 100.dp)
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
            .drawWithCache {
                val opacityEdge = (64f / size.height.coerceAtLeast(1f)).coerceAtMost(.5f)
                val brush = Brush.verticalGradient(0f to Color.Transparent, opacityEdge to Color.Black,
                    (1f - opacityEdge) to Color.Black, 1f to Color.Transparent)
                onDrawWithContent {
                    drawContent()
                    if (scroll.maxValue in 1 until Int.MAX_VALUE) drawRect(brush, blendMode = BlendMode.DstIn)
                }
            }
            // Reverse layout pins the latest line during measurement. Only the chat list accepts drags.
            .verticalScroll(scroll, enabled = false, reverseScrolling = true)
    }
    Box(frame) {
        val body = MaterialTheme.typography.bodySmall.copy(fontFamily = LocalTextStyle.current.fontFamily)
        MarkdownBody(text, query, width, body = body, chat = true)
    }
}
