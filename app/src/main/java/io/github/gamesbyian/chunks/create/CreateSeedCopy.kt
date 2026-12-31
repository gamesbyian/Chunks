package io.github.gamesbyian.chunks.create

import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import io.github.gamesbyian.chunks.model.TorrentIdentity
import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import io.github.gamesbyian.chunks.l10n.tr

/**
 * "Seed a copy on this device" for a created torrent. The local engine can only
 * seed real files, and picked files are provider documents, so Chunks copies
 * them into a NEW folder in a verified download Place and seeds that copy.
 * The originals are never touched, and nothing existing is overwritten.
 *
 * Success is claimed only after (1) the copy rebuilds to the same info hash
 * and (2) the engine has verified every piece. Anything else is refused.
 */
internal object CreateSeedCopy {
    /** Kept free beyond the copy itself, so seeding never fills the local device. */
    const val SPACE_MARGIN = 64L * 1024 * 1024

    sealed class Outcome {
        /** [superSeeding] is the O215 initial-seeding result when it was asked for, else null. */
        data class Seeding(val identity: TorrentIdentity, val copy: File,
            val superSeeding: io.github.gamesbyian.chunks.engine.LocalSuperSeedingOutcome?,
            internal val registration: io.github.gamesbyian.chunks.engine.LocalTransferStatus) : Outcome() {
            val infoHash: String get() = identity.v1 ?: requireNotNull(identity.v2)
        }
        data class Unconfirmed(val copy: File) : Outcome()
        data class Refused(val reason: String) : Outcome()
    }

    fun copyVerifyAndSeed(
        request: TorrentMetainfoBuilder.Request,
        expected: TorrentMetainfoBuilder.Created,
        root: File,
        engine: LocalTorrentEngine,
        onProgress: (Long) -> Unit = {},
        isCancelled: () -> Boolean = { false },
        verifyTimeoutMs: Long = 120_000,
        /** O215 optional initial seeding: super-seed, applied only once every piece is verified. */
        superSeed: Boolean = false
    ): Outcome {

        val definition = expected.torrent.copyOf()
        val identity = TorrentIdentity((expected as? TorrentMetainfoBuilder.Result)?.infoHashV1, expected.infoHashV2)
        val pureV2 = expected is TorrentMetainfoBuilder.V2Only
        fun safeSegment(value: String) = value.isNotEmpty() && value != "." && value != ".." &&
            value.toByteArray(Charsets.UTF_8).size <= 1024 &&
            value.none { it == '/' || it == '\\' || it.code < 32 || it.code == 127 }
        if (!safeSegment(request.name) ||
            request.entries.isEmpty() || request.entries.size > TorrentMetainfoBuilder.MAX_FILES ||
            request.entries.any { entry ->
                entry.path.isEmpty() || entry.path.size > 64 ||
                    entry.path.any { !safeSegment(it) } || entry.sizeBytes < 0
            }) return Outcome.Refused(tr("create.create_seed_copy.the_torrent_has_an_unsafe_copy_destination",
                "The torrent has an unsafe copy destination. Nothing was copied."))
        val base = root.toPath()
        if (!root.isAbsolute || !Files.isDirectory(base, LinkOption.NOFOLLOW_LINKS) ||
            Files.isSymbolicLink(base))
            return Outcome.Refused(tr("create.create_seed_copy.the_copy_destination_is_unavailable_or_indirect",
                "The copy destination is unavailable or indirect."))
        val target = File(root, request.name)
        val targetPath = target.toPath()
        // File.exists() follows links and can miss dangling symlinks.
        if (!Files.notExists(targetPath, LinkOption.NOFOLLOW_LINKS)) return Outcome.Refused(
            tr("create.create_seed_copy.something_named_is_already_in_this_folder",
                "Something named \"{requestName}\" is already in this folder. Nothing was copied or replaced.",
                request.name))
        if (root.usableSpace < SPACE_MARGIN ||
            root.usableSpace - SPACE_MARGIN < expected.totalBytes)
            return Outcome.Refused(tr("create.create_seed_copy.not_enough_free_space_here_for_a",
                "Not enough free space here for a copy. Nothing was copied."))

        val single = request.entries.size == 1 && request.entries[0].path == listOf(request.name)
        // A created pathname can be replaced while FileChannel is still open.
        // These observations fence subsequent writes/rebuild reads; they cannot
        // prove creation ownership and never authorize cleanup.
        data class OwnedPath(val path: java.nio.file.Path, val fileKey: Any?)
        fun keyAt(path: java.nio.file.Path): Any? = try {
            Files.readAttributes(path, BasicFileAttributes::class.java,
                LinkOption.NOFOLLOW_LINKS).fileKey()
        } catch (_: Exception) { null }
        fun definitelyOwned(entry: OwnedPath, directory: Boolean): Boolean = try {
            val attributes = Files.readAttributes(entry.path,
                BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            entry.fileKey != null && entry.fileKey == attributes.fileKey() &&
                (if (directory) attributes.isDirectory else attributes.isRegularFile)
        } catch (_: Exception) { false }
        val rootKey = keyAt(base) ?: return Outcome.Refused(
            tr("create.create_seed_copy.the_copy_destination_cannot_prove_filesystem_identity",
                "The copy destination cannot prove filesystem identity. Nothing was copied."))
        val ownedFiles = ArrayList<OwnedPath>()
        val ownedDirs = ArrayList<OwnedPath>()
        val ownedDirSet = HashSet<java.nio.file.Path>()
        // A previously created directory may be replaced by a link while
        // copying. Refuse subsequent writes and rebuild reads through that link.
        // This is an observation gate, not an atomic defense against races.
        fun parentChainStillDirect(path: java.nio.file.Path): Boolean = try {
            if (!Files.isDirectory(base, LinkOption.NOFOLLOW_LINKS) ||
                Files.isSymbolicLink(base) || keyAt(base) != rootKey) false
            else {
                var parent = path.parent
                var direct = true
                while (parent != null && parent.startsWith(targetPath)) {
                    val created = ownedDirs.firstOrNull { it.path == parent }
                    if (Files.isSymbolicLink(parent) ||
                        !Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS) ||
                        (created != null && !definitelyOwned(created, directory = true))) {
                        direct = false
                        break
                    }
                    parent = parent.parent
                }
                direct
            }
        } catch (_: Exception) { false }
        // Path attributes are observations, not creation-scoped ownership.
        // Another actor can substitute a file or directory between creation
        // and keyAt(). Do not delete failed/cancelled copy paths on that basis.
        // Preserve any partial output for explicit review instead.

        val copies = try {
            if (!single) {
                // Exclusive directory creation prevents reusing a foreign
                // folder (or a pre-existing dangling symlink).
                Files.createDirectory(targetPath)
                ownedDirs.add(OwnedPath(targetPath, keyAt(targetPath)))
                check(ownedDirs.last().fileKey != null) { tr("create.create_seed_copy.new_folder_identity_is_unavailable",
                    "New folder identity is unavailable") }
                ownedDirSet.add(targetPath)
            }
            var copied = 0L
            request.entries.map { entry ->
                val path = if (single) targetPath else {
                    var parent = targetPath
                    for (segment in entry.path.dropLast(1)) {
                        parent = parent.resolve(segment)
                        if (ownedDirSet.add(parent)) {
                            Files.createDirectory(parent)
                            ownedDirs.add(OwnedPath(parent, keyAt(parent)))
                            check(ownedDirs.last().fileKey != null) {
                                tr("create.create_seed_copy.new_folder_identity_is_unavailable", "New folder identity is unavailable")
                            }
                        }
                    }
                    parent.resolve(entry.path.last())
                }
                check(path.startsWith(if (single) base else targetPath)) {
                    tr("create.create_seed_copy.copy_path_escapes_its_destination", "Copy path escapes its destination")
                }
                check(parentChainStillDirect(path)) {
                    tr("create.create_seed_copy.copy_destination_changed_or_became_indirect", "Copy destination changed or became indirect")
                }
                // Write the final file through an EXCLUSIVE non-following
                // descriptor. No predictable .chunks-part file or rename.
                FileChannel.open(path, StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS).use { out ->
                    ownedFiles.add(OwnedPath(path, keyAt(path)))
                    check(ownedFiles.last().fileKey != null) {
                        tr("create.create_seed_copy.new_file_identity_is_unavailable", "New file identity is unavailable")
                    }
                    entry.open().use { input ->
                        val buffer = ByteArray(64 * 1024)
                        var zeroReads = 0
                        var remaining = entry.sizeBytes
                        while (true) {
                            if (isCancelled()) throw TorrentMetainfoBuilder.Cancelled()
                            val count = input.read(buffer)
                            if (count < 0) break
                            if (count == 0) {
                                check(++zeroReads <= 16) { tr("create.create_seed_copy.copy_source_stopped_making_progress",
                                    "Copy source stopped making progress") }
                                continue
                            }
                            zeroReads = 0
                            // A document/provider may change after the metainfo
                            // was built. Never let it consume an unbounded
                            // amount of space before the later hash check.
                            check(count.toLong() <= remaining &&
                                count.toLong() <= expected.totalBytes - copied) {
                                tr("create.create_seed_copy.copy_source_is_larger_than_its_reviewed",
                                    "Copy source is larger than its reviewed torrent")
                            }
                            val chunk = ByteBuffer.wrap(buffer, 0, count)
                            while (chunk.hasRemaining()) {
                                check(out.write(chunk) > 0) { tr("create.create_seed_copy.copy_write_stopped_making_progress",
                                    "Copy write stopped making progress") }
                            }
                            copied += count
                            remaining -= count
                            onProgress(copied)
                        }
                        check(remaining == 0L) { tr("create.create_seed_copy.copy_source_is_shorter_than_its_reviewed",
                            "Copy source is shorter than its reviewed torrent") }
                    }
                    out.force(true)
                }
                check(parentChainStillDirect(path) &&
                    definitelyOwned(ownedFiles.last(), directory = false)) {
                    tr("create.create_seed_copy.copy_output_or_destination_changed_while_writing",
                        "Copy output or destination changed while writing")
                }
                // The rebuild is a second read of the newly copied payload.
                // A sibling-file copy may have allowed an earlier output to
                // be replaced after its initial write/identity check. Refuse
                // that path before opening, and never follow a planted link.
                // This remains a pre-open gate, not an atomic open-by-inode.
                val owned = ownedFiles.last()
                TorrentMetainfoBuilder.Entry(entry.path, entry.sizeBytes) {
                    check(parentChainStillDirect(path) &&
                        definitelyOwned(owned, directory = false)) {
                        tr("create.create_seed_copy.copied_file_identity_changed_before_hash_verification",
                            "Copied file identity changed before hash verification")
                    }
                    Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)
                }
            }
        } catch (e: Exception) {
            val suffix = tr("create.create_seed_copy.any_partial_files_were_kept_for_manual",
                "Any partial files were kept for manual review at {path}.",
                target.path)
            return Outcome.Refused(
                (if (e is TorrentMetainfoBuilder.Cancelled) tr("common.cancelled", "Cancelled.")
                    else tr("create.create_seed_copy.the_copy_failed",
                        "The copy failed ({eMessage}).",
                        e.message ?: tr("create.create_seed_copy.read_or_write_error", "read or write error"))) + " " + suffix
            )
        }
        val rebuilt = try {
            TorrentMetainfoBuilder.buildForShare(request.copy(entries = copies, pieceLength = expected.pieceLength),
                v2Only = pureV2, isCancelled = isCancelled)
        } catch (_: TorrentMetainfoBuilder.Cancelled) {
            return Outcome.Refused(tr("create.create_seed_copy.cancelled_no_transfer_was_started_review_the",
                "Cancelled. No transfer was started. Review the copy at {path}.",
                target.path))
        } catch (e: Exception) { null }
        if (rebuilt == null || !rebuilt.torrent.contentEquals(definition) ||
            (rebuilt as? TorrentMetainfoBuilder.Result)?.infoHashV1 != identity.v1 ||
            rebuilt.infoHashV2 != identity.v2) return Outcome.Refused(
            tr("create.create_seed_copy.the_files_changed_after_the_torrent_was",
                "The files changed after the torrent was created, so the copy does not match it. The copy is kept at {path}; create " +
                "the torrent again to seed it.",
                target.path))
        // Revalidate every copy, not only the last file's path, before giving
        // libtorrent its save root. External racing mutation after this point
        // is still an unresolved native ownership/TOCTOU acceptance boundary.
        if (ownedFiles.any { !parentChainStillDirect(it.path) ||
                !definitelyOwned(it, directory = false) }) return Outcome.Refused(
            tr("create.create_seed_copy.the_copied_files_changed_ownership_before_seeding",
                "The copied files changed ownership before seeding. No torrent was started. Review the copy at {path}.",
                target.path))

        // Never send a BEP 52 definition through the unchecked v1 registration path.
        if (isCancelled()) return Outcome.Refused(tr("create.create_seed_copy.cancelled_no_transfer_was_started_review_the",
            "Cancelled. No transfer was started. Review the copy at {path}.",
            target.path))
        try {
            val added = if (identity.v2 == null) engine.addStopped(definition, root) else {
                val verified = try { TorrentMetainfoReader.inspectV2(definition).identity }
                    catch (_: IllegalArgumentException) { null }
                if (verified != identity)
                    return Outcome.Refused(tr("create.create_seed_copy.the_created_torrent_could_not_be_verified",
                        "The created torrent could not be verified. The copy is kept at {path}.",
                        target.path))
                engine.addStoppedChecked(definition, root, identity)
            }
            if (added !is LocalAddResult.AddedStopped) return Outcome.Refused(
                tr("create.create_seed_copy.the_copy_is_kept_at",
                    "{reason}. The copy is kept at {path}.",
                    ((added as? LocalAddResult.Refused)?.reason ?: tr("create.create_seed_copy.the_local_engine_did_not_accept_the",
                    "The local engine did not accept the torrent")), target.path))
            val created = added.status
            val hash = created.infoHash
            if (hash != identity.legacyLocator() || created.nativeReviewToken.isBlank() ||
                created.verifiedV2Identity != identity.takeIf { it.v2 != null }) return Outcome.Unconfirmed(target)
            if (engine.setRegisteredStarted(created, true).outcome != LocalCommandOutcome.VERIFIED) return Outcome.Unconfirmed(target)
            fun current() = engine.registeredStatus(created, readTrackers = false)
                ?.takeIf { !it.stopped && it.error == null }
            val deadline = System.nanoTime() + verifyTimeoutMs * 1_000_000L
            while (true) {
                val row = current() ?: return Outcome.Unconfirmed(target)
                if (row.state == LocalTransferState.SEEDING && row.progressPpm == 1_000_000) break
                if (System.nanoTime() >= deadline) {
                    if (engine.setRegisteredStarted(created, false).outcome != LocalCommandOutcome.VERIFIED) return Outcome.Unconfirmed(target)
                    return Outcome.Refused(tr("create.create_seed_copy.the_local_engine_could_not_verify_every",
                        "The local engine could not verify every piece of the copy. The torrent is stopped in On this device."))
                }
                Thread.sleep(200)
            }
            val applied = if (superSeed) engine.setSuperSeeding(hash, true, reviewed = created) else null
            if (current()?.state != LocalTransferState.SEEDING) return Outcome.Unconfirmed(target)
            return Outcome.Seeding(identity, target, applied, created)
        } catch (failure: Exception) {
            if (failure is InterruptedException) Thread.currentThread().interrupt()
            // Registration or Start may already have reached the session. Never resubmit it here.
            return Outcome.Unconfirmed(target)
        }
    }
}
