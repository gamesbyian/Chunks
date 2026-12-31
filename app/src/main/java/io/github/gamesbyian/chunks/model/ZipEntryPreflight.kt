package io.github.gamesbyian.chunks.model

import java.text.Normalizer
import java.util.Locale
import java.util.TreeMap
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Read-only ZIP central-directory preflight. Entries are untrusted; passing this scan
 * is NEVER authorization to write files, follow links or delete an original archive.
 * The extraction executor must independently re-check each streamed byte, output handle,
 * member type, destination scope and actual expanded size during extraction.
 */
data class ZipMemberDescriptor(
    val rawName: String,
    val directory: Boolean,
    val declaredSizeBytes: Long?,
    val compressedSizeBytes: Long?
)

data class ZipPreflightLimits(
    val maxEntries: Int = 10_000,
    val maxDeclaredBytes: Long = 8L * 1024 * 1024 * 1024,
    val maxRatio: Long = 200,
    val maxDepth: Int = 32
) {
    init {
        require(maxEntries in 1..100_000)
        require(maxDeclaredBytes > 0)
        require(maxRatio in 1..1_000_000)
        require(maxDepth in 1..128)
    }
}

enum class ZipPreflightStatus { BLOCKED, BOUNDED_STREAM_CHECK_REQUIRED }

data class ZipPreflightResult(
    val status: ZipPreflightStatus,
    val reasons: List<String>,
    val declaredOutputBytes: Long?,
    val fileCount: Int,
    val names: List<String>,
    /** Original spellings of the first eight validated entries, for preview and exact copying. */
    internal val previewSourceNames: List<String> = emptyList()
)

object ZipEntryPreflight {
    fun inspect(
        entries: List<ZipMemberDescriptor>,
        limits: ZipPreflightLimits = ZipPreflightLimits()
    ): ZipPreflightResult {
        val problems = linkedSetOf<String>()
        val names = mutableListOf<String>()
        val preview = mutableListOf<String>()
        val seen = TreeMap<String, Boolean>()
        var total: Long? = 0
        var files = 0
        if (entries.size > limits.maxEntries)
            problems += tr("model.zip_entry_preflight.zip_entry_count_exceeds_the_configured_limit",
                "ZIP entry count exceeds the configured limit")

        for (entry in entries.asSequence().take(limits.maxEntries + 1)) {
            val canonical = safeName(entry.rawName, entry.directory, limits.maxDepth)
            if (canonical == null) {
                problems += tr("model.zip_entry_preflight.zip_entry_has_an_unsafe_absolute_ambiguous",
                    "ZIP entry has an unsafe, absolute, ambiguous or excessively deep path")
                continue
            }
            val key = canonical.lowercase(Locale.ROOT)
            if (seen.putIfAbsent(key, entry.directory) != null)
                problems += tr("model.zip_entry_preflight.zip_contains_duplicate_or_unicode_case_colliding",
                    "ZIP contains duplicate or Unicode/case-colliding paths")
            names += canonical
            if (preview.size < 8) preview += entry.rawName
            if (entry.directory) continue

            files++
            val size = entry.declaredSizeBytes
            val compressed = entry.compressedSizeBytes
            if (size != null && size < 0 || compressed != null && compressed < 0) {
                problems += tr("model.zip_entry_preflight.zip_contains_an_invalid_negative_length",
                    "ZIP contains an invalid negative length")
                continue
            }
            if (size == null) total = null
            else {
                val previous = total
                total = if (previous == null) null
                    else try { Math.addExact(previous, size) }
                    catch (_: ArithmeticException) {
                        problems += tr("model.zip_entry_preflight.zip_declared_output_byte_total_overflows",
                            "ZIP declared output byte total overflows")
                        null
                    }
                if (size > limits.maxDeclaredBytes || total != null && total > limits.maxDeclaredBytes)
                    problems += tr("model.zip_entry_preflight.zip_declared_output_exceeds_the_configured_byte",
                        "ZIP declared output exceeds the configured byte limit")
            }
            if (size != null && compressed != null) {
                if (compressed == 0L && size > 0L ||
                    compressed > 0L && (size / compressed > limits.maxRatio ||
                        size / compressed == limits.maxRatio && size % compressed > 0L)) {
                    problems += tr("model.zip_entry_preflight.zip_member_expansion_ratio_exceeds_the_configured",
                        "ZIP member expansion ratio exceeds the configured limit")
                }
            }
        }
        // The first key at or after the exact directory prefix is the only
        // candidate needed. Neighbors such as "name-extra" can sort between
        // the file itself and its descendants.
        if (seen.entries.any { (path, directory) ->
                if (directory) false else {
                    val prefix = "$path/"
                    seen.ceilingKey(prefix)?.startsWith(prefix) == true
                }
            }) {
            problems += tr("model.zip_entry_preflight.zip_has_a_file_that_is_also", "ZIP has a file that is also a parent directory")
        }

        return ZipPreflightResult(
            if (problems.isEmpty()) ZipPreflightStatus.BOUNDED_STREAM_CHECK_REQUIRED
            else ZipPreflightStatus.BLOCKED,
            problems.toList(),
            total,
            files,
            names,
            if (problems.isEmpty()) preview else emptyList()
        )
    }

    /**
     * The single canonical member-path rule shared by preflight and the extractor,
     * so an executor can never write a name the review would have refused.
     */
    internal fun canonicalPath(raw: String, directory: Boolean, maxDepth: Int): String? =
        safeName(raw, directory, maxDepth)

    private fun safeName(raw: String, directory: Boolean, maxDepth: Int): String? {
        if (raw.isEmpty() || raw.length > 4096 || raw.startsWith("/") ||
            raw.contains('\\') ||
            raw.hasWindowsDrivePrefix() ||
            raw.any { it.isISOControl() || it.isBidiFormattingControl() }) return null

        val name = if (directory && raw.endsWith('/')) raw.dropLast(1) else raw
        val parts = name.split("/")
        if (parts.size > maxDepth || parts.any {
                it.isBlank() || it == "." || it == ".." ||
                    it.trimEnd(' ', '.') != it
            }) return null
        return Normalizer.normalize(name, Normalizer.Form.NFC)
    }
}
