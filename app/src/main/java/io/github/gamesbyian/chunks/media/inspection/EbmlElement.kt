package io.github.gamesbyian.chunks.media.inspection

/** A Matroska/WebM element whose header and extent fit within the enclosing element. */
internal class EbmlElement(val id: Long, val start: Long, val end: Long, val unknownSize: Boolean)

internal inline fun readEbmlElement(offset: Long, parentEnd: Long, byte: (Long) -> Int): EbmlElement? {
    if (offset !in 0 until parentEnd) return null
    val firstId = byte(offset)
    if (firstId < 0) return null
    val idLength = Integer.numberOfLeadingZeros(firstId) - 23
    if (idLength !in 1..4 || idLength >= parentEnd - offset) return null
    var id = firstId.toLong()
    for (index in 1 until idLength) {
        val next = byte(offset + index)
        if (next < 0) return null
        id = (id shl 8) or next.toLong()
    }

    val firstSize = byte(offset + idLength)
    if (firstSize < 0) return null
    val sizeLength = Integer.numberOfLeadingZeros(firstSize) - 23
    if (sizeLength !in 1..8 || sizeLength > parentEnd - offset - idLength) return null
    var size = (firstSize and (0xFF shr sizeLength)).toLong()
    var unknownSize = size == (0xFF shr sizeLength).toLong()
    for (index in 1 until sizeLength) {
        val next = byte(offset + idLength + index)
        if (next < 0) return null
        unknownSize = unknownSize && next == 0xFF
        size = (size shl 8) or next.toLong()
    }
    val start = offset + idLength + sizeLength
    if (unknownSize) return EbmlElement(id, start, parentEnd, true)
    if (size > parentEnd - start) return null
    return EbmlElement(id, start, start + size, false)
}
