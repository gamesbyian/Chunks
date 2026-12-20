package io.github.gamesbyian.chunks.rpc

/** rTorrent 0.9.8 and 0.16.17 return full, high-bit-first bytes as hexadecimal text. */
internal object RTorrentPieceStates {
    val versions = setOf("0.9.8", "0.16.17")

    fun map(pieceCount: Int, verifiedCount: Int, bitfield: String): ReportedPieceMap? {
        if (pieceCount !in 1..ReportedPieceMap.MAX_PIECES || verifiedCount !in 0..pieceCount) return null
        val byteCount = (pieceCount + 7) / 8
        if (bitfield.length != byteCount * 2) return null
        val bytes = ByteArray(byteCount)
        for (index in bytes.indices) {
            val high = nibble(bitfield[index * 2]) ?: return null
            val low = nibble(bitfield[index * 2 + 1]) ?: return null
            bytes[index] = ((high shl 4) or low).toByte()
        }
        val unused = byteCount * 8 - pieceCount
        if ((bytes.last().toInt() and ((1 shl unused) - 1)) != 0) return null
        val result = ReportedPieceMap.group(pieceCount) { index ->
            if ((bytes[index / 8].toInt() and (0x80 shr (index % 8))) != 0) 2 else 0
        }
        return result.takeIf { it.ranges.sumOf(ReportedPieceMap.Range::downloaded) == verifiedCount }
    }

    private fun nibble(character: Char): Int? = when (character) {
        in '0'..'9' -> character - '0'
        in 'a'..'f' -> character - 'a' + 10
        in 'A'..'F' -> character - 'A' + 10
        else -> null
    }
}
