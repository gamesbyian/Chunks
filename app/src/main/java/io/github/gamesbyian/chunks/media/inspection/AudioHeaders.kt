package io.github.gamesbyian.chunks.media.inspection

import java.nio.ByteBuffer
import java.nio.ByteOrder
import io.github.gamesbyian.chunks.l10n.tr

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

    /** Walk IFF/RIFF chunk envelopes without reading unknown chunks or sample payloads. */
    private inline fun readPaddedChunks(src: MediaByteSource, head: ByteArray, sizeOrder: ByteOrder,
                                        visit: (type: Int, offset: Long, length: Long) -> Unit): Boolean {
        val end = (ByteBuffer.wrap(head).order(sizeOrder).getInt(4).toLong() and 0xffffffffL) + 8
        if (end != src.size) return false
        var offset = 12L
        var chunks = 0
        while (offset < end) {
            if (++chunks > 32 || end - offset < 8) return false
            val header = ByteBuffer.wrap(src.read(offset, 8))
            val type = header.int // FourCC uses the same byte order in both containers.
            val length = header.order(sizeOrder).int.toLong() and 0xffffffffL
            offset += 8
            val next = offset + length + length % 2
            if (next > end) return false
            visit(type, offset, length)
            offset = next
        }
        return true
    }

    /** Uncompressed AIFF only. Read chunk headers, never metadata bodies or sample bytes. */
    fun aiff(src: MediaByteSource, head: ByteArray): MediaTechnicalInfo? {
        var common: ByteBuffer? = null
        var dataSize: Long? = null
        val complete = readPaddedChunks(src, head, ByteOrder.BIG_ENDIAN) { type, offset, length ->
            when (type) {
                0x434f4d4d -> { // COMM
                    if (common != null || length != 18L) return null
                    common = ByteBuffer.wrap(src.read(offset, 18))
                }
                0x53534e44 -> { // SSND
                    if (dataSize != null || length <= 8) return null
                    // Offsets and disk-block alignment need their own frame accounting.
                    if (ByteBuffer.wrap(src.read(offset, 8)).long != 0L) return null
                    dataSize = length - 8
                }
            }
        }
        if (!complete) return null
        val format = common ?: return null
        val channels = format.short.toInt()
        val frames = format.int.toLong() and 0xffffffffL
        val bits = format.short.toInt()
        if (channels !in 1..32 || frames == 0L || bits !in 1..32 ||
            dataSize != frames * channels * ((bits + 7) / 8)) return null
        // Extended 80-bit rate with an explicit leading bit. Only report exact positive integers.
        val exponent = format.short.toInt() - 16383
        val significand = format.long
        if (exponent !in 0..19 || significand >= 0 || (significand shl (exponent + 1)) != 0L) return null
        val rate = (significand ushr (63 - exponent)).toInt()
        if (rate !in 1..768000) return null
        return audio("AIFF", "PCM", channels, rate, bits, frames)
    }

    fun wave(src: MediaByteSource, head: ByteArray): MediaTechnicalInfo? {
        fun little(bytes: ByteArray) = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var format: ByteBuffer? = null
        readPaddedChunks(src, head, ByteOrder.LITTLE_ENDIAN) { type, offset, length ->
            when (type) {
                0x666d7420 -> { // fmt
                    if (format != null || length < 16) return null
                    format = little(src.read(offset, if (length >= 40) 40 else 16))
                }
                0x64617461 -> return waveFormat(format ?: return null, length) // data
            }
        }
        return null
    }

    private fun waveFormat(fmt: ByteBuffer, length: Long): MediaTechnicalInfo? {
        var encoding = fmt.short.toInt() and 65535
        val channels = fmt.short.toInt()
        val rate = fmt.int
        val byteRate = fmt.int
        val stride = fmt.short.toInt()
        val bits = fmt.short.toInt()
        var precision = bits
        if (encoding == 0xfffe) {
            // WAVEFORMATEXTENSIBLE stores valid bits separately from the sample stride.
            if (fmt.remaining() < 24 || fmt.short.toInt() != 22) return null
            precision = fmt.short.toInt()
            val speakers = fmt.int
            if (speakers != 0 && Integer.bitCount(speakers) != channels) return null
            encoding = fmt.int
            // KSDATAFORMAT_SUBTYPE_{PCM,IEEE_FLOAT}: GUID suffix in RIFF byte order.
            if (fmt.int != 0x00100000 || fmt.long != 0x719b3800aa000080L) return null
            if (precision !in 1..bits || (encoding == 3 && precision != bits)) return null
        }
        val codec = when {
            encoding == 1 && bits in setOf(8, 16, 24, 32) -> "PCM"
            encoding == 3 && bits in setOf(32, 64) -> tr("inspection.audio_headers.ieee_float", "IEEE float")
            else -> return null
        }
        if (channels !in 1..32 || rate !in 1..768000 || stride != channels * bits / 8 ||
            byteRate != rate * stride || length == 0L || length % stride != 0L) return null
        return audio("WAVE", codec, channels, rate, precision, length / stride)
    }
}
