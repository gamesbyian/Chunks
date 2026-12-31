package io.github.gamesbyian.chunks.engine

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Read-only, bounded detection of other BitTorrent clients' incomplete-file
 * naming next to a torrent's declared payload paths (FOREIGN-PARTIAL-TORRENT-RECOVERY P1).
 *
 * This reports *candidates only*. A suffix match proves nothing about identity,
 * completeness or piece validity: no percent complete is derived, nothing is
 * renamed, deleted, opened for write or followed through a symbolic link, and
 * auxiliary sidecars (aria2 control files, BitComet piece fragments) are only
 * surfaced as untouched, unsupported state.
 */
internal object ForeignPartialLayoutScanner {
    enum class Kind(val suffix: String, val importable: Boolean) {
        QBITTORRENT(".!qB", true),
        TRANSMISSION(".part", true),
        UTORRENT(".!ut", true),
        /** BitTorrent (Windows, µTorrent-derived) "Append .!bt to incomplete files". */
        BITTORRENT(".!bt", true),
        BITCOMET(".bc!", true),
        CUSTOM("", true),
        /**
         * aria2 control file: unsupported auxiliary state, never trusted or removed.
         * aria2 writes BitTorrent payload at the exact declared paths (usually
         * preallocated) and keeps `<file>.aria2` beside a single-file torrent, or
         * `<torrent name>.aria2` beside a multi-file torrent's top directory. Those
         * exact files are ordinary exact-path reuse verified by libtorrent's check.
         */
        ARIA2_CONTROL(".aria2", false),
        /** BitComet partial-piece fragment: unsupported auxiliary state. */
        BITCOMET_PIECE_PART(".piece_part.bc!", false)
    }

    data class Candidate(
        val declaredPath: String,
        val relativeCandidatePath: String,
        val kind: Kind,
        val sizeBytes: Long,
        /**
         * True when the candidate shares its inode with another name (link count > 1)
         * or the count cannot be read. libtorrent writes into an adopted file in
         * place, which would silently change every other name of that inode, so
         * such candidates are disclosed but never adopted.
         */
        val sharedOrUnknownLinks: Boolean = false,
        val reviewed: ForeignPartialRebind.Stamp? = null
    )

    sealed interface Result {
        /** [ambiguous] holds declared paths with more than one importable candidate. */
        data class Found(
            val candidates: List<Candidate>,
            val ambiguous: Set<String>,
            val truncated: Boolean
        ) : Result
        data class Unknown(val problem: String) : Result
    }

    // One explicit marker for this review only. Never accept generic file extensions,
    // paths, resume files or client control formats as an additional payload suffix.
    private val marker = Regex("""[.](?:![A-Za-z0-9_-]{1,16}|[A-Za-z0-9_-]{1,16}!|(?:[A-Za-z0-9_-]{1,16}[.])?(?:incomplete|partial|downloading|unfinished))""",
        RegexOption.IGNORE_CASE)
    fun validSuffix(value: String) = value.length in 3..32 && value.all { it.code in 33..126 } &&
        marker.matches(value) && Kind.entries.none { it.suffix.equals(value, ignoreCase = true) }

    const val MAX_DECLARED_PATHS = 20_000
    const val MAX_CANDIDATES = 500

    /**
     * Probes only the exact sibling names `<declared><suffix>` of declared paths whose exact
     * file is absent. Declared paths that already exist as regular files are the exact-path
     * reuse case and are not scanned for partial copies. aria2 control files are disclosed
     * wherever aria2 actually puts them (see [Kind.ARIA2_CONTROL]), including beside exact
     * files. Unsafe layouts yield [Result.Unknown].
     */
    fun scan(root: File, relativePaths: List<String>, suffix: String? = null): Result {
        if (suffix != null && !validSuffix(suffix)) return Result.Unknown(tr("engine.foreign_partial_layout_scanner.unsupported_partial_file_suffix",
            "Unsupported partial file suffix"))
        if (relativePaths.isEmpty() || relativePaths.size > MAX_DECLARED_PATHS)
            return Result.Unknown(tr("common.payload_path_count_is_unsupported", "Payload path count is unsupported"))
        val base: Path = try {
            val lexical = root.toPath().toAbsolutePath()
            if (lexical.any { it.toString() == ".." }) return Result.Unknown(tr("common.download_root_contains_parent_traversal",
                "Download root contains parent traversal"))
            val normal = lexical.normalize()
            if (!Files.isDirectory(normal, LinkOption.NOFOLLOW_LINKS))
                return Result.Unknown(tr("common.download_root_is_unavailable_or_indirect", "Download root is unavailable or indirect"))
            normal.toRealPath()
        } catch (_: Exception) { return Result.Unknown(tr("common.download_root_cannot_be_inspected", "Download root cannot be inspected")) }

        val found = ArrayList<Candidate>()
        val importableByDeclared = HashMap<String, Int>()
        var truncated = false
        val aria2Seen = HashSet<String>()
        // A multi-file torrent's aria2 control file is named after its top directory.
        val top = relativePaths.first().substringBefore('/', "")
        if (top.isNotEmpty() && top != "." && top != ".." && relativePaths.all { it.startsWith("$top/") }) {
            aria2Seen += top
            try {
                aria2Control(base, top)?.let { found += Candidate(top, top + Kind.ARIA2_CONTROL.suffix, Kind.ARIA2_CONTROL, it) }
            } catch (_: Exception) { return Result.Unknown(tr("common.torrent_payload_path_cannot_be_inspected",
                "Torrent payload path cannot be inspected")) }
        }
        for (relative in relativePaths) {
            if (relative.isBlank() || relative.length > 4096 || relative.startsWith('/') ||
                relative.contains('\\') || relative.any { it.code < 32 || it.code == 127 })
                return Result.Unknown(tr("common.torrent_contains_an_ambiguous_payload_path", "Torrent contains an ambiguous payload path"))
            val segments = relative.split('/')
            if (segments.any { it.isEmpty() || it == "." || it == ".." })
                return Result.Unknown(tr("common.torrent_payload_path_is_not_a_relative", "Torrent payload path is not a relative child"))
            try {
                // Walk parents without crossing links; a missing parent means no sibling can exist.
                var dir: Path = base
                var parentsOk = true
                for (segment in segments.dropLast(1)) {
                    dir = dir.resolve(segment)
                    val parent = dir.readPayloadAttributes()
                    if (parent == null) { parentsOk = false; break }
                    if (parent.isSymbolicLink) return Result.Unknown(tr("common.torrent_payload_path_crosses_a_symbolic_link",
                        "Torrent payload path crosses a symbolic link"))
                    if (!parent.isDirectory)
                        return Result.Unknown(tr("common.torrent_payload_parent_is_not_a_directory",
                            "Torrent payload parent is not a directory"))
                }
                if (!parentsOk) continue
                val exact = dir.resolve(segments.last())
                if (relative !in aria2Seen) {
                    aria2Seen += relative
                    aria2Control(dir, segments.last())?.let { size ->
                        if (found.size >= MAX_CANDIDATES) truncated = true
                        else found += Candidate(relative, relative + Kind.ARIA2_CONTROL.suffix, Kind.ARIA2_CONTROL, size)
                    }
                }
                if (exact.readPayloadAttributes() != null) continue
                for (kind in Kind.entries) {
                    if (kind == Kind.ARIA2_CONTROL) continue
                    val ending = if (kind == Kind.CUSTOM) suffix ?: continue else kind.suffix
                    val leaf = segments.last() + ending
                    if (kind.importable && leaf.endsWith(Kind.BITCOMET_PIECE_PART.suffix, ignoreCase = true)) continue
                    val sibling = dir.resolve(leaf)
                    val entry = sibling.readPayloadAttributes()?.takeIf { it.isRegularFile } ?: continue
                    // The presentation cap must not turn a partially listed pair
                    // into an apparently unique reusable file. Keep counting
                    // importable siblings even when their rows are omitted.
                    if (kind.importable) importableByDeclared.merge(relative, 1, Int::plus)
                    if (found.size >= MAX_CANDIDATES) { truncated = true; continue }
                    val stamp = if (kind.importable) ForeignPartialRebind.capture(sibling) else null
                    found += Candidate(relative, relative + ending, kind,
                        stamp?.file?.backing?.size ?: entry.size(),
                        sharedOrUnknownLinks = kind.importable && stamp == null, reviewed = stamp)
                }
            } catch (_: Exception) {
                return Result.Unknown(tr("common.torrent_payload_path_cannot_be_inspected", "Torrent payload path cannot be inspected"))
            }
        }
        val ambiguous = importableByDeclared.filterValues { it > 1 }.keys
        return Result.Found(found, ambiguous, truncated)
    }

    /** Size of a regular, non-link `<name>.aria2` in [dir], or null. Never opened. */
    private fun aria2Control(dir: Path, name: String): Long? {
        val control = dir.resolve(name + Kind.ARIA2_CONTROL.suffix)
        return control.readPayloadAttributes()?.takeIf { it.isRegularFile }?.size()
    }
}
