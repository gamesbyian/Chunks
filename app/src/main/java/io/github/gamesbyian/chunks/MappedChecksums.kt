package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.LocalChecksumComparison.Algorithm
import io.github.gamesbyian.chunks.LocalChecksumManifest.ReviewResult

/** One whole verified inventory. Never join by basename or open a path supplied in pasted text. */
internal object MappedChecksums {
    const val LIMIT = 32768
    private val digest = Regex("[a-f0-9]{64}")

    fun export(files: List<MappingCheck.Found>): String? {
        if (files.size !in 1..LocalChecksumManifest.MAX_ROWS) return null
        val result = StringBuilder()
        for (file in files) {
            val hash = file.payloadSha256 ?: return null
            if (file.node.folder || !digest.matches(hash) || result.length + 67 + file.path.length > LIMIT) return null
            result.append(hash).append("  ").append(file.path).append('\n')
        }
        val text = result.toString()
        val parsed = parse(text) as? ReviewResult.Ready ?: return null
        if (parsed.plan.entries.map { it.row.path } != files.map { it.path }) return null
        return text
    }

    private fun parse(input: String) = LocalChecksumManifest.parse(input, Algorithm.SHA256, emptyList())

    fun compare(files: List<MappingCheck.Found>, input: String): List<String> {
        if (input.length > LIMIT) return listOf("Paste up to $LIMIT characters. Nothing was compared.")
        if (input.isBlank() || export(files) == null) return emptyList()
        val supplied = when (val result = parse(input)) {
            is ReviewResult.Refused -> return listOf(result.reason)
            is ReviewResult.Ready -> result.plan.entries.associate { it.row.path to it.row.digest }
        }
        val missing = files.filter { it.path !in supplied }
        val different = files.filter { it.path in supplied && !supplied[it.path].equals(it.payloadSha256, ignoreCase = true) }
        val matched = files.size - missing.size - different.size
        val extra = supplied.size - matched - different.size
        return buildList {
            add("Match · $matched of ${files.size}   Different · ${different.size}   Missing · ${missing.size}   Other paths · $extra")
            different.forEach { add("Different SHA-256 · ${it.path}") }
            missing.forEach { add("No supplied checksum · ${it.path}") }
        }
    }
}
