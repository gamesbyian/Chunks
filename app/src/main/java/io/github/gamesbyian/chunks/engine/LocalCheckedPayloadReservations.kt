package io.github.gamesbyian.chunks.engine

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.TreeMap
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Session-local exclusion of *declared backing names* across checked .torrent jobs.
 *
 * This is admission conflict detection between simultaneously registered
 * torrents, NOT proof of filesystem ownership or a race-free path lock.
 * The selected root authorizes libtorrent to recheck/reuse/replace existing
 * regular declared-path files; a custom owned-descriptor backend is not a
 * prerequisite. This reservation cannot authorize an escape or cleanup.
 *
 * Keep reservations for a running or stopped handle, not merely until Start,
 * so a second checked Add cannot target the same data while the first is live.
 */
internal class LocalCheckedPayloadReservations {
    internal sealed interface Result {
        data object Reserved : Result
        data class Refused(val problem: String) : Result
    }

    private val byPath = TreeMap<String, String>()
    private data class Reservation(val realRoot: Path, val foldedPaths: Set<String>)
    private enum class Admission {
        NEW, REUSE_OR_CREATE, EXISTING_ONLY, REBIND_SOURCE, REBIND_TARGET, CONFIRM_REBIND
    }
    private val byOwner = HashMap<String, Reservation>()
    private val rebindTargets = HashMap<String, Reservation>()

    /**
     * Called after the non-mutating path/target survey, before native Add.
     * Resolve real roots to equate aliases such as /data/user/0 and /data/data
     * while conservatively folding names for FAT/provider namespaces.
     * Reservation excludes competing torrent writers, not regular payload reuse.
     */
    @Synchronized
    fun reserve(
        owner: String, root: File, relativePaths: List<String>,
        allowExistingOwner: Boolean = false
    ): Result = checkReservation(owner, root, relativePaths,
        if (allowExistingOwner) Admission.REUSE_OR_CREATE else Admission.NEW)

    /** Match an existing owner without granting any new reservation. */
    @Synchronized
    fun matches(owner: String, root: File, relativePaths: List<String>): Boolean =
        checkReservation(owner, root, relativePaths, Admission.EXISTING_ONLY) == Result.Reserved

    /** A previously reserved save folder itself may have been moved away. */
    @Synchronized
    fun matchesRebindSource(owner: String, root: File, relativePaths: List<String>): Boolean =
        checkReservation(owner, root, relativePaths, Admission.REBIND_SOURCE) == Result.Reserved

    /** Keep the old reservation until the exact native destination is confirmed. */
    @Synchronized
    fun reserveRebindTarget(owner: String, root: File, relativePaths: List<String>): Result =
        checkReservation(owner, root, relativePaths, Admission.REBIND_TARGET)

    @Synchronized
    fun confirmRebind(owner: String, root: File, relativePaths: List<String>): Boolean =
        checkReservation(owner, root, relativePaths, Admission.CONFIRM_REBIND) == Result.Reserved

    @Synchronized
    fun isRebinding(owner: String): Boolean = rebindTargets.containsKey(owner)

    /**
     * Narrow a confirmed claim to a subset of its own paths, releasing the rest. Refused while
     * a rebind is unconfirmed or when [relativePaths] are not all already claimed by [owner].
     */
    @Synchronized
    fun narrowTo(owner: String, root: File, relativePaths: List<String>): Boolean {
        if (rebindTargets.containsKey(owner)) return false
        val previous = byOwner[owner] ?: return false
        val realRoot = try { root.toPath().toAbsolutePath().toRealPath() } catch (_: Exception) { return false }
        if (realRoot != previous.realRoot || relativePaths.isEmpty()) return false
        val paths = LinkedHashSet<String>()
        for (relative in relativePaths) {
            if (ambiguous(relative)) return false
            if (!paths.add(fold(realRoot.resolve(relative).toString().replace(File.separatorChar, '/')))) return false
        }
        if (!previous.foldedPaths.containsAll(paths)) return false
        byOwner[owner] = Reservation(realRoot, paths)
        previous.foldedPaths.forEach { path -> if (path !in paths && byPath[path] == owner) byPath.remove(path) }
        return true
    }

    private fun ambiguous(relative: String): Boolean =
        relative.isBlank() || relative.length > 4096 ||
            relative.startsWith('/') || relative.contains('\\') ||
            relative.any { it.code < 32 || it.code == 127 } ||
            relative.split('/').any { it.isBlank() || it == "." || it == ".." }

    /** Drop an unconfirmed target, keeping the owner's confirmed reservation. */
    @Synchronized
    fun abandonRebind(owner: String) {
        val target = rebindTargets.remove(owner) ?: return
        val kept = byOwner[owner]?.foldedPaths.orEmpty()
        target.foldedPaths.forEach { path -> if (path !in kept && byPath[path] == owner) byPath.remove(path) }
    }

    /** True when any of [foldedPaths] is reserved by any job. */
    @Synchronized
    fun claimedByAnyone(foldedPaths: Set<String>): Boolean = foldedPaths.any { conflictsWithReserved(it) }

    /** True when any of [foldedPaths] is reserved by a job other than [owner]. */
    @Synchronized
    fun claimedByOthers(owner: String, foldedPaths: Set<String>): Boolean =
        foldedPaths.any { conflictsWithReserved(it, exceptOwner = owner) }

    @Synchronized
    fun overlapsPendingRebind(owner: String, foldedPaths: Set<String>): Boolean =
        rebindTargets.isNotEmpty() &&
            foldedPaths.any { conflictsWithReserved(it, exceptOwner = owner, pendingOnly = true) }

    private fun checkReservation(
        owner: String, root: File, relativePaths: List<String>, admission: Admission
    ): Result {
        if (relativePaths.isEmpty() ||
            relativePaths.size > LocalPayloadCollisionSurvey.MAX_NATIVE_PATHS)
            return Result.Refused(tr("common.payload_path_count_is_unsupported", "Payload path count is unsupported"))
        val realRoot = try {
            val lexical = root.toPath().toAbsolutePath()
            if (lexical.any { it.toString() == ".." })
                return Result.Refused(tr("engine.local_checked_payload_reservations.download_root_is_not_directly_inspectable",
                    "Download root is not directly inspectable"))
            if (admission == Admission.REBIND_SOURCE && Files.notExists(lexical, LinkOption.NOFOLLOW_LINKS))
                lexical.toFile().canonicalFile.toPath()
            else {
                if (!Files.isDirectory(lexical, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(lexical))
                    return Result.Refused(tr("engine.local_checked_payload_reservations.download_root_is_not_directly_inspectable",
                        "Download root is not directly inspectable"))
                lexical.toRealPath()
            }
        } catch (_: Exception) {
            return Result.Refused(tr("engine.local_checked_payload_reservations.download_root_cannot_be_resolved",
                "Download root cannot be resolved"))
        }
        val paths = LinkedHashSet<String>()
        for (relative in relativePaths) {
            if (ambiguous(relative)) return Result.Refused(tr("common.torrent_contains_an_ambiguous_payload_path",
                "Torrent contains an ambiguous payload path"))
            val full = fold(realRoot.resolve(relative).toString().replace(File.separatorChar, '/'))
            if (!paths.add(full))
                return Result.Refused(tr("engine.local_checked_payload_reservations.torrent_declares_aliased_backing_paths",
                    "Torrent declares aliased backing paths"))
        }
        // Folded paths only establish inter-owner conflicts. A distinct real
        // root can have the same folded spelling as the previously claimed root.
        val claim = Reservation(realRoot, paths)
        if (admission == Admission.CONFIRM_REBIND) {
            if (rebindTargets[owner] != claim)
                return Result.Refused(tr("engine.local_checked_payload_reservations.the_native_destination_does_not_match_the",
                    "The native destination does not match the reserved folder"))
            val previous = byOwner.put(owner, claim)
            previous?.foldedPaths?.forEach { path ->
                if (path !in paths && byPath[path] == owner) byPath.remove(path)
            }
            rebindTargets.remove(owner)
            return Result.Reserved
        }
        if (rebindTargets.containsKey(owner))
            return Result.Refused(tr("engine.local_checked_payload_reservations.this_transfer_has_an_unconfirmed_folder_change",
                "This transfer has an unconfirmed folder change"))
        if (admission == Admission.REBIND_TARGET) {
            if (!byOwner.containsKey(owner))
                return Result.Refused(tr("engine.local_checked_payload_reservations.this_transfer_has_no_original_download_path",
                    "This transfer has no original download path reservation"))
            if (paths.any { conflictsWithReserved(it, exceptOwner = owner) })
                return Result.Refused(tr("engine.local_checked_payload_reservations.another_checked_transfer_already_reserves_these_download",
                    "Another checked transfer already reserves these download paths"))
            paths.forEach { byPath[it] = owner }
            rebindTargets[owner] = claim
            return Result.Reserved
        }
        byOwner[owner]?.let { previous ->
            return if (admission != Admission.NEW && previous == claim) Result.Reserved
            else Result.Refused(tr("engine.local_checked_payload_reservations.this_transfer_already_reserves_different_download_paths",
                "This transfer already reserves different download paths"))
        }
        if (admission == Admission.EXISTING_ONLY || admission == Admission.REBIND_SOURCE)
            return Result.Refused(tr("engine.local_checked_payload_reservations.this_transfer_has_no_download_path_reservation",
                "This transfer has no download path reservation"))
        for (path in paths) {
            if (conflictsWithReserved(path))
                return Result.Refused(tr("engine.local_checked_payload_reservations.another_checked_transfer_already_reserves_these_download",
                    "Another checked transfer already reserves these download paths"))
        }
        // Commit the whole set only after validating every path; a refused Add
        // never leaves a partial reservation behind.
        paths.forEach { byPath[it] = owner }
        byOwner[owner] = claim
        return Result.Reserved
    }

    /** Same admitted magnet may be observed again at an explicit Start. */
    @Synchronized
    fun hasReservation(owner: String): Boolean = byOwner.containsKey(owner)

    @Synchronized
    fun release(owner: String) {
        val claims = listOfNotNull(byOwner.remove(owner), rebindTargets.remove(owner))
        for (claim in claims) {
            claim.foldedPaths.forEach { path ->
                if (byPath[path] == owner) byPath.remove(path)
            }
        }
    }

    @Synchronized
    fun clear() {
        byOwner.clear()
        rebindTargets.clear()
        byPath.clear()
    }

    private fun conflictsWithReserved(path: String, exceptOwner: String? = null, pendingOnly: Boolean = false): Boolean {
        fun competing(owner: String): Boolean =
            owner != exceptOwner && (!pendingOnly || owner in rebindTargets)
        if (byPath[path]?.let(::competing) == true) return true
        // Exact parent-file conflicts. A nearby lexical key is not necessarily
        // the nearest path ancestor, so TreeMap.floorKey alone is insufficient.
        var end = path.lastIndexOf('/')
        while (end > 0) {
            if (byPath[path.substring(0, end)]?.let(::competing) == true) return true
            end = path.lastIndexOf('/', end - 1)
        }
        // If a new payload path is the parent of any already-reserved file,
        // the first key at or above "path/" must begin with that prefix.
        val prefix = "$path/"
        if (exceptOwner == null && !pendingOnly) return byPath.ceilingKey(prefix)?.startsWith(prefix) == true
        for ((reserved, owner) in byPath.tailMap(prefix)) {
            if (!reserved.startsWith(prefix)) break
            if (competing(owner)) return true
        }
        return false
    }

    private fun fold(path: String): String =
        LocalPayloadCollisionSurvey.aliasKey(path)
}
