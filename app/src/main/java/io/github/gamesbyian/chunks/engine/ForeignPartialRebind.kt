package io.github.gamesbyian.chunks.engine

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/**
 * Explicit, reversible adoption of user-approved foreign partial files
 * (FOREIGN-PARTIAL-TORRENT-RECOVERY P1). Each approved candidate is renamed
 * inside its own directory from `<declared><suffix>` to the declared name so
 * libtorrent's ordinary hash check can verify it. Rename is never a claim of
 * validity: the caller must force a real recheck before reuse.
 *
 * Guarantees: only importable candidates from a fresh scan; the destination must
 * be absent (never replaces); symlinks and non-regular files refused; no copy,
 * delete or cross-directory move; if any step fails every completed rename is
 * reversed, and the returned [Receipt] can undo a successful adoption later.
 */
internal object ForeignPartialRebind {
    data class Stamp(val folder: LocalExclusiveRename.Folder, val file: LocalExclusiveRename.Identity,
                     val changed: java.time.Instant)
    data class MovedFile(val original: String, val adopted: String, val after: Stamp)

    data class Receipt(val files: List<MovedFile>) {
        val count: Int get() = files.size
    }

    internal fun capture(path: Path): Stamp? {
        val folder = LocalExclusiveRename.folder(path.parent) ?: return null
        val changed = LocalRenameSource.changeTime(path) ?: return null
        val file = LocalExclusiveRename.observe(path)?.takeIf { it.links == 1 } ?: return null
        if (LocalRenameSource.changeTime(path) != changed || LocalExclusiveRename.folder(path.parent) != folder)
            return null
        return Stamp(folder, file.identity, changed)
    }

    private fun rename(base: Path, from: Path, to: Path, stamp: Stamp): LocalExclusiveRename.Result {
        if (from.parent != to.parent || !withinDirectParents(base, from) || !withinDirectParents(base, to))
            return LocalExclusiveRename.Result.Refused("The reviewed folder changed")
        return LocalExclusiveRename.rename(from.parent, stamp.folder, from.fileName.toString(),
            to.fileName.toString(), stamp.file, expectedChange = stamp.changed)
    }

    sealed interface Result {
        data class Adopted(val receipt: Receipt) : Result
        data class Refused(val problem: String, val rolledBack: Boolean) : Result
    }

    fun adopt(root: File, approved: List<ForeignPartialLayoutScanner.Candidate>,
              cancelled: () -> Boolean = { false }): Result {
        return adoptAfterScan(root, approved, cancelled) { declared, suffix ->
            ForeignPartialLayoutScanner.scan(root, declared, suffix)
        }
    }

    /** The caller supplies a fresh layout scan, possibly over the full torrent rather than only its approved files. */
    internal fun adoptAfterScan(
        root: File, approved: List<ForeignPartialLayoutScanner.Candidate>, cancelled: () -> Boolean,
        scanNow: (List<String>, String?) -> ForeignPartialLayoutScanner.Result
    ): Result {
        if (approved.isEmpty()) return Result.Refused("Nothing approved", true)
        if (approved.any { !it.kind.importable }) return Result.Refused("Auxiliary state cannot be adopted", true)
        if (approved.any { it.sharedOrUnknownLinks })
            return Result.Refused("A partial file shares its data with another file name", true)
        val declared = approved.mapTo(LinkedHashSet()) { it.declaredPath }
        if (declared.size != approved.size)
            return Result.Refused("Several candidates approved for one file", true)
        // Revalidate against the live filesystem instead of trusting a stale scan.
        val custom = approved.filter { it.kind == ForeignPartialLayoutScanner.Kind.CUSTOM }
            .map { it.relativeCandidatePath.removePrefix(it.declaredPath) }.distinct()
        if (custom.size > 1) return Result.Refused("Review one custom suffix at a time", true)
        val fresh = scanNow(declared.toList(), custom.singleOrNull())
        if (fresh !is ForeignPartialLayoutScanner.Result.Found)
            return Result.Refused((fresh as ForeignPartialLayoutScanner.Result.Unknown).problem, true)
        if (fresh.ambiguous.any(declared::contains))
            return Result.Refused("Candidate set changed or is ambiguous", true)
        val confirmed = fresh.candidates.toHashSet()
        if (approved.any { it.reviewed == null || it !in confirmed })
            return Result.Refused("Candidate changed since review", true)
        val base = try { root.toPath().toAbsolutePath().normalize().toRealPath() }
            catch (_: java.io.IOException) { return Result.Refused("Download root changed since review", true) }
        val moved = ArrayList<MovedFile>(approved.size)
        fun rollback(): Boolean = rollbackMovedFiles(base, moved)
        fun withdrawn() = try { cancelled() } catch (_: Exception) { true }
        fun cancel() = Result.Refused("Partial file reuse cancelled", rollback())
        for (candidate in approved) {
            if (withdrawn()) return cancel()
            val stamp = requireNotNull(candidate.reviewed)
            val from = base.resolve(candidate.relativeCandidatePath)
            val to = base.resolve(candidate.declaredPath)
            try {
                when (val result = rename(base, from, to, stamp)) {
                    is LocalExclusiveRename.Result.Refused -> return Result.Refused(result.reason, rollback())
                    is LocalExclusiveRename.Result.Uncertain -> {
                        rollback()
                        return Result.Refused(result.reason, false)
                    }
                    LocalExclusiveRename.Result.Renamed -> Unit
                }
                // Rename changes ctime. Bind rollback to the same object with its new timestamp.
                val after = capture(to)
                if (after == null || after.folder != stamp.folder || after.file != stamp.file) {
                    rollback()
                    return Result.Refused("The adopted file could not be confirmed", false)
                }
                moved += MovedFile(candidate.relativeCandidatePath, candidate.declaredPath, after)
            } catch (_: Exception) {
                rollback()
                return Result.Refused("Rename could not be confirmed", false)
            }
        }
        // Last cancellation point before handing ownership to the native check.
        if (withdrawn()) return cancel()
        return Result.Adopted(Receipt(moved.toList()))
    }

    /**
     * Reverses all still-safe renames after a partially failed adoption.
     * Never short-circuit on one failed reverse: every other file still needs
     * its own independent recovery attempt. Never overwrite an occupied name.
     */
    internal fun rollbackMovedFiles(base: Path, moved: List<MovedFile>): Boolean {
        var allRestored = true
        for ((original, adopted, after) in moved.asReversed()) {
            val restored = try {
                rename(base, base.resolve(adopted).normalize(), base.resolve(original).normalize(), after) ==
                    LocalExclusiveRename.Result.Renamed
            } catch (_: Exception) { false }
            if (!restored) allRestored = false
        }
        return allRestored
    }

    /** A parent symbolic link must never redirect a rollback outside the reviewed root. */
    private fun withinDirectParents(base: Path, child: Path): Boolean {
        if (child == base || !child.normalize().startsWith(base)) return false
        var parent = child.parent
        while (parent != null && parent != base) {
            if (Files.isSymbolicLink(parent) ||
                !Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)) return false
            parent = parent.parent
        }
        return parent == base
    }

    /**
     * Reverse an accepted adoption only if every receipt path and name still
     * qualifies. Preflight ALL entries before moving the first file; otherwise
     * an occupied original near the end would cause a needlessly partial undo.
     * A concurrent filesystem change can still prevent full rollback, so the
     * result must be checked by the caller rather than presumed successful.
     */
    fun undo(root: File, receipt: Receipt): Boolean {
        val base = try { root.toPath().toAbsolutePath().normalize().toRealPath() }
            catch (_: Exception) { return false }
        if (receipt.files.isEmpty()) return false
        val seen = HashSet<Path>()
        for ((original, adopted, after) in receipt.files) {
            val src = base.resolve(original).normalize()
            val dst = base.resolve(adopted).normalize()
            if (src == dst || !withinDirectParents(base, src) || !withinDirectParents(base, dst) ||
                src.parent != dst.parent || capture(dst) != after ||
                !Files.notExists(src, LinkOption.NOFOLLOW_LINKS) ||
                !seen.add(src) || !seen.add(dst)) return false
        }
        return rollbackMovedFiles(base, receipt.files)
    }
}
