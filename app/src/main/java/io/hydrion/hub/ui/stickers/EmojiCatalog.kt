package io.hydrion.hub.ui.stickers

import android.content.Context
import android.icu.text.BreakIterator
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import java.util.Locale

internal data class EmojiEntry(
    val group: Int,
    val emoji: String,
    val english: String,
    val chinese: String,
    val keywords: String,
    val variants: List<String>,
) {
    fun matches(words: List<String>) = words.all {
        keywords.contains(it, ignoreCase = true) || english.contains(it, ignoreCase = true) ||
            chinese.contains(it) || emoji.contains(it) || variants.contains(it)
    }
}

internal fun readEmoji(context: Context) = context.assets.open("emoji.tsv").bufferedReader().useLines { lines ->
    lines.map {
        val fields = it.split('\t')
        EmojiEntry(fields[0].toInt(), fields[1], fields[2], fields[3], fields[4],
            fields.getOrNull(5)?.split(' ').orEmpty())
    }.toList()
}

/** Use grapheme boundaries for joined families, flags, keycaps and skin tones. */
internal fun TextFieldValue.editEmoji(insert: String): TextFieldValue {
    var start = selection.min
    var end = selection.max
    if (insert.isEmpty() && selection.collapsed && start == 0) return this
    if (text.isNotEmpty()) {
        val breaks = BreakIterator.getCharacterInstance(Locale.ROOT).apply { setText(this@editEmoji.text) }
        if ((insert.isEmpty() && selection.collapsed) || !breaks.isBoundary(start)) {
            start = breaks.preceding(start).coerceAtLeast(0)
        }
        if (!breaks.isBoundary(end)) end = breaks.following(end).takeIf { it >= 0 } ?: text.length
    }
    return TextFieldValue(text.replaceRange(start, end, insert), TextRange(start + insert.length))
}
