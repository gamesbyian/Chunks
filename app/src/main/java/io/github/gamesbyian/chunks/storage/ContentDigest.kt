package io.github.gamesbyian.chunks.storage

import java.io.InputStream
import java.security.MessageDigest

internal fun sha256(bytes: ByteArray): String = sha256(bytes, bytes.size)

/** Compare a verified prefix without allocating a second copy of the source. */
internal fun sha256(bytes: ByteArray, length: Int): String =
    MessageDigest.getInstance("SHA-256").apply { update(bytes, 0, length) }.digest().toHexString()

/** Hash exactly the next [length] bytes. The caller owns the stream and decides whether EOF is required. */
internal fun MessageDigest.updatePrefix(input: InputStream, length: Long, current: () -> Boolean): Boolean {
    if (length < 0 || !current()) return false
    if (length == 0L) return true
    val buffer = ByteArray(minOf(length, 64L * 1024).toInt())
    var remaining = length
    while (remaining > 0) {
        val requested = minOf(remaining, buffer.size.toLong()).toInt()
        val count = input.read(buffer, 0, requested)
        if (count !in 1..requested || !current()) return false
        update(buffer, 0, count)
        remaining -= count
    }
    return true
}
