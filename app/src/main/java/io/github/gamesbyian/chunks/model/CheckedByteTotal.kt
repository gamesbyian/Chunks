package io.github.gamesbyian.chunks.model

/** Unknown, invalid or overflowing byte counts cannot establish an exact total. */
internal inline fun <T> Iterable<T>.checkedByteTotal(bytesOf: (T) -> Long?): Long? {
    var total = 0L
    for (item in this) {
        val bytes = bytesOf(item) ?: return null
        if (bytes < 0L || bytes > Long.MAX_VALUE - total) return null
        total += bytes
    }
    return total
}
