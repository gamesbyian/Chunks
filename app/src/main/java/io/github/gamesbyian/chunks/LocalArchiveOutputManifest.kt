package io.github.gamesbyian.chunks

import java.io.InputStream
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale

/** Parent-side interpretation of the bounded decoder manifest. Never a destination path authority. */
internal object LocalArchiveOutputManifest {
    /** ASCII only. It crosses Binder as UTF-16, so this stays well inside one transaction. */
    const val MAX_WIRE_BYTES = 256 * 1024
    const val MAX_MEMBERS = 1_000
    private const val MAX_PATH = 512
    private const val MAX_DEPTH = 16
    /** Small reviewed outputs (7-Zip and the in-memory paths). */
    const val MAX_OUTPUT_BYTES = 16L * 1024 * 1024
    /** Streamed RAR output; the caller sizes each budget from actual free space. */
    const val MAX_LARGE_OUTPUT_BYTES = 64L * 1024 * 1024 * 1024
    const val MAX_RAR_VOLUMES = 256
    private val drive = Regex("^[A-Za-z]:")
    private val digestChars = Regex("[0-9a-f]{64}")
    private val decimal = Regex("0|[1-9][0-9]{0,10}")

    /** Mirrors the native worker's wall-clock allowance (slow-device floor of 2 MiB/s). */
    fun decodeSeconds(inputBytes: Long, outputBudget: Long): Long =
        if (inputBytes < 0 || outputBudget < 0) 0L
        else minOf(86_400L, 10L + (inputBytes + outputBudget) / (2L * 1024 * 1024))

    data class Member(val path: String, val size: Long, val sha256: String)
    data class Manifest(val members: List<Member>, val size: Long)

    /**
     * A name that is safe to list and compare. Nothing is ever opened by it. No controls, no direction
     * overrides, no broken or private-use characters, and no component that another system reads as a different name.
     */
    fun validPath(path: String): Boolean {
        if (path.length !in 1..MAX_PATH || drive.containsMatchIn(path) || path.any {
                it.isISOControl() || it == '\\' || it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069' ||
                    it in '\uE000'..'\uF8FF' }) return false
        for (index in path.indices) {
            if (path[index].isHighSurrogate() && !(index + 1 < path.length && path[index + 1].isLowSurrogate()) ||
                path[index].isLowSurrogate() && !(index > 0 && path[index - 1].isHighSurrogate())) return false
        }
        val components = path.split('/')
        return components.size <= MAX_DEPTH &&
            components.none { it.isEmpty() || it.startsWith(' ') || it.endsWith(' ') || it.endsWith('.') }
    }

    private fun plain(byte: Int) = byte in 'a'.code..'z'.code || byte in 'A'.code..'Z'.code ||
        byte in '0'.code..'9'.code || byte.toChar() in "_-./ ,()"

    /** The wire is plain ASCII: every other UTF-8 byte, and '%' itself, is written as %XX, as the native worker does. */
    fun encodePath(path: String): String = buildString(path.length) {
        for (value in path.toByteArray(Charsets.UTF_8)) {
            val byte = value.toInt() and 255
            if (plain(byte)) append(byte.toChar())
            else append('%').append(HEX[byte shr 4]).append(HEX[byte and 15])
        }
    }

    /** Null unless [wire] is exactly what [encodePath] writes for one valid path. */
    private fun decodePath(wire: String): String? {
        val bytes = java.io.ByteArrayOutputStream(wire.length)
        var at = 0
        while (at < wire.length) {
            if (wire[at] != '%') { bytes.write(wire[at].code); at++; continue }
            if (at + 2 >= wire.length) return null
            val high = HEX.indexOf(wire[at + 1])
            val low = HEX.indexOf(wire[at + 2])
            if (high < 0 || low < 0) return null
            bytes.write(high * 16 + low)
            at += 3
        }
        val path = bytes.toByteArray().toString(Charsets.UTF_8)
        return path.takeIf { validPath(it) && encodePath(it) == wire }
    }

    private const val HEX = "0123456789ABCDEF"

    fun parse(wire: String, budget: Long): Manifest? {
        if (budget !in 1..MAX_LARGE_OUTPUT_BYTES || wire.length !in 1..MAX_WIRE_BYTES ||
            !wire.endsWith('\n') || wire.any { it.code > 127 }) return null
        val rows = wire.dropLast(1).split('\n')
        if (rows.size !in 1..MAX_MEMBERS) return null
        val files = HashSet<String>()
        val folders = HashSet<String>()
        val members = mutableListOf<Member>()
        var total = 0L
        for (row in rows) {
            val parts = row.split(':')
            if (parts.size != 3 || !decimal.matches(parts[0]) || !digestChars.matches(parts[2])) return null
            val size = parts[0].toLongOrNull() ?: return null
            val path = decodePath(parts[1]) ?: return null
            if (size > budget - total) return null
            // No name may stand for another file, or for a folder that holds one, on any file system.
            val folded = Normalizer.normalize(path, Normalizer.Form.NFC).lowercase(Locale.ROOT)
            if (folded in folders || !files.add(folded)) return null
            var slash = folded.indexOf('/')
            while (slash >= 0) {
                val folder = folded.substring(0, slash)
                if (folder in files) return null
                folders += folder
                slash = folded.indexOf('/', slash + 1)
            }
            members += Member(path, size, parts[2])
            total += size
        }
        return Manifest(members.toList(), total)
    }

    /** A single ordered stream: verify each independently declared member and exact final EOF. */
    fun verify(manifest: Manifest, input: InputStream, cancelled: () -> Boolean): Boolean {
        val buffer = ByteArray(32 * 1024)
        val digest = MessageDigest.getInstance("SHA-256")
        for (member in manifest.members) {
            if (cancelled() || Thread.currentThread().isInterrupted) return false
            digest.reset()
            var left = member.size
            while (left > 0) {
                if (cancelled() || Thread.currentThread().isInterrupted) return false
                val count = input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
                if (count <= 0 || count.toLong() > left) return false
                digest.update(buffer, 0, count)
                left -= count
            }
            val observed = digest.digest().toHexString()
            if (observed != member.sha256) return false
        }
        if (cancelled() || Thread.currentThread().isInterrupted || input.read() != -1) return false
        return !cancelled() && !Thread.currentThread().isInterrupted
    }
}
