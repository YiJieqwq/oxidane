package io.hydrion.hub.stickers

import android.graphics.Bitmap
import android.net.Uri
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject

/** Export the current layout without registering any pages or changing chat access. */
internal suspend fun StickerStore.exportAtlas(
    uri: Uri, plan: List<AtlasPage>, library: Map<String, Sticker>, visible: Int, image: Bitmap,
    captions: Map<String, String>, localName: String,
) {
    require(visible in plan.indices)
    val shown = plan[visible]
    require(shown.columns in 1..MAX_ATLAS_COLUMNS && shown.entries.size in 1..shown.columns * shown.columns)
    require((shown.columns == MAX_ATLAS_COLUMNS) == (image.width == MAX_ATLAS_SIDE))
    val context = currentCoroutineContext()
    // withAtlasPages finishes encoding every PNG before we truncate the chosen document.
    withAtlasPages(plan, library, visible, image) { pages ->
        context.ensureActive()
        openExportDocument(uri).buffered().use { output ->
            ZipOutputStream(output).use { zip ->
                zip.setLevel(Deflater.BEST_SPEED)
                val manifest = JSONArray()
                pages.forEachIndexed { index, page ->
                    context.ensureActive()
                    val layout = plan[index]
                    val name = "atlas-${(index + 1).toString().padStart(3, '0')}.png"
                    zip.writeAtlasEntry(name, page.artwork)
                    val stickers = JSONArray()
                    page.labels.forEachIndexed { cell, label ->
                        val key = layout.entries[cell].key
                        stickers.put(JSONObject().put("code", label.code).put("name", label.pack.ifBlank { localName })
                            .put("emoji", label.emoji).put("caption", captions[key].orEmpty()))
                    }
                    manifest.put(JSONObject().put("image", name)
                        .put("columns", layout.columns).put("stickers", stickers))
                }
                context.ensureActive()
                val json = JSONObject().put("pages", manifest).toString(2)
                zip.writeAtlasEntry("atlas.json", json.toByteArray(Charsets.UTF_8))
            }
        }
    }
}

private fun ZipOutputStream.writeAtlasEntry(name: String, bytes: ByteArray) {
    putNextEntry(ZipEntry(name))
    write(bytes)
    closeEntry()
}
