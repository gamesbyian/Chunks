package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.LocalChecksumComparison.Algorithm
import io.github.gamesbyian.chunks.LocalChecksumManifest.ReviewResult
import io.github.gamesbyian.chunks.LocalChecksumComparison.Row
import io.github.gamesbyian.chunks.l10n.tr

/** One whole verified inventory. Never join by basename or open a path supplied in pasted text. */
internal object MappedChecksums {
    fun rows(files: List<MappingCheck.Found>): List<Row>? {
        if (files.size !in 1..LocalChecksumManifest.MAX_ROWS) return null
        return files.map { file ->
            if (file.node.folder) return null
            Row(file.path, file.payloadSha256 ?: return null)
        }
    }

    fun export(files: List<MappingCheck.Found>) = rows(files)?.let { PayloadChecksums.export(it) }
    fun compare(files: List<MappingCheck.Found>, input: String) =
        rows(files)?.let { PayloadChecksums.compare(it, input) }.orEmpty()
}

internal object PayloadChecksums {
    const val LIMIT = 32768
    private val digest = Regex("[a-f0-9]{64}")

    fun export(files: List<Row>): String? = review(files)?.text

    /** Retain the exact validated output for repeated comparisons in one review. */
    class Review internal constructor(val text: String, private val files: List<Row>) {
        fun compare(input: String): List<String> = compareReviewed(files, input)
    }

    fun review(files: List<Row>): Review? {
        if (files.size !in 1..LocalChecksumManifest.MAX_ROWS) return null
        val result = StringBuilder()
        for (file in files) {
            val hash = file.digest
            if (!digest.matches(hash) || result.length + 67 + file.path.length > LIMIT) return null
            result.append(hash).append("  ").append(file.path).append('\n')
        }
        val text = result.toString()
        val parsed = parse(text) as? ReviewResult.Ready ?: return null
        if (parsed.plan.entries.size != files.size ||
            files.indices.any { parsed.plan.entries[it].row != files[it] }) return null
        return Review(text, files.toList())
    }

    private fun parse(input: String) = LocalChecksumManifest.parse(input, Algorithm.SHA256, emptyList())

    fun compare(files: List<Row>, input: String): List<String> {
        if (input.length > LIMIT) return listOf(tr("common.paste_up_to_characters_nothing_was_compared",
            "Paste up to {limit} characters. Nothing was compared.",
            LIMIT))
        if (input.isBlank()) return emptyList()
        return review(files)?.compare(input).orEmpty()
    }

    private fun compareReviewed(files: List<Row>, input: String): List<String> {
        if (input.length > LIMIT) return listOf(tr("common.paste_up_to_characters_nothing_was_compared",
            "Paste up to {limit} characters. Nothing was compared.",
            LIMIT))
        if (input.isBlank()) return emptyList()
        val supplied = when (val result = parse(input)) {
            is ReviewResult.Refused -> return listOf(result.reason)
            is ReviewResult.Ready -> result.plan.entries.associate { it.row.path to it.row.digest }
        }
        val missing = files.filter { it.path !in supplied }
        val different = files.filter { it.path in supplied && !supplied[it.path].equals(it.digest, ignoreCase = true) }
        val matched = files.size - missing.size - different.size
        val extra = supplied.size - matched - different.size
        return buildList {
            add(tr("mapped_checksums.match_of_different_missing_other_paths",
                "Match · {matched} of {filesCount}   Different · {differentCount}   Missing · {missingCount}   Other paths · {extra}",
                matched, files.size, different.size, missing.size, extra))
            different.forEach { add(tr("mapped_checksums.different_sha_256", "Different SHA-256 · {path}", it.path)) }
            missing.forEach { add(tr("mapped_checksums.no_supplied_checksum", "No supplied checksum · {path}", it.path)) }
        }
    }
}
