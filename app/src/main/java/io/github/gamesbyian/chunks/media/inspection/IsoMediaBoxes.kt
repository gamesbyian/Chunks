package io.github.gamesbyian.chunks.media.inspection

/** One bounded box walk for ISO BMFF metadata and track headers. Body reads stay with each parser. */
internal class IsoMediaBoxes(private val source: MediaByteSource, private val limit: Int) {
    private var visited = 0
    private val header = ByteArray(16)
    var incomplete = false
        private set

    fun read(offset: Long, length: Int): ByteArray = source.read(offset, length)

    fun children(start: Long, end: Long, visit: (type: String, bodyStart: Long, bodyEnd: Long) -> Unit) {
        var offset = start
        while (offset >= 0 && offset <= end && end - offset >= 8) {
            if (visited == limit) {
                incomplete = true
                return
            }
            visited++
            val count = source.readInto(offset, header, 0, minOf(header.size.toLong(), end - offset).toInt())
            if (count < 8) {
                incomplete = true
                return
            }

            val declared = mediaBigEndian(header, 0, 4)
            val headerLength = if (declared == 1L) 16 else 8
            if (count < headerLength) {
                incomplete = true
                return
            }
            val size = when (declared) {
                0L -> end - offset
                1L -> mediaBigEndian(header, 8, 8)
                else -> declared
            }
            if (size < headerLength || size > end - offset) {
                incomplete = true
                return
            }

            val next = offset + size
            // A nested visit may reuse the header after these fields have been read.
            visit(String(header, 4, 4, Charsets.ISO_8859_1), offset + headerLength, next)
            offset = next
        }
    }
}

/** An unsigned field of up to eight bytes, returned with its high bit intact. */
internal fun mediaBigEndian(bytes: ByteArray, offset: Int, length: Int): Long {
    var value = 0L
    for (index in offset until offset + length) value = (value shl 8) or (bytes[index].toLong() and 255)
    return value
}
