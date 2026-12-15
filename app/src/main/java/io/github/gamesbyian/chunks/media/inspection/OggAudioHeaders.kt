package io.github.gamesbyian.chunks.media.inspection

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** RFC 3533 pages and RFC 7845 / Vorbis I headers. Never scan through sample data. */
internal object OggAudioHeaders {
    private data class Page(val serial: Int, val end: Long, val firstPacket: ByteArray)
    private data class Audio(val page: Page, val codec: String, val channels: Int, val rate: Int)

    // Ogg uses the non-reflected CRC-32 polynomial with zero initial and final values.
    private val table = IntArray(256) { byte ->
        var word = byte shl 24
        repeat(8) { word = (word shl 1) xor (if (word < 0) 0x04c11db7 else 0) }
        word
    }

    private fun page(src: MediaByteSource, offset: Long, first: Boolean): Page? {
        val header = src.read(offset, 27)
        if (header.size != 27 || header.decodeToString(0, 4) != "OggS" || header[4].toInt() != 0) return null
        val fields = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        if (header[5].toInt() != (if (first) 2 else 0) || fields.getLong(6) != 0L ||
            fields.getInt(18) != (if (first) 0 else 1)) return null
        val count = header[26].toInt() and 255
        if (count == 0 || first && count != 1) return null
        val sizes = src.read(offset + 27, count)
        if (sizes.size != count) return null
        val stop = sizes.indexOfFirst { it.toInt() != -1 }
        if (stop < 0) return null // Only self-contained header packets.
        val length = sizes.sumOf { it.toInt() and 255 }
        val start = offset + 27 + count
        if (start + length >= src.size) return null
        val body = src.read(start, length)
        if (body.size != length) return null
        val checksum = fields.getInt(22)
        fields.putInt(22, 0)
        var crc = 0
        for (part in listOf(header, sizes, body)) for (byte in part) {
            crc = (crc shl 8) xor table[(crc ushr 24) xor (byte.toInt() and 255)]
        }
        if (checksum != crc) return null
        val size = 255 * stop + (sizes[stop].toInt() and 255)
        return Page(fields.getInt(14), start + length, body.copyOf(size))
    }

    private fun audio(src: MediaByteSource): Audio? {
        val first = page(src, 0, true) ?: return null
        val p = first.firstPacket
        if (p.size == 19 && p.decodeToString(0, 8) == "OpusHead" && p[8].toInt() == 1 &&
            p[9].toInt() in 1..2 && p[18].toInt() == 0) {
            // The input sample rate field is informational. Opus uses a 48 kHz timebase.
            return Audio(first, "Opus", p[9].toInt(), 48000)
        }
        if (p.size != 30 || p.decodeToString(0, 7) != "\u0001vorbis") return null
        val fields = ByteBuffer.wrap(p).order(ByteOrder.LITTLE_ENDIAN)
        val channels = p[11].toInt() and 255
        val rate = fields.getInt(12)
        val small = p[28].toInt() and 15
        val large = (p[28].toInt() and 255) ushr 4
        if (fields.getInt(7) != 0 || channels == 0 || rate !in 1..768000 ||
            small !in 6..13 || large !in small..13 || p[29].toInt() != 1) return null
        return Audio(first, "Vorbis", channels, rate)
    }

    fun inspect(src: MediaByteSource): MediaTechnicalInfo? {
        val audio = audio(src) ?: return null
        return MediaTechnicalInfo("Ogg", null, listOf(MediaTrack(TrackKind.AUDIO, audio.codec, null,
            FactSource.MISSING, channels = audio.channels, sampleRate = audio.rate)), partial = true)
    }

    fun comments(src: MediaByteSource): ByteArray? {
        val audio = audio(src) ?: return null
        val second = page(src, audio.page.end, false) ?: return null
        if (second.serial != audio.page.serial) return null
        val prefix = if (audio.codec == "Opus") "OpusTags" else "\u0003vorbis"
        val packet = second.firstPacket
        if (packet.size < prefix.length + 8 || packet.decodeToString(0, prefix.length) != prefix) return null
        return packet.copyOfRange(prefix.length, packet.size)
    }
}
