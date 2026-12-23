package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import io.github.gamesbyian.chunks.media.inspection.MediaByteSource
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Semaphore
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resume
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

/**
 * F03.24: one remote client's own folder name ("/downloads" inside a container,
 * "/home/me/files" on a seedbox) for a folder this device can read through the
 * Android folder picker (an SMB, WebDAV or SFTP share, or a synced copy).
 *
 * A rule is per exact remote client and root. It is read-only and one-way, from
 * the client's path to this device's folder, and is only saved after a test-read
 * proves that a complete transfer's bytes there match that torrent's piece hashes.
 * Two folders that share a name are never assumed to share bytes.
 */
internal data class RemotePathRule(
    val remoteRoot: String,
    /** The Android tree URI the person chose, with a persisted read grant. */
    val treeUri: String,
    val proof: Proof
) {
    /** What made the rule usable: the exact transfer and how many pieces matched. */
    data class Proof(val infoHash: String, val pieces: Int, val files: Int, val atMillis: Long)
}

/** Path rules for remote folder names. Exact and case-sensitive, like the Linux filesystems remote clients run on. */
internal object RemotePaths {
    const val MAX_SEGMENTS = 128

    /**
     * The canonical form of a root a person typed, or null when it is not a plain
     * absolute folder path: relative, `.`/`..`, empty segments, backslashes or
     * control characters. A single trailing slash is dropped; "/" itself is refused,
     * because it would map every path the client has.
     */
    fun normalRoot(value: String): String? {
        val trimmed = if (value.length > 1 && value.endsWith('/')) value.dropLast(1) else value
        val segments = segments(trimmed) ?: return null
        return if (segments.isEmpty()) null else trimmed
    }

    /** The safe segments of an absolute path, or null. No normalization: the client's own bytes are kept. */
    fun segments(path: String): List<String>? {
        if (!path.startsWith('/') || path.length > 4096) return null
        if (path == "/") return emptyList()
        val parts = path.substring(1).split('/')
        if (parts.size > MAX_SEGMENTS) return null
        return parts.takeIf { it.all(::safeSegment) }
    }

    fun safeSegment(part: String): Boolean =
        part.isNotEmpty() && part != "." && part != ".." && part.length <= 255 &&
            part.none { it == '\\' || it.code < 32 || it.code == 127 }

    /**
     * The segments of [path] below [root], when [path] is the root or lies under it
     * on a segment boundary ("/data" never covers "/database"). Null otherwise.
     */
    fun below(root: String, path: String): List<String>? {
        val rootParts = segments(root)?.takeIf { it.isNotEmpty() } ?: return null
        val parts = segments(path) ?: return null
        if (parts.size < rootParts.size || parts.subList(0, rootParts.size) != rootParts) return null
        return parts.drop(rootParts.size)
    }

    /** True when either root contains the other, so the two rules could disagree about one path. */
    fun overlaps(a: String, b: String): Boolean = below(a, b) != null || below(b, a) != null
}

/** A folder this device can read; the Android adapter is [SafMappedTree]. */
internal interface MappedTree {
    /** The chosen folder itself, or null when it can no longer be read (access removed, share gone). */
    fun root(): Node?
    fun children(folder: Node, rowLimit: Int, checkActive: () -> Unit = {}): Listing
    /** Open exactly the requested range, or report that a nonzero offset cannot be sought. */
    fun open(file: Node, offset: Long, length: Long): InputStream

    data class Node(val id: String, val name: String, val folder: Boolean, val size: Long?, val uri: String, val mime: String?)
    data class Listing(val nodes: List<Node>, val rows: Int, val truncated: Boolean)
    class NonSeekable : IOException()
}

/** Why a mapping test or lookup did not prove anything; each names what to check, never a secret. */
internal sealed interface MappingCheck {
    data class Verified(val pieces: Int, val files: List<Found>) : MappingCheck
    data class Refused(val reason: Reason, val detail: String? = null) : MappingCheck

    /** One file of the transfer, where it was found on this device. */
    data class Found(val path: String, val node: MappedTree.Node, val payloadSha256: String? = null,
                     val ranges: MappedMediaRanges? = null,
                     val pieceRanges: ((MappedTree, () -> Boolean) -> MediaByteSource)? = null,
                     /** Every byte of this file, each from a whole piece that matches the torrent. For one receiving app. */
                     val checkedBytes: ((MappedTree, () -> Boolean) -> MediaByteSource)? = null) {
        fun textEligible() = payloadSha256 != null && !node.folder &&
            (node.size ?: 0L) in 1L..LocalFileInspection.MAX_PREVIEW_BYTES.toLong() &&
            path.substringAfterLast('.', "").lowercase(java.util.Locale.ROOT) in
                setOf("txt", "nfo", "md", "srt", "vtt", "ass", "cue", "sfv", "sha1", "sha256", "md5")

        fun mediaEligible() = payloadSha256 != null && !node.folder && (node.size ?: 0L) in 1L..RemotePathMapper.MAX_SAMPLE_BYTES &&
            path.substringAfterLast('.', "").lowercase(java.util.Locale.ROOT) in LocalCompletedMediaFiles.INSPECTABLE
    }

    enum class Reason {
        BAD_ROOT, NOT_UNDER_ROOT, NOT_COMPLETE, NO_FOLDER_REPORTED, NO_METAINFO, METAINFO_MISMATCH,
        FOLDER_UNAVAILABLE, MISSING, ONLY_DIFFERENT_CASE, AMBIGUOUS, SIZE_DIFFERS, HASH_DIFFERS, READ_FAILED,
        READ_LIMIT, DIRECTORY_BUSY, DIRECTORY_TIMEOUT
    }
}

internal object RemotePathMapper {
    /** Pieces read per check: the first, the last, and the one holding each file's middle byte, up to this many. */
    const val MAX_PIECES = 16
    const val MAX_PROVIDER_ROWS = 50_000
    const val MAX_SAMPLE_BYTES = 128L * 1024 * 1024
    /** Larger pieces would need too much memory to check before each read. */
    const val MAX_HANDOFF_PIECE = 16L * 1024 * 1024
    private const val HANDOFF_BLOCK = 1024 * 1024
    const val MAX_STREAM_SKIP_BYTES = 16L * 1024 * 1024
    private const val DIRECTORY_BUDGET_MILLIS = 20_000L
    private val directoryCalls = Semaphore(2)

    private class ReadLimit : IOException()
    private class DirectoryFailure(val reason: MappingCheck.Reason) : IOException()

    /** Android can leave a directory Binder call held after the caller cancels. */
    private suspend fun <T> readDirectory(deadline: TimeMark, read: (() -> Unit) -> T): T {
        val remaining = (-deadline.elapsedNow()).inWholeMilliseconds
        if (remaining <= 0) throw DirectoryFailure(MappingCheck.Reason.DIRECTORY_TIMEOUT)
        val result = withTimeoutOrNull(remaining) {
            val operation = currentCoroutineContext()
            suspendCancellableCoroutine<Result<T>> { continuation ->
                if (!directoryCalls.tryAcquire()) {
                    continuation.resume(Result.failure(DirectoryFailure(MappingCheck.Reason.DIRECTORY_BUSY)))
                    return@suspendCancellableCoroutine
                }
                try {
                    Dispatchers.IO.dispatch(EmptyCoroutineContext) {
                        val completed = try {
                            runCatching {
                                operation.ensureActive()
                                read(operation::ensureActive)
                            }
                        } finally {
                            // A timeout only ends the wait. Keep this slot until the provider call exits.
                            directoryCalls.release()
                        }
                        continuation.resume(completed)
                    }
                } catch (_: RejectedExecutionException) {
                    directoryCalls.release()
                    continuation.resume(Result.failure(DirectoryFailure(MappingCheck.Reason.DIRECTORY_BUSY)))
                }
            }
        } ?: throw DirectoryFailure(MappingCheck.Reason.DIRECTORY_TIMEOUT)
        return result.getOrThrow()
    }

    private class DirectoryReads(private val tree: MappedTree) {
        private var remaining = MAX_PROVIDER_ROWS
        private val byFolder = HashMap<String, Map<String, List<MappedTree.Node>>>()

        suspend fun boundedChildren(folder: MappedTree.Node, deadline: TimeMark): Map<String, List<MappedTree.Node>> =
            byFolder[folder.id] ?: readDirectory(deadline) { checkActive -> children(folder, checkActive) }

        fun children(folder: MappedTree.Node, checkActive: () -> Unit): Map<String, List<MappedTree.Node>> =
            byFolder.getOrPut(folder.id) {
                if (remaining == 0) throw ReadLimit()
                val listing = tree.children(folder, remaining, checkActive)
                checkActive()
                if (listing.truncated || listing.rows > remaining) throw ReadLimit()
                remaining -= listing.rows
                listing.nodes.groupBy { it.name }
            }
    }

    /**
     * The test-read: [torrent] must be complete on its client, [metainfo] must be
     * that exact transfer's, and each of its files must exist under the mapped
     * folder at the client's own size; then the first and last pieces and the piece
     * holding each file's middle byte (at most [MAX_PIECES]) are read from this
     * device's copy and must match the torrent's SHA-1 digests, so every file of a
     * smaller torrent is tested by its own bytes.
     * Reads only; nothing on the remote client or in the folder is changed.
     */
    suspend fun check(remoteRoot: String, tree: MappedTree, torrent: ClientTorrent, metainfo: ByteArray?,
                      directoryBudgetMillis: Long = DIRECTORY_BUDGET_MILLIS, allPieces: Boolean = false,
                      selected: MappingCheck.Found? = null, current: () -> Boolean = { true }): MappingCheck {
        val root = RemotePaths.normalRoot(remoteRoot) ?: return refuse(MappingCheck.Reason.BAD_ROOT)
        if (torrent.runState == ClientRunState.CHECKING || torrent.totalBytes == null ||
            torrent.completedBytes != torrent.totalBytes) return refuse(MappingCheck.Reason.NOT_COMPLETE)
        val directory = torrent.downloadDirectory ?: return refuse(MappingCheck.Reason.NO_FOLDER_REPORTED)
        val below = RemotePaths.below(root, directory) ?: return refuse(MappingCheck.Reason.NOT_UNDER_ROOT, directory)
        val bytes = metainfo ?: return refuse(MappingCheck.Reason.NO_METAINFO)
        val preview = try { TorrentMetainfoReader.preview(bytes) }
            catch (_: IllegalArgumentException) { return refuse(MappingCheck.Reason.METAINFO_MISMATCH) }
            catch (_: IllegalStateException) { return refuse(MappingCheck.Reason.METAINFO_MISMATCH) }
        if (!preview.infoHashV1.equals(torrent.hash, ignoreCase = true) || preview.sizeBytes != torrent.totalBytes)
            return refuse(MappingCheck.Reason.METAINFO_MISMATCH)
        if (allPieces && preview.sizeBytes !in 1..MAX_SAMPLE_BYTES) return refuse(MappingCheck.Reason.READ_LIMIT)
        val digests = TorrentMetainfoReader.v1PieceHashes(bytes)
        val layout = preview.files.ifEmpty { listOf(io.github.gamesbyian.chunks.rpc.TorrentMetainfoFile(preview.name, preview.sizeBytes, false)) }

        val operation = currentCoroutineContext()
        val directoryDeadline = TimeSource.Monotonic.markNow() + directoryBudgetMillis.milliseconds
        val directories = DirectoryReads(tree)
        val start = try { readDirectory(directoryDeadline) { tree.root() }?.takeIf { it.folder } }
            catch (error: DirectoryFailure) { return refuse(error.reason) }
            catch (_: IOException) { null } catch (_: SecurityException) { null }
            ?: return refuse(MappingCheck.Reason.FOLDER_UNAVAILABLE)

        // Resolve every real file first, by exact name at each level, and compare sizes.
        val found = ArrayList<MappingCheck.Found>()
        val nodes = ArrayList<MappedTree.Node?>()
        for (file in layout) {
            if (file.padding) { nodes += null; continue }
            operation.ensureActive()
            val parts = below + file.path.split('/')
            if (!parts.all(RemotePaths::safeSegment)) return refuse(MappingCheck.Reason.METAINFO_MISMATCH)
            var at = start
            for ((i, part) in parts.withIndex()) {
                val last = i == parts.lastIndex
                val names = try { directories.boundedChildren(at, directoryDeadline) }
                    catch (_: ReadLimit) { return refuse(MappingCheck.Reason.READ_LIMIT) }
                    catch (error: DirectoryFailure) { return refuse(error.reason) }
                    catch (_: IOException) { return refuse(MappingCheck.Reason.READ_FAILED, describe(parts.take(i))) }
                    catch (_: SecurityException) { return refuse(MappingCheck.Reason.FOLDER_UNAVAILABLE) }
                val list = names[part] ?: names.entries.firstOrNull { it.key.equals(part, ignoreCase = true) }?.value.orEmpty()
                val exact = list.filter { it.name == part }
                at = when {
                    exact.size > 1 -> return refuse(MappingCheck.Reason.AMBIGUOUS, describe(parts.take(i + 1)))
                    exact.size == 1 && exact[0].folder != last -> exact[0]
                    exact.isEmpty() && list.isNotEmpty() ->
                        return refuse(MappingCheck.Reason.ONLY_DIFFERENT_CASE, describe(parts.take(i + 1)))
                    else -> return refuse(MappingCheck.Reason.MISSING, describe(parts.take(i + 1)))
                }
            }
            if (at.size != file.sizeBytes) return refuse(MappingCheck.Reason.SIZE_DIFFERS, file.path)
            nodes += at
            found += MappingCheck.Found(file.path, at)
        }

        // Then read the chosen pieces across file boundaries; padding files are zeros.
        val count = digests.size / 20
        var origin = 0L
        val checkedBytes = HashMap<String, (MappedTree, () -> Boolean) -> MediaByteSource>()
        for (entry in layout) {
            val start = origin
            origin += entry.sizeBytes
            if (!entry.padding && preview.pieceLength in 1L..MAX_HANDOFF_PIECE) checkedBytes[entry.path] = { provider, allowed ->
                checkedReader(provider, layout, nodes, preview.pieceLength.toInt(), preview.sizeBytes, digests,
                    start, entry.sizeBytes, allowed)
            }
        }
        if (allPieces || selected != null) {
            var first = 0
            var after = count
            if (selected != null) {
                // Include every byte of the boundary pieces even when they start or finish in siblings.
                if (allPieces || found.singleOrNull { it.path == selected.path }?.node != selected.node ||
                    (selected.node.size ?: 0) <= 0) return refuse(MappingCheck.Reason.METAINFO_MISMATCH)
                val index = layout.indexOfFirst { !it.padding && it.path == selected.path }
                val startByte = layout.take(index).sumOf { it.sizeBytes }
                first = (startByte / preview.pieceLength).toInt()
                after = ((startByte + layout[index].sizeBytes - 1) / preview.pieceLength).toInt() + 1
            }
            val from = first * preview.pieceLength
            val end = if (after == count) preview.sizeBytes else after * preview.pieceLength
            if (end - from !in 1..MAX_SAMPLE_BYTES) return refuse(MappingCheck.Reason.READ_LIMIT)
            val matches = try {
                verifySpan(tree, layout, nodes, preview.pieceLength, digests.copyOfRange(first * 20, after * 20),
                    from, end, selected, current)
            } catch (_: IOException) { return refuse(MappingCheck.Reason.READ_FAILED) }
              catch (_: SecurityException) { return refuse(MappingCheck.Reason.FOLDER_UNAVAILABLE) }
            operation.ensureActive()
            if (!current()) return refuse(MappingCheck.Reason.FOLDER_UNAVAILABLE)
            return if (matches != null) MappingCheck.Verified(after - first,
                matches.map { it.copy(checkedBytes = checkedBytes[it.path]) }) else refuse(MappingCheck.Reason.HASH_DIFFERS)
        }
        val middles = ArrayList<Int>()
        var start0 = 0L
        for (file in layout) {
            if (!file.padding && file.sizeBytes > 0) middles += ((start0 + file.sizeBytes / 2) / preview.pieceLength).toInt()
            start0 += file.sizeBytes
        }
        val chosen = (listOf(0, count - 1) + middles).distinct().take(MAX_PIECES).sorted()
        if (chosen.sumOf { piece -> minOf(preview.pieceLength, preview.sizeBytes - piece.toLong() * preview.pieceLength) } >
            MAX_SAMPLE_BYTES) return refuse(MappingCheck.Reason.READ_LIMIT)
        val sha = MessageDigest.getInstance("SHA-1")
        val streamBudget = StreamBudget()
        for (piece in chosen) {
            operation.ensureActive()
            val offset = piece.toLong() * preview.pieceLength
            val length = minOf(preview.pieceLength, preview.sizeBytes - offset)
            sha.reset()
            try { readRange(tree, layout, nodes, offset, length, sha, streamBudget) { operation.ensureActive() } }
            catch (_: ReadLimit) { return refuse(MappingCheck.Reason.READ_LIMIT) }
            catch (_: IOException) { return refuse(MappingCheck.Reason.READ_FAILED) }
            catch (_: SecurityException) { return refuse(MappingCheck.Reason.FOLDER_UNAVAILABLE) }
            if (!sha.digest().contentEquals(digests.copyOfRange(piece * 20, piece * 20 + 20)))
                return refuse(MappingCheck.Reason.HASH_DIFFERS)
        }
        operation.ensureActive()
        // Large members cannot use the full-file check. A sample alone never authorizes
        // preview bytes. Re-read and verify each requested v1 piece including shared edges.
        if (preview.pieceLength in 16384L..SNAPSHOT_BYTES.toLong()) {
            var position = 0L
            var member = 0
            for (entry in layout) {
                val origin = position
                position += entry.sizeBytes
                if (entry.padding) continue
                val file = found[member]
                if (entry.sizeBytes > MAX_SAMPLE_BYTES &&
                    entry.path.substringAfterLast('.', "").lowercase(java.util.Locale.ROOT) in LocalCompletedMediaFiles.INSPECTABLE) {
                    val width = preview.pieceLength.toInt()
                    val total = preview.sizeBytes
                    found[member] = file.copy(pieceRanges = { provider, allowed ->
                        VerifiedMediaReader(entry.sizeBytes, origin, total, width, allowed) { index, startByte, size, check ->
                            val block = ByteArray(size)
                            val digest = MessageDigest.getInstance("SHA-1")
                            readRange(provider, layout, nodes, startByte, size.toLong(), digest, null, block, check)
                            if (!digest.digest().contentEquals(digests.copyOfRange(index * 20, (index + 1) * 20)))
                                throw IOException("Mapped piece changed")
                            block
                        }
                    })
                }
                member++
            }
        }
        return MappingCheck.Verified(chosen.size, found.map { it.copy(checkedBytes = checkedBytes[it.path]) })
    }

    /** Small pieces are read together, so a receiving app's request does not reopen the document for each one. */
    private fun checkedReader(
        tree: MappedTree, layout: List<io.github.gamesbyian.chunks.rpc.TorrentMetainfoFile>,
        nodes: List<MappedTree.Node?>, pieceLength: Int, total: Long, digests: ByteArray,
        origin: Long, size: Long, allowed: () -> Boolean
    ): MediaByteSource {
        val pieces = maxOf(1, HANDOFF_BLOCK / pieceLength)
        return VerifiedMediaReader(size, origin, total, pieces * pieceLength, allowed, Long.MAX_VALUE) { index, start, count, check ->
            val block = ByteArray(count)
            readRange(tree, layout, nodes, start, count.toLong(), null, null, block, check)
            val sha = MessageDigest.getInstance("SHA-1")
            var at = 0
            var piece = index * pieces
            while (at < count) {
                val length = minOf(pieceLength, count - at)
                sha.update(block, at, length)
                if (!sha.digest().contentEquals(digests.copyOfRange(piece * 20, piece * 20 + 20)))
                    throw IOException("Mapped piece changed")
                at += length
                piece++
            }
            block
        }
    }

    // One sequential read per overlapping document. Only a leading boundary may require seeking.
    private suspend fun verifySpan(
        tree: MappedTree, layout: List<io.github.gamesbyian.chunks.rpc.TorrentMetainfoFile>,
        nodes: List<MappedTree.Node?>, pieceLength: Long, digests: ByteArray,
        from: Long, end: Long, selected: MappingCheck.Found?, current: () -> Boolean
    ): List<MappingCheck.Found>? {
        val checked = ArrayList<MappingCheck.Found>()
        val member = MessageDigest.getInstance("SHA-256")
        val operation = currentCoroutineContext()
        val buffer = ByteArray(64 * 1024)
        val sha = MessageDigest.getInstance("SHA-1")
        var remaining = pieceLength
        var offset = 0
        fun finishPiece(): Boolean {
            val hash = sha.digest()
            if (offset + hash.size > digests.size || !hash.contentEquals(digests.copyOfRange(offset, offset + hash.size)))
                return false
            offset += hash.size
            remaining = pieceLength
            return true
        }
        var position = 0L
        for ((index, file) in layout.withIndex()) {
            operation.ensureActive()
            val start = position
            position += file.sizeBytes
            if (selected != null && (position <= from || start >= end)) continue
            if (!current()) throw IOException("Review expired")
            val readStart = maxOf(start, from)
            var left = minOf(position, end) - readStart
            val capture = !file.padding && (selected == null || file.path == selected.path)
            val ranges = if (capture && left > SNAPSHOT_BYTES) MappedMediaRanges() else null
            if (capture && left != file.sizeBytes) throw IOException("Incomplete member")
            val stream = if (file.padding || left == 0L) null else tree.open(requireNotNull(nodes[index]), readStart - start, left)
            stream.use { input ->
                if (input == null) buffer.fill(0)
                while (left > 0) {
                    operation.ensureActive()
                    if (!current()) throw IOException("Review expired")
                    val requested = minOf(remaining, left, buffer.size.toLong()).toInt()
                    val count = input?.read(buffer, 0, requested) ?: requested
                    if (count !in 1..requested) throw IOException("Short or stalled document")
                    sha.update(buffer, 0, count)
                    if (capture) member.update(buffer, 0, count)
                    ranges?.append(buffer, count, left == count.toLong())
                    remaining -= count
                    left -= count
                    if (remaining == 0L && !finishPiece()) return null
                }
            }
            if (capture) {
                val digest = member.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
                checked += MappingCheck.Found(file.path, requireNotNull(nodes[index]), digest, ranges)
            }
        }
        return checked.takeIf { (remaining == pieceLength || finishPiece()) && offset == digests.size }
    }

    private class StreamBudget {
        private var remaining = MAX_STREAM_SKIP_BYTES

        fun admitSkip(bytes: Long) {
            if (bytes > remaining) throw ReadLimit()
            remaining -= bytes
        }
    }

    private fun readRange(
        tree: MappedTree, layout: List<io.github.gamesbyian.chunks.rpc.TorrentMetainfoFile>,
        nodes: List<MappedTree.Node?>, offset: Long, length: Long, sha: MessageDigest?,
        streamBudget: StreamBudget?, capture: ByteArray? = null, check: () -> Unit
    ) {
        var fileStart = 0L
        val buffer = ByteArray(64 * 1024)
        for ((index, file) in layout.withIndex()) {
            val fileEnd = fileStart + file.sizeBytes
            val from = maxOf(offset, fileStart)
            val to = minOf(offset + length, fileEnd)
            if (from < to) {
                check()
                val node = nodes[index]
                if (node == null) {
                    var left = to - from
                    java.util.Arrays.fill(buffer, 0)
                    while (left > 0) { val n = minOf(left, buffer.size.toLong()).toInt(); sha?.update(buffer, 0, n); left -= n }
                } else {
                    val fileOffset = from - fileStart
                    var skip = 0L
                    val stream = try { tree.open(node, fileOffset, to - from) }
                    catch (unseekable: MappedTree.NonSeekable) {
                        if (fileOffset == 0L || streamBudget == null) throw unseekable
                        streamBudget.admitSkip(fileOffset)
                        skip = fileOffset
                        tree.open(node, 0, to - fileStart)
                    }
                    stream.use { input ->
                        var left = to - from
                        while (skip > 0 || left > 0) {
                            check()
                            val requested = minOf(if (skip > 0) skip else left, buffer.size.toLong()).toInt()
                            val n = input.read(buffer, 0, requested)
                            if (n !in 1..requested) throw IOException("short or stalled file")
                            if (skip > 0) skip -= n
                            else {
                                sha?.update(buffer, 0, n)
                                if (capture != null) buffer.copyInto(capture, (to - offset - left).toInt(), 0, n)
                                left -= n
                            }
                        }
                    }
                }
            }
            fileStart = fileEnd
            if (fileStart >= offset + length) break
        }
    }

    /**
     * Where a remote client's [path] is on this device under [rule], resolved by exact
     * names. Null when the path is not under the rule's root or anything is missing.
     */
    fun locate(rule: RemotePathRule, tree: MappedTree, path: String): MappedTree.Node? {
        val parts = RemotePaths.below(rule.remoteRoot, path) ?: return null
        return try {
            val directories = DirectoryReads(tree)
            var at = tree.root() ?: return null
            for (part in parts) {
                at = directories.children(at, checkActive = {})[part]?.singleOrNull() ?: return null
            }
            at
        } catch (_: IOException) { null } catch (_: SecurityException) { null }
    }

    /** Resolve the reviewed node again without opening the payload or following a changed path. */
    suspend fun sameNode(rule: RemotePathRule, directory: String, tree: MappedTree, file: MappingCheck.Found,
                         current: () -> Boolean): Boolean {
        if (!current()) return false
        val parts = RemotePaths.below(rule.remoteRoot, directory + "/" + file.path) ?: return false
        val deadline = TimeSource.Monotonic.markNow() + DIRECTORY_BUDGET_MILLIS.milliseconds
        val directories = DirectoryReads(tree)
        return try {
            var at = readDirectory(deadline) { tree.root() } ?: return false
            for (part in parts) {
                if (!at.folder || !current()) return false
                at = directories.boundedChildren(at, deadline)[part]?.singleOrNull() ?: return false
            }
            at == file.node && !at.folder && current()
        } catch (_: IOException) { false } catch (_: SecurityException) { false }
    }

    const val SNAPSHOT_BYTES = 8 * 1024 * 1024

    /** Preserve absolute file offsets. A request crossing the uncached middle must fail, never return spliced headers. */
    private class HeaderWindows(override val size: Long, private val bytes: ByteArray) : MediaByteSource {
        override fun read(offset: Long, length: Int): ByteArray {
            if (offset !in 0 until size || length <= 0) return ByteArray(0)
            val count = minOf(length.toLong(), size - offset).toInt()
            val split = SNAPSHOT_BYTES / 2
            val start = when {
                size <= SNAPSHOT_BYTES || offset + count <= split -> offset.toInt()
                offset >= size - split -> (offset - size + SNAPSHOT_BYTES).toInt()
                else -> throw IOException("Header outside retained ranges")
            }
            return bytes.copyOfRange(start, start + count)
        }
    }

    suspend fun inspectionRanges(rule: RemotePathRule, directory: String, tree: MappedTree, file: MappingCheck.Found,
                                 current: () -> Boolean): MediaByteSource? {
        if (!sameNode(rule, directory, tree, file, current)) return null
        if (file.pieceRanges != null) return file.pieceRanges.invoke(tree, current)
        return if (file.mediaEligible()) file.ranges?.open(tree, file.node, current) else null
    }

    /** Only the declared payload range of a fully checked member. Never use a sampled file as evidence. */
    suspend fun inspectionSnapshot(rule: RemotePathRule, directory: String, tree: MappedTree, file: MappingCheck.Found,
                              current: () -> Boolean): io.github.gamesbyian.chunks.media.inspection.MediaByteSource? {
        val expected = file.payloadSha256 ?: return null
        val size = file.node.size ?: return null
        if ((!file.mediaEligible() && !file.textEligible()) || !current()) return null
        if (!sameNode(rule, directory, tree, file, current)) return null
        val operation = currentCoroutineContext()
        return try {
            val at = file.node
            val bytes = ByteArray(minOf(size.toInt(), SNAPSHOT_BYTES))
            val digest = MessageDigest.getInstance("SHA-256")
            val scratch = ByteArray(65536)
            tree.open(at, 0, size).use { input ->
                var n = 0
                val end = size.toInt()
                val head = if (end <= SNAPSHOT_BYTES) end else SNAPSHOT_BYTES / 2
                val tail = end - (bytes.size - head)
                while (n < end) {
                    operation.ensureActive()
                    if (!current()) return null
                    val target = if (n in head until tail) scratch else bytes
                    val offset = when {
                        n < head -> n
                        n < tail -> 0
                        else -> head + (n - tail)
                    }
                    val boundary = when {
                        n < head -> head
                        n < tail -> tail
                        else -> end
                    }
                    val requested = minOf(scratch.size, boundary - n)
                    val count = input.read(target, offset, requested)
                    if (count !in 1..requested) return null
                    digest.update(target, offset, count)
                    n += count
                }
            }
            operation.ensureActive()
            val actual = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
            if (actual != expected || !current()) return null
            HeaderWindows(size, bytes)
        } catch (_: IOException) { null } catch (_: SecurityException) { null }
    }

    private fun describe(parts: List<String>) = parts.joinToString("/")
    private fun refuse(reason: MappingCheck.Reason, detail: String? = null) = MappingCheck.Refused(reason, detail)

    /** Plain words for a refusal. [detail] is a path the person's own client reported, never a secret. */
    fun explain(check: MappingCheck.Refused): String = when (check.reason) {
        MappingCheck.Reason.BAD_ROOT -> "Enter the client's folder as a full path, such as /downloads. \"/\" alone is too wide."
        MappingCheck.Reason.NOT_UNDER_ROOT -> "This transfer is in ${check.detail}, which is not inside the client folder you entered."
        MappingCheck.Reason.NOT_COMPLETE -> "Test with a transfer that is complete on the client, so every piece can be checked."
        MappingCheck.Reason.NO_FOLDER_REPORTED -> "The client did not report a full folder for this transfer."
        MappingCheck.Reason.NO_METAINFO -> "The client did not give Chunks this transfer's torrent, so its pieces cannot be checked."
        MappingCheck.Reason.METAINFO_MISMATCH -> "The torrent the client gave does not match this transfer."
        MappingCheck.Reason.FOLDER_UNAVAILABLE -> "Chunks can no longer read the folder you chose. Choose it again, or sign in if it uses SFTP."
        MappingCheck.Reason.MISSING -> "Nothing named ${check.detail} is in the folder you chose."
        MappingCheck.Reason.ONLY_DIFFERENT_CASE -> "${check.detail} exists only with different capital letters. Chunks matches names exactly."
        MappingCheck.Reason.AMBIGUOUS -> "The folder you chose lists ${check.detail} more than once."
        MappingCheck.Reason.SIZE_DIFFERS -> "${check.detail} has a different size in the folder you chose."
        MappingCheck.Reason.HASH_DIFFERS -> "The files in the folder you chose do not match this torrent. It may be a different folder with the same names."
        MappingCheck.Reason.READ_FAILED -> "A file in the folder you chose could not be read."
        MappingCheck.Reason.READ_LIMIT -> "This check needs more folder entries or file data than Chunks can read safely. Try a smaller completed transfer or a narrower folder."
        MappingCheck.Reason.DIRECTORY_BUSY -> "Earlier folder reads are still waiting for their providers. Try again after they return."
        MappingCheck.Reason.DIRECTORY_TIMEOUT -> "The folder's provider took too long to list its contents. Check the folder and try again."
    }
}
