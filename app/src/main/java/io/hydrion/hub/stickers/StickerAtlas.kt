package io.hydrion.hub.stickers

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import androidx.core.graphics.createBitmap
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.DELETE_ON_CLOSE
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.util.UUID
import kotlin.math.ceil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray

private const val TILE = 256
internal const val RECOMMENDED_ATLAS_COLUMNS = 4
internal const val MAX_ATLAS_COLUMNS = 5
// Capacity of one PNG and its matching name table. A selection may span many pages.
internal const val ATLAS_CAPACITY = MAX_ATLAS_COLUMNS * MAX_ATLAS_COLUMNS
private const val SIDE = TILE * RECOMMENDED_ATLAS_COLUMNS
internal const val MAX_ATLAS_SIDE = TILE * MAX_ATLAS_COLUMNS
internal const val MAX_ATLAS_BYTES = 8 * 1024 * 1024

internal data class AtlasPage(val entries: List<ChatSticker>, val columns: Int)

/** Automatic pages hold up to 4×4. Manual choices fix a prefix of the layout only.
 * A zero in that prefix keeps the corresponding page automatic. */
internal fun arrangeAtlas(entries: List<ChatSticker>, choices: List<Int> = emptyList()): List<AtlasPage> {
    val seen = hashSetOf<String>()
    require(entries.isNotEmpty() && entries.all { seen.add(it.id) })
    return buildList {
        var start = 0
        while (start < entries.size) {
            val choice = choices.getOrNull(size) ?: 0
            require(choice in 0..MAX_ATLAS_COLUMNS)
            val remaining = entries.size - start
            val columns = if (choice > 0) choice else (1..RECOMMENDED_ATLAS_COLUMNS)
                .firstOrNull { it * it >= remaining } ?: RECOMMENDED_ATLAS_COLUMNS
            val end = start + minOf(remaining, columns * columns)
            add(AtlasPage(entries.subList(start, end), columns))
            start = end
        }
    }
}

/** A name table is independent of the artwork. Never include a source URL or a file path. */
internal data class StickerLabel(val code: String, val pack: String, val emoji: String)

internal fun atlasLabels(entries: List<ChatSticker>, library: Map<String, Sticker>) = entries.map { entry ->
    val item = library.getValue(entry.key)
    StickerLabel(entry.code, item.title, item.emoji)
}

internal class LocalAtlas(val artwork: ByteArray, val labels: List<StickerLabel>) {
    init {
        require(artwork.size in 1..MAX_ATLAS_BYTES)
        require(labels.size in 1..ATLAS_CAPACITY && labels.distinctBy { it.code }.size == labels.size)
    }

    fun nameTable() = JSONArray().apply {
        for (label in labels) put(JSONArray().put(label.code).put(label.pack).put(label.emoji))
    }.toString()

    companion object {
        fun decodeNames(text: String): List<StickerLabel> {
            val names = JSONArray(text)
            require(names.length() in 1..ATLAS_CAPACITY)
            return List(names.length()) { i ->
                val row = names.getJSONArray(i)
                StickerLabel(row.getString(0), row.getString(1), row.getString(2))
            }
        }

        fun encode(bitmap: Bitmap, names: List<StickerLabel>): LocalAtlas {
            require(bitmap.height == bitmap.width && (bitmap.width == SIDE || bitmap.width == MAX_ATLAS_SIDE))
            val columns = bitmap.width / TILE
            require(names.size in 1..columns * columns)
            val bytes = ByteArrayOutputStream()
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, bytes))
            return LocalAtlas(bytes.toByteArray(), names)
        }
    }
}


/** Generate only the selected cells, in selection order. No message attachment or cache file. */
internal suspend fun StickerStore.renderAtlas(
    entries: List<ChatSticker>,
    saved: Map<String, Sticker>,
    columns: Int = RECOMMENDED_ATLAS_COLUMNS,
): Bitmap {
    require(columns in 1..MAX_ATLAS_COLUMNS && entries.size in 1..columns * columns)
    require(entries.distinctBy { it.id }.size == entries.size)
    val side = if (columns == MAX_ATLAS_COLUMNS) MAX_ATLAS_SIDE else SIDE
    // Use even cells for equal margins. A 3×3 sheet has three 340 px cells and
    // two pixels of background at each edge. The original 4×4 coordinates stay exact.
    val cell = side / (columns * 2) * 2
    val margin = (side - cell * columns) / 2f
    val zoom = cell.toFloat() / TILE
    val imageEdge = ceil(224 * zoom).toInt()
    val result = createBitmap(side, side, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(result)
    val background = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xff242c35.toInt() }
    val image = Paint(Paint.FILTER_BITMAP_FLAG)
    val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xfff4f7fa.toInt()
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        textSize = 26f
    }
    try {
        canvas.drawColor(0xff141a21.toInt())
        canvas.translate(margin, margin)
        canvas.scale(zoom, zoom)
        for ((i, entry) in entries.withIndex()) {
            currentCoroutineContext().ensureActive()
            val left = (i % columns) * TILE.toFloat()
            val top = (i / columns) * TILE.toFloat()
            val cx = left + TILE / 2f
            val cy = top + 109f
            val tile = RectF(left + 5, top + 5, left + TILE - 5, top + TILE - 5)
            canvas.drawRoundRect(tile, 22f, 22f, background)
            val bitmap = thumbnail(saved.getValue(entry.key), imageEdge)
            try {
                val scale = minOf(112f / bitmap.width, 96f / bitmap.height)
                val dx = bitmap.width * scale
                val dy = bitmap.height * scale
                canvas.drawBitmap(bitmap, null, RectF(cx - dx, cy - dy, cx + dx, cy + dy), image)
            } finally {
                bitmap.recycle()
            }
            label.textSize = 26f
            label.textSize *= minOf(1f, 218f / label.measureText(entry.code))
            canvas.drawText(entry.code, cx, top + 237f, label)
        }
        return result
    } catch (cause: Throwable) {
        result.recycle()
        throw cause
    }
}

/** Render only on explicit save, outside the conversation's publication lock. The
 * displayed page is already full resolution and is never redrawn or recycled here. */
internal suspend fun StickerStore.withAtlasPages(
    plan: List<AtlasPage>, library: Map<String, Sticker>, visible: Int, image: Bitmap,
    save: (Sequence<LocalAtlas>) -> Unit,
) = withContext(Dispatchers.IO) {
    val labels = plan.map { atlasLabels(it.entries, library) }
    suspend fun encode(index: Int): LocalAtlas {
        currentCoroutineContext().ensureActive()
        val page = plan[index]
        val bitmap = if (index == visible) image else renderAtlas(page.entries, library, page.columns)
        return try {
            LocalAtlas.encode(bitmap, labels[index])
        } finally {
            if (index != visible) bitmap.recycle()
        }
    }

    // Spill longer runs to a private, delete-on-close file. The save transaction
    // reads one compressed page at a time regardless of the number of stickers.
    if (plan.size <= 2) {
        val pages = plan.indices.map { encode(it) }
        currentCoroutineContext().ensureActive()
        save(pages.asSequence())
    } else {
        val file = File(cacheDirectory, "atlas-${UUID.randomUUID()}")
        FileChannel.open(file.toPath(), CREATE_NEW, READ, WRITE, DELETE_ON_CLOSE).use { channel ->
            val out = Channels.newOutputStream(channel)
            val sizes = plan.indices.map { index ->
                val png = encode(index).artwork
                out.write(png)
                png.size
            }
            channel.position(0)
            val input = DataInputStream(Channels.newInputStream(channel))
            currentCoroutineContext().ensureActive()
            save(sizes.asSequence().mapIndexed { index, size ->
                LocalAtlas(ByteArray(size).also(input::readFully), labels[index])
            })
        }
    }
}
