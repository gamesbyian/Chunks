package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalVerifiedFileInventory
import io.github.gamesbyian.chunks.engine.LocalArchivePiecePlan
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.media.MediaFileHint
import io.github.gamesbyian.chunks.media.inspection.MediaByteSource
import io.github.gamesbyian.chunks.model.RarVolumeCandidates
import io.github.gamesbyian.chunks.model.RarVolumeHeaderReader
import io.github.gamesbyian.chunks.model.RarVolumeStructure
import java.io.File
import java.io.IOException
import io.github.gamesbyian.chunks.l10n.tr

/** Bounded exact native registration and verified-piece observation.
 * Filename candidates do not establish archive identity, durable disk bytes,
 * final volume, or safe extraction. */
internal object LocalArchiveInventory {
    private const val MAX_HEADER_VOLUMES = LocalArchiveOutputManifest.MAX_RAR_VOLUMES
    private const val MAX_TOTAL_HEADER_BYTES = 8 * 1024 * 1024

    data class Review(
        val infoHash: String,
        val nativeToken: String,
        val savePath: String,
        val torrentProgressPpm: Int,
        val allFilesVerified: Boolean,
        val candidates: List<RarVolumeCandidates.Candidate>,
        val full: TorrentIdentity? = null
    )

    /** Candidate discovery uses one bounded native observation. Each capture takes fresh piece evidence. */
    fun observe(engine: LocalTorrentEngine, infoHash: String): LocalVerifiedFileInventory? =
        engine.readVerifiedFileInventory(infoHash, RarVolumeCandidates.MAX_FILES)

    fun review(engine: LocalTorrentEngine, infoHash: String): Review? = observe(engine, infoHash)?.let(::review)

    fun review(inventory: LocalVerifiedFileInventory): Review? {
        return try {
            val status = inventory.status
            val candidates = RarVolumeCandidates.identify(inventory.files) ?: return null
            Review(status.infoHash, status.nativeReviewToken, status.savePath,
                status.progressPpm, inventory.files.all { it.doneBytes == it.sizeBytes }, candidates, status.verifiedV2Identity)
        } catch (_: Exception) { null }
    }

    fun canInspectHeaders(candidate: RarVolumeCandidates.Candidate): Boolean =
        !candidate.ambiguous && candidate.missingCount == 0 &&
            candidate.volumes.size in 1..MAX_HEADER_VOLUMES && candidate.allListedComplete &&
            candidate.volumes.all { it.file.wanted }

    fun canReviewExactBytes(candidate: RarVolumeCandidates.Candidate): Boolean =
        canCapture(candidate, LocalArchivePiecePlan.CaptureBudget.MEMORY)

    fun canStageExactBytes(candidate: RarVolumeCandidates.Candidate): Boolean =
        canCapture(candidate, LocalArchivePiecePlan.CaptureBudget.DISK)

    /** Completed volumes too large to copy privately are verified and lent in place. */
    fun canPinExactBytes(candidate: RarVolumeCandidates.Candidate): Boolean =
        canCapture(candidate, LocalArchivePiecePlan.CaptureBudget.PINNED)

    private fun canCapture(candidate: RarVolumeCandidates.Candidate, budget: LocalArchivePiecePlan.CaptureBudget): Boolean =
        canInspectHeaders(candidate) && candidate.volumes.all { it.file.sizeBytes in 1L..budget.selectedBytes } &&
            candidate.volumes.sumOf { it.file.sizeBytes } <= budget.selectedBytes

    /** Fresh subset flush and independent whole-piece hashes, including
     * boundaries of unrelated files in an incomplete torrent. */
    fun captureExactBytes(engine: LocalTorrentEngine, reviewed: Review,
                          candidate: RarVolumeCandidates.Candidate): LocalArchiveByteSnapshot? =
        capture(engine, reviewed, candidate, LocalArchivePiecePlan.CaptureBudget.MEMORY, discard = {}) { plan, source ->
            LocalArchiveByteSnapshot.capture(plan, source, ::interrupted)
        }

    fun captureExactDiskStage(engine: LocalTorrentEngine, reviewed: Review,
                              candidate: RarVolumeCandidates.Candidate, privateCache: File,
                              cancelled: () -> Boolean = ::interrupted): LocalArchiveInputStage? =
        capture(engine, reviewed, candidate, LocalArchivePiecePlan.CaptureBudget.DISK,
            LocalArchiveInputStage::close, cancelled) { plan, source ->
            LocalArchiveDiskStage.stage(privateCache, plan, source, cancelled)
        }

    /** Small groups keep the private copied stage; larger groups are pinned in place. */
    fun captureExactInputStage(engine: LocalTorrentEngine, reviewed: Review,
                               candidate: RarVolumeCandidates.Candidate, privateCache: File,
                               cancelled: () -> Boolean = ::interrupted): LocalArchiveInputStage? =
        (if (canStageExactBytes(candidate)) captureExactDiskStage(engine, reviewed, candidate, privateCache, cancelled) else null)
            // Also for small groups the copy path refuses, such as pieces over 8 MiB.
            ?: if (!canPinExactBytes(candidate) || cancelled()) null
            else capture(engine, reviewed, candidate, LocalArchivePiecePlan.CaptureBudget.PINNED,
                LocalArchivePinnedStage::close, cancelled) { plan, boundary ->
                LocalArchivePinnedStage.stage(File(reviewed.savePath), plan, boundary, cancelled)
            }

    /** One complete file: copied privately up to 128 MiB, otherwise verified and lent in place. */
    fun captureFileInputStage(engine: LocalTorrentEngine, infoHash: String, nativeToken: String, savePath: String,
                              full: TorrentIdentity?, file: LocalTransferFile, privateCache: File,
                              cancelled: () -> Boolean, current: () -> Boolean): LocalArchiveInputStage? =
        captureFilesInputStage(engine, infoHash, nativeToken, savePath, full, listOf(file), privateCache, cancelled, current)

    /** Ordered complete volumes: copied privately up to 128 MiB in total, otherwise verified and lent in place. */
    fun captureFilesInputStage(engine: LocalTorrentEngine, infoHash: String, nativeToken: String, savePath: String,
                               full: TorrentIdentity?, files: List<LocalTransferFile>, privateCache: File,
                               cancelled: () -> Boolean, current: () -> Boolean): LocalArchiveInputStage? {
        val disk = LocalArchivePiecePlan.CaptureBudget.DISK
        val pinned = LocalArchivePiecePlan.CaptureBudget.PINNED
        val total = files.sumOf { it.sizeBytes }
        if (files.isEmpty() || files.size > LocalArchivePiecePlan.MAX_SELECTED || files.any { it.sizeBytes <= 0 }) return null
        if (total <= disk.selectedBytes) {
            captureVerifiedGroup(engine, infoHash, nativeToken, savePath, files, disk, LocalArchiveInputStage::close,
                cancelled, full, current) { plan, source -> LocalArchiveDiskStage.stage(privateCache, plan, source, cancelled) }
                ?.let { return it }
        }
        if (total > pinned.selectedBytes || cancelled()) return null
        return captureVerifiedGroup(engine, infoHash, nativeToken, savePath, files, pinned,
            LocalArchivePinnedStage::close, cancelled, full, current) { plan, boundary ->
            LocalArchivePinnedStage.stage(File(savePath), plan, boundary, cancelled)
        }
    }

    private fun <T : Any> capture(
        engine: LocalTorrentEngine, reviewed: Review, candidate: RarVolumeCandidates.Candidate,
        budget: LocalArchivePiecePlan.CaptureBudget, discard: (T) -> Unit,
        cancelled: () -> Boolean = ::interrupted,
        read: (LocalArchivePiecePlan, (LocalTransferFile) -> MediaByteSource?) -> T?
    ): T? {
        if (candidate !in reviewed.candidates || !canCapture(candidate, budget) || cancelled()) return null
        return captureVerifiedGroup(engine, reviewed.infoHash, reviewed.nativeToken, reviewed.savePath,
            candidate.volumes.map { it.file }, budget, discard, cancelled, reviewed.full,
            current = {
                val after = review(engine, reviewed.infoHash)
                after != null && after.full == reviewed.full && after.nativeToken == reviewed.nativeToken && after.savePath == reviewed.savePath &&
                    candidate in after.candidates
            }, read = read)
    }

    /** Reuse the same whole-piece and Place fence for small read-only format checks. */
    fun captureVerifiedSmallGroup(
        engine: LocalTorrentEngine, infoHash: String, nativeToken: String, savePath: String,
        selected: List<LocalTransferFile>, full: TorrentIdentity? = null, cancelled: () -> Boolean = ::interrupted
    ): LocalArchiveByteSnapshot? = captureVerifiedGroup(engine, infoHash, nativeToken, savePath, selected,
        LocalArchivePiecePlan.CaptureBudget.MEMORY, discard = {}, cancelled = cancelled, full = full, current = { true }) { plan, source ->
        LocalArchiveByteSnapshot.capture(plan, source, cancelled)
    }

    fun stageVerifiedSmallGroup(
        engine: LocalTorrentEngine, infoHash: String, nativeToken: String, savePath: String,
        selected: List<LocalTransferFile>, privateCache: File, full: TorrentIdentity?, cancelled: () -> Boolean, current: () -> Boolean
    ): LocalArchiveInputStage? = captureVerifiedGroup(engine, infoHash, nativeToken, savePath, selected,
        LocalArchivePiecePlan.CaptureBudget.MEMORY, LocalArchiveInputStage::close, cancelled, full, current) { plan, source ->
        LocalArchiveDiskStage.stage(privateCache, plan, source, cancelled)
    }

    private fun <T : Any> captureVerifiedGroup(
        engine: LocalTorrentEngine, infoHash: String, nativeToken: String, savePath: String,
        selected: List<LocalTransferFile>, budget: LocalArchivePiecePlan.CaptureBudget, discard: (T) -> Unit,
        cancelled: () -> Boolean, full: TorrentIdentity?, current: () -> Boolean,
        read: (LocalArchivePiecePlan, (LocalTransferFile) -> MediaByteSource?) -> T?
    ): T? {
        return try {
            if (cancelled() || !engine.flushVerifiedFilesForRead(infoHash, nativeToken, savePath, selected)) return null
            fun plan() = engine.readArchivePiecePlan(infoHash, nativeToken, savePath, selected, budget)
            if (cancelled()) return null
            val before = plan() ?: return null
            if (before.definition?.identity != full) return null
            val files = buildSet {
                for (piece in before.pieces) for (slice in piece.slices) add(slice.file)
            }.toList()
            val reader = LocalCompletedMediaFiles(savePath, files)
            val captured = read(before, reader::openPieceBoundary) ?: return null
            var accepted = false
            try {
                accepted = !cancelled() && current() && !cancelled() && before.sameLayout(plan()) && !cancelled()
                if (accepted) captured else null
            } finally {
                if (!accepted) discard(captured)
            }
        } catch (_: Exception) { null }
    }

    private fun interrupted() = Thread.currentThread().isInterrupted

    /** Cache readback and pinned header ranges for one reviewed group. No decoder or destination access. */
    fun inspectHeaders(
        engine: LocalTorrentEngine,
        reviewed: Review,
        candidate: RarVolumeCandidates.Candidate
    ): RarVolumeStructure {
        val unconfirmed = RarVolumeStructure.UNCONFIRMED
        if (candidate !in reviewed.candidates || !canInspectHeaders(candidate)) return unconfirmed
        val files = candidate.volumes.map { it.file }
        return try {
            if (!engine.flushVerifiedFilesForRead(reviewed.infoHash, reviewed.nativeToken, reviewed.savePath, files))
                return unconfirmed
            val reader = LocalCompletedMediaFiles(reviewed.savePath, files)
            val sources = files.map { file ->
                reader.open(MediaFileHint(file.path, file.sizeBytes)) ?: return unconfirmed
            }
            var remaining = MAX_TOTAL_HEADER_BYTES
            val headers = sources.map { source ->
                RarVolumeHeaderReader.inspect(object : MediaByteSource {
                    override val size = source.size
                    override fun read(offset: Long, length: Int): ByteArray {
                        if (Thread.currentThread().isInterrupted || length > remaining)
                            throw IOException(tr("local_archive_inventory.rar_header_review_interrupted_or_over_budget",
                                "RAR header review interrupted or over budget"))
                        remaining -= length
                        return source.read(offset, length)
                    }
                })
            }
            // An empty range still rechecks the original physical observation.
            sources.forEach { it.read(0, 0) }
            val after = review(engine, reviewed.infoHash) ?: return unconfirmed
            if (after.full != reviewed.full || after.nativeToken != reviewed.nativeToken || after.savePath != reviewed.savePath ||
                candidate !in after.candidates) return unconfirmed
            RarVolumeStructure.inspect(headers)
        } catch (_: Exception) { unconfirmed }
    }
}
