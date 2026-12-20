package io.hydrion.hub.stickers

import java.nio.ByteBuffer

/** Reused 8-bit YUV420 planes. Alpha is a full-range opacity mask, not a second colour image. */
internal class StickerPixels(private val width: Int, private val height: Int, alpha: Boolean) {
    private val chromaWidth = (width + 1) / 2
    private val y = ByteArray(width * height)
    private val u = ByteArray(chromaWidth * ((height + 1) / 2))
    private val v = ByteArray(u.size)
    private val mask = if (alpha) ByteArray(y.size) else null
    val argb = IntArray(y.size)

    // flexible YUV can have row padding and interleaved chroma. The final row may have no padding.
    fun copyPlane(index: Int, data: ByteBuffer, rowStride: Int, pixelStride: Int, left: Int, top: Int) {
        val plane = when (index) {
            0 -> y
            1 -> u
            2 -> v
            else -> requireNotNull(mask)
        }
        val cols = if (index == 1 || index == 2) chromaWidth else width
        val rows = plane.size / cols
        val start = data.position() + top * rowStride + left * pixelStride
        for (row in 0 until rows) {
            val pos = start + row * rowStride
            val dst = row * cols
            if (pixelStride == 1) {
                data.position(pos)
                data.get(plane, dst, cols)
            } else {
                for (i in 0 until cols) plane[dst + i] = data.get(pos + i * pixelStride)
            }
        }
    }

    // Fixed-point BT.601 / BT.709. Bitmap.setPixels accepts straight ARGB and premultiplies once.
    fun compose(full: Boolean, bt709: Boolean) {
        val luma = if (full) 256 else 298
        val offset = if (full) 0 else 16
        val redV = if (bt709) (if (full) 403 else 459) else (if (full) 359 else 409)
        val greenU = if (bt709) (if (full) 48 else 55) else (if (full) 88 else 100)
        val greenV = if (bt709) (if (full) 120 else 136) else (if (full) 183 else 208)
        val blueU = if (bt709) (if (full) 475 else 541) else (if (full) 454 else 516)
        for (row in 0 until height) {
            val rowStart = row * width
            val uvStart = (row / 2) * chromaWidth
            for (col in 0 until width) {
                val i = rowStart + col
                val a = if (mask != null) mask[i].toInt() and 255 else 255
                if (a == 0) {
                    argb[i] = 0
                    continue
                }
                val uv = uvStart + col / 2
                val light = ((y[i].toInt() and 255) - offset) * luma + 128
                val cb = (u[uv].toInt() and 255) - 128
                val cr = (v[uv].toInt() and 255) - 128
                val r = ((light + redV * cr) shr 8).coerceIn(0, 255)
                val g = ((light - greenU * cb - greenV * cr) shr 8).coerceIn(0, 255)
                val b = ((light + blueU * cb) shr 8).coerceIn(0, 255)
                argb[i] = (a shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
    }
}
