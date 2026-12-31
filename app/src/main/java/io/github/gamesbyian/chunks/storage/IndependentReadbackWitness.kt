package io.github.gamesbyian.chunks.storage

import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import io.github.gamesbyian.chunks.l10n.tr

/** Read-only byte evidence from a newly opened stream whose identity the caller has checked. */
internal object IndependentReadbackWitness {
    /**
     * The opener must bind to the exact claimed object, not a rediscovered name.
     * This helper neither opens a pathname nor infers identity from its contents.
     * Returns null on absent, interrupted, stalled, oversized or truncated streams.
     */
    fun sha256ByIdentity(size: Long, openByIdentity: () -> InputStream?,
             cancelled: () -> Boolean = { false }): String? {
        if (size < 0 || stopped(cancelled)) return null
        return try {
            openByIdentity()?.use { input -> sha256OfExactStream(input, size, cancelled) }
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    /** Read exactly [size] bytes and EOF from a borrowed, already identified stream. */
    fun sha256OfExactStream(
        input: InputStream, size: Long, cancelled: () -> Boolean
    ): String? {
        val digest = MessageDigest.getInstance("SHA-256")
        if (!digest.updatePrefix(input, size) { !stopped(cancelled) }) return null
        if (input.read() != -1 || stopped(cancelled)) return null
        return digest.digest().toHexString()
    }

    /** Compare expected bytes and exact EOF without materializing a second copy. */
    fun matchesBytes(input: InputStream, expected: ByteArray): Boolean {
        val buffer = ByteArray(minOf(expected.size, 8192))
        var offset = 0
        while (offset < expected.size) {
            val requested = minOf(buffer.size, expected.size - offset)
            val count = input.read(buffer, 0, requested)
            if (count < 0) return false
            if (count !in 1..requested) throw IOException(tr("storage.independent_readback_witness.readback_made_no_progress",
                "Readback made no progress"))
            for (index in 0 until count) if (buffer[index] != expected[offset + index]) return false
            offset += count
        }
        return input.read() == -1
    }

    private fun stopped(cancelled: () -> Boolean): Boolean =
        Thread.currentThread().isInterrupted || cancelled()
}
