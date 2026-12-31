package io.github.gamesbyian.chunks

import android.system.Os
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalExclusiveRename
import io.github.gamesbyian.chunks.engine.LocalMovedFolderRebind
import io.github.gamesbyian.chunks.engine.LocalPayloadCopy
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.storage.ExclusiveFsyncJournal
import io.github.gamesbyian.chunks.model.TorrentIdentity
import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.UUID
import io.github.gamesbyian.chunks.l10n.tr

/** An independent copy. Neither original nor any existing destination is opened for writing. */
internal object LocalStoppedReconstruction {
    private val idPattern = Regex("[a-f0-9]{32}")
    private val REFUSED: String get() = tr("local_stopped_reconstruction.the_stopped_jobs_storage_or_verified_pieces",
        "The stopped jobs, storage or verified pieces changed. No folder switch was attempted.")
    private val UNCERTAIN: String get() = tr("local_stopped_reconstruction.check_the_destination_folder_and_run_recheck",
        "Check the destination folder and run Recheck files before starting. No retry occurred.")
    fun newId() = UUID.randomUUID().toString().replace("-", "")
    fun destination(root: File, id: String): File {
        require(idPattern.matches(id))
        return File(root, "merged-$id")
    }
    private fun records(root: File) = File(root, "stopped-merge-receipts")
    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
    private fun sync(folder: File) = FileChannel.open(folder.toPath(), StandardOpenOption.READ).use { it.force(true) }

    class Result(val recovered: Long, val message: String)
    private fun blocked(message: String) = Result(0, message)

    // Preserve existing v1 receipt keys. A hybrid must never inherit its v1-only history.
    private fun TorrentIdentity.receiptKey() = if (v2 == null) requireNotNull(v1) else encode()

    private fun confirmedOnDisk(folder: File, engine: LocalTorrentEngine, receipt: LocalStoppedMergeReceipt, token: String,
                                checkpoint: Boolean = false, cancelled: () -> Boolean = { false }): Boolean {
        val owner = receipt.target
        val bitmap = receipt.bitmap
        val hash = owner.legacyLocator()
        val inventory = engine.readVerifiedFileInventory(hash, 1) ?: return false
        val row = inventory.status
        if (row.nativeReviewToken != token || !row.stopped || row.savePath != folder.path || row.error != null ||
            row.automaticallyManaged || row.waitingForSlot) return false
        val file = inventory.files.singleOrNull() ?: return false
        val identity = engine.readVerifiedInfohashes(hash)?.identity ?: return false
        if (identity != owner) return false
        val plan = io.github.gamesbyian.chunks.engine.StoppedPieceComparison.recovery(
            engine.comparisonMetainfo(hash) ?: return false, identity) ?: return false
        if (file.path != plan.name || !file.wanted || file.priority <= 0 || file.sizeBytes != plan.size.toLong() ||
            plan.size != receipt.size || file.doneBytes != row.doneBytes ||
            row.doneBytes < (receipt.size - receipt.remaining).toLong() || !engine.independentStoppedBacking(row)) return false
        val recorded = bitmap ?: List(plan.count) { true }
        if (recorded.size != plan.count) return false
        val pieces = engine.swarmSearchPieces(owner, row.nativeReviewToken, row.savePath) ?: return false
        if (plan.missingBytes(recorded) != receipt.remaining ||
            plan.missingBytes(pieces)?.toLong() != file.sizeBytes - row.doneBytes) return false
        fun matchesNative() = !cancelled() && engine.registrationStillStopped(row) &&
            pieces.indices.all { engine.hasVerifiedPiece(hash, it) == pieces[it] }
        if (!matchesNative()) return false
        val backing = File(folder, file.path)
        val physical = LocalPinnedReadIdentity.from(Os.lstat(backing.absolutePath))
        val staged = LocalPinnedPayloadRead.withPinnedBytes(folder, backing, physical, cancelled, {}) { bytes, _ ->
            plan.stagedImage(bytes, recorded, pieces, cancelled)?.sha256(cancelled)
        }
        return staged == receipt.digest &&
            matchesNative() && (!checkpoint || engine.checkpointStoppedReconstruction(row, pieces)) &&
            engine.independentStoppedBacking(row) && engine.readVerifiedInfohashes(hash)?.identity == owner
    }

    internal fun originalScope(sample: LocalStoppedSwarmReview.Sample): String {
        val bits = sample.have.joinToString("") { if (it) "1" else "0" }
        val pin = sample.physical
        val kind = if (sample.absent) "absent-v1" else "original-v1"
        return digest(listOf(kind, sample.job.key.identity.encode(), sample.job.place,
            sample.file.path, pin.dev, pin.inode, pin.size, bits).joinToString("\u0000").toByteArray())
    }

    private fun original(engine: LocalTorrentEngine, record: LocalStoppedMergeReceipt, token: String,
                         place: String): LocalStoppedSwarmReview.Sample? {
        val scope = record.originalScope ?: return null
        val row = engine.status(record.target.legacyLocator()) ?: return null
        if (row.nativeReviewToken != token || row.savePath != place || row.wantedBytes != record.size.toLong() ||
            row.doneBytes != (record.size - record.remaining - record.gained).toLong()) return null
        return LocalStoppedSwarmReview.originalTarget(engine, row)?.takeIf {
            it.job.key.identity == record.target && originalScope(it) == scope
        }
    }

    /** A different Place never inherits staged credit. The original is read only on explicit confirmation. */
    private fun checkpointOriginal(engine: LocalTorrentEngine, record: LocalStoppedMergeReceipt, token: String,
                                   place: String, cancelled: () -> Boolean, current: () -> Boolean): Boolean {
        val sample = original(engine, record, token, place) ?: return false
        val row = engine.status(record.target.legacyLocator()) ?: return false
        fun verified(): Boolean {
            if (!current() || !sample.unchanged(original(engine, record, token, place))) return false
            val matched = sample.withOriginal(cancelled, {}) { bytes, digest ->
                digest == record.originalDigest && sample.plan.verifiedOriginalMap(bytes, sample.have, cancelled)
            }
            return matched &&
                sample.unchanged(original(engine, record, token, place)) && current()
        }
        return verified() && engine.checkpointStoppedSwarm(row, sample.have) && verified()
    }

    // Record a fresh independent checkpoint separately. Never reopen the interrupted
    // journal for writing, infer whether its original command succeeded, or retry it.
    private fun confirmation(lines: List<String>) = "CHECKPOINT ${digest(lines.joinToString("\n").toByteArray())}"

    private fun confirmed(root: File, id: String, lines: List<String>): Boolean {
        val directory = File(root, "stopped-merge-checkpoints")
        if (!directory.isDirectory || directory.canonicalFile != directory) return false
        return ExclusiveFsyncJournal.readCompleteLines(File(directory, "$id.log").toPath()) == listOf(confirmation(lines))
    }

    class Interrupted internal constructor(val owner: TorrentIdentity, val token: String, val place: String,
                                           val witness: String, val verifiedBytes: Long, val originalFolder: Boolean = false)

    fun checkpoint(root: File, engine: LocalTorrentEngine, reviewed: Interrupted, cancelled: () -> Boolean): Boolean =
        settle(root, engine, reviewed.owner, reviewed.token, reviewed.place, reviewed, cancelled)

    internal fun readyForNextMerge(root: File, engine: LocalTorrentEngine, owner: TorrentIdentity,
        token: String, place: String, cancelled: () -> Boolean): Boolean =
        settle(root, engine, owner, token, place, null, cancelled)

    private fun settle(root: File, engine: LocalTorrentEngine, owner: TorrentIdentity,
        token: String, place: String, reviewed: Interrupted?, cancelled: () -> Boolean): Boolean {
        val directory = records(root)
        if (directory.canonicalFile != directory || !directory.isDirectory) return false
        val prior = directory.listFiles()?.takeIf { it.size < 256 } ?: return false
        val unresolved = prior.mapNotNull { log ->
            if (cancelled() || !log.name.endsWith(".log") || !idPattern.matches(log.nameWithoutExtension)) return false
            val lines = ExclusiveFsyncJournal.readCompleteLines(log.toPath()) ?: return false
            val record = LocalStoppedMergeReceipt.parse(lines) ?: return false
            if (record.target == owner && record.stage == LocalStoppedMergeReceipt.Stage.SWITCH &&
                !confirmed(root, log.nameWithoutExtension, lines)) Triple(log, lines, record) else null
        }
        if (unresolved.isEmpty()) return reviewed == null
        val (log, lines, record) = unresolved.singleOrNull() ?: return false
        if (reviewed != null && (reviewed.witness != confirmation(lines) ||
                engine.status(owner.legacyLocator())?.doneBytes != reviewed.verifiedBytes)) return false
        val id = log.nameWithoutExtension
        val expected = destination(root, id)
        val priorFolder = place != expected.path
        if (priorFolder != (reviewed?.originalFolder == true)) return false
        val live = engine.swarmSearchPieces(owner, token, place) ?: return false
        fun current() = !cancelled() && token.isNotBlank() &&
            engine.swarmSearchPieces(owner, token, place) == live &&
            engine.status(owner.legacyLocator())?.let { it.nativeReviewToken == token && it.savePath == place } == true &&
            ExclusiveFsyncJournal.readCompleteLines(log.toPath()) == lines
        if (priorFolder) {
            if (!checkpointOriginal(engine, record, token, place, cancelled, ::current)) return false
        } else if (!current() || !confirmedOnDisk(expected, engine, record, token, checkpoint = true, cancelled = cancelled) ||
            !current() || !confirmedOnDisk(expected, engine, record, token, cancelled = cancelled) || !current()) return false
        val proofs = File(root, "stopped-merge-checkpoints")
        if (proofs.mkdir()) sync(root)
        if (proofs.canonicalFile != proofs || !proofs.isDirectory || !current()) return false
        ExclusiveFsyncJournal.create(proofs.toPath(), id).use { it.append(confirmation(lines)) }
        return current() && confirmed(root, id, lines)
    }

    /** Writes a new file a block at a time. */
    fun FileChannel.writeImage(image: io.github.gamesbyian.chunks.engine.PieceBytes, cancelled: () -> Boolean) {
        val block = ByteArray(io.github.gamesbyian.chunks.engine.PieceBytes.BLOCK)
        image.chunks(0, image.size, block) { _, length ->
            val data = ByteBuffer.wrap(block, 0, length)
            while (data.hasRemaining()) check(!cancelled() && write(data) > 0)
        }
    }

    /** Cold readback only. A receipt never grants access to another folder or authorizes a replay. */
    fun history(root: File, engine: LocalTorrentEngine, owner: TorrentIdentity, token: String,
                place: String? = null, cancelled: () -> Boolean = { false },
                offer: (Interrupted) -> Unit = {}): List<String> {
        val hash = owner.legacyLocator()
        val folder = records(root)
        if (Files.notExists(folder.toPath(), LinkOption.NOFOLLOW_LINKS)) return emptyList()
        require(folder.canonicalFile == folder)
        val logs = requireNotNull(folder.listFiles()).also { require(it.size <= 256) }
        val before = requireNotNull(engine.status(hash))
        require(token.isNotBlank() && before.nativeReviewToken == token && !before.identityUnresolved)
        require(place == null || before.savePath == place)
        require(engine.readVerifiedInfohashes(hash)?.identity == owner)
        var pending: Interrupted? = null
        var unresolved = 0
        var unreadable = 0
        val entries = logs.sortedWith(compareByDescending<File> {
            idPattern.matches(it.nameWithoutExtension) && before.savePath == destination(root, it.nameWithoutExtension).path
        }.thenBy { it.name }).mapNotNull { log ->
            if (!log.name.endsWith(".log") || !idPattern.matches(log.nameWithoutExtension)) return@mapNotNull null
            // A damaged receipt cannot identify an owner. Keep it separate from every job's history.
            val lines = try {
                ExclusiveFsyncJournal.readCompleteLines(log.toPath())
            } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (_: Exception) { null }
            val receipt = lines?.let(LocalStoppedMergeReceipt::parse)
            if (receipt == null) {
                unreadable++
                return@mapNotNull null
            }
            if (receipt.target != owner) return@mapNotNull null
            val remainder = if (receipt.remaining > 0) tr("local_stopped_reconstruction.bytes_were_missing_at_staging",
                " {remaining} bytes were missing at staging.",
                receipt.remaining) else ""
            val expected = destination(root, log.nameWithoutExtension)
            val stage = when (receipt.stage) {
                LocalStoppedMergeReceipt.Stage.VERIFIED -> tr("local_stopped_reconstruction.previously_verified_recovered_bytes_at_that_check",
                    "Previously verified {gained} recovered bytes. At that check, {receiptCount} of {receiptCount2} bytes " +
                    "verified.{remainder}",
                    receipt.gained, receipt.size - receipt.remaining, receipt.size, remainder)
                LocalStoppedMergeReceipt.Stage.REFUSED -> tr("local_stopped_reconstruction.folder_switch_refused_existing_originals_were_kept",
                    "Folder switch refused. Existing originals were kept.")
                LocalStoppedMergeReceipt.Stage.SWITCH -> if (confirmed(root, log.nameWithoutExtension, requireNotNull(lines)))
                    tr("local_stopped_reconstruction.interrupted_switch_a_later_stopped_checkpoint_was",
                        "Interrupted switch. A later stopped checkpoint was verified.{remainder}",
                        remainder)
                else {
                    unresolved++
                    if (before.savePath == expected.path && confirmedOnDisk(expected, engine, receipt, token, cancelled = cancelled)) {
                        pending = Interrupted(owner, token, expected.path, confirmation(lines), before.doneBytes)
                        tr("local_stopped_reconstruction.interrupted_switch_the_current_stopped_piece_map",
                            "Interrupted switch. The current stopped piece map independently verifies.{remainder} No action was " +
                            "repeated.",
                            remainder)
                    } else if (before.savePath != expected.path && original(engine, receipt, token, before.savePath) != null) {
                        pending = Interrupted(owner, token, before.savePath, confirmation(lines), before.doneBytes, true)
                        tr("local_stopped_reconstruction.interrupted_switch_the_original_folder_is_still",
                            "Interrupted switch. The original folder is still selected. No recovered bytes credited.")
                    } else tr("local_stopped_reconstruction.folder_switch_unconfirmed_recheck_the_current_destinatio",
                        "Folder switch unconfirmed. Recheck the current destination before starting.")
                }
                LocalStoppedMergeReceipt.Stage.STAGED_INTENT -> tr("local_stopped_reconstruction.interrupted_before_switching_an_incomplete_copy_may",
                    "Interrupted before switching. An incomplete copy may remain.")
            }
            val location = if (before.savePath == expected.path) tr("local_stopped_reconstruction.current_destination",
                "Current destination.") else tr("local_stopped_reconstruction.not_the_current_destination",
                "Not the current destination.")
            val donors = receipt.sources.joinToString("\n") { source ->
                val topics = listOfNotNull(source.v1?.let { "v1 $it" }, source.v2?.let { "v2 $it" })
                tr("local_stopped_reconstruction.reviewed_source", "Reviewed source · {topics}", topics.joinToString(" · "))
            }
            "$stage $location ${expected.path}\n$donors"
        }
        require(engine.registrationCurrent(before))
        if (unreadable == 0 && unresolved == 1 && logs.size < 256 && engine.registrationStillStopped(before))
            pending?.let(offer)
        if (unreadable == 0) return entries
        return entries + tr("local_stopped_reconstruction.local_merge_history_is_incomplete_unreadable_records",
            "Local merge history is incomplete. Unreadable records across all transfers: {unreadable}. No retry occurred.",
            unreadable)
    }

    /** Called under LocalDetailsRuns. After native dispatch, settle by observation even if the screen closes. */
    fun run(engine: LocalTorrentEngine, review: LocalStoppedSwarmReview.Review, root: File, id: String,
            cancelled: () -> Boolean, switching: () -> Unit = {}, progress: (Long) -> Unit): Result {
        val source = review.a.job
        val target = review.b.job
        if (target.member != null) return blocked(REFUSED)
        val hash = target.key.identity.legacyLocator()
        val receipt = target.key.identity.receiptKey()
        val folder = destination(root, id)
        val name = review.b.file.path
        val file = File(folder, name)
        var attempted = false
        var created = false
        return try {
            if (!review.recoverable || cancelled() || root.canonicalFile != root || file.parentFile != folder ||
                !Files.notExists(folder.toPath(), LinkOption.NOFOLLOW_LINKS) ||
                root.usableSpace < target.size + LocalPayloadCopy.SPACE_MARGIN_BYTES) return blocked(REFUSED)
            // Nothing escapes the pinned originals: every outcome below is reported by this block or its catch.
            LocalStoppedSwarmReview.prepare(engine, review, cancelled, progress) { image ->
            val imageDigest = image.sha256(cancelled)
            val left = engine.status(source.key.identity.legacyLocator())?.takeIf(source::matches)
                ?: return@prepare blocked(REFUSED)
            val right = engine.status(hash)?.takeIf { LocalStoppedSwarmReview.job(it) == target }
                ?: return@prepare blocked(REFUSED)
            val directory = records(root)
            if (directory.mkdir()) sync(root)
            if (directory.canonicalFile != directory || !directory.isDirectory || cancelled()) return@prepare blocked(REFUSED)
            if (!readyForNextMerge(root, engine, target.key.identity, target.token, target.place, cancelled))
                return@prepare blocked(tr("local_stopped_reconstruction.review_earlier_stopped_merge_receipts_first_nothing",
                    "Review earlier stopped merge receipts first. Nothing was copied."))
            ExclusiveFsyncJournal.create(directory.toPath(), id).use { journal ->
                val pins = "$imageDigest:${originalScope(review.b)}:${review.targetDigest}"
                // Receipts track registrations. File pins belong only to this approval.
                val owners = review.donors.map { it.sample.job.key.identity }.distinct()
                val sources = owners.joinToString("/") { it.encode() }
                val details = "$sources $receipt ${review.evidence.compatible} ${image.size} $pins"
                val bitmap = io.github.gamesbyian.chunks.engine.StoppedPieceComparison.encodeMap(review.expected)
                journal.append(when {
                    owners.size > 1 && !review.completeTarget -> "G2 $details $bitmap ${review.remaining}"
                    owners.size > 1 -> "G1 $details"
                    review.completeTarget -> "V1 $details"
                    else -> "R2 $details $bitmap ${review.remaining}"
                })
                if (cancelled()) return@use blocked(REFUSED)
                Files.createDirectory(folder.toPath())
                created = true
                sync(root)
                FileChannel.open(file.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE,
                    LinkOption.NOFOLLOW_LINKS).use { out ->
                    out.writeImage(image, cancelled)
                    out.force(true)
                }
                sync(folder)
                val staged = requireNotNull(LocalExclusiveRename.observe(file.toPath()))
                check(staged.links == 1)
                val pin = LocalPinnedReadIdentity.from(Os.lstat(file.absolutePath))
                fun identical(stop: () -> Boolean): Boolean {
                    val stat = Os.lstat(file.absolutePath)
                    if (stat.st_nlink != 1L || !pin.matches(stat) || LocalExclusiveRename.observe(file.toPath()) != staged) return false
                    return LocalPinnedPayloadRead.withPinnedBytes(folder, file, LocalPinnedReadIdentity.from(stat), stop, {}) { observed, digest ->
                        digest == imageDigest && review.b.plan.verifiedMap(observed, review.expected, stop)
                    }
                }
                check(identical(cancelled) && LocalStoppedSwarmReview.unchanged(engine, review) && !cancelled())
                switching()
                if (cancelled()) return@use blocked(tr("local_stopped_reconstruction.stopped_before_switching_independent_copy_kept_at",
                    "Stopped before switching. Independent copy kept at {path}.",
                    folder.path))
                journal.append("SWITCH")
                attempted = true
                // The switch marker must reach disk before native dispatch. Revalidate after
                // that gap under the engine command lock, before reserving the new backing.
                val result = engine.switchToReconstruction(left, right, folder, name, staged) {
                    !cancelled() && LocalStoppedSwarmReview.unchanged(engine, review) &&
                        pin.matches(Os.lstat(file.absolutePath)) && !cancelled()
                }
                if (result is LocalMovedFolderRebind.Refused) {
                    journal.append("REFUSED")
                    return@use blocked(tr("local_stopped_reconstruction.the_folder_switch_was_refused_independent_copy",
                        "The folder switch was refused. Independent copy kept at {path}.",
                        folder.path))
                }
                check(result is LocalMovedFolderRebind.Rebound && result.persisted && result.untouched)
                val moved = requireNotNull(engine.status(hash))
                check(moved.nativeReviewToken == target.token && moved.savePath == folder.path && moved.stopped)
                // A full check of a large copy takes proportionally longer.
                val checked = engine.recheckRegistration(moved, engine.checkTime(image.size))
                check(checked.outcome == LocalCommandOutcome.VERIFIED)
                val row = requireNotNull(checked.status)
                val expectedState = if (review.completeTarget) row.progressPpm == 1_000_000 &&
                    row.state in setOf(LocalTransferState.SEEDING, LocalTransferState.FINISHED)
                else row.progressPpm < 1_000_000 && row.state == LocalTransferState.DOWNLOADING
                check(expectedState && row.stopped && row.doneBytes == target.size - review.remaining &&
                    row.nativeReviewToken == target.token && row.savePath == folder.path &&
                    row.payloadDownloadedBytes == right.payloadDownloadedBytes && row.payloadUploadedBytes == right.payloadUploadedBytes)
                check(engine.checkpointStoppedReconstruction(row, review.expected) && identical { false } &&
                    review.originalsIntact() && engine.registrationStillStopped(moved) &&
                    review.donors.all { donor ->
                        val job = donor.sample.job
                        job.matches(requireNotNull(engine.status(job.key.identity.legacyLocator())))
                    })
                journal.append("VERIFIED")
                val coverage = if (review.completeTarget) tr("local_stopped_reconstruction.every_piece_verified", "Every piece verified.") else tr("local_stopped_reconstruction.bytes_still_missing_refresh_transfers_and_compare",
                    "{remaining} bytes still missing. Refresh Transfers and compare another stopped source to recover more pieces.",
                    review.remaining)
                Result(review.evidence.compatible.toLong(),
                    tr("local_stopped_reconstruction.recovered_bytes_destination_stopped_in_existing_original",
                        "Recovered {compatible} bytes. {coverage} Destination stopped in {path}. Existing originals were kept.",
                        review.evidence.compatible, coverage, folder.path))
            }
            } ?: blocked(REFUSED)
        } catch (_: Exception) {
            blocked(when {
                attempted -> tr("local_stopped_reconstruction.check", "{uncertain} Check {path}.", UNCERTAIN, folder.path)
                created -> tr("local_stopped_reconstruction.stopped_before_switching_a_partial_copy_may",
                    "Stopped before switching. A partial copy may remain in {path}. Existing originals were kept.",
                    folder.path)
                else -> REFUSED
            })
        }
    }
}
