package io.github.gamesbyian.chunks

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.media.PlexNameAnalyzer
import io.github.gamesbyian.chunks.model.LibraryCopyFile
import io.github.gamesbyian.chunks.storage.OwnedMediaStoreDocumentPublication
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest

/**
 * The same qualified *fresh owned MediaStore row* adapter used by standalone ZIP
 * publication, now reading ONE verified completed wanted local torrent file.
 *
 * No generic SAF, Replace, path deletion, archive modification, or relocation.
 * This does not assume that native complete == on-disk cache flushed: require
 * the production exact-hash flush and recheck before independently reading.
 */
internal object LocalSingleLibraryMediaStoreCopy {
    const val MAX_BYTES = OwnedMediaStoreDocumentPublication.MAX_BYTES
    internal val supportedName =
        Regex("[A-Za-z0-9][A-Za-z0-9._() -]{0,155}\\.(json|chunksnap|torrent|txt|bin)")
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
        val file = folder.files.singleOrNull()?.takeIf { it.sizeBytes in 1L..MAX_BYTES.toLong() } ?: return null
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
        if (cancelled()) return blocked("Cancelled before destination creation.")
        val transfer = try { engine.status(infoHash) } catch (_: Exception) { null }
            ?: return blocked("This transfer is no longer available.")
        val token = transfer.nativeReviewToken
        if (!transfer.infoHash.equals(infoHash, ignoreCase = true) || token.isBlank() ||
            (expectedNativeReviewToken != null && token != expectedNativeReviewToken))
            return blocked("The reviewed transfer changed. No destination was created.")
        if (!ready(transfer))
            return blocked("The transfer's finished bytes are not ready for independent copying.")
        val source = try { LocalLibraryCopySource.forDownloads(engine, transfer) } catch (_: Exception) { null }
            ?: return blocked("The complete wanted files could not be enumerated.")
        val file = source.files.singleOrNull()
            ?: return blocked("Multi-file library copies remain unavailable in this adapter.")
        val relative = file.outputPath
        val (targetName, mime) = if (plex == null) {
            if (!supportedName.matches(relative) || file.sizeBytes !in 1L..MAX_BYTES.toLong())
                return blocked("Only one flat, completed .txt, .json, .bin, .torrent or .chunksnap file up to 64 MiB is supported.")
            relative to when (relative.substringAfterLast('.')) {
                "txt" -> "text/plain"
                "json" -> "application/json"
                "torrent" -> "application/x-bittorrent"
                else -> "application/octet-stream"
            }
        } else {
            val planned = plex.proposedName to plex.mime
            if (plex.sourceRoot != source.sourceRoot || plex.source != file || file.sizeBytes !in 1L..MAX_BYTES.toLong() ||
                plexTarget(relative) != planned) return blocked("The reviewed media file or suggested name changed.")
            planned
        }
        if (cancelled()) return blocked("Cancelled before reading completed bytes.")

        // A seeding/completed libtorrent snapshot may precede a durable on-disk
        // cache flush; do not trust a completed UI status as source-read proof.
        if (try { !engine.flushCompletedForLibraryRead(infoHash, 30_000L) }
            catch (_: Exception) { true })
            return blocked("The native cache could not be confirmed flushed. No destination was created.")

        val refreshed = try { engine.status(infoHash) } catch (_: Exception) { null }
            ?: return blocked("The transfer disappeared before copying.")
        if (refreshed.infoHash != transfer.infoHash || refreshed.nativeReviewToken != token || !ready(refreshed))
            return blocked("The transfer changed before the copy.")
        val checked = try { LocalLibraryCopySource.forDownloads(engine, refreshed) } catch (_: Exception) { null }
        if (checked == null || checked.proof?.identity != source.proof?.identity || checked.files.size != 1 ||
            checked.files.single().outputPath != relative ||
            checked.files.single().sizeBytes != file.sizeBytes ||
            checked.files.single().source != file.source)
            return blocked("The source inventory changed before the copy.")

        var publication: Result? = null
        return try {
            LocalPinnedPayloadRead.withVerifiedStream(source.sourceRoot, file.source, file.sizeBytes, cancelled, source.proof) { payload, sha256 ->
                if (cancelled()) return@withVerifiedStream blocked("Cancelled before destination creation.")
                val latest = runCatching { engine.status(infoHash) }.getOrNull()
                val latestSource = latest?.takeIf {
                    it.infoHash == transfer.infoHash && it.nativeReviewToken == token && ready(it)
                }?.let { runCatching { LocalLibraryCopySource.forDownloads(engine, it) }.getOrNull() }
                if (latestSource == null || latestSource.proof?.identity != source.proof?.identity ||
                    latestSource.sourceRoot != source.sourceRoot || latestSource.files != source.files)
                    return@withVerifiedStream blocked("The reviewed source changed before destination creation.")
                val outcome = try {
                    val receipt = OwnedMediaStoreDocumentPublication.publishVerified(
                        context, targetName, mime, payload, file.sizeBytes, sha256, cancelled = cancelled)
                    Result(State.COPIED, "A distinct verified Downloads copy was created; the original file remains available for seeding.",
                        receipt.publishedName, receipt.uri)
                } catch (_: Exception) {
                    // A pending row may exist. Preserve its durable receipt for read-only reconciliation.
                    Result(State.NEEDS_ATTENTION,
                        "Copy publication is uncertain. Review Downloads/Chunks Exports and the saved operation record. The original was not removed.")
                }
                outcome.also { publication = it }
            }
        } catch (_: Exception) {
            publication ?: blocked("The original file changed or could not be read safely. No destination was created.")
        }
    }

    /**
     * Open only a regular read-only source without waiting on a substituted
     * FIFO. The earlier pathname survey is point-in-time; an attacker can
     * swap a regular file for a FIFO between the survey and this open.
     * O_NOFOLLOW rejects a leaf symlink, O_NONBLOCK prevents FIFO-open hangs,
     * and fstat refuses every non-regular descriptor before any reads.
     *
     * Caller must close the returned pinned descriptor and independently
     * verify expected source inode, size and digest. This does not confer
     * provider write/delete authority or solve arbitrary parent-path races.
     */
    internal fun openPinnedRegularSource(file: File): java.io.FileDescriptor {
        val flags = android.system.OsConstants.O_RDONLY or
            android.system.OsConstants.O_CLOEXEC or
            android.system.OsConstants.O_NOFOLLOW or
            android.system.OsConstants.O_NONBLOCK
        val fd = android.system.Os.open(file.absolutePath, flags, 0)
        try {
            if (!android.system.OsConstants.S_ISREG(android.system.Os.fstat(fd).st_mode))
                throw IOException("Library source is not a regular file")
            return fd
        } catch (failure: Exception) {
            android.system.Os.close(fd)
            throw failure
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
        require(expected.size in 0L..Int.MAX_VALUE.toLong())
        return readPinned(root, file, expected.size, 0, cancelled, false, progress, expected) { fd, result ->
            val bytes = object : io.github.gamesbyian.chunks.engine.PieceBytes(expected.size.toInt()) {
                override fun read(offset: Int, into: ByteArray, at: Int, length: Int) {
                    require(offset >= 0 && length >= 0 && offset <= size - length)
                    var done = 0
                    while (done < length) {
                        val n = android.system.Os.pread(fd, into, at + done, length - done, (offset + done).toLong())
                        if (n <= 0 || n > length - done) throw IOException("Incomplete piece read")
                        done += n
                    }
                }
            }
            val value = use(bytes, result.sha256)
            if (!expected.matches(android.system.Os.fstat(fd)) ||
                !expected.matches(android.system.Os.lstat(file.absolutePath)))
                throw IOException("Source was replaced or changed during read")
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
                if (offset < 0 || count < 0 || offset > files[file].second.size - count) throw IOException("Range outside the reviewed file")
                var done = 0
                while (done < count) {
                    val n = android.system.Os.pread(open[file], into, done, count - done, offset + done)
                    if (n <= 0 || n > count - done) throw IOException("Incomplete range read")
                    done += n
                }
            })
            val (file, expected) = files[at]
            return readPinned(root, file, expected.size, 0, cancelled, false, {}, expected) { fd, _ ->
                open += fd
                val value = next(at + 1)
                if (!expected.matches(android.system.Os.fstat(fd)) ||
                    !expected.matches(android.system.Os.lstat(file.absolutePath)))
                    throw IOException("Source was replaced or changed during read")
                value
            }
        }
        return next(0)
    }

    /** One range of a file in [root], for a caller that checks these bytes against a piece hash of its own. */
    fun readRange(root: File, file: File, expectedLength: Long, offset: Long, count: Long, cancelled: () -> Boolean,
                  consume: (ByteArray, Int) -> Unit) {
        if (offset < 0 || count < 0 || offset > expectedLength - count) throw IOException("Range outside the reviewed file")
        val path = file.toPath()
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) ||
            !path.toRealPath().startsWith(root.toPath().toRealPath())) throw IOException("Untrusted source path")
        val fd = LocalSingleLibraryMediaStoreCopy.openPinnedRegularSource(file)
        try {
            if (android.system.Os.fstat(fd).st_size != expectedLength) throw IOException("Source file did not have expected size")
            val block = ByteArray(minOf(64L * 1024, count).toInt())
            var done = 0L
            while (done < count) {
                if (cancelled()) throw IOException("Read cancelled")
                val n = android.system.Os.pread(fd, block, 0, minOf(block.size.toLong(), count - done).toInt(), offset + done)
                if (n <= 0) throw IOException("Incomplete range read")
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
            var read = 0
            while (read < count) {
                val n = android.system.Os.pread(fd, block, read, count - read, position + read)
                if (n <= 0 || n > count - read) throw IOException("Incomplete piece read")
                read += n
            }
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
                var done = 0
                while (done < length) {
                    val n = android.system.Os.pread(fd, into, done, length - done, offset + done)
                    if (n <= 0 || n > length - done) throw IOException("Incomplete source read")
                    done += n
                }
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
            throw IOException("Unsafe source length or capture limit")
        val root = sourceRoot.toPath()
        val path = file.toPath()
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS) ||
            !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) ||
            !path.toRealPath().startsWith(root.toRealPath()))
            throw IOException("Untrusted source path")

        val fd = LocalSingleLibraryMediaStoreCopy.openPinnedRegularSource(file)
        try {
            val before = android.system.Os.fstat(fd)
            val namedBefore = android.system.Os.lstat(file.absolutePath)
            fun sameObject(stat: android.system.StructStat): Boolean =
                stat.st_dev == before.st_dev && stat.st_ino == before.st_ino &&
                    android.system.OsConstants.S_ISREG(stat.st_mode) &&
                    stat.st_size == expectedLength &&
                    (expected == null || stat.st_nlink == 1L && expected.matches(stat))
            if (!sameObject(before) || !sameObject(namedBefore))
                throw IOException("Source file was substituted or did not have expected size")
            val buffer = ByteArray(64 * 1024)
            val captureBytes = minOf(captureLimit.toLong(), expectedLength).toInt()
            val output = ByteArrayOutputStream(captureBytes)
            val digestFirst = MessageDigest.getInstance("SHA-256")
            val digestSecond = MessageDigest.getInstance("SHA-256")
            // Legacy results are opt-in and derive from the first pass, whose
            // exact bytes are independently checked by the second SHA-256 pass.
            val sha1 = if (includeLegacy) MessageDigest.getInstance("SHA-1") else null
            val md5 = if (includeLegacy) MessageDigest.getInstance("MD5") else null
            val crc = if (includeLegacy) java.util.zip.CRC32() else null
            fun pass(hash: MessageDigest, capture: Boolean, base: Long) {
                var offset = 0L
                var lastProgress = 0L
                while (offset < expectedLength) {
                    if (cancelled()) throw IOException("Read cancelled")
                    val want = minOf(buffer.size.toLong(), expectedLength - offset).toInt()
                    val count = android.system.Os.pread(fd, buffer, 0, want, offset)
                    if (count <= 0 || count > want) throw IOException("Source stopped making progress")
                    hash.update(buffer, 0, count)
                    if (capture) {
                        sha1?.update(buffer, 0, count)
                        md5?.update(buffer, 0, count)
                        crc?.update(buffer, 0, count)
                    }
                    if (capture && output.size() < captureBytes)
                        output.write(buffer, 0, minOf(count, captureBytes - output.size()))
                    offset += count
                    if (offset - lastProgress >= 4L * 1024 * 1024 || offset == expectedLength) {
                        lastProgress = offset
                        onProgress(base + offset)
                    }
                }
                if (android.system.Os.pread(fd, buffer, 0, 1, expectedLength) != 0)
                    throw IOException("Source grew during read")
            }
            pass(digestFirst, true, 0L)
            pass(digestSecond, false, expectedLength)
            val first = digestFirst.digest()
            val namedAfter = android.system.Os.lstat(file.absolutePath)
            val after = android.system.Os.fstat(fd)
            if (!sameObject(namedAfter) || !sameObject(after) ||
                !MessageDigest.isEqual(first, digestSecond.digest()))
                throw IOException("Source was replaced or changed during read")
            fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
            val legacy = if (includeLegacy) mapOf(
                LocalChecksumComparison.Algorithm.SHA1 to hex(requireNotNull(sha1).digest()),
                LocalChecksumComparison.Algorithm.MD5 to hex(requireNotNull(md5).digest()),
                LocalChecksumComparison.Algorithm.CRC32 to requireNotNull(crc).value.toString(16).padStart(8, '0')
            ) else emptyMap()
            return consume(fd, Result(hex(first), output.toByteArray(), legacy))
        } finally {
            android.system.Os.close(fd)
        }
    }
}
