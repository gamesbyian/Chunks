package io.github.gamesbyian.chunks.media.inspection

/** HEVC container declarations corroborated by the sequence parameter set headers. */
data class HevcConfigurationFacts(val profileSpace: Int, val profileIdc: Int, val highTier: Boolean,
    val profileCompatibility: Long, val levelIdc: Int)

/** ISO/IEC 14496-15 HEVCDecoderConfigurationRecord. This parses no coded video samples. */
internal fun readHevcConfiguration(bytes: ByteArray?): HevcConfigurationFacts? {
    if (bytes == null || bytes.size < 23) return null
    fun unsigned(index: Int) = bytes[index].toInt() and 255
    fun bigEndianShort(index: Int) = (unsigned(index) shl 8) or unsigned(index + 1)
    if (unsigned(0) != 1 || (unsigned(13) and 0xf0) != 0xf0 || (unsigned(15) and 0xfc) != 0xfc ||
        (unsigned(16) and 0xfc) != 0xfc || (unsigned(17) and 0xf8) != 0xf8 || (unsigned(18) and 0xf8) != 0xf8 ||
        (unsigned(21) and 3) == 2) return null
    val profile = unsigned(1)
    val level = unsigned(12)
    if (profile and 31 == 0 || level == 0) return null
    val expectedHeader = bytes.copyOfRange(1, 13)
    var position = 23
    var spsCount = 0
    val typesSeen = HashSet<Int>()
    repeat(unsigned(22)) {
        if (bytes.size - position < 3) return null
        val arrayHeader = unsigned(position++)
        val type = arrayHeader and 63
        if (arrayHeader and 64 != 0 || !typesSeen.add(type)) return null
        val count = bigEndianShort(position)
        position += 2
        if (count == 0) return null
        repeat(count) {
            if (bytes.size - position < 2) return null
            val length = bigEndianShort(position)
            position += 2
            if (length < 3 || length > bytes.size - position || unsigned(position) ushr 1 != type ||
                unsigned(position + 1) and 7 == 0) return null
            if (type == 33) {
                val header = hevcSequenceProfile(bytes, position + 2, position + length) ?: return null
                if (!header.contentEquals(expectedHeader)) return null
                spsCount++
            }
            position += length
        }
    }
    if (position != bytes.size || spsCount == 0) return null
    val compatibility = (2..5).fold(0L) { value, index -> (value shl 8) or unsigned(index).toLong() }
    return HevcConfigurationFacts(profile ushr 6, profile and 31, profile and 32 != 0, compatibility, level)
}

/** Skip the first SPS byte, then read just the general profile, tier, constraint and level prefix. */
private fun hevcSequenceProfile(bytes: ByteArray, from: Int, until: Int): ByteArray? {
    val unescaped = ByteArray(13)
    var output = 0
    var offset = from
    var zeroes = 0
    while (output < unescaped.size && offset < until) {
        val unsigned = bytes[offset++].toInt() and 255
        if (zeroes == 2) {
            if (unsigned == 3) {
                if (offset >= until || (bytes[offset].toInt() and 255) > 3) return null
                zeroes = 0
                continue
            }
            if (unsigned < 3) return null
        }
        unescaped[output++] = unsigned.toByte()
        zeroes = if (unsigned == 0) zeroes + 1 else 0
    }
    return unescaped.copyOfRange(1, unescaped.size).takeIf { output == unescaped.size }
}
