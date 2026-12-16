package io.github.gamesbyian.chunks

import java.io.InputStream
import java.security.MessageDigest
import java.util.Locale

/** Parent-side interpretation of the bounded decoder manifest. Never a destination path authority. */
internal object LocalArchiveOutputManifest {
    const val MAX_WIRE_BYTES = 8192
    const val MAX_MEMBERS = 32
    /** Small reviewed outputs (7-Zip and the in-memory paths). */
    const val MAX_OUTPUT_BYTES = 16L * 1024 * 1024
    /** Streamed RAR output; the caller sizes each budget from actual free space. */
    const val MAX_LARGE_OUTPUT_BYTES = 64L * 1024 * 1024 * 1024
    const val MAX_RAR_VOLUMES = 256
    private val pathChars = Regex("[A-Za-z0-9_.,() \\-/]{1,128}")
    private val digestChars = Regex("[0-9a-f]{64}")
    private val decimal = Regex("0|[1-9][0-9]{0,10}")

    /** Mirrors the native worker's wall-clock allowance (slow-device floor of 2 MiB/s). */
    fun decodeSeconds(inputBytes: Long, outputBudget: Long): Long =
        if (inputBytes < 0 || outputBudget < 0) 0L
        else minOf(86_400L, 10L + (inputBytes + outputBudget) / (2L * 1024 * 1024))

    data class Member(val path: String, val size: Long, val sha256: String)
    data class Manifest(val members: List<Member>, val size: Long)

    fun parse(wire: String, budget: Long): Manifest? {
        if (budget !in 1..MAX_LARGE_OUTPUT_BYTES || wire.length !in 1..MAX_WIRE_BYTES ||
            !wire.endsWith('\n') || wire.any { it.code > 127 }) return null
        val rows = wire.dropLast(1).split('\n')
        if (rows.size !in 1..MAX_MEMBERS) return null
        val seen = mutableSetOf<String>()
        val members = mutableListOf<Member>()
        var total = 0L
        for (row in rows) {
            val parts = row.split(':')
            if (parts.size != 3 || !decimal.matches(parts[0]) || !digestChars.matches(parts[2])) return null
            val size = parts[0].toLongOrNull() ?: return null
            val path = parts[1]
            if (size > budget - total || !pathChars.matches(path)) return null
            val components = path.split('/')
            if (components.size > 8 || components.any { it.isEmpty() || it.startsWith(' ') || it.endsWith(' ') || it.endsWith('.') }) return null
            val folded = path.lowercase(Locale.ROOT)
            if (seen.any { it == folded || it.startsWith("$folded/") || folded.startsWith("$it/") }) return null
            seen += folded
            members += Member(path, size, parts[2])
            total += size
        }
        return Manifest(members.toList(), total)
    }

    /** A single ordered stream: verify each independently declared member and exact final EOF. */
    fun verify(manifest: Manifest, input: InputStream, cancelled: () -> Boolean): Boolean {
        val buffer = ByteArray(32 * 1024)
        for (member in manifest.members) {
            if (cancelled() || Thread.currentThread().isInterrupted) return false
            val digest = MessageDigest.getInstance("SHA-256")
            var left = member.size
            while (left > 0) {
                if (cancelled() || Thread.currentThread().isInterrupted) return false
                val count = input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
                if (count <= 0 || count.toLong() > left) return false
                digest.update(buffer, 0, count)
                left -= count
            }
            val observed = digest.digest().joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
            if (observed != member.sha256) return false
        }
        return !cancelled() && !Thread.currentThread().isInterrupted && input.read() == -1
    }
}
