package io.github.gamesbyian.chunks

import android.content.Context
import io.github.gamesbyian.chunks.engine.LocalExclusiveRename
import io.github.gamesbyian.chunks.engine.LocalFileBatchOutcome
import io.github.gamesbyian.chunks.engine.LocalOriginalRemoval
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.model.RarVolumeCandidates
import io.github.gamesbyian.chunks.model.SevenZipVolumeReview
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.storage.OwnedMediaStorePublicationJournal
import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import io.github.gamesbyian.chunks.l10n.tr

/**
 * "Delete archive after extraction" (STORAGE-AND-EXTRACTION, O054), Local Device only.
 *
 * Eligibility is never inferred from names. Each volume of the reviewed group is hashed in
 * full while the stopped transfer's file stays the same single-link file, and the RAR
 * publication key is derived from those hashes exactly as the extraction derived it. Only a
 * publication journal that the platform still reads back as VERIFIED_PUBLISHED (same row,
 * owner, name, folder, size and SHA-256) makes the group eligible.
 *
 * Deletion is a separate, explicitly confirmed action. It repeats the whole check, skips the
 * volumes in the stopped transfer (so Start never downloads them again) and then lets the
 * engine delete only those exact, now-skipped files. The transfer stays stopped and its other
 * files are untouched; pieces shared with neighbouring files may be downloaded again.
 */
internal object LocalArchiveSourceCleanup {
    data class Volume(val index: Int, val path: String, val sha256: String, val identity: LocalExclusiveRename.Identity,
        val parent: LocalExclusiveRename.Folder? = null)

    /** What was extracted: a RAR volume or volume group, one complete ZIP, a split ZIP, or a 7z volume group. */
    sealed interface Origin {
        val full: TorrentIdentity?
        val infoHash: String
        val nativeToken: String
        val savePath: String
        data class Rar(val review: LocalArchiveInventory.Review, val candidate: RarVolumeCandidates.Candidate) : Origin {
            override val full get() = review.full
            override val infoHash get() = review.infoHash
            override val nativeToken get() = review.nativeToken
            override val savePath get() = review.savePath
        }
        data class Zip(val review: LocalZipTransferExtraction.Review, val file: LocalTransferFile) : Origin {
            override val full get() = review.full
            override val infoHash get() = review.hash
            override val nativeToken get() = review.token
            override val savePath get() = review.place
        }
        data class SevenZip(val review: LocalSevenZipInventory.Review, val group: SevenZipVolumeReview.Group) : Origin {
            override val full get() = review.full
            override val infoHash get() = review.hash
            override val nativeToken get() = review.token
            override val savePath get() = review.place
        }
        data class SplitZip(val root: LocalArchiveRoot.SplitZip) : Origin {
            override val full get() = root.full
            override val infoHash get() = root.hash
            override val nativeToken get() = root.token
            override val savePath get() = root.place
        }
        /** A confirmed deletion that did not finish: the archive is skipped, but some of it is still here. */
        data class Interrupted(
            val record: LocalArchiveCleanupIntents.Record, override val full: TorrentIdentity?, override val infoHash: String,
            override val nativeToken: String, override val savePath: String
        ) : Origin
    }

    sealed interface Check {
        data class Eligible(
            val origin: Origin,
            val volumes: List<Volume>,
            val operationId: String,
            val outputName: String,
            val outputBytes: Long
        ) : Check {
            val bytes: Long get() = volumes.sumOf { it.identity.backing.size }
        }
        data class NotEligible(val reason: String) : Check
    }

    sealed interface Removal {
        data class Removed(val files: Int, val bytes: Long) : Removal
        data class Partial(val removed: Int, val total: Int, val reason: String) : Removal
        data class Refused(val reason: String) : Removal
    }

    private const val BUFFER_BYTES = 1 shl 20

    private class Stop(val reason: String) : Exception()
    private fun fail(reason: String): Nothing = throw Stop(reason)

    fun check(
        context: Context, engine: LocalTorrentEngine, review: LocalArchiveInventory.Review,
        candidate: RarVolumeCandidates.Candidate, cancelled: () -> Boolean = { Thread.currentThread().isInterrupted }
    ): Check = try {
        fun current() {
            val now = LocalArchiveInventory.review(engine, review.infoHash) ?: fail(tr("common.the_transfers_files_cannot_be_confirmed",
                "The transfer's files cannot be confirmed"))
            if (now.nativeToken != review.nativeToken || now.savePath != review.savePath ||
                now.full != review.full || candidate !in now.candidates)
                fail(tr("common.the_transfer_changed_since_review", "The transfer changed since review"))
        }
        current()
        if (!LocalArchiveInventory.canInspectHeaders(candidate) || candidate.form == RarVolumeCandidates.Form.MIXED ||
            candidate.volumes.size !in 1..LocalArchiveOutputManifest.MAX_RAR_VOLUMES)
            fail(tr("local_archive_source_cleanup.only_a_complete_unambiguous_rar_volume_set",
                "Only a complete, unambiguous RAR volume set can be checked"))
        owned(candidate.volumes.map { it.file }, review.full, review.nativeToken, review.savePath)
        stopped(engine, review.infoHash, review.nativeToken, review.savePath, review.full)
        val volumes = candidate.volumes.map { hashVolume(File(review.savePath), it.file, cancelled) }
        val key = LocalRarDownloadsExtraction.operationId(context, review, candidate, volumes.map { it.sha256 })
        val (outputName, outputBytes) = outputs(context, key, cancelled)
        current()
        if (cancelled()) fail(tr("local_archive_source_cleanup.check_stopped", "Check stopped"))
        Check.Eligible(Origin.Rar(review, candidate), volumes, key, outputName, outputBytes)
    } catch (stop: Stop) { Check.NotEligible(stop.reason) }

    /** One complete ZIP, after Extract all saved and verified every one of its files. */
    fun checkZip(
        context: Context, engine: LocalTorrentEngine, review: LocalZipTransferExtraction.Review, file: LocalTransferFile,
        cancelled: () -> Boolean = { Thread.currentThread().isInterrupted }
    ): Check = try {
        fun current() {
            val now = LocalZipTransferExtraction.review(engine, review.hash) ?: fail(tr("common.the_transfers_files_cannot_be_confirmed",
                "The transfer's files cannot be confirmed"))
            if (now.token != review.token || now.place != review.place || now.full != review.full || file !in now.zips)
                fail(tr("common.the_transfer_changed_since_review", "The transfer changed since review"))
        }
        current()
        if (!LocalZipTransferExtraction.complete(file)) fail(tr("local_archive_source_cleanup.only_a_complete_zip_can_be_checked",
            "Only a complete ZIP can be checked"))
        owned(listOf(file), review.full, review.token, review.place)
        stopped(engine, review.hash, review.token, review.place, review.full)
        val volume = hashVolume(File(review.place), file, cancelled)
        val key = LocalZipTransferExtraction.groupId(context, review, file, volume.sha256)
        val (outputName, outputBytes) = groupOutputs(context, key, cancelled)
        current()
        if (cancelled()) fail(tr("local_archive_source_cleanup.check_stopped", "Check stopped"))
        Check.Eligible(Origin.Zip(review, file), listOf(volume), key, outputName, outputBytes)
    } catch (stop: Stop) { Check.NotEligible(stop.reason) }

    /** Every volume of a split ZIP, after every file it holds was saved and verified. */
    fun checkSplitZip(
        context: Context, engine: LocalTorrentEngine, root: LocalArchiveRoot.SplitZip,
        cancelled: () -> Boolean = { Thread.currentThread().isInterrupted }
    ): Check = try {
        fun current() { if (!root.current(engine)) fail(tr("common.the_transfer_changed_since_review", "The transfer changed since review")) }
        current()
        if (!root.ready()) fail(tr("local_archive_source_cleanup.only_a_complete_split_zip_can_be",
            "Only a complete split ZIP can be checked"))
        owned(root.files, root.full, root.token, root.place)
        stopped(engine, root.hash, root.token, root.place, root.full)
        val volumes = root.files.map { hashVolume(File(root.place), it, cancelled) }
        val key = root.groupId(context, volumes.map { it.sha256 })
        val (outputName, outputBytes) = groupOutputs(context, key, cancelled)
        current()
        if (cancelled()) fail(tr("local_archive_source_cleanup.check_stopped", "Check stopped"))
        Check.Eligible(Origin.SplitZip(root), volumes, key, outputName, outputBytes)
    } catch (stop: Stop) { Check.NotEligible(stop.reason) }

    /** A complete 7z group, after every file it holds was saved and verified (one record per exact volume set). */
    fun checkSevenZip(
        context: Context, engine: LocalTorrentEngine, review: LocalSevenZipInventory.Review, group: SevenZipVolumeReview.Group,
        cancelled: () -> Boolean = { Thread.currentThread().isInterrupted }
    ): Check = try {
        fun current() {
            if (!LocalSevenZipInventory.matches(engine, review, group)) fail(tr("common.the_transfer_changed_since_review",
                "The transfer changed since review"))
        }
        current()
        if (!group.canExtract || group.files.size > SevenZipVolumeReview.MAX_LARGE_VOLUMES)
            fail(tr("local_archive_source_cleanup.only_a_complete_7z_volume_set_can", "Only a complete 7z volume set can be checked"))
        owned(group.files, review.full, review.token, review.place)
        stopped(engine, review.hash, review.token, review.place, review.full)
        val volumes = group.files.map { hashVolume(File(review.place), it, cancelled) }
        val key = LocalSevenZipDownloadsPublication.groupId(context, review, group, volumes.map { it.sha256 })
        val (outputName, outputBytes) = groupOutputs(context, key, cancelled)
        current()
        if (cancelled()) fail(tr("local_archive_source_cleanup.check_stopped", "Check stopped"))
        Check.Eligible(Origin.SevenZip(review, group), volumes, key, outputName, outputBytes)
    } catch (stop: Stop) { Check.NotEligible(stop.reason) }

    /** What an interrupted deletion left behind: volumes already gone are fine, any other must be unchanged. */
    fun checkInterrupted(
        context: Context, engine: LocalTorrentEngine, origin: Origin.Interrupted,
        cancelled: () -> Boolean = { Thread.currentThread().isInterrupted }
    ): Check = checkInterrupted(LocalArchiveCleanupIntents.root(context), engine, origin, cancelled) { outputs(context, it, cancelled) }

    internal fun checkInterrupted(
        intents: Path, engine: LocalTorrentEngine, origin: Origin.Interrupted, cancelled: () -> Boolean,
        outputs: (String) -> Pair<String, Long>
    ): Check = try {
        fun current() = LocalArchiveCleanupIntents.recover(intents, engine, origin)
            ?: fail(tr("local_archive_source_cleanup.the_transfer_or_its_skipped_archive_changed",
                "The transfer or its skipped archive changed since review"))
        if (cancelled()) fail(tr("local_archive_source_cleanup.check_stopped", "Check stopped"))
        val before = current()
        if (!before.stopped) fail(tr("local_archive_source_cleanup.stop_the_transfer_to_check_its_archive",
            "Stop the transfer to check its archive"))
        val root = File(origin.savePath)
        val recorded = origin.record.volumes.associateBy { it.index }
        owned(before.remaining, origin.full, origin.nativeToken, origin.savePath)
        val volumes = before.remaining.map { file ->
            hashVolume(root, file, cancelled).also {
                if (it.sha256 != recorded.getValue(file.index).sha256)
                    fail(tr("local_archive_source_cleanup.is_not_the_file_that_was_extracted",
                        "\"{path}\" is not the file that was extracted",
                        file.path))
            }
        }
        val (outputName, outputBytes) = outputs(origin.record.operationId)
        if (cancelled()) fail(tr("local_archive_source_cleanup.check_stopped", "Check stopped"))
        val after = current()
        if (!after.stopped || before.remaining.map { it.index } != after.remaining.map { it.index })
            fail(tr("local_archive_source_cleanup.the_transfer_or_its_skipped_archive_changed",
                "The transfer or its skipped archive changed since review"))
        if (cancelled()) fail(tr("local_archive_source_cleanup.check_stopped", "Check stopped"))
        Check.Eligible(origin, volumes, origin.record.operationId, outputName, outputBytes)
    } catch (stop: Stop) { Check.NotEligible(stop.reason) }

    /** A v2 or hybrid job's files must belong to exactly this registration. */
    private fun owned(files: List<LocalTransferFile>, full: TorrentIdentity?, token: String, place: String) {
        if (full != null && files.any {
                val owner = it.registration
                owner == null || owner.identity != full || owner.token != token || owner.place != place
            }) fail(tr("local_archive_source_cleanup.this_archive_needs_its_original_registration",
                "This archive needs its original registration"))
    }

    private fun stopped(engine: LocalTorrentEngine, infoHash: String, token: String, savePath: String,
                        full: TorrentIdentity?) {
        val stopped = engine.readStoppedFilePriorities(infoHash, full) ?: fail(tr("local_archive_source_cleanup.stop_the_transfer_to_check_its_archive",
            "Stop the transfer to check its archive"))
        if (stopped.registration != token || stopped.place != canonicalPlace(savePath)) fail(tr("common.the_transfer_changed_since_review",
            "The transfer changed since review"))
    }

    /** The whole file, read while it stays the same single-link regular file of the transfer. */
    private fun hashVolume(root: File, file: LocalTransferFile, cancelled: () -> Boolean): Volume {
        if (cancelled()) fail(tr("local_archive_source_cleanup.check_stopped", "Check stopped"))
        val relative = file.path.substringBeforeLast('/', "")
        val parent = LocalExclusiveRename.exactFolder(root.toPath(), relative)?.let(LocalExclusiveRename::folder)
            ?: fail(tr("local_archive_source_cleanup.archive_folder_cannot_be_confirmed", "Archive folder cannot be confirmed"))
        val path = root.toPath().resolve(file.path)
        val before = LocalExclusiveRename.observe(path) ?: fail(tr("local_archive_source_cleanup.cannot_be_found_as_a_regular_file",
            "\"{path}\" cannot be found as a regular file",
            file.path))
        if (before.links != 1) fail(tr("local_archive_source_cleanup.is_linked_elsewhere_so_deleting_it_would",
            "\"{path}\" is linked elsewhere, so deleting it would not free its data",
            file.path))
        if (before.identity.backing.size != file.sizeBytes) fail(tr("local_archive_source_cleanup.is_not_the_transfers_complete_file",
            "\"{path}\" is not the transfer's complete file",
            file.path))
        val digest = MessageDigest.getInstance("SHA-256")
        val read = try {
            FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { channel ->
                val buffer = ByteBuffer.allocate(BUFFER_BYTES)
                var total = 0L
                while (true) {
                    if (cancelled()) fail(tr("local_archive_source_cleanup.check_stopped", "Check stopped"))
                    buffer.clear()
                    val count = channel.read(buffer)
                    if (count < 0) break
                    digest.update(buffer.array(), 0, count)
                    total += count
                }
                total
            }
        } catch (stop: Stop) { throw stop } catch (_: Exception) { fail(tr("local_archive_source_cleanup.could_not_be_read",
            "\"{path}\" could not be read",
            file.path)) }
        if (read != file.sizeBytes || LocalExclusiveRename.exactFolder(root.toPath(), relative, parent) == null ||
            LocalExclusiveRename.observe(path) != before) fail(tr("local_archive_source_cleanup.changed_while_it_was_checked",
                "\"{path}\" changed while it was checked",
                file.path))
        return Volume(file.index, file.path, digest.digest().toHexString(), before.identity, parent)
    }

    private fun verifiedOutput(context: Context, key: String, cancelled: () -> Boolean):
        OwnedMediaStorePublicationJournal.Evidence? {
        val result = OwnedMediaStorePublicationJournal.assess(context, key, cancelled)
        if (cancelled()) fail(tr("local_archive_source_cleanup.check_stopped", "Check stopped"))
        return result.publishedEvidence
    }

    /** One extracted file, or every file of an Extract all, still verified in Downloads. */
    private fun outputs(context: Context, key: String, cancelled: () -> Boolean): Pair<String, Long> =
        verifiedOutput(context, key, cancelled)?.let { it.requestedName to it.expectedSize }
            ?: groupOutputs(context, key, cancelled)

    /** Extract all: every member of the verified manifest, each under its own receipt. */
    private fun groupOutputs(context: Context, key: String, cancelled: () -> Boolean): Pair<String, Long> {
        val members = ArchiveGroupPublicationReceipts.read(context, key)
            ?: fail(tr("local_archive_source_cleanup.no_verified_extraction_of_exactly_these_bytes",
                "No verified extraction of exactly these bytes was found in Downloads/Chunks Exports"))
        var total = 0L
        for (member in members) {
            if (cancelled()) fail(tr("local_archive_source_cleanup.check_stopped", "Check stopped"))
            total += verifiedOutput(context, member, cancelled)?.expectedSize
                ?: fail(tr("local_archive_source_cleanup.a_file_extracted_from_this_archive_is",
                    "A file extracted from this archive is no longer verified in Downloads/Chunks Exports"))
        }
        return (if (members.size == 1) tr("local_archive_source_cleanup.1_extracted_file", "1 extracted file") else tr("local_archive_source_cleanup.extracted_files",
            "{membersCount} extracted files",
            members.size)) to total
    }

    /**
     * The stopped priority review names its Place canonically, while a job's save path keeps the
     * form it was added with (on Android, app storage under the /data/user/0 link). Compare them
     * in the same form; an unresolvable path never matches.
     */
    private fun canonicalPlace(savePath: String): String? = LocalArchiveCleanupIntents.canonical(savePath)

    /** The explicitly confirmed deletion: repeats [check], skips the volumes, then deletes them exactly. */
    fun remove(
        context: Context, engine: LocalTorrentEngine, reviewed: Check.Eligible,
        cancelled: () -> Boolean = { Thread.currentThread().isInterrupted }
    ): Removal {
        val origin = reviewed.origin
        val fresh = when (origin) {
            is Origin.Rar -> check(context, engine, origin.review, origin.candidate, cancelled)
            is Origin.Zip -> checkZip(context, engine, origin.review, origin.file, cancelled)
            is Origin.SplitZip -> checkSplitZip(context, engine, origin.root, cancelled)
            is Origin.SevenZip -> checkSevenZip(context, engine, origin.review, origin.group, cancelled)
            is Origin.Interrupted -> checkInterrupted(context, engine, origin, cancelled)
        }
        if (fresh !is Check.Eligible) return Removal.Refused(tr("local_archive_source_cleanup.nothing_was_deleted",
            "{reason}; nothing was deleted",
            (fresh as Check.NotEligible).reason))
        if (fresh != reviewed) return Removal.Refused(tr("local_archive_source_cleanup.the_archive_changed_since_it_was_checked",
            "The archive changed since it was checked; nothing was deleted"))
        val intents = LocalArchiveCleanupIntents.root(context)
        if (origin is Origin.Interrupted) return deleteSkipped(engine, reviewed, intents, origin.record.id)
        val full = origin.full
        val priorities = engine.readStoppedFilePriorities(origin.infoHash, full)
            ?: return Removal.Refused(tr("local_archive_source_cleanup.stop_the_transfer_to_delete_its_archive",
                "Stop the transfer to delete its archive; nothing was deleted"))
        if (priorities.registration != origin.nativeToken || priorities.place != canonicalPlace(origin.savePath))
            return Removal.Refused(tr("common.the_transfer_changed_since_review_nothing_was",
                "The transfer changed since review; nothing was deleted"))
        val skipped = reviewed.volumes.map { it.index }.toSet()
        val desired = priorities.files.associate { it.index to if (it.index in skipped) 0 else it.priority }
        // Last cancellation boundary. Once we dispatch the skip, settle the
        // exact reviewed operation rather than abandoning a partial native edit.
        if (cancelled()) return Removal.Refused(tr("local_archive_source_cleanup.check_stopped_before_skipping_nothing_was_deleted",
            "Check stopped before skipping. Nothing was deleted"))
        val record = LocalArchiveCleanupIntents.Record(LocalArchiveCleanupIntents.newId(),
            full ?: TorrentIdentity(origin.infoHash, null), priorities.place, reviewed.operationId,
            reviewed.volumes.map { LocalArchiveCleanupIntents.Volume(it.index, it.path, it.identity.backing.size, it.sha256) })
        if (!LocalArchiveCleanupIntents.write(intents, record)) {
            LocalArchiveCleanupIntents.settle(intents, record.id)
            return Removal.Refused(tr("local_archive_source_cleanup.the_deletion_could_not_be_recorded_first",
                "The deletion could not be recorded first; nothing was deleted"))
        }
        when (engine.applyStoppedFilePriorities(priorities, desired)) {
            LocalFileBatchOutcome.VERIFIED, LocalFileBatchOutcome.UNCHANGED -> Unit
            LocalFileBatchOutcome.UNCERTAIN ->
                return Removal.Refused(tr("local_archive_source_cleanup.skipping_the_archive_could_not_be_confirmed",
                    "Skipping the archive could not be confirmed; nothing was deleted"))
            else -> {
                LocalArchiveCleanupIntents.settle(intents, record.id)
                return Removal.Refused(tr("local_archive_source_cleanup.the_transfer_changed_before_its_archive_could",
                    "The transfer changed before its archive could be skipped; nothing was deleted"))
            }
        }
        return deleteSkipped(engine, reviewed, intents, record.id)
    }

    /**
     * Skipping can create libtorrent's part file for shared pieces, after which the priority
     * review is no longer offered; the engine re-checks the same registration itself.
     */
    internal fun deleteSkipped(engine: LocalTorrentEngine, reviewed: Check.Eligible, intents: Path, intent: String): Removal {
        val origin = reviewed.origin
        val parents = reviewed.volumes.associate { it.index to (it.parent
            ?: return Removal.Refused(tr("local_archive_source_cleanup.the_archive_folder_could_not_be_confirmed",
                "The archive folder could not be confirmed"))) }
        val place = canonicalPlace(origin.savePath) ?: return Removal.Refused(tr("local_archive_source_cleanup.the_transfers_folder_could_not_be_confirmed",
            "The transfer's folder could not be confirmed"))
        return when (val done = engine.removeSkippedStoppedFiles(origin.infoHash, origin.nativeToken, place,
            reviewed.volumes.associate { it.index to it.identity }, origin.full, parents)) {
            is LocalOriginalRemoval.Removed -> {
                LocalArchiveCleanupIntents.settle(intents, intent)
                Removal.Removed(done.files, done.bytes)
            }
            is LocalOriginalRemoval.Partial -> Removal.Partial(done.removed, done.total, done.reason)
            is LocalOriginalRemoval.Refused -> Removal.Refused(done.reason)
        }
    }
}
