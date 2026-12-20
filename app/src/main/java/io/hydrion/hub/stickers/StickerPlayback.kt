package io.hydrion.hub.stickers

import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.SystemClock
import androidx.core.graphics.createBitmap
import java.io.Closeable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** The two VP9 streams have independent reference frames. Never draw an unmatched colour frame. */
private class Vp9Frames(private val webm: StickerWebm, private val alpha: Boolean) : Closeable {
    private val info = MediaCodec.BufferInfo()
    private var next = 0
    private val IntRange.length get() = last - first + 1
    private fun packet(frame: StickerWebm.Frame) = if (alpha) requireNotNull(frame.alpha) else frame.color

    private val codec = run {
        val mime = MediaFormat.MIMETYPE_VIDEO_VP9
        val format = MediaFormat.createVideoFormat(mime, webm.width, webm.height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, webm.frames.maxOf { packet(it).length })
        }
        // Prefer the system software VP9 decoder for small, possibly unaligned images.
        val decoders = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .filter { !it.isEncoder && mime in it.supportedTypes }
            .sortedByDescending { if (Build.VERSION.SDK_INT >= 29) it.isSoftwareOnly else it.name.startsWith("OMX.google.") }
        decoders.firstNotNullOfOrNull { entry ->
            val decoder = try { MediaCodec.createByCodecName(entry.name) } catch (_: Exception) { return@firstNotNullOfOrNull null }
            try {
                decoder.configure(format, null, null, 0)
                decoder.start()
                decoder
            } catch (_: Exception) {
                decoder.release()
                null
            }
        } ?: error("No VP9 decoder")
    }

    private fun feed() {
        if (next > webm.frames.size) return
        val slot = codec.dequeueInputBuffer(0)
        if (slot < 0) return
        val frame = webm.frames.getOrNull(next++)
        if (frame == null) {
            codec.queueInputBuffer(slot, 0, 0, webm.durationUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        } else {
            val range = packet(frame)
            requireNotNull(codec.getInputBuffer(slot)).put(webm.data, range.first, range.length)
            codec.queueInputBuffer(slot, 0, range.length, frame.timeUs, 0)
        }
    }

    suspend fun read(frame: StickerWebm.Frame, pixels: StickerPixels) {
        // Bound a stalled decoder and recheck cancellation during backpressure.
        repeat(200) {
            currentCoroutineContext().ensureActive()
            feed()
            val slot = codec.dequeueOutputBuffer(info, 10_000)
            if (slot < 0) return@repeat
            try {
                if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) return@repeat
                check(info.size > 0 && info.presentationTimeUs == frame.timeUs)
                requireNotNull(codec.getOutputImage(slot)).use { image ->
                    val crop = image.cropRect
                    check(image.format == ImageFormat.YUV_420_888 && crop.width() == webm.width && crop.height() == webm.height)
                    val planes = image.planes
                    for (i in 0..(if (alpha) 0 else 2)) {
                        val scale = if (i == 0) 1 else 2
                        val plane = planes[i]
                        pixels.copyPlane(if (alpha) 3 else i, plane.buffer, plane.rowStride, plane.pixelStride,
                            crop.left / scale, crop.top / scale)
                    }
                }
                if (!alpha) {
                    val output = codec.getOutputFormat(slot)
                    pixels.compose(output.containsKey(MediaFormat.KEY_COLOR_RANGE) &&
                        output.getInteger(MediaFormat.KEY_COLOR_RANGE) == MediaFormat.COLOR_RANGE_FULL,
                        output.containsKey(MediaFormat.KEY_COLOR_STANDARD) &&
                            output.getInteger(MediaFormat.KEY_COLOR_STANDARD) == MediaFormat.COLOR_STANDARD_BT709)
                }
                return
            } finally {
                codec.releaseOutputBuffer(slot, false)
            }
        }
        error("VP9 frame timeout")
    }

    fun rewind() {
        codec.flush()
        next = 0
    }

    override fun close() = codec.release()
}

/** Called only for an open detail. Decode short loops once, stream longer ones into two buffers. */
internal suspend fun playStickerWebm(data: ByteArray, show: (Bitmap) -> Unit) = withContext(Dispatchers.Default) {
    val video = StickerWebm(data)
    val alpha = video.frames.first().alpha != null
    val pixels = StickerPixels(video.width, video.height, alpha)
    val cache = video.width * video.height * 4L * video.frames.size <= 8L * 1024 * 1024
    val images = List(if (cache) video.frames.size else 2) {
        createBitmap(video.width, video.height, Bitmap.Config.ARGB_8888)
    }
    var due = 0L
    var buffer = 0
    suspend fun present(i: Int, image: Bitmap, write: Boolean) {
        val now = SystemClock.uptimeMillis()
        if (due > now) delay(due - now)
        val end = video.frames.getOrNull(i + 1)?.timeUs ?: video.durationUs
        val interval = (end / 1000 - video.frames[i].timeUs / 1000).coerceAtLeast(16)
        due = maxOf(now, due) + interval
        withContext(Dispatchers.Main.immediate) {
            if (write) image.setPixels(pixels.argb, 0, video.width, 0, 0, video.width, video.height)
            show(image)
        }
    }
    Vp9Frames(video, false).use { color ->
        (if (alpha) Vp9Frames(video, true) else null).use { mask ->
            while (true) {
                for ((i, frame) in video.frames.withIndex()) {
                    mask?.read(frame, pixels)
                    color.read(frame, pixels)
                    present(i, images[buffer], true)
                    buffer = (buffer + 1) % images.size
                }
                if (cache) break
                color.rewind()
                mask?.rewind()
            }
        }
    }
    if (images.size == 1) awaitCancellation()
    while (true) for (i in images.indices) present(i, images[i], false)
}
