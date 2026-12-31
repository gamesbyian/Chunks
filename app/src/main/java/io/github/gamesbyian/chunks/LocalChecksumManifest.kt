package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.hasWindowsDrivePrefix
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException

/** Untrusted manifest names join an exact reviewed inventory. Only inventory paths can reach a file reader. */
internal object LocalChecksumManifest {
    const val MAX_BYTES = 256 * 1024
    const val MAX_ROWS = 256

    data class Entry(val row: LocalChecksumComparison.Row, val file: LocalTransferFile?)
    data class Plan(val algorithm: LocalChecksumComparison.Algorithm, val entries: List<Entry>) {
        val eligibleCount = entries.count { it.file != null }
        val totalBytes = entries.sumOf { it.file?.sizeBytes ?: 0L }
        val canRead = eligibleCount > 0 && totalBytes <= LocalPinnedPayloadRead.MAX_BYTES
    }

    sealed interface ReviewResult {
        data class Ready(val plan: Plan) : ReviewResult
        data class Refused(val reason: String) : ReviewResult
    }

    enum class Status(val label: String) {
        MATCH("Matches supplied checksum"), DIFFERENT("Differs from supplied checksum"),
        UNLISTED("No exact eligible file"), UNREADABLE("Could not read the reviewed file")
    }

    data class Observation(val path: String, val status: Status)

    sealed interface Outcome {
        data class Compared(val rows: List<Observation>) : Outcome
        data class Refused(val reason: String) : Outcome
    }

    fun review(input: InputStream, algorithm: LocalChecksumComparison.Algorithm,
        inventory: List<LocalTransferFile>, cancelled: () -> Boolean = { false }): ReviewResult {
        val bytes = ByteArray(MAX_BYTES + 1)
        var length = 0
        while (length < bytes.size) {
            if (cancelled()) return ReviewResult.Refused("Manifest review was cancelled.")
            val n = input.read(bytes, length, minOf(16 * 1024, bytes.size - length))
            if (n < 0) break
            if (n == 0) return ReviewResult.Refused("The checksum document stopped responding.")
            length += n
        }
        if (length > MAX_BYTES) return ReviewResult.Refused("Choose a checksum document of 256 KiB or less.")
        val content = try {
            Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes, 0, length)).toString()
        } catch (_: CharacterCodingException) {
            return ReviewResult.Refused("The checksum document must use UTF-8 text.")
        }
        return parse(content, algorithm, inventory, cancelled)
    }

    fun parse(content: String, algorithm: LocalChecksumComparison.Algorithm,
        inventory: List<LocalTransferFile>, cancelled: () -> Boolean = { false }): ReviewResult =
        parseLines(content.removePrefix("\uFEFF").lineSequence(), algorithm, inventory, cancelled)

    fun parseLines(lines: Sequence<String>, algorithm: LocalChecksumComparison.Algorithm,
        inventory: List<LocalTransferFile>, cancelled: () -> Boolean = { false }): ReviewResult {
        val rows = linkedMapOf<String, LocalChecksumComparison.Row>()
        for ((index, line) in lines.withIndex()) {
            if (cancelled()) return ReviewResult.Refused("Manifest review was cancelled.")
            if (!LocalChecksumComparison.validLine(line)) return invalid(index)
            if (line.isBlank() || (algorithm == LocalChecksumComparison.Algorithm.CRC32 && line.startsWith(';')))
                continue
            val row = LocalChecksumComparison.namedRow(algorithm, line) ?: return invalid(index)
            if (!LocalChecksumComparison.safeRelativePath(row.path) || row.path.hasWindowsDrivePrefix())
                return invalid(index)
            if (rows.putIfAbsent(row.path, row) != null)
                return ReviewResult.Refused("Line ${index + 1} repeats a checksum path. Choose a manifest with one row per file.")
            if (rows.size > MAX_ROWS) return ReviewResult.Refused("Choose a manifest with at most $MAX_ROWS checksum rows.")
        }
        if (rows.isEmpty()) return ReviewResult.Refused("No checksum rows found in the selected document.")
        return ReviewResult.Ready(plan(algorithm, rows.values, inventory))
    }

    fun plan(algorithm: LocalChecksumComparison.Algorithm, rows: Collection<LocalChecksumComparison.Row>,
        inventory: List<LocalTransferFile>): Plan {
        if (inventory.isEmpty() || rows.isEmpty())
            return Plan(algorithm, rows.map { Entry(it, null) })
        val requested = rows.mapTo(HashSet(rows.size)) { it.path }
        val unique = HashMap<String, LocalTransferFile>()
        for (file in inventory) {
            if (file.path in requested && unique.putIfAbsent(file.path, file) != null) {
                unique.remove(file.path)
                requested.remove(file.path)
            }
        }
        return Plan(algorithm, rows.map { row -> Entry(row, unique[row.path]) })
    }


    private fun invalid(index: Int) = ReviewResult.Refused("Line ${index + 1} is not a supported checksum row or comment.")
}
