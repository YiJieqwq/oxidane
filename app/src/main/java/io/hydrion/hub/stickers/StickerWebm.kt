package io.hydrion.hub.stickers

/**
 * Telegram video stickers use VP9. WebM stores opacity as a second VP9 frame in
 * BlockAdditional (BlockAddID 1), which the platform video player can discard.
 * Only retain slices of the selected video track. Never decode an audio track.
 */
internal class StickerWebm(val data: ByteArray) {
    data class Frame(val timeUs: Long, val color: IntRange, val alpha: IntRange?)

    val width: Int
    val height: Int
    val frames: List<Frame>
    val durationUs: Long

    // Read only known containers, with bounded depth and work even for a bad provider file.
    private class Element(val id: Int, val start: Int, val end: Int)
    private var remaining = 8192

    init {
        validateStickerVideo(data)
        val file = Element(0, 0, data.size).children()
        val segment = file.single { it.id == 0x18538067 }.children()
        val info = segment.single { it.id == 0x1549a966 }.children()
        val scale = info.number(0x2ad7b1) ?: 1_000_000L // nanoseconds per timestamp tick
        require(scale in 1..1_000_000_000L)
        val track = segment.single { it.id == 0x1654ae6b }.children()
            .filter { it.id == 0xae }.map { it.children() }.single { it.number(0x83) == 1L }
        val number = requireNotNull(track.number(0xd7))
        val codec = track.single { it.id == 0x86 }
        require(codec.end - codec.start == 5 && String(data, codec.start, 5, Charsets.US_ASCII) == "V_VP9")
        val video = track.single { it.id == 0xe0 }.children()
        width = requireNotNull(video.number(0xb0)).also { require(it in 1..512) }.toInt()
        height = requireNotNull(video.number(0xba)).also { require(it in 1..512) }.toInt()
        val declaredAlpha = video.number(0x53c0) == 1L

        val packets = mutableListOf<Frame>()
        for (cluster in segment.filter { it.id == 0x1f43b675 }) {
            val elements = cluster.children()
            val base = requireNotNull(elements.number(0xe7))
            for (entry in elements) {
                if (entry.id != 0xa0 && entry.id != 0xa3) continue
                val group = if (entry.id == 0xa0) entry.children() else emptyList()
                val block = if (entry.id == 0xa3) entry else group.single { it.id == 0xa1 }
                val trackSize = vintWidth(block.start, block.end)
                if (vint(block.start, trackSize) != number) continue
                val start = block.start + trackSize
                require(start + 3 < block.end && byte(start + 2) and 6 == 0) // no lacing
                val relative = ((byte(start) shl 8) or byte(start + 1)).toShort()
                val ticks = Math.addExact(base, relative.toLong())
                val timeUs = Math.multiplyExact(ticks, scale) / 1000
                val alpha = group.firstOrNull { it.id == 0x75a1 }?.children()
                    ?.filter { it.id == 0xa6 }?.map { it.children() }
                    ?.firstOrNull { (it.number(0xee) ?: 1L) == 1L }
                    ?.single { it.id == 0xa5 }?.let { it.start until it.end }
                require(packets.size < 90 && timeUs >= 0 && timeUs > (packets.lastOrNull()?.timeUs ?: -1L))
                require(alpha == null || !alpha.isEmpty())
                packets += Frame(timeUs, start + 3 until block.end, alpha)
            }
        }
        val first = packets.first()
        checkKeyFrame(first.color)
        first.alpha?.let(::checkKeyFrame)
        val needsAlpha = declaredAlpha || packets.any { it.alpha != null }
        require(!needsAlpha || packets.all { it.alpha != null })
        frames = packets.map { it.copy(timeUs = it.timeUs - first.timeUs) }
        val last = frames.last().timeUs
        val interval = track.number(0x23e383)?.div(1000)
            ?: if (frames.size > 1) last - frames[frames.lastIndex - 1].timeUs else 1_000_000L
        durationUs = Math.addExact(last, interval)
        require(interval > 0 && durationUs in 1..3_100_000) // 3 s plus timestamp rounding
    }

    private fun byte(i: Int) = data[i].toInt() and 255

    // Check both bitstreams before allocating decoders. A profile 0 keyframe carries
    // the coded dimensions after its 3-byte sync word and 4 bits of colour metadata.
    private fun checkKeyFrame(packet: IntRange) {
        val start = packet.first
        require(packet.last >= start + 8 && byte(start) and 0xfc == 0x80)
        require(uint(start + 1, start + 4) == 0x498342L)
        val size = uint(start + 4, start + 9) ushr 4
        require((size ushr 16).toInt() and 0xffff == width - 1)
        require(size.toInt() and 0xffff == height - 1)
    }

    private fun vintWidth(i: Int, limit: Int): Int {
        require(i < limit && byte(i) != 0)
        val size = Integer.numberOfLeadingZeros(byte(i)) - 23
        require(i + size <= limit)
        return size
    }

    private fun uint(start: Int, end: Int): Long {
        require(end - start in 1..8)
        var result = 0L
        for (i in start until end) result = (result shl 8) or byte(i).toLong()
        return result.also { require(it >= 0) }
    }

    private fun vint(start: Int, size: Int): Long =
        uint(start, start + size) and ((1L shl (size * 7)) - 1)

    private fun List<Element>.number(id: Int) = firstOrNull { it.id == id }?.let { uint(it.start, it.end) }

    private fun Element.children(): List<Element> {
        val list = mutableListOf<Element>()
        var p = start
        while (p < end) {
            require(--remaining >= 0)
            val idBytes = vintWidth(p, end)
            require(idBytes <= 4)
            val type = uint(p, p + idBytes).toInt()
            p += idBytes
            val sizeBytes = vintWidth(p, end)
            val length = vint(p, sizeBytes)
            p += sizeBytes
            val unknown = length == (1L shl (7 * sizeBytes)) - 1
            val next = if (unknown && type == 0x18538067) end else {
                require(!unknown && length <= end - p)
                p + length.toInt()
            }
            list += Element(type, p, next)
            p = next
        }
        return list
    }
}
