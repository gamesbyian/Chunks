package io.github.gamesbyian.chunks

import android.content.Context
import io.github.gamesbyian.chunks.engine.LocalExclusiveRename
import io.github.gamesbyian.chunks.engine.LocalFileBatchOutcome
import io.github.gamesbyian.chunks.engine.LocalOriginalRemoval
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.model.RarVolumeCandidates
import io.github.gamesbyian.chunks.storage.OwnedMediaStorePublicationJournal
import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest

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
    data class Volume(val index: Int, val path: String, val sha256: String, val identity: LocalExclusiveRename.Identity)

    sealed interface Check {
        data class Eligible(
            val review: LocalArchiveInventory.Review,
            val candidate: RarVolumeCandidates.Candidate,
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

    fun check(
        context: Context, engine: LocalTorrentEngine, review: LocalArchiveInventory.Review,
        candidate: RarVolumeCandidates.Candidate, cancelled: () -> Boolean = { Thread.currentThread().isInterrupted }
    ): Check {
        val now = LocalArchiveInventory.review(engine, review.infoHash)
            ?: return Check.NotEligible("The transfer's files cannot be confirmed")
        if (now.nativeToken != review.nativeToken || now.savePath != review.savePath || candidate !in now.candidates)
            return Check.NotEligible("The transfer changed since review")
        if (!LocalArchiveInventory.canInspectHeaders(candidate) || candidate.form == RarVolumeCandidates.Form.MIXED ||
            candidate.volumes.size !in 2..LocalArchiveOutputManifest.MAX_RAR_VOLUMES)
            return Check.NotEligible("Only a complete, unambiguous RAR volume set can be checked")
        val stopped = engine.readStoppedFilePriorities(review.infoHash)
            ?: return Check.NotEligible("Stop the transfer to check its archive")
        if (stopped.registration != review.nativeToken || stopped.place != canonicalPlace(review.savePath))
            return Check.NotEligible("The transfer changed since review")
        val root = File(review.savePath)
        val volumes = candidate.volumes.map { volume ->
            if (cancelled()) return Check.NotEligible("Check stopped")
            val file = volume.file
            val path = root.toPath().resolve(file.path)
            val before = LocalExclusiveRename.observe(path)
                ?: return Check.NotEligible("\"${file.path}\" cannot be found as a regular file")
            if (before.links != 1)
                return Check.NotEligible("\"${file.path}\" is linked elsewhere, so deleting it would not free its data")
            if (before.identity.backing.size != file.sizeBytes)
                return Check.NotEligible("\"${file.path}\" is not the transfer's complete file")
            val digest = MessageDigest.getInstance("SHA-256")
            try {
                FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { channel ->
                    val buffer = ByteBuffer.allocate(BUFFER_BYTES)
                    var read = 0L
                    while (true) {
                        if (cancelled()) return Check.NotEligible("Check stopped")
                        buffer.clear()
                        val count = channel.read(buffer)
                        if (count < 0) break
                        digest.update(buffer.array(), 0, count)
                        read += count
                    }
                    if (read != file.sizeBytes) return Check.NotEligible("\"${file.path}\" changed while it was checked")
                }
            } catch (_: Exception) {
                return Check.NotEligible("\"${file.path}\" could not be read")
            }
            if (LocalExclusiveRename.observe(path) != before)
                return Check.NotEligible("\"${file.path}\" changed while it was checked")
            Volume(file.index, file.path, digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }, before.identity)
        }
        val key = LocalRarDownloadsExtraction.operationId(context, review, candidate, volumes.map { it.sha256 })
        val verified = OwnedMediaStorePublicationJournal.Verdict.VERIFIED_PUBLISHED
        val (outputName, outputBytes) = if (OwnedMediaStorePublicationJournal.assess(context, key).verdict == verified) {
            val evidence = OwnedMediaStorePublicationJournal.readEvidence(context, key)
                ?: return Check.NotEligible("The extraction receipt could not be read")
            evidence.requestedName to evidence.expectedSize
        } else {
            // Extract all: every member of the verified manifest, each under its own receipt.
            val members = LocalRarGroupOutputs.read(context, key)
                ?: return Check.NotEligible("No verified extraction of exactly these volumes was found in Downloads/Chunks Exports")
            var total = 0L
            for (member in members) {
                if (cancelled()) return Check.NotEligible("Check stopped")
                if (OwnedMediaStorePublicationJournal.assess(context, member).verdict != verified)
                    return Check.NotEligible("A file extracted from this archive is no longer verified in Downloads/Chunks Exports")
                total += OwnedMediaStorePublicationJournal.readEvidence(context, member)?.expectedSize
                    ?: return Check.NotEligible("An extraction receipt could not be read")
            }
            "${members.size} extracted files" to total
        }
        val after = LocalArchiveInventory.review(engine, review.infoHash)
        if (after == null || after.nativeToken != review.nativeToken || after.savePath != review.savePath ||
            candidate !in after.candidates)
            return Check.NotEligible("The transfer changed since review")
        return Check.Eligible(review, candidate, volumes, key, outputName, outputBytes)
    }

    /**
     * The stopped priority review names its Place canonically, while a job's save path keeps the
     * form it was added with (on Android, app storage under the /data/user/0 link). Compare them
     * in the same form; an unresolvable path never matches.
     */
    private fun canonicalPlace(savePath: String): String? =
        try { File(savePath).canonicalPath } catch (_: java.io.IOException) { null }

    /** The explicitly confirmed deletion: repeats [check], skips the volumes, then deletes them exactly. */
    fun remove(
        context: Context, engine: LocalTorrentEngine, reviewed: Check.Eligible,
        cancelled: () -> Boolean = { Thread.currentThread().isInterrupted }
    ): Removal {
        val fresh = check(context, engine, reviewed.review, reviewed.candidate, cancelled)
        if (fresh !is Check.Eligible) return Removal.Refused((fresh as Check.NotEligible).reason + "; nothing was deleted")
        if (fresh != reviewed) return Removal.Refused("The archive changed since it was checked; nothing was deleted")
        val priorities = engine.readStoppedFilePriorities(reviewed.review.infoHash)
            ?: return Removal.Refused("Stop the transfer to delete its archive; nothing was deleted")
        if (priorities.registration != reviewed.review.nativeToken ||
            priorities.place != canonicalPlace(reviewed.review.savePath))
            return Removal.Refused("The transfer changed since review; nothing was deleted")
        val skipped = reviewed.volumes.map { it.index }.toSet()
        val desired = priorities.files.associate { it.index to if (it.index in skipped) 0 else it.priority }
        when (engine.applyStoppedFilePriorities(priorities, desired)) {
            LocalFileBatchOutcome.VERIFIED, LocalFileBatchOutcome.UNCHANGED -> Unit
            LocalFileBatchOutcome.UNCERTAIN ->
                return Removal.Refused("Skipping the archive could not be confirmed; nothing was deleted")
            else -> return Removal.Refused("The transfer changed before its archive could be skipped; nothing was deleted")
        }
        // Skipping can create libtorrent's part file for shared pieces, after which the priority
        // review is no longer offered; the engine re-checks the same registration itself.
        return when (val done = engine.removeSkippedStoppedFiles(reviewed.review.infoHash, priorities.registration,
            priorities.place, reviewed.volumes.associate { it.index to it.identity })) {
            is LocalOriginalRemoval.Removed -> Removal.Removed(done.files, done.bytes)
            is LocalOriginalRemoval.Partial -> Removal.Partial(done.removed, done.total, done.reason)
            is LocalOriginalRemoval.Refused -> Removal.Refused(done.reason)
        }
    }
}
