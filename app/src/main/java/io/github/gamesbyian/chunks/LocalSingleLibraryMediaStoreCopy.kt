package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.storage.PinnedRegularFile
import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.media.PlexNameAnalyzer
import io.github.gamesbyian.chunks.model.LibraryCopyFile
import io.github.gamesbyian.chunks.storage.OwnedMediaStoreDocumentPublication
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest
import io.github.gamesbyian.chunks.l10n.tr

/**
 * The same qualified *fresh owned MediaStore row* adapter used by standalone ZIP
 * publication, now reading ONE verified completed wanted local torrent file.
 *
 * No generic SAF, Replace, path deletion, archive modification, or relocation.
 * This does not assume that native complete == on-disk cache flushed: require
 * the production exact-hash flush and recheck before independently reading.
 */
internal object LocalSingleLibraryMediaStoreCopy {
    const val MAX_BYTES = OwnedMediaStoreDocumentPublication.MAX_VERIFIED_BYTES
    private val reviewedPlexEdits = setOf("alternate-episode-notation", "multi-episode-notation", "bare-year")

    enum class State { COPIED, BLOCKED, NEEDS_ATTENTION }
    data class Result(
        val state: State,
        val message: String,
        val publishedName: String? = null,
        val publishedUri: Uri? = null
    )

    data class PlexReview(
        val infoHash: String, val nativeReviewToken: String, val sourceRoot: File,
        val source: LibraryCopyFile, val proposedName: String, val mime: String
    )

    private fun blocked(reason: String) = Result(State.BLOCKED, reason)

    fun reviewPlexCopy(engine: LocalTorrentEngine, reviewed: LocalTransferStatus): PlexReview? {
        val current = engine.status(reviewed.infoHash)?.takeIf {
            it.infoHash == reviewed.infoHash && it.nativeReviewToken.isNotBlank() &&
                it.nativeReviewToken == reviewed.nativeReviewToken && ready(it)
        } ?: return null
        val folder = LocalLibraryCopySource.forDownloads(engine, current) ?: return null
        val file = folder.files.singleOrNull()?.takeIf { it.sizeBytes in 1L..MAX_BYTES } ?: return null
        val (name, mime) = plexTarget(file.outputPath) ?: return null
        return PlexReview(current.infoHash, current.nativeReviewToken, folder.sourceRoot, file, name, mime)
    }

    fun copyReviewedPlex(
        context: Context, engine: LocalTorrentEngine, review: PlexReview, cancelled: () -> Boolean
    ): Result = copyNewFile(context, engine, review.infoHash, review.nativeReviewToken, review, cancelled)

    fun copyNew(
        context: Context,
        engine: LocalTorrentEngine,
        infoHash: String,
        expectedNativeReviewToken: String? = null,
        cancelled: () -> Boolean = { false }
    ): Result = copyNewFile(context, engine, infoHash, expectedNativeReviewToken, null, cancelled)

    private fun ready(transfer: LocalTransferStatus): Boolean =
        transfer.error == null && transfer.metadataKnown && transfer.progressPpm == 1_000_000 &&
            transfer.state in setOf(LocalTransferState.FINISHED, LocalTransferState.SEEDING)

    internal fun plexTarget(original: String): Pair<String, String>? {
        if (original.substringAfterLast('.') !in setOf("mkv", "mp4")) return null
        val finding = PlexNameAnalyzer.analyze(original)
        if (!finding.changed || finding.reasons.singleOrNull()?.code !in reviewedPlexEdits) return null
        val name = finding.proposed
        // The owned Downloads publisher keeps at most 140 characters of the stem before adding its unique suffix.
        if (name.substringBeforeLast('.').length > 140 || name.substringAfterLast('.') != original.substringAfterLast('.'))
            return null
        val mime = OwnedMediaStoreDocumentPublication.zipMemberMime(name) ?: return null
        return name to mime
    }

    private fun copyNewFile(
        context: Context, engine: LocalTorrentEngine, infoHash: String, expectedNativeReviewToken: String?,
        plex: PlexReview?, cancelled: () -> Boolean
    ): Result = copyFile(context, engine, infoHash, expectedNativeReviewToken, plex, cancelled).also {
        recordSavedFiles(engine, infoHash, io.github.gamesbyian.chunks.model.TransferActionKind.PUBLISH, if (it.state == State.COPIED) 1 else 0, all = true)
    }

    private fun copyFile(
        context: Context, engine: LocalTorrentEngine, infoHash: String, expectedNativeReviewToken: String?,
        plex: PlexReview?, cancelled: () -> Boolean
    ): Result {
        if (cancelled()) return blocked(tr("common.cancelled_before_destination_creation", "Cancelled before destination creation."))
        val transfer = try { engine.status(infoHash) } catch (_: Exception) { null }
            ?: return blocked(tr("common.this_transfer_is_no_longer_available", "This transfer is no longer available."))
        val token = transfer.nativeReviewToken
        if (!transfer.infoHash.equals(infoHash, ignoreCase = true) || token.isBlank() ||
            (expectedNativeReviewToken != null && token != expectedNativeReviewToken))
            return blocked(tr("local_single_library_media_store_copy.the_reviewed_transfer_changed_no_destination_was",
                "The reviewed transfer changed. No destination was created."))
        if (!ready(transfer))
            return blocked(tr("local_single_library_media_store_copy.the_transfers_finished_bytes_are_not_ready",
                "The transfer's finished bytes are not ready for independent copying."))
        val source = try { LocalLibraryCopySource.forDownloads(engine, transfer) } catch (_: Exception) { null }
            ?: return blocked(tr("local_single_library_media_store_copy.the_complete_wanted_files_could_not_be",
                "The complete wanted files could not be enumerated."))
        val file = source.files.singleOrNull()
            ?: return blocked(tr("local_single_library_media_store_copy.this_transfer_has_several_files_use_copy",
                "This transfer has several files. Use Copy multiple files to Downloads."))
        val relative = file.outputPath
        val (targetName, mime) = if (plex == null) {
            val name = LocalDownloadsCopyNames.plan(source.files)[relative]
                ?: return blocked(tr("local_single_library_media_store_copy.this_file_is_empty_or_its_name",
                    "This file is empty or its name can't be used in Downloads."))
            if (!LocalMultiLibraryMediaStoreCopy.inPlace(source, file))
                return blocked(tr("local_single_library_media_store_copy.the_files_folder_could_not_be_confirmed",
                    "The file's folder could not be confirmed. No destination was created."))
            name to requireNotNull(OwnedMediaStoreDocumentPublication.zipMemberMime(name))
        } else {
            val planned = plex.proposedName to plex.mime
            if (plex.sourceRoot != source.sourceRoot || plex.source != file || file.sizeBytes !in 1L..MAX_BYTES ||
                plexTarget(relative) != planned) return blocked(tr("local_single_library_media_store_copy.the_reviewed_media_file_or_suggested_name",
                    "The reviewed media file or suggested name changed."))
            planned
        }
        if (cancelled()) return blocked(tr("local_single_library_media_store_copy.cancelled_before_reading_completed_bytes",
            "Cancelled before reading completed bytes."))
        LocalDownloadsCopyNames.shortage(context, file.sizeBytes)?.let { return blocked(it) }

        // A seeding/completed libtorrent snapshot may precede a durable on-disk
        // cache flush; do not trust a completed UI status as source-read proof.
        if (try { !engine.flushCompletedForLibraryRead(infoHash, 30_000L) }
            catch (_: Exception) { true })
            return blocked(tr("local_single_library_media_store_copy.the_native_cache_could_not_be_confirmed",
                "The native cache could not be confirmed flushed. No destination was created."))

        val refreshed = try { engine.status(infoHash) } catch (_: Exception) { null }
            ?: return blocked(tr("local_single_library_media_store_copy.the_transfer_disappeared_before_copying",
                "The transfer disappeared before copying."))
        if (refreshed.infoHash != transfer.infoHash || refreshed.nativeReviewToken != token || !ready(refreshed))
            return blocked(tr("local_single_library_media_store_copy.the_transfer_changed_before_the_copy",
                "The transfer changed before the copy."))
        val checked = try { LocalLibraryCopySource.forDownloads(engine, refreshed) } catch (_: Exception) { null }
        if (checked == null || checked.proof?.identity != source.proof?.identity || checked.files.size != 1 ||
            checked.files.single().outputPath != relative ||
            checked.files.single().sizeBytes != file.sizeBytes ||
            checked.files.single().source != file.source)
            return blocked(tr("local_single_library_media_store_copy.the_source_inventory_changed_before_the_copy",
                "The source inventory changed before the copy."))

        var publication: Result? = null
        return try {
            LocalPinnedPayloadRead.withVerifiedStream(source.sourceRoot, file.source, file.sizeBytes, cancelled, source.proof) { payload, sha256 ->
                if (cancelled()) return@withVerifiedStream blocked(tr("common.cancelled_before_destination_creation",
                    "Cancelled before destination creation."))
                val latest = runCatching { engine.status(infoHash) }.getOrNull()
                val latestSource = latest?.takeIf {
                    it.infoHash == transfer.infoHash && it.nativeReviewToken == token && ready(it)
                }?.let { runCatching { LocalLibraryCopySource.forDownloads(engine, it) }.getOrNull() }
                if (latestSource == null || latestSource.proof?.identity != source.proof?.identity ||
                    latestSource.sourceRoot != source.sourceRoot || latestSource.files != source.files)
                    return@withVerifiedStream blocked(tr("local_single_library_media_store_copy.the_reviewed_source_changed_before_destination_creation",
                        "The reviewed source changed before destination creation."))
                val outcome = try {
                    val receipt = OwnedMediaStoreDocumentPublication.publishVerified(
                        context, targetName, mime, payload, file.sizeBytes, sha256, cancelled = cancelled, maxBytes = MAX_BYTES)
                    Result(State.COPIED, tr("local_single_library_media_store_copy.a_distinct_verified_downloads_copy_was_created",
                        "A distinct verified Downloads copy was created; the original file remains available for seeding."),
                        receipt.publishedName, receipt.uri)
                } catch (_: Exception) {
                    // A pending row may exist. Preserve its durable receipt for read-only reconciliation.
                    Result(State.NEEDS_ATTENTION,
                        tr("local_single_library_media_store_copy.copy_publication_is_uncertain_review_downloads_chunks",
                            "Copy publication is uncertain. Review Downloads/Chunks Exports and the saved operation record. The " +
                            "original was not removed."))
                }
                outcome.also { publication = it }
            }
        } catch (_: Exception) {
            publication ?: blocked(tr("local_single_library_media_store_copy.the_original_file_changed_or_could_not",
                "The original file changed or could not be read safely. No destination was created."))
        }
    }
}

/**
 * Shared read-only source boundary for library copies and independent checksums.
 * Two complete passes over the SAME pinned descriptor must agree; a stable
 * filename or an engine completion flag alone does not prove stable bytes.
 * This is bounded observation, not protection against every external writer
 * or permission to delete, publish or reattach files.
 */
internal object LocalPinnedPayloadRead {
    const val MAX_BYTES = 64L * 1024 * 1024 * 1024
    const val MAX_CAPTURE = 8 * 1024 * 1024

    data class Result(val sha256: String, val captured: ByteArray,
        val legacy: Map<LocalChecksumComparison.Algorithm, String> = emptyMap())

    fun read(
        sourceRoot: File,
        file: File,
        expectedLength: Long,
        captureLimit: Int,
        cancelled: () -> Boolean,
        includeLegacy: Boolean = false,
        onProgress: (Long) -> Unit = {}
    ): Result = readPinned(sourceRoot, file, expectedLength, captureLimit, cancelled, includeLegacy, onProgress) { _, result ->
        result
    }

    /** Capture only the exact reviewed, independently backed regular file. */
    internal fun captureForReview(
        root: File, file: File, expected: LocalPinnedReadIdentity, cancelled: () -> Boolean, progress: (Long) -> Unit
    ): ByteArray {
        require(expected.size in 0L..MAX_CAPTURE.toLong())
        return readPinned(root, file, expected.size, MAX_CAPTURE, cancelled, false, progress, expected) { _, result ->
            result.captured
        }
    }

    /**
     * Random access to the exact reviewed file for as long as [use] runs, without holding it in memory.
     * The same descriptor is hashed twice first; a changed identity after [use] discards its result.
     */
    fun <T> withPinnedBytes(
        root: File, file: File, expected: LocalPinnedReadIdentity, cancelled: () -> Boolean, progress: (Long) -> Unit,
        use: (io.github.gamesbyian.chunks.engine.PieceBytes, sha256: String) -> T
    ): T {
        require(expected.size in 0L..MAX_BYTES)
        return readPinned(root, file, expected.size, 0, cancelled, false, progress, expected) { fd, result ->
            val bytes = object : io.github.gamesbyian.chunks.engine.PieceBytes(expected.size) {
                override fun read(offset: Long, into: ByteArray, at: Int, length: Int) {
                    require(offset >= 0 && length >= 0 && offset <= size - length)
                    PinnedRegularFile.readExactly(fd, offset, into, at, length)
                }
            }
            val value = use(bytes, result.sha256)
            if (!expected.matches(android.system.Os.fstat(fd)) ||
                !expected.matches(android.system.Os.lstat(file.absolutePath)))
                throw IOException(tr("local_single_library_media_store_copy.source_was_replaced_or_changed_during_read",
                    "Source was replaced or changed during read"))
            value
        }
    }

    /** Exact ranges of several pinned files, by their position in the list. */
    fun interface PinnedFiles { fun read(file: Int, offset: Long, into: ByteArray, count: Int) }

    /** Random access to every reviewed file at once, each hashed twice first. A changed identity afterwards discards the result. */
    fun <T> withPinnedFiles(root: File, files: List<Pair<File, LocalPinnedReadIdentity>>, cancelled: () -> Boolean,
                            use: (PinnedFiles) -> T): T {
        val open = ArrayList<java.io.FileDescriptor>()
        fun next(at: Int): T {
            if (at == files.size) return use(PinnedFiles { file, offset, into, count ->
                if (offset < 0 || count < 0 || offset > files[file].second.size - count) throw IOException(tr("local_single_library_media_store_copy.range_outside_the_reviewed_file",
                    "Range outside the reviewed file"))
                PinnedRegularFile.readExactly(open[file], offset, into, 0, count)
            })
            val (file, expected) = files[at]
            return readPinned(root, file, expected.size, 0, cancelled, false, {}, expected) { fd, _ ->
                open += fd
                val value = next(at + 1)
                if (!expected.matches(android.system.Os.fstat(fd)) ||
                    !expected.matches(android.system.Os.lstat(file.absolutePath)))
                    throw IOException(tr("local_single_library_media_store_copy.source_was_replaced_or_changed_during_read",
                        "Source was replaced or changed during read"))
                value
            }
        }
        return next(0)
    }

    /** One range of a file in [root], for a caller that checks these bytes against a piece hash of its own. */
    fun readRange(root: File, file: File, expectedLength: Long, offset: Long, count: Long, cancelled: () -> Boolean,
                  consume: (ByteArray, Int) -> Unit) {
        if (offset < 0 || count < 0 || offset > expectedLength - count) throw IOException(tr("local_single_library_media_store_copy.range_outside_the_reviewed_file",
            "Range outside the reviewed file"))
        val path = file.toPath()
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) ||
            !path.toRealPath().startsWith(root.toPath().toRealPath())) throw IOException(tr("local_single_library_media_store_copy.untrusted_source_path",
                "Untrusted source path"))
        val fd = PinnedRegularFile.open(file)
        try {
            if (android.system.Os.fstat(fd).st_size != expectedLength) throw IOException(tr("local_single_library_media_store_copy.source_file_did_not_have_expected_size",
                "Source file did not have expected size"))
            val block = ByteArray(minOf(64L * 1024, count).toInt())
            var done = 0L
            while (done < count) {
                if (cancelled()) throw IOException(tr("common.read_cancelled", "Read cancelled"))
                val n = android.system.Os.pread(fd, block, 0, minOf(block.size.toLong(), count - done).toInt(), offset + done)
                if (n <= 0) throw IOException(tr("local_single_library_media_store_copy.incomplete_range_read", "Incomplete range read"))
                consume(block, n)
                done += n
            }
        } finally { android.system.Os.close(fd) }
    }

    /** The unchanged read-only descriptor stays pinned through piece checks and the publisher-verified pass. */
    fun <T> withVerifiedStream(
        sourceRoot: File, file: File, expectedLength: Long, cancelled: () -> Boolean,
        proof: LocalLibraryPieceProof? = null,
        consume: (InputStream, String) -> T
    ): T = readPinned(sourceRoot, file, expectedLength, 0, cancelled, false, {}) { fd, result ->
        proof?.verify(file, expectedLength, result.sha256, cancelled) { position, block, count ->
            PinnedRegularFile.readExactly(fd, position, block, 0, count)
        }
        ParcelFileDescriptor.AutoCloseInputStream(ParcelFileDescriptor.dup(fd)).use { input ->
            consume(input, result.sha256)
        }
    }

    /** The same pinned descriptor, readable at any position and more than once while [use] runs. */
    fun <T> withPinnedContent(
        sourceRoot: File, file: File, expectedLength: Long, cancelled: () -> Boolean, proof: LocalLibraryPieceProof?,
        use: (io.github.gamesbyian.chunks.storage.SftpDelivery.Content, sha256: String) -> T
    ): T = readPinned(sourceRoot, file, expectedLength, 0, cancelled, false, {}) { fd, result ->
        val content = object : io.github.gamesbyian.chunks.storage.SftpDelivery.Content {
            override fun size() = expectedLength
            override fun read(offset: Long, into: ByteArray, length: Int) {
                PinnedRegularFile.readExactly(fd, offset, into, 0, length)
            }
        }
        proof?.verify(file, expectedLength, result.sha256, cancelled) { position, block, count ->
            content.read(position, block, count)
        }
        use(content, result.sha256)
    }

    private fun <T> readPinned(
        sourceRoot: File, file: File, expectedLength: Long, captureLimit: Int,
        cancelled: () -> Boolean, includeLegacy: Boolean, onProgress: (Long) -> Unit,
        expected: LocalPinnedReadIdentity? = null,
        consume: (java.io.FileDescriptor, Result) -> T
    ): T {
        if (expectedLength !in 0..MAX_BYTES || captureLimit !in 0..PicturePreview.MAX_BYTES)
            throw IOException(tr("local_single_library_media_store_copy.unsafe_source_length_or_capture_limit",
                "Unsafe source length or capture limit"))
        val root = sourceRoot.toPath()
        val path = file.toPath()
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS) ||
            !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) ||
            !path.toRealPath().startsWith(root.toRealPath()))
            throw IOException(tr("local_single_library_media_store_copy.untrusted_source_path", "Untrusted source path"))

        val fd = PinnedRegularFile.open(file)
        try {
            val before = android.system.Os.fstat(fd)
            val namedBefore = android.system.Os.lstat(file.absolutePath)
            fun sameObject(stat: android.system.StructStat): Boolean =
                stat.st_dev == before.st_dev && stat.st_ino == before.st_ino &&
                    android.system.OsConstants.S_ISREG(stat.st_mode) &&
                    stat.st_size == expectedLength &&
                    (expected == null || stat.st_nlink == 1L && expected.matches(stat))
            if (!sameObject(before) || !sameObject(namedBefore))
                throw IOException(tr("local_single_library_media_store_copy.source_file_was_substituted_or_did_not",
                    "Source file was substituted or did not have expected size"))
            val buffer = ByteArray(expectedLength.coerceIn(1L, 64L * 1024).toInt())
            val captureBytes = minOf(captureLimit.toLong(), expectedLength).toInt()
            val captured = ByteArray(captureBytes)
            val digestFirst = MessageDigest.getInstance("SHA-256")
            val digestSecond = MessageDigest.getInstance("SHA-256")
            // Legacy results are opt-in and derive from the first pass, whose
            // exact bytes are independently checked by the second SHA-256 pass.
            val sha1 = if (includeLegacy) MessageDigest.getInstance("SHA-1") else null
            val md5 = if (includeLegacy) MessageDigest.getInstance("MD5") else null
            val crc = if (includeLegacy) java.util.zip.CRC32() else null
            fun pass(hash: MessageDigest, capture: Boolean, base: Long) {
                var lastProgress = 0L
                PinnedRegularFile.forEachExactChunk(fd, expectedLength, buffer, cancelled) { offset, count ->
                    hash.update(buffer, 0, count)
                    if (capture) {
                        sha1?.update(buffer, 0, count)
                        md5?.update(buffer, 0, count)
                        crc?.update(buffer, 0, count)
                        if (offset < captureBytes) {
                            val start = offset.toInt()
                            buffer.copyInto(captured, start, endIndex = minOf(count, captureBytes - start))
                        }
                    }
                    val end = offset + count
                    if (end - lastProgress >= 4L * 1024 * 1024 || end == expectedLength) {
                        lastProgress = end
                        onProgress(base + end)
                    }
                }
            }
            pass(digestFirst, true, 0L)
            pass(digestSecond, false, expectedLength)
            val first = digestFirst.digest()
            val namedAfter = android.system.Os.lstat(file.absolutePath)
            val after = android.system.Os.fstat(fd)
            if (!sameObject(namedAfter) || !sameObject(after) ||
                !MessageDigest.isEqual(first, digestSecond.digest()))
                throw IOException(tr("local_single_library_media_store_copy.source_was_replaced_or_changed_during_read",
                    "Source was replaced or changed during read"))
            val legacy = if (includeLegacy) mapOf(
                LocalChecksumComparison.Algorithm.SHA1 to requireNotNull(sha1).digest().toHexString(),
                LocalChecksumComparison.Algorithm.MD5 to requireNotNull(md5).digest().toHexString(),
                LocalChecksumComparison.Algorithm.CRC32 to requireNotNull(crc).value.toString(16).padStart(8, '0')
            ) else emptyMap()
            return consume(fd, Result(first.toHexString(), captured, legacy))
        } finally {
            android.system.Os.close(fd)
        }
    }
}
