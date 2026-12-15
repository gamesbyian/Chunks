package io.github.gamesbyian.chunks.media.inspection

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Only fixed-size header reads. Skip metadata and sample payloads by validated offsets. */
internal object AudioHeaders {
    private fun audio(container: String, codec: String, channels: Int, rate: Int, bits: Int, frames: Long) =
        MediaTechnicalInfo(container, frames.takeIf { it > 0 }?.let { it * 1000L / rate },
            listOf(MediaTrack(TrackKind.AUDIO, codec, null, FactSource.MISSING, channels = channels,
                sampleRate = rate, audioBitDepth = bits)), partial = false)

    // RFC 9639 STREAMINFO is the first block. Its packed fields occupy exactly 64 bits.
    fun flac(src: MediaByteSource): MediaTechnicalInfo? {
        val block = ByteBuffer.wrap(src.read(4, 38))
        val header = block.int
        if (block.remaining() != 34 || (header and Int.MAX_VALUE) != 34) return null
        val minimum = block.short.toInt() and 65535
        val maximum = block.short.toInt() and 65535
        if (minimum < 16 || maximum < minimum) return null
        val packed = block.getLong(14)
        val rate = (packed ushr 44).toInt()
        val channels = ((packed ushr 41) and 7).toInt() + 1
        val bits = ((packed ushr 36) and 31).toInt() + 1
        val samples = packed and 0xfffffffffL
        if (rate !in 1..655350 || bits < 4) return null
        var offset = 42L
        var last = header < 0
        repeat(32) {
            if (last) {
                if (src.size - offset < 6) return null
                return audio("FLAC", "FLAC", channels, rate, bits, samples)
            }
            val next = ByteBuffer.wrap(src.read(offset, 4)).int
            if ((next ushr 24 and 127) !in 1..126) return null
            offset += 4L + (next and 0xffffff)
            if (offset > src.size) return null
            last = next < 0
        }
        return null
    }

    fun wave(src: MediaByteSource, head: ByteArray): MediaTechnicalInfo? {
        fun little(bytes: ByteArray) = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val end = (little(head).getInt(4).toLong() and 0xffffffffL) + 8
        if (end != src.size) return null
        var offset = 12L
        var format: ByteBuffer? = null
        repeat(32) {
            if (offset + 8 > end) return null
            val chunk = src.read(offset, 8)
            val length = little(chunk).getInt(4).toLong() and 0xffffffffL
            offset += 8
            val next = offset + length + length % 2
            if (next > end) return null
            when (chunk.decodeToString(0, 4)) {
                "fmt " -> {
                    if (format != null || length < 16) return null
                    format = little(src.read(offset, 16))
                }
                "data" -> {
                    val fmt = format ?: return null
                    val encoding = fmt.short.toInt()
                    val channels = fmt.short.toInt()
                    val rate = fmt.int
                    val byteRate = fmt.int
                    val stride = fmt.short.toInt()
                    val bits = fmt.short.toInt()
                    val codec = when {
                        encoding == 1 && bits in setOf(8, 16, 24, 32) -> "PCM"
                        encoding == 3 && bits in setOf(32, 64) -> "IEEE float"
                        else -> return null
                    }
                    if (channels !in 1..32 || rate !in 1..768000 || stride != channels * bits / 8 ||
                        byteRate != rate * stride || length == 0L || length % stride != 0L) return null
                    return audio("WAVE", codec, channels, rate, bits, length / stride)
                }
            }
            offset = next
        }
        return null
    }
}
