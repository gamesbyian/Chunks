package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.LocalFileDiskCheck
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import java.io.File
import java.util.Locale
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Independent local read-only file inspection (F03.13). First capability is
 * completed wanted files of a fully complete local job. A native review token
 * and exact file index/path/size identify the source, not a display alias.
 */
internal object LocalFileInspection {
    const val MAX_PREVIEW_BYTES = 64 * 1024

    data class Review(
        val infoHash: String,
        val nativeToken: String,
        val savePath: String,
        val files: List<LocalTransferFile>,
        val verifiedV2Identity: TorrentIdentity? = null
    ) {
        fun matchesOwner(expected: UnifiedTransferObservation?) =
            matchesFileOwner(expected, infoHash, nativeToken, savePath, verifiedV2Identity)

        fun sameOwner(other: Review) = infoHash == other.infoHash && nativeToken == other.nativeToken &&
            savePath == other.savePath && verifiedV2Identity == other.verifiedV2Identity
    }

    sealed interface Outcome {
        data class Observed(
            val file: LocalTransferFile,
            val sha256: String,
            val textPreview: String?,
            val previewTruncated: Boolean,
            val legacy: Map<LocalChecksumComparison.Algorithm, String> = emptyMap(),
            /** The whole file is a picture small enough to show, read in the same check. */
            val isPicture: Boolean = false,
            val picture: android.graphics.Bitmap? = null
        ) : Outcome
        data class Refused(val reason: String) : Outcome
    }

    private fun ready(status: LocalTransferStatus, infoHash: String) =
        status.infoHash.equals(infoHash, ignoreCase = true) &&
            status.nativeReviewToken.isNotBlank() && status.metadataKnown &&
            status.error == null && status.progressPpm == 1_000_000 &&
            (status.state == LocalTransferState.FINISHED || status.state == LocalTransferState.SEEDING) &&
            File(status.savePath).isAbsolute

    private fun matches(status: LocalTransferStatus, review: Review) =
        ready(status, review.infoHash) && status.nativeReviewToken == review.nativeToken &&
            status.savePath == review.savePath && status.verifiedV2Identity == review.verifiedV2Identity

    fun review(engine: LocalTorrentEngine, infoHash: String): Review? = readReview(engine, infoHash, null)

    private fun readReview(engine: LocalTorrentEngine, infoHash: String, selectedIndex: Int?): Review? = try {
        val inventory = engine.readVerifiedFileInventory(infoHash, LocalLibraryCopySelection.MAX_FILES, selectedIndex)
        val status = inventory?.status?.takeIf { ready(it, infoHash) }
        if (inventory == null || status == null) null
        else {
            val files = inventory.files.filter {
                it.wanted && it.sizeBytes in 0..LocalPinnedPayloadRead.MAX_BYTES &&
                    it.doneBytes == it.sizeBytes
            }
            val review = Review(status.infoHash, status.nativeReviewToken, status.savePath, files, status.verifiedV2Identity)
            review.takeIf { files.isNotEmpty() && engine.registrationCurrent(status) &&
                currentStatusMatches(engine, review) }
        }
    } catch (_: Exception) { null }

    private fun currentStatusMatches(engine: LocalTorrentEngine, review: Review): Boolean =
        engine.status(review.infoHash, readAvailability = false, readTrackers = false)?.let { matches(it, review) } == true

    fun fileStillReviewed(engine: LocalTorrentEngine, review: Review, file: LocalTransferFile): Boolean {
        val fresh = readReview(engine, review.infoHash, file.index) ?: return false
        return fresh.sameOwner(review) && fresh.files.singleOrNull() == file
    }

    fun inspect(
        engine: LocalTorrentEngine,
        review: Review,
        file: LocalTransferFile,
        cancelled: () -> Boolean = { false },
        includeLegacy: Boolean = false,
        onProgress: (Long) -> Unit = {},
        /** Receives the confirmed start of the file, up to a checksum document's limit. */
        content: ((ByteArray) -> Unit)? = null
    ): Outcome {
        fun refused(reason: String) = Outcome.Refused(reason)
        fun stillReviewed() = fileStillReviewed(engine, review, file)
        if (cancelled() || file !in review.files || !stillReviewed())
            return refused(tr("local_file_inspection.the_reviewed_file_or_transfer_is_no",
                "The reviewed file or transfer is no longer current. Inspect the file list again."))
        // Completion alone does not establish a durable native cache flush.
        if (!runCatching { engine.flushCompletedForLibraryRead(review.infoHash, 30_000L) }.getOrDefault(false))
            return refused(tr("local_file_inspection.the_native_file_cache_could_not_be",
                "The native file cache could not be confirmed ready for reading."))
        if (cancelled() || !stillReviewed())
            return refused(tr("local_file_inspection.the_inspection_was_cancelled_or_the_reviewed",
                "The inspection was cancelled or the reviewed file changed."))
        return try {
            val selectedRoot = File(review.savePath)
            if (!present(selectedRoot, file)) return refused(tr("local_file_inspection.the_exact_regular_file_could_not_be",
                "The exact regular file could not be found at its expected size."))
            val root = selectedRoot.canonicalFile
            val preview = wantsPreview(file.path)
            val picture = content == null && PicturePreview.eligible(file.path, file.sizeBytes)
            val observed = readFile(root, file, captureLimit = if (content != null) LocalChecksumManifest.MAX_BYTES else if (picture) PicturePreview.MAX_BYTES else if (preview) MAX_PREVIEW_BYTES else 0,
                cancelled = cancelled, includeLegacy = includeLegacy, onProgress = onProgress
            )
            if (cancelled() || !stillReviewed() || !present(selectedRoot, file) || selectedRoot.canonicalFile != root)
                return refused(tr("local_file_inspection.the_inspection_was_cancelled_or_the_source",
                    "The inspection was cancelled or the source changed during reading."))
            content?.invoke(observed.captured)
            Outcome.Observed(file, observed.sha256,
                if (preview && content == null) inertText(observed.captured) else null,
                preview && file.sizeBytes > observed.captured.size.toLong(), observed.legacy,
                picture, if (picture) PicturePreview.decode(observed.captured) else null)
        } catch (_: Exception) {
            refused(tr("local_file_inspection.the_file_could_not_be_read_twice",
                "The file could not be read twice with matching bytes. No checksum was accepted."))
        }
    }

    /** A checksum file inside the transfer, read back the same way and joined to the files beside it. */
    fun sidecar(engine: LocalTorrentEngine, review: Review, file: LocalTransferFile,
                cancelled: () -> Boolean): LocalChecksumManifest.ReviewResult {
        if (!ChecksumSidecar.readable(file.path, file.sizeBytes))
            return LocalChecksumManifest.ReviewResult.Refused(tr("local_file_inspection.choose_a_checksum_file_of_256_kib",
                "Choose a checksum file of 256 KiB or less."))
        var bytes: ByteArray? = null
        val outcome = inspect(engine, review, file, cancelled) { bytes = it }
        val content = bytes ?: return LocalChecksumManifest.ReviewResult.Refused(
            (outcome as? Outcome.Refused)?.reason ?: tr("local_file_inspection.the_checksum_file_could_not_be_read",
                "The checksum file could not be read."))
        return when (val parsed = ChecksumSidecar.rows(file.path, content)) {
            is ChecksumSidecar.Parsed.Refused -> LocalChecksumManifest.ReviewResult.Refused(parsed.reason)
            is ChecksumSidecar.Parsed.Rows -> LocalChecksumManifest.ReviewResult.Ready(
                LocalChecksumManifest.plan(parsed.algorithm, parsed.rows, review.files))
        }
    }

    fun inspectManifest(engine: LocalTorrentEngine, review: Review, plan: LocalChecksumManifest.Plan,
        cancelled: () -> Boolean, onProgress: (Long) -> Unit): LocalChecksumManifest.Outcome {
        fun refused(reason: String) = LocalChecksumManifest.Outcome.Refused(reason)
        val stale = tr("local_file_inspection.the_inspection_was_cancelled_or_the_reviewed_2",
            "The inspection was cancelled or the reviewed transfer changed. Refresh the file review.")
        fun currentPlan(): Boolean {
            val fresh = LocalFileInspection.review(engine, review.infoHash) ?: return false
            return fresh.sameOwner(review) &&
                LocalChecksumManifest.plan(plan.algorithm, plan.entries.map { it.row }, fresh.files) == plan
        }
        return try {
            if (cancelled() || !plan.canRead || !currentPlan()) return refused(stale)
            if (!engine.flushCompletedForLibraryRead(review.infoHash, 30_000L))
                return refused(tr("local_file_inspection.the_native_file_cache_could_not_be",
                    "The native file cache could not be confirmed ready for reading."))
            if (cancelled() || !currentPlan()) return refused(stale)
            val selectedRoot = File(review.savePath)
            val root = selectedRoot.canonicalFile
            fun currentPlace() = !cancelled() && selectedRoot.canonicalFile == root &&
                currentStatusMatches(engine, review)
            var totalRead = 0L
            val observations = plan.entries.map { (row, file) ->
                if (!currentPlace()) return refused(stale)
                val status = if (file == null) LocalChecksumManifest.Status.UNLISTED else {
                    var fileRead = 0L
                    val observed = try {
                        if (present(selectedRoot, file)) readFile(root, file, 0, cancelled,
                            plan.algorithm != LocalChecksumComparison.Algorithm.SHA256) { read ->
                            fileRead = read
                            onProgress(totalRead + read)
                        } else null
                    } catch (_: Exception) { null }
                    totalRead += fileRead
                    val digest = if (plan.algorithm == LocalChecksumComparison.Algorithm.SHA256)
                        observed?.sha256 else observed?.legacy?.get(plan.algorithm)
                    when {
                        digest == null || !present(selectedRoot, file) -> LocalChecksumManifest.Status.UNREADABLE
                        digest.equals(row.digest, ignoreCase = true) -> LocalChecksumManifest.Status.MATCH
                        else -> LocalChecksumManifest.Status.DIFFERENT
                    }
                }
                LocalChecksumManifest.Observation(row.path, status)
            }
            if (!currentPlace() || !currentPlan()) return refused(stale)
            LocalChecksumManifest.Outcome.Compared(observations)
        } catch (_: Exception) {
            refused(tr("local_file_inspection.the_manifest_comparison_could_not_confirm_the",
                "The manifest comparison could not confirm the reviewed files."))
        }
    }

    private fun present(root: File, file: LocalTransferFile) = LocalFileDiskCheck.check(root, file).status == LocalFileDiskCheck.Status.PRESENT

    private fun readFile(root: File, file: LocalTransferFile, captureLimit: Int,
        cancelled: () -> Boolean, includeLegacy: Boolean, onProgress: (Long) -> Unit) =
        LocalPinnedPayloadRead.read(root, File(root, file.path), file.sizeBytes, captureLimit,
            cancelled, includeLegacy, onProgress)

    internal fun wantsPreview(path: String): Boolean =
        path.substringAfterLast('.', "").lowercase(Locale.ROOT) in
            setOf("nfo", "txt", "sfv", "md5", "sha1", "sha256")

    /** Render as ordinary text, never HTML, a link, a command or a provider query. */
    internal fun inertText(bytes: ByteArray): String =
        bytes.toString(Charsets.UTF_8).map { ch ->
            if ((ch.isISOControl() && ch !in "\n\r\t") ||
                Character.getType(ch) == Character.FORMAT.toInt()) '\uFFFD' else ch
        }.joinToString("")
}

internal fun matchesFileOwner(expected: UnifiedTransferObservation?, locator: String, token: String,
                              place: String, full: TorrentIdentity?): Boolean {
    if (expected == null) return full == null
    val key = expected.key
    return key.environment == EnvironmentSnapshots.LOCAL && key.identity.legacyLocator() == locator &&
        key.identity.takeIf { it.v2 != null } == full && token.isNotBlank() &&
        token == expected.localRegistration && place == expected.reportedSaveFolder
}
