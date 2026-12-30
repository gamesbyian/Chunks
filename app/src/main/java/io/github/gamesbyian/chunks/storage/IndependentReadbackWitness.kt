package io.github.gamesbyian.chunks.storage

import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest

/** Read-only byte evidence from a newly opened stream whose identity the caller has checked. */
internal object IndependentReadbackWitness {
    /**
     * The opener must bind to the exact claimed object, not a rediscovered name.
     * This helper neither opens a pathname nor infers identity from its contents.
     * Returns null on absent, interrupted, stalled, oversized or truncated streams.
     */
    fun read(size: Long, openByIdentity: () -> InputStream?,
             cancelled: () -> Boolean = { false }): OwnedPublicationRecovery.Digest? {
        if (size < 0 || stopped(cancelled)) return null
        return try {
            openByIdentity()?.use { input -> checkedDigest(input, size, cancelled) }
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    /** Read exactly [size] bytes and EOF from a borrowed, already identified stream. */
    fun checkedDigest(
        input: InputStream, size: Long, cancelled: () -> Boolean
    ): OwnedPublicationRecovery.Digest? {
        if (size < 0 || stopped(cancelled)) return null
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(size.coerceIn(1L, 64L * 1024).toInt())
        var remaining = size
        while (remaining > 0) {
            if (stopped(cancelled)) return null
            val requested = minOf(remaining, buffer.size.toLong()).toInt()
            val count = input.read(buffer, 0, requested)
            if (count !in 1..requested) return null
            digest.update(buffer, 0, count)
            remaining -= count
        }
        if (stopped(cancelled) || input.read() != -1 || stopped(cancelled)) return null
        return OwnedPublicationRecovery.Digest(size, digest.digest().toHexString())
    }

    /** Compare expected bytes and exact EOF without materializing a second copy. */
    fun matchesBytes(input: InputStream, expected: ByteArray): Boolean {
        val buffer = ByteArray(minOf(expected.size, 8192))
        var offset = 0
        while (offset < expected.size) {
            val requested = minOf(buffer.size, expected.size - offset)
            val count = input.read(buffer, 0, requested)
            if (count < 0) return false
            if (count !in 1..requested) throw IOException("Readback made no progress")
            for (index in 0 until count) if (buffer[index] != expected[offset + index]) return false
            offset += count
        }
        return input.read() == -1
    }

    private fun stopped(cancelled: () -> Boolean): Boolean =
        Thread.currentThread().isInterrupted || cancelled()
}
