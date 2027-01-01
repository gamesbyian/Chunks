package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.rpc.ClientFile
import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import io.github.gamesbyian.chunks.media.inspection.MediaByteSource
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import io.github.gamesbyian.chunks.l10n.tr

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
    val proof: Proof,
    /** A second route must never inherit a standing copy's authorization for the original route. */
    val complementary: Boolean = false
) {
    /** What made the rule usable: the exact transfer and how many pieces matched. */
    data class Proof(val infoHash: String, val pieces: Int, val files: Int, val atMillis: Long)
}

private fun fileAccessRouteOrder(route: String) = when {
    WebFolderReadRoutes.isWebFolder(route) -> 0
    SftpReadRoutes.isSftp(route) -> 1
    WebDavReadRoutes.isWebDav(route) -> 2
    else -> 3
}

internal fun compatibleFileAccessRoutes(saved: RemotePathRule, root: String, route: String): Boolean =
    !RemotePaths.overlaps(saved.remoteRoot, root) || saved.remoteRoot == root &&
        fileAccessRouteOrder(saved.treeUri) != fileAccessRouteOrder(route)

/** Opening a file prefers ranged HTTPS. Recovery selects a separately admitted listing route. */
internal fun List<RemotePathRule>.readRoutes(directory: String): List<RemotePathRule> =
    filter { RemotePaths.contains(it.remoteRoot, directory) }.sortedBy { fileAccessRouteOrder(it.treeUri) }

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
        return trimmed.takeIf { contains(it, it) }
    }

    /** The safe segments of an absolute path, or null. No normalization: the client's own bytes are kept. */
    fun segments(path: String): List<String>? {
        if (path == "/") return emptyList()
        val parts = ArrayList<String>()
        if (!visitSegments(path) { start, end -> parts.add(path.substring(start, end)) }) return null
        return parts
    }

    fun safeSegment(part: String): Boolean = safeSegment(part, 0, part.length)

    private fun safeSegment(text: String, from: Int, end: Int): Boolean {
        val size = end - from
        if (size !in 1..255 || (size == 1 && text[from] == '.') ||
            (size == 2 && text[from] == '.' && text[from + 1] == '.')) return false
        for (index in from until end) {
            val char = text[index]
            if (char == '\\' || char.code < 32 || char.code == 127) return false
        }
        return true
    }

    private inline fun visitSegments(path: String, visit: (Int, Int) -> Unit): Boolean {
        if (path.length !in 1..4096 || path[0] != '/') return false
        if (path.length == 1) return true
        var start = 1
        var count = 0
        while (true) {
            val slash = path.indexOf('/', start)
            val end = if (slash < 0) path.length else slash
            if (++count > MAX_SEGMENTS || !safeSegment(path, start, end)) return false
            visit(start, end)
            if (end == path.length) return true
            start = end + 1
        }
    }

    /** An exact root or a descendant on a segment boundary, with every segment validated. */
    fun contains(root: String, path: String): Boolean =
        root.length > 1 && path.startsWith(root) &&
            (path.length == root.length || path[root.length] == '/') &&
            visitSegments(path) { _, _ -> }

    fun containsDescendant(root: String, path: String): Boolean =
        path.length > root.length && contains(root, path)

    /** The segments of [path] below [root], when [path] is inside the root or equals it. */
    fun below(root: String, path: String): List<String>? {
        if (!contains(root, path)) return null
        return if (path.length == root.length) emptyList() else path.substring(root.length + 1).split('/')
    }

    /** True when either root contains the other, so the two rules could disagree about one path. */
    fun overlaps(a: String, b: String): Boolean = contains(a, b) || contains(b, a)
}

/** A folder this device can read; the Android adapter is [SafMappedTree]. */
internal interface MappedTree {
    /** The chosen folder itself, or null when it can no longer be read (access removed, share gone). */
    fun root(): Node?
    /** A provider may bind a platform cancellation signal to this directory operation. */
    fun forDirectoryRead(read: ProviderReadLane.Read): MappedTree? = null
    fun children(folder: Node, rowLimit: Int, checkActive: () -> Unit = {}): Listing
    /**
     * For a place whose folders cannot be [listed]: what one exact [name] in [folder] is, or null when nothing is there.
     * [leaf] is false for a folder on the way to a file.
     */
    fun exact(folder: Node, name: String, leaf: Boolean): Node? = throw IOException(tr("remote_path_mapping.its_folders_are_listed_instead",
        "Its folders are listed instead"))
    val listed: Boolean get() = true
    /** Open exactly the requested range, or report that a nonzero offset cannot be sought. */
    fun open(file: Node, offset: Long, length: Long): InputStream

    data class Node(val id: String, val name: String, val folder: Boolean, val size: Long?, val uri: String, val mime: String?,
                    /** When the listing itself said it was last changed, in epoch milliseconds. Never asked for separately. */
                    val modified: Long? = null)
    data class Listing(val nodes: List<Node>, val rows: Int, val truncated: Boolean)
    class NonSeekable : IOException()
    /** A bounded listing would have gone past its limit. What was read before it still stands. */
    class Limit(message: String) : IOException(message)
    /** The place answered, and [message] says for the person why its answer cannot be used. */
    class Refused(override val message: String) : IOException(message)
}

/** Why a mapping test or lookup did not prove anything; each names what to check, never a secret. */
internal sealed interface MappingCheck {
    /** [others]: files of the transfer its client has not finished, or that nothing here could prove. */
    data class Verified(val pieces: Int, val files: List<Found>, val others: Int = 0) : MappingCheck
    data class Refused(val reason: Reason, val detail: String? = null) : MappingCheck

    /** One file of the transfer, where it was found on this device. */
    data class Found(val path: String, val node: MappedTree.Node, val payloadSha256: String? = null,
                     val ranges: MappedMediaRanges? = null,
                     val pieceRanges: ((MappedTree, () -> Boolean) -> MediaByteSource)? = null,
                     /** Bytes at the ends of this file in pieces shared with files its client does not have. Nothing can prove them. */
                     val unproven: Long = 0,
                     /** Every byte of this file, each from a whole piece that matches the torrent, except [unproven]. For one receiving app. */
                     val checkedBytes: ((MappedTree, () -> Boolean) -> MediaByteSource)? = null) {
        fun textEligible() = payloadSha256 != null && !node.folder &&
            (node.size ?: 0L) in 1L..LocalFileInspection.MAX_PREVIEW_BYTES.toLong() &&
            path.substringAfterLast('.', "").lowercase(java.util.Locale.ROOT) in
                setOf("txt", "nfo", "md", "srt", "vtt", "ass", "cue", "sfv", "sha1", "sha256", "md5")

        fun pictureEligible() = payloadSha256 != null && !node.folder && PicturePreview.eligible(path, node.size ?: 0L)

        fun mediaEligible() = payloadSha256 != null && !node.folder && (node.size ?: 0L) in 1L..RemotePathMapper.MAX_SAMPLE_BYTES &&
            path.substringAfterLast('.', "").lowercase(java.util.Locale.ROOT) in LocalCompletedMediaFiles.INSPECTABLE
    }

    enum class Reason {
        BAD_ROOT, NOT_UNDER_ROOT, NOT_COMPLETE, SOME_FILES, NO_FOLDER_REPORTED, NO_METAINFO, METAINFO_MISMATCH,
        FOLDER_UNAVAILABLE, MISSING, ONLY_DIFFERENT_CASE, AMBIGUOUS, SIZE_DIFFERS, HASH_DIFFERS, READ_FAILED,
        READ_LIMIT, DIRECTORY_BUSY, DIRECTORY_TIMEOUT,
        /** The place did not accept the account. */
        SIGN_IN,
        /** The detail is the whole explanation. */
        PLACE
    }
}

internal object RemotePathMapper {
    /** Pieces read per check: the first, the last, and the one holding each file's middle byte, up to this many. */
    const val MAX_PIECES = 16
    const val MAX_PROVIDER_ROWS = 50_000
    const val MAX_SAMPLE_BYTES = 128L * 1024 * 1024
    /** Larger pieces are never held whole; see [checkedReader]. */
    const val MAX_HELD_PIECE = 16L * 1024 * 1024
    const val MAX_STREAM_SKIP_BYTES = 16L * 1024 * 1024
    private const val DIRECTORY_BUDGET_MILLIS = 20_000L
    private val directoryCalls = ProviderReadLane(2)

    private class ReadLimit : IOException()
    private class DirectoryFailure(val reason: MappingCheck.Reason) : IOException()

    private suspend fun <T> readDirectory(
        deadline: TimeMark, tree: MappedTree, read: (MappedTree, () -> Unit) -> T
    ): T {
        val remaining = (-deadline.elapsedNow()).inWholeMilliseconds
        if (remaining <= 0) throw DirectoryFailure(MappingCheck.Reason.DIRECTORY_TIMEOUT)
        val result = withTimeoutOrNull(remaining) {
            directoryCalls.execute { control ->
                // Wrap nullable results so a missing folder is distinct from timeout.
                Result.success(read(tree.forDirectoryRead(control) ?: tree, control.checkActive))
            } ?: throw DirectoryFailure(MappingCheck.Reason.DIRECTORY_BUSY)
        } ?: throw DirectoryFailure(MappingCheck.Reason.DIRECTORY_TIMEOUT)
        return result.getOrThrow()
    }

    private class DirectoryReads(private val tree: MappedTree) {
        private var remaining = MAX_PROVIDER_ROWS
        private val byFolder = HashMap<String, Map<String, List<MappedTree.Node>>>()

        /** Everything in [folder] with exactly [name], or with another case of it where the folder can be listed. */
        suspend fun named(folder: MappedTree.Node, name: String, leaf: Boolean, deadline: TimeMark): List<MappedTree.Node> {
            if (!tree.listed) return exact.getOrPut(folder.id + "/" + name) {
                readDirectory(deadline, tree) { source, _ -> listOfNotNull(source.exact(folder, name, leaf)) } }
            val names = boundedChildren(folder, deadline)
            return names[name] ?: names.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value.orEmpty()
        }

        private val exact = HashMap<String, List<MappedTree.Node>>()

        suspend fun boundedChildren(folder: MappedTree.Node, deadline: TimeMark): Map<String, List<MappedTree.Node>> =
            byFolder[folder.id] ?: readDirectory(deadline, tree) { source, checkActive ->
                children(folder, checkActive, source)
            }

        fun children(folder: MappedTree.Node, checkActive: () -> Unit, source: MappedTree = tree): Map<String, List<MappedTree.Node>> =
            byFolder.getOrPut(folder.id) {
                if (remaining == 0) throw ReadLimit()
                val listing = source.children(folder, remaining, checkActive)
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
     * device's copy and must match the torrent's own piece digests, so every file of a
     * smaller torrent is tested by its own bytes. [registered] is the full identity of a
     * job the client lists with a v2 hash; its torrent must carry exactly that identity.
     * With [files], the client's own list, a transfer with unfinished or skipped files is checked for its finished
     * ones, and files the client renamed are looked for under their present names.
     * Reads only; nothing on the remote client or in the folder is changed.
     */
    /** Why a read failed, when the place itself said so. */
    private fun refusal(error: IOException, otherwise: MappingCheck.Reason, detail: String? = null) = when (error) {
        is MappedTree.Refused -> refuse(MappingCheck.Reason.PLACE, error.message)
        is io.github.gamesbyian.chunks.storage.WebDavDelivery.SignInRefused, is net.schmizz.sshj.userauth.UserAuthException ->
            refuse(MappingCheck.Reason.SIGN_IN)
        else -> refuse(otherwise, detail)
    }

    suspend fun check(remoteRoot: String, tree: MappedTree, torrent: ClientTorrent, metainfo: ByteArray?,
                      directoryBudgetMillis: Long = DIRECTORY_BUDGET_MILLIS, allPieces: Boolean = false,
                      selected: MappingCheck.Found? = null, registered: io.github.gamesbyian.chunks.model.TorrentIdentity? = null,
                      files: List<ClientFile>? = null, only: Int? = null, allPiecesLimit: Long = MAX_SAMPLE_BYTES,
                      current: () -> Boolean = { true }): MappingCheck =
        checkDeclared(remoteRoot, tree, torrent, directoryBudgetMillis, allPieces, selected, files, only,
            allPiecesLimit, current, metainfo?.let { bytes -> { parseDefinition(bytes, torrent.hash, registered) } })

    private fun parseDefinition(
        bytes: ByteArray, hash: String, registered: io.github.gamesbyian.chunks.model.TorrentIdentity?
    ): MappedPieces? = try {
        if (registered == null) MappedPieces.v1(bytes, hash)
        else TorrentMetainfoReader.inspectV2(bytes).takeIf { it.identity == registered }?.let(MappedPieces::v2)
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: IllegalArgumentException) { null }
      catch (_: IllegalStateException) { null }
      catch (_: ArithmeticException) { null }

    suspend fun checkRecovery(
        remoteRoot: String, tree: MappedTree, torrent: ClientTorrent, definition: MappedPieces.V1Review,
        allPieces: Boolean = false, selected: MappingCheck.Found? = null, files: List<ClientFile>? = null,
        only: Int? = null, allPiecesLimit: Long = MAX_SAMPLE_BYTES, current: () -> Boolean
    ): MappingCheck =
        checkDeclared(remoteRoot, tree, torrent, DIRECTORY_BUDGET_MILLIS, allPieces, selected,
            files, only, allPiecesLimit, current) { definition.forTopic(torrent.hash) }

    private suspend fun checkDeclared(
        remoteRoot: String, tree: MappedTree, torrent: ClientTorrent, directoryBudgetMillis: Long,
        allPieces: Boolean, selected: MappingCheck.Found?, files: List<ClientFile>?, only: Int?,
        allPiecesLimit: Long, current: () -> Boolean, declare: (() -> MappedPieces?)?
    ): MappingCheck {
        val root = RemotePaths.normalRoot(remoteRoot) ?: return refuse(MappingCheck.Reason.BAD_ROOT)
        if (torrent.runState == ClientRunState.CHECKING || torrent.totalBytes == null ||
            files == null && torrent.completedBytes != torrent.totalBytes) return refuse(MappingCheck.Reason.NOT_COMPLETE)
        val directory = torrent.downloadDirectory ?: return refuse(MappingCheck.Reason.NO_FOLDER_REPORTED)
        val below = RemotePaths.below(root, directory) ?: return refuse(MappingCheck.Reason.NOT_UNDER_ROOT, directory)
        if (declare == null) return refuse(MappingCheck.Reason.NO_METAINFO)
        val declared = declare()
        val finished = declared != null && declared.payload == torrent.totalBytes && torrent.completedBytes == torrent.totalBytes
        if (declared == null || !finished && files == null) return refuse(MappingCheck.Reason.METAINFO_MISMATCH)
        val listed = clientFiles(declared.layout, files.orEmpty().map { it.copy(path = it.path.removePrefix(directory.trimEnd('/') + "/")) })
        val pieces = declared.named(listed.mapValues { it.value.first })
        // Which entries this check is about. A finished job has all of them.
        val complete = pieces.layout.indices.filter { !pieces.layout[it].padding && (finished || listed[it]?.second == true) }.toSet()
        val target = only?.let { index ->
            (listed.entries.singleOrNull { it.value.third == index }?.key ?: return refuse(MappingCheck.Reason.METAINFO_MISMATCH))
                .also { if (it !in complete) return refuse(MappingCheck.Reason.NOT_COMPLETE) }
        }
        // One file is proven with the finished files it shares pieces with. No other is looked for.
        val ready = complete.filterTo(HashSet()) { target == null || it == target || pieces.sharesPiece(it, target) }
        val whole = finished && target == null
        if (!whole) {
            if (ready.isEmpty()) return refuse(MappingCheck.Reason.NOT_COMPLETE)
            if (allPieces) return refuse(MappingCheck.Reason.SOME_FILES)
        }
        if (allPieces && pieces.payload !in 1..allPiecesLimit) return refuse(MappingCheck.Reason.READ_LIMIT)
        val layout = pieces.layout
        val pieceLength = pieces.pieceLength
        val total = pieces.total

        val operation = currentCoroutineContext()
        val directoryDeadline = TimeSource.Monotonic.markNow() + directoryBudgetMillis.milliseconds
        val directories = DirectoryReads(tree)
        val start = try { readDirectory(directoryDeadline, tree) { source, _ -> source.root() }?.takeIf { it.folder } }
            catch (error: DirectoryFailure) { return refuse(error.reason) }
            catch (error: IOException) { return refusal(error, MappingCheck.Reason.FOLDER_UNAVAILABLE) } catch (_: SecurityException) { null }
            ?: return refuse(MappingCheck.Reason.FOLDER_UNAVAILABLE)

        // Resolve every real file first, by exact name at each level, and compare sizes.
        suspend fun resolve(file: io.github.gamesbyian.chunks.rpc.TorrentMetainfoFile): Pair<MappedTree.Node?, MappingCheck?> {
            fun no(answer: MappingCheck) = null to answer
            val parts = below + file.path.split('/')
            if (!parts.all(RemotePaths::safeSegment)) return no(refuse(MappingCheck.Reason.METAINFO_MISMATCH))
            var at = start
            for ((i, part) in parts.withIndex()) {
                val last = i == parts.lastIndex
                val list = try { directories.named(at, part, last, directoryDeadline) }
                    catch (_: ReadLimit) { return no(refuse(MappingCheck.Reason.READ_LIMIT)) }
                    catch (error: DirectoryFailure) { return no(refuse(error.reason)) }
                    catch (error: IOException) { return no(refusal(error, MappingCheck.Reason.READ_FAILED, describe(parts.take(i)))) }
                    catch (_: SecurityException) { return no(refuse(MappingCheck.Reason.FOLDER_UNAVAILABLE)) }
                val exact = list.filter { it.name == part }
                at = when {
                    exact.size > 1 -> return no(refuse(MappingCheck.Reason.AMBIGUOUS, describe(parts.take(i + 1))))
                    exact.size == 1 && exact[0].folder != last -> exact[0]
                    exact.isEmpty() && list.isNotEmpty() ->
                        return no(refuse(MappingCheck.Reason.ONLY_DIFFERENT_CASE, describe(parts.take(i + 1))))
                    else -> return no(refuse(MappingCheck.Reason.MISSING, describe(parts.take(i + 1))))
                }
            }
            return if (at.size != file.sizeBytes) no(refuse(MappingCheck.Reason.SIZE_DIFFERS, file.path)) else at to null
        }
        val nodes = ArrayList<MappedTree.Node?>()
        for ((index, file) in layout.withIndex()) {
            if (index !in ready) { nodes += null; continue }
            operation.ensureActive()
            val (node, refused) = resolve(file)
            if (refused != null) {
                // A neighbour that is gone here leaves only the shared ends of the one file unproven.
                if (target == null || index == target) return refused
                ready -= index
            }
            nodes += node
        }
        val found = layout.indices.filter { it in ready }.mapTo(ArrayList()) { index ->
            val unproven = if (whole) 0L else pieces.unproven(index, ready).sumOf { pieces.overlap(index, it) }
            MappingCheck.Found(layout[index].path, requireNotNull(nodes[index]), unproven = unproven)
        }

        // Then read the chosen pieces across file boundaries; padding files are zeros.
        val count = pieces.count
        val checkedBytes = HashMap<String, (MappedTree, () -> Boolean) -> MediaByteSource>()
        for ((index, entry) in layout.withIndex()) {
            val start = pieces.fileStart(index)
            if (index in ready && pieces.handoffReadable()) checkedBytes[entry.path] = { provider, allowed ->
                pieces.checkedReader(start, entry.sizeBytes, allowed, { !whole && pieces.lacks(it, ready) }) { from, length, sum, into, check ->
                    readRange(provider, pieces, nodes, from, length, sum, null, into, check)
                }
            }
        }
        if (allPieces || selected != null) {
            var first = 0
            var after = count
            if (selected != null) {
                // Include every byte of the boundary pieces even when they start or finish in siblings.
                if (allPieces || found.singleOrNull { it.path == selected.path }?.node != selected.node ||
                    (selected.node.size ?: 0) <= 0) return refuse(MappingCheck.Reason.METAINFO_MISMATCH)
                if (found.single { it.path == selected.path }.unproven > 0) return refuse(MappingCheck.Reason.SOME_FILES)
                val index = layout.indexOfFirst { !it.padding && it.path == selected.path }
                val startByte = pieces.fileStart(index)
                first = (startByte / pieceLength).toInt()
                after = ((startByte + layout[index].sizeBytes - 1) / pieceLength).toInt() + 1
            }
            val from = first * pieceLength
            val end = if (after == count) total else after * pieceLength
            if (pieces.realBytes(from, end) !in 1..allPiecesLimit) return refuse(MappingCheck.Reason.READ_LIMIT)
            val matches = try {
                verifySpan(tree, nodes, pieces, first, from, end, selected, current)
            } catch (_: IOException) { return refuse(MappingCheck.Reason.READ_FAILED) }
              catch (_: SecurityException) { return refuse(MappingCheck.Reason.FOLDER_UNAVAILABLE) }
            operation.ensureActive()
            if (!current()) return refuse(MappingCheck.Reason.FOLDER_UNAVAILABLE)
            return if (matches != null) MappingCheck.Verified(after - first,
                matches.map { it.copy(checkedBytes = checkedBytes[it.path]) }) else refuse(MappingCheck.Reason.HASH_DIFFERS)
        }
        val middles = ArrayList<Int>()
        val unproved = HashSet<String>()
        for ((index, file) in layout.withIndex()) {
            val middle = ((pieces.fileStart(index) + file.sizeBytes / 2) / pieceLength).toInt()
            if (index in ready && file.sizeBytes > 0 && (target == null || index == target)) {
                val provable = if (whole || !pieces.lacks(middle, ready)) middle
                    else pieces.span(index)?.firstOrNull { !pieces.lacks(it, ready) }
                if (provable != null) middles += provable else unproved += file.path
            }
        }
        found.removeAll { it.path in unproved || target != null && it.path != layout[target].path }
        val sampleLimit = minOf(MAX_PIECES, (MAX_SAMPLE_BYTES / pieceLength).coerceAtLeast(1).toInt())
        val chosen = ((if (whole) listOf(0, count - 1) else emptyList()) + middles).distinct().take(sampleLimit).sorted()
        if (chosen.isEmpty()) return refuse(MappingCheck.Reason.SOME_FILES)
        if (chosen.sumOf { piece -> pieces.realBytes(piece * pieceLength, (piece + 1) * pieceLength) } >
            MAX_SAMPLE_BYTES) return refuse(MappingCheck.Reason.READ_LIMIT)
        val sum = pieces.sum()
        val streamBudget = StreamBudget()
        for (piece in chosen) {
            operation.ensureActive()
            val offset = piece.toLong() * pieceLength
            val length = minOf(pieceLength, total - offset)
            sum.begin(piece)
            try { readRange(tree, pieces, nodes, offset, length, { b, n -> sum.update(b, 0, n) }, streamBudget) { operation.ensureActive() } }
            catch (_: ReadLimit) { return refuse(MappingCheck.Reason.READ_LIMIT) }
            catch (error: IOException) { return refusal(error, MappingCheck.Reason.READ_FAILED) }
            catch (_: SecurityException) { return refuse(MappingCheck.Reason.FOLDER_UNAVAILABLE) }
            if (!sum.matches()) return refuse(MappingCheck.Reason.HASH_DIFFERS)
        }
        operation.ensureActive()
        // Large members cannot use the full-file check. A sample alone never authorizes
        // preview bytes. Re-read and verify each requested piece including shared edges.
        if (target == null && pieceLength in 16384L..SNAPSHOT_BYTES.toLong()) {
            var member = 0
            for ((at, entry) in layout.withIndex()) {
                val origin = pieces.fileStart(at)
                if (at !in ready || entry.path in unproved) continue
                val file = found[member]
                if (entry.sizeBytes > MAX_SAMPLE_BYTES &&
                    entry.path.substringAfterLast('.', "").lowercase(java.util.Locale.ROOT) in LocalCompletedMediaFiles.INSPECTABLE) {
                    val width = pieceLength.toInt()
                    found[member] = file.copy(pieceRanges = { provider, allowed ->
                        VerifiedMediaReader(entry.sizeBytes, origin, total, width, allowed) { index, startByte, size, check ->
                            val block = ByteArray(size)
                            val piece = pieces.sum().apply { begin(index) }
                            readRange(provider, pieces, nodes, startByte, size.toLong(), { b, n -> piece.update(b, 0, n) }, null, block, check)
                            if (!piece.matches() && (whole || !pieces.lacks(index, ready)))
                                throw IOException(tr("common.mapped_piece_changed", "Mapped piece changed"))
                            block
                        }
                    })
                }
                member++
            }
        }
        return MappingCheck.Verified(chosen.size, found.map { it.copy(checkedBytes = checkedBytes[it.path]) },
            layout.count { !it.padding } - found.size)
    }

    /** The pieces an entry has bytes in. */
    private fun MappedPieces.span(index: Int): IntRange? {
        val start = fileStart(index)
        val size = layout[index].sizeBytes
        return if (size == 0L) null else (start / pieceLength).toInt()..((start + size - 1) / pieceLength).toInt()
    }

    private fun MappedPieces.sharesPiece(a: Int, b: Int): Boolean {
        val one = span(a) ?: return false
        val other = span(b) ?: return false
        return one.first <= other.last && other.first <= one.last
    }

    /** Only a file's first and last piece can hold bytes of another one. */
    private fun MappedPieces.unproven(index: Int, ready: Set<Int>): Set<Int> =
        span(index)?.let { listOf(it.first, it.last) }.orEmpty().filterTo(HashSet()) { lacks(it, ready) }

    private fun MappedPieces.overlap(index: Int, piece: Int): Long {
        val start = fileStart(index)
        return minOf(fileEnd(index), (piece + 1) * pieceLength) - maxOf(start, piece * pieceLength)
    }

    /**
     * The client's present name for each torrent file, whether it says that file is finished, and its own number for it. A file is known by
     * its own path. Renamed ones are known by their place, only in a list with every file at its own size.
     */
    private fun clientFiles(layout: List<io.github.gamesbyian.chunks.rpc.TorrentMetainfoFile>,
                            files: List<ClientFile>): Map<Int, Triple<String, Boolean, Int>> {
        fun done(file: ClientFile) = file.sizeBytes > 0 && file.completedBytes == file.sizeBytes
        val real = layout.indices.filter { !layout[it].padding }
        val byPath = files.associateBy { it.path }.takeIf { it.size == files.size } ?: return emptyMap()
        val ordered = files.sortedBy { it.index }
        val paired = when {
            ordered.map { it.sizeBytes } == real.map { layout[it].sizeBytes } -> real.zip(ordered)
            // A client can list the padding too.
            ordered.map { it.sizeBytes } == layout.map { it.sizeBytes } -> real.map { it to ordered[it] }
            else -> emptyList()
        }
        // Some clients leave the torrent's own folder out of every path.
        val bare = real.all { byPath[layout[it].path.substringAfter('/')]?.sizeBytes == layout[it].sizeBytes } &&
            real.any { layout[it].path !in byPath }
        if (paired.isNotEmpty()) return paired.associate { (index, file) ->
            index to Triple(if (bare) layout[index].path else file.path, done(file), file.index) }
        return real.mapNotNull { index ->
            byPath[layout[index].path]?.takeIf { it.sizeBytes == layout[index].sizeBytes }?.let { index to Triple(it.path, done(it), it.index) }
        }.toMap()
    }

    // One sequential read per overlapping document. Only a leading boundary may require seeking.
    private suspend fun verifySpan(
        tree: MappedTree, nodes: List<MappedTree.Node?>, pieces: MappedPieces, first: Int, from: Long, end: Long,
        selected: MappingCheck.Found?, current: () -> Boolean
    ): List<MappingCheck.Found>? {
        val checked = ArrayList<MappingCheck.Found>()
        val member = MessageDigest.getInstance("SHA-256")
        val operation = currentCoroutineContext()
        val buffer = ByteArray(64 * 1024)
        val sum = pieces.sum()
        val pieceLength = pieces.pieceLength
        var piece = first
        var remaining = pieceLength
        sum.begin(piece)
        fun finishPiece(): Boolean {
            if (!sum.matches()) return false
            piece++
            if (piece < pieces.count) sum.begin(piece)
            remaining = pieceLength
            return true
        }
        for ((index, file) in pieces.layout.withIndex()) {
            operation.ensureActive()
            val start = pieces.fileStart(index)
            val position = pieces.fileEnd(index)
            if (selected != null && (position <= from || start >= end)) continue
            if (!current()) throw IOException(tr("common.review_expired", "Review expired"))
            val readStart = maxOf(start, from)
            var left = minOf(position, end) - readStart
            val capture = !file.padding && (selected == null || file.path == selected.path)
            val ranges = if (capture && left > SNAPSHOT_BYTES) MappedMediaRanges() else null
            if (capture && left != file.sizeBytes) throw IOException(tr("remote_path_mapping.incomplete_member", "Incomplete member"))
            val stream = if (file.padding || left == 0L) null else tree.open(requireNotNull(nodes[index]), readStart - start, left)
            stream.use { input ->
                if (input == null) buffer.fill(0)
                while (left > 0) {
                    operation.ensureActive()
                    if (!current()) throw IOException(tr("common.review_expired", "Review expired"))
                    val requested = minOf(remaining, left, buffer.size.toLong()).toInt()
                    val count = input?.read(buffer, 0, requested) ?: requested
                    if (count !in 1..requested) throw IOException(tr("remote_path_mapping.short_or_stalled_document",
                        "Short or stalled document"))
                    sum.update(buffer, 0, count)
                    if (capture) member.update(buffer, 0, count)
                    ranges?.append(buffer, count, left == count.toLong())
                    remaining -= count
                    left -= count
                    if (remaining == 0L && !finishPiece()) return null
                }
            }
            if (capture) {
                val digest = member.digest().toHexString()
                checked += MappingCheck.Found(file.path, requireNotNull(nodes[index]), digest, ranges)
            }
        }
        return checked.takeIf { (remaining == pieceLength || finishPiece()) &&
            piece == ((end + pieceLength - 1) / pieceLength).toInt() }
    }

    private class StreamBudget {
        private var remaining = MAX_STREAM_SKIP_BYTES

        fun admitSkip(bytes: Long) {
            if (bytes > remaining) throw ReadLimit()
            remaining -= bytes
        }
    }

    private fun readRange(
        tree: MappedTree, pieces: MappedPieces,
        nodes: List<MappedTree.Node?>, offset: Long, length: Long, sum: ((ByteArray, Int) -> Unit)?,
        streamBudget: StreamBudget?, capture: ByteArray? = null, check: () -> Unit
    ) {
        val buffer = ByteArray(64 * 1024)
        val end = offset + length
        for (index in pieces.firstFileWithBytesAtOrAfter(offset) until pieces.layout.size) {
            val fileStart = pieces.fileStart(index)
            if (fileStart >= end) break
            val from = maxOf(offset, fileStart)
            val to = minOf(end, pieces.fileEnd(index))
            if (from < to) {
                check()
                val node = nodes[index]
                if (node == null) {
                    var left = to - from
                    java.util.Arrays.fill(buffer, 0)
                    while (left > 0) { val n = minOf(left, buffer.size.toLong()).toInt(); sum?.invoke(buffer, n); left -= n }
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
                            if (n !in 1..requested) throw IOException(tr("remote_path_mapping.short_or_stalled_file",
                                "short or stalled file"))
                            if (skip > 0) skip -= n
                            else {
                                sum?.invoke(buffer, n)
                                if (capture != null) buffer.copyInto(capture, (to - offset - left).toInt(), 0, n)
                                left -= n
                            }
                        }
                    }
                }
            }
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
            for ((i, part) in parts.withIndex()) {
                at = (if (tree.listed) directories.children(at, checkActive = {})[part]?.singleOrNull()
                    else tree.exact(at, part, i == parts.lastIndex)) ?: return null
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
            var at = readDirectory(deadline, tree) { source, _ -> source.root() } ?: return false
            for ((i, part) in parts.withIndex()) {
                if (!at.folder || !current()) return false
                at = directories.named(at, part, i == parts.lastIndex, deadline).singleOrNull { it.name == part } ?: return false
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
                bytes.size.toLong() == size || offset + count <= split -> offset.toInt()
                offset >= size - split -> (offset - size + SNAPSHOT_BYTES).toInt()
                else -> throw IOException(tr("remote_path_mapping.header_outside_retained_ranges", "Header outside retained ranges"))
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
        if ((!file.mediaEligible() && !file.textEligible() && !file.pictureEligible()) || !current()) return null
        if (!sameNode(rule, directory, tree, file, current)) return null
        val operation = currentCoroutineContext()
        return try {
            val at = file.node
            val whole = size <= SNAPSHOT_BYTES || file.pictureEligible()
            val bytes = ByteArray(if (whole) size.toInt() else SNAPSHOT_BYTES)
            val digest = MessageDigest.getInstance("SHA-256")
            val scratch = ByteArray(65536)
            tree.open(at, 0, size).use { input ->
                var n = 0
                val end = size.toInt()
                val head = if (whole) end else SNAPSHOT_BYTES / 2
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
            val actual = digest.digest().toHexString()
            if (actual != expected || !current()) return null
            HeaderWindows(size, bytes)
        } catch (_: IOException) { null } catch (_: SecurityException) { null }
    }

    private fun describe(parts: List<String>) = parts.joinToString("/")
    private fun refuse(reason: MappingCheck.Reason, detail: String? = null) = MappingCheck.Refused(reason, detail)

    /** Plain words for a refusal. [detail] is a path the person's own client reported, never a secret. */
    fun explain(check: MappingCheck.Refused): String = when (check.reason) {
        MappingCheck.Reason.BAD_ROOT -> tr("remote_path_mapping.enter_the_clients_folder_as_a_full",
            "Enter the client's folder as a full path, such as /downloads. \"/\" alone is too wide.")
        MappingCheck.Reason.NOT_UNDER_ROOT -> tr("remote_path_mapping.this_transfer_is_in_which_is_not",
            "This transfer is in {detail}, which is not inside the client folder you entered.",
            check.detail)
        MappingCheck.Reason.NOT_COMPLETE -> tr("remote_path_mapping.test_with_a_transfer_that_has_a",
            "Test with a transfer that has a finished file on the client, so its pieces can be checked.")
        MappingCheck.Reason.SOME_FILES -> tr("remote_path_mapping.the_client_does_not_have_every_file",
            "The client does not have every file of this transfer, so this cannot be checked completely.")
        MappingCheck.Reason.NO_FOLDER_REPORTED -> tr("remote_path_mapping.the_client_did_not_report_a_full",
            "The client did not report a full folder for this transfer.")
        MappingCheck.Reason.NO_METAINFO -> tr("remote_path_mapping.the_client_did_not_give_chunks_this",
            "The client did not give Chunks this transfer's torrent, so its pieces cannot be checked.")
        MappingCheck.Reason.METAINFO_MISMATCH -> tr("remote_path_mapping.the_torrent_the_client_gave_does_not",
            "The torrent the client gave does not match this transfer.")
        MappingCheck.Reason.FOLDER_UNAVAILABLE -> tr("remote_path_mapping.chunks_can_no_longer_read_the_folder",
            "Chunks can no longer read the folder you chose. Choose it again, or sign in if it uses SFTP or WebDAV.")
        MappingCheck.Reason.MISSING -> tr("remote_path_mapping.nothing_named_is_in_the_folder_you",
            "Nothing named {detail} is in the folder you chose.",
            check.detail)
        MappingCheck.Reason.ONLY_DIFFERENT_CASE -> tr("remote_path_mapping.exists_only_with_different_capital_letters_chunks",
            "{detail} exists only with different capital letters. Chunks matches names exactly.",
            check.detail)
        MappingCheck.Reason.AMBIGUOUS -> tr("remote_path_mapping.the_folder_you_chose_lists_more_than",
            "The folder you chose lists {detail} more than once.",
            check.detail)
        MappingCheck.Reason.SIZE_DIFFERS -> tr("remote_path_mapping.has_a_different_size_in_the_folder",
            "{detail} has a different size in the folder you chose.",
            check.detail)
        MappingCheck.Reason.HASH_DIFFERS -> tr("remote_path_mapping.the_files_in_the_folder_you_chose",
            "The files in the folder you chose do not match this torrent. It may be a different folder with the same names.")
        MappingCheck.Reason.READ_FAILED -> tr("remote_path_mapping.a_file_in_the_folder_you_chose",
            "A file in the folder you chose could not be read.")
        MappingCheck.Reason.READ_LIMIT -> tr("remote_path_mapping.this_check_needs_more_folder_entries_or",
            "This check needs more folder entries or file data than Chunks can read safely. Try a smaller completed transfer or a " +
            "narrower folder.")
        MappingCheck.Reason.DIRECTORY_BUSY -> tr("remote_path_mapping.earlier_folder_reads_are_still_waiting_for",
            "Earlier folder reads are still waiting for their providers. Try again after they return.")
        MappingCheck.Reason.SIGN_IN -> tr("remote_path_mapping.the_server_refused_the_sign_in_check",
            "The server refused the sign-in. Check the account and password.")
        MappingCheck.Reason.PLACE -> check.detail ?: tr("remote_path_mapping.the_server_did_not_return_the_file",
            "The server did not return the file.")
        MappingCheck.Reason.DIRECTORY_TIMEOUT -> tr("remote_path_mapping.the_folders_provider_took_too_long_to",
            "The folder's provider took too long to list its contents. Check the folder and try again.")
    }
}
