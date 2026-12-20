package io.hydrion.hub.stickers

import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class StickerWebmTest {
    // Generated lossless VP9 with a moving square and both invisible and opaque white.
    private fun sample(name: String) = requireNotNull(javaClass.getResourceAsStream("/stickers/$name.webm"))
        .use { it.readBytes() }

    @Test fun pairsColourWithOpacityByBlockAndSkipsTheAudioTrack() {
        val clean = StickerWebm(sample("alpha"))
        val sound = StickerWebm(sample("audio-first"))
        for (clip in listOf(clean, sound)) {
            assertEquals(96, clip.width)
            assertEquals(96, clip.height)
            assertEquals(500_000L, clip.durationUs)
            assertEquals(listOf(0L, 100_000L, 200_000L, 300_000L, 400_000L), clip.frames.map { it.timeUs })
            assertTrue(clip.frames.all { it.alpha != null })
        }
        clean.frames.zip(sound.frames).forEach { (a, b) ->
            assertArrayEquals(clean.data.sliceArray(a.color), sound.data.sliceArray(b.color))
            assertArrayEquals(clean.data.sliceArray(a.alpha!!), sound.data.sliceArray(b.alpha!!))
        }
    }

    @Test fun opaqueWebmNeedsOnlyOneDecoder() {
        val clip = StickerWebm(sample("opaque"))
        assertEquals(5, clip.frames.size)
        assertTrue(clip.frames.all { it.alpha == null })
    }

    @Test fun mismatchedCodedDimensionsAreRejectedBeforeDecoding() {
        val input = sample("alpha")
        val first = StickerWebm(input).frames.first()
        for (packet in listOf(first.color, first.alpha!!)) {
            val bytes = input.copyOf()
            bytes[packet.first + 5] = 0xff.toByte()
            assertThrows(IllegalArgumentException::class.java) { StickerWebm(bytes) }
        }
    }

    @Test fun brokenTransparencyDoesNotSilentlyBecomeOpaque() {
        val bytes = sample("alpha")
        val first = StickerWebm(bytes).frames.first()
        val id = (0 until first.alpha!!.first - 3).last { bytes[it] == 0xee.toByte() &&
            bytes[it + 1] == 0x81.toByte() && bytes[it + 2] == 1.toByte() && bytes[it + 3] == 0xa5.toByte() }
        bytes[id + 2] = 2
        assertThrows(IllegalArgumentException::class.java) { StickerWebm(bytes) }
        assertThrows(IllegalArgumentException::class.java) { StickerWebm(bytes.copyOf(bytes.size / 2)) }
    }

    @Test fun opacityIsIndependentOfColourAndRespectsPlaneStridesAndCropping() {
        val pixels = StickerPixels(3, 2, alpha = true)
        fun plane(i: Int, stride: Int, step: Int, vararg values: Int) {
            // One initial byte, one cropped sample per row and no padding on the last row.
            val bytes = byteArrayOf(0) + ByteArray(values.size) { values[it].toByte() }
            val buffer = ByteBuffer.wrap(bytes).asReadOnlyBuffer().apply { position(1) }
            pixels.copyPlane(i, buffer, stride, step, 1, 0)
        }
        plane(0, 5, 1, 0, 235, 235, 81, 0, 0, 16, 16, 81)
        plane(1, 6, 2, 0, 0, 128, 0, 90)
        plane(2, 6, 2, 0, 0, 128, 0, 240)
        plane(3, 4, 1, 0, 0, 255, 128, 0, 1, 255, 254)
        pixels.compose(full = false, bt709 = false)
        assertArrayEquals(intArrayOf(0, -1, 0x80ff0000.toInt(), 0x01000000, 0xff000000.toInt(), 0xfeff0000.toInt()),
            pixels.argb)
    }

    @Test fun noMaskPreservesFullRangeBlackAndWhite() {
        val pixels = StickerPixels(2, 1, alpha = false)
        pixels.copyPlane(0, ByteBuffer.wrap(byteArrayOf(0, -1)), 2, 1, 0, 0)
        for (i in 1..2) pixels.copyPlane(i, ByteBuffer.wrap(byteArrayOf(128.toByte())), 1, 1, 0, 0)
        pixels.compose(full = true, bt709 = true)
        assertArrayEquals(intArrayOf(0xff000000.toInt(), -1), pixels.argb)
    }
}
