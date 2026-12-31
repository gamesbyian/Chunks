package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message

/**
 * Interpret explicitly supplied checksum text as data only. No filesystem
 * lookup, path rewriting, basename guessing, command execution or network
 * access. A manifest row must name the exact reviewed relative torrent path.
 */
internal object LocalChecksumComparison {
    enum class Algorithm(private val labelMessage: Message, val digits: Int) {
        SHA256(Message { "SHA-256" }, 64), SHA1(message("local_checksum_comparison.sha_1_weak", "SHA-1 (weak)"), 40),
        MD5(message("local_checksum_comparison.md5_weak", "MD5 (weak)"), 32), CRC32(message("local_checksum_comparison.crc_32_non_cryptographic", "CRC-32 (non-cryptographic)"), 8);
        val label: String get() = labelMessage.text
    }
    enum class State { NONE, INVALID, WRONG_FILE, MATCHES, DIFFERS }
    const val MAX_INPUT = 4096

    fun compare(algorithm: Algorithm, observed: String, supplied: String, exactPath: String): State {
        if (supplied.isBlank()) return State.NONE
        if (!validLine(supplied)) return State.INVALID
        val value = supplied.trim()
        if (Regex(hexPattern(algorithm)).matches(value)) return match(observed, value)
        val row = namedRow(algorithm, supplied) ?: return State.INVALID
        if (!safeRelativePath(exactPath) || row.path != exactPath) return State.WRONG_FILE
        return match(observed, row.digest)
    }

    data class Row(val path: String, val digest: String)

    private fun hexPattern(algorithm: Algorithm) = "[0-9a-fA-F]{" + algorithm.digits + "}"

    // GNU checksum form: digest + space + text/binary marker + exact name.
    // SFV uses exact name + space + CRC-32. BSD and GNU escaped rows are unsupported.
    private val namedPatterns = Algorithm.entries.associateWith { algorithm ->
        val hex = hexPattern(algorithm)
        Regex(if (algorithm == Algorithm.CRC32) "(.+) ($hex)" else "($hex) [ *](.+)")
    }

    fun namedRow(algorithm: Algorithm, line: String): Row? {
        val fields = namedPatterns.getValue(algorithm).matchEntire(line)?.groupValues ?: return null
        return if (algorithm == Algorithm.CRC32) Row(fields[1], fields[2]) else Row(fields[2], fields[1])
    }

    fun validLine(line: String) = line.length <= MAX_INPUT && line.none(::unsafeCharacter)

    private fun unsafeCharacter(ch: Char) =
        ch.isISOControl() || Character.getType(ch) == Character.FORMAT.toInt()

    private fun match(observed: String, expected: String) =
        if (observed.equals(expected, ignoreCase = true)) State.MATCHES else State.DIFFERS

    fun safeRelativePath(path: String) =
        path.isNotEmpty() && !path.startsWith('/') && !path.contains('\\') &&
            path.none(::unsafeCharacter) &&
            path.split('/').none { it.isEmpty() || it == "." || it == ".." }
}
