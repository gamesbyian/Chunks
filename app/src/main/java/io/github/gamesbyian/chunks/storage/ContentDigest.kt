package io.github.gamesbyian.chunks.storage

import java.security.MessageDigest

internal fun sha256(bytes: ByteArray): String = sha256(bytes, bytes.size)

/** Compare a verified prefix without allocating a second copy of the source. */
internal fun sha256(bytes: ByteArray, length: Int): String =
    MessageDigest.getInstance("SHA-256").apply { update(bytes, 0, length) }.digest().toHexString()
