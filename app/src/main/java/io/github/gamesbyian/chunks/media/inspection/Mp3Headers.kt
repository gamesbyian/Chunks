package io.github.gamesbyian.chunks.media.inspection

import io.github.gamesbyian.chunks.l10n.tr

/** Layer III only. Require three consecutive complete frame extents. Never estimate VBR duration. */
internal object Mp3Headers {
    private val mpeg1 = intArrayOf(0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320)
    private val low = intArrayOf(0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160)
    private val rates = intArrayOf(44100, 48000, 32000)

    fun inspect(source: MediaByteSource, head: ByteArray): MediaTechnicalInfo? {
        var offset = 0L
        if (head.decodeToString(0, 3) == "ID3") {
            val version = head[3].toInt()
            if (version !in 2..4 || head[4].toInt() == -1 || (6..9).any { head[it] < 0 }) return null
            val flags = head[5].toInt() and 255
            if (flags and (255 ushr version) != 0) return null
            offset = 10L + EmbeddedTagReader.syncsafe(head, 6)
            if (version == 4 && flags and 16 != 0) offset += 10
        }
        var rate = 0
        var channels = 0
        repeat(3) { index ->
            val bytes = source.read(offset, 4)
            if (bytes.size != 4 || bytes[0].toInt() != -1) return null
            val flags = bytes[1].toInt() and 255
            val version = (flags ushr 3) and 3
            if (flags and 0xe6 != 0xe2 || version == 1) return null
            val format = bytes[2].toInt() and 255
            val bitrateIndex = format ushr 4
            val rateIndex = (format ushr 2) and 3
            val mode = bytes[3].toInt() and 255
            if (bitrateIndex !in 1..14 || rateIndex == 3 || mode and 3 == 2) return null
            val hz = rates[rateIndex] / when (version) { 3 -> 1; 2 -> 2; else -> 4 }
            val count = if (mode ushr 6 == 3) 1 else 2
            if (index > 0 && (hz != rate || count != channels)) return null
            rate = hz
            channels = count
            val scaled = if (version == 3) 144000 * mpeg1[bitrateIndex] else 72000 * low[bitrateIndex]
            offset += scaled / rate + ((format ushr 1) and 1)
            if (offset > source.size) return null
        }
        return MediaTechnicalInfo(tr("inspection.mp3_headers.mpeg_audio", "MPEG audio"), null, listOf(MediaTrack(TrackKind.AUDIO, "MP3", null,
            FactSource.MISSING, channels = channels, sampleRate = rate)), partial = true)
    }
}
