package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import io.github.gamesbyian.chunks.rpc.LifecycleOutcome
import io.github.gamesbyian.chunks.rpc.RTorrentFolder
import io.github.gamesbyian.chunks.rpc.RTorrentFolderEditor
import io.github.gamesbyian.chunks.rpc.RTorrentPieceStates
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.rpc.RemoteHashRecheckOutcome
import io.github.gamesbyian.chunks.rpc.RemoteTransfer
import io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence
import io.github.gamesbyian.chunks.rpc.SettingEditOutcome
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Bounded, read-only search in a freshly authorized filesystem root. No guessed provider paths. */
internal class RemoteMovedFileRecovery(
    private val remote: RTorrentRemote, private val row: RemoteTransfer, private val root: String,
    private val tree: MappedTree, private val authorized: () -> Boolean
) {
    private val editor = RTorrentFolderEditor(remote, row)

    class Plan internal constructor(
        val old: RTorrentFolder, val folder: String, val pieces: Int, val files: Int,
        internal val definition: ByteArray
    )

    data class Search(val plans: List<Plan>, val message: String?)
    data class RestoreResult(val message: String, val complete: Boolean = false)

    suspend fun search(progress: (String) -> Unit = {}): Search = withContext(Dispatchers.IO) {
        if (!authorized() || !tree.listed || remote.version() !in RTorrentPieceStates.versions)
            return@withContext Search(emptyList(), "This client or file connection cannot search for moved files.")
        val stopped = editor.read()?.takeIf { it.stopped && RemotePaths.below(root, it.directory) != null }
            ?: return@withContext Search(emptyList(), "The exact stopped transfer is not in this authorized folder.")
        val definition = remote.readOriginalMetainfo(row.hash)
            ?: return@withContext Search(emptyList(), "The original torrent definition is unavailable.")
        val layout = definitionLayout(definition)
            ?: return@withContext Search(emptyList(), "This torrent’s layout is outside the supported recovery limits.")
        val scan = RecoveryDirectoryScan(tree, root, authorized)
        if (!scan.missingOriginal(stopped.directory, layout))
            return@withContext Search(emptyList(), "Files still exist at the reported location. Use Recheck to diagnose them.")
        val candidates = scan.candidates(stopped, row.name, layout)
        val plans = ArrayList<Plan>()
        var proofBudget = MAX_PAYLOAD
        for ((at, folder) in candidates.withIndex()) {
            if (row.sizeBytes > proofBudget) break
            proofBudget -= row.sizeBytes
            progress("Checking candidate ${at + 1} of ${candidates.size}")
            val check = verify(definition, folder, full = true) as? MappingCheck.Verified ?: continue
            plans += Plan(stopped, folder, check.pieces, check.files.size, definition)
        }
        Search(plans, when {
            plans.isNotEmpty() -> null
            candidates.isEmpty() -> "No matching folder in the bounded search. Renamed or scattered files need a separate repair."
            else -> "No candidate passed the complete torrent check."
        })
    }

    private fun definitionLayout(definition: ByteArray): List<Pair<List<String>, Long>>? {
        val preview = TorrentMetainfoReader.preview(definition)
        if (!preview.infoHashV1.equals(row.hash, true) || preview.name != row.name ||
            preview.sizeBytes != row.sizeBytes || preview.sizeBytes !in 1..MAX_PAYLOAD) return null
        if (preview.files.isEmpty()) return listOf(listOf(preview.name) to preview.sizeBytes)
        return preview.files.filterNot { it.padding }.map {
            it.path.substringAfter('/').split('/') to it.sizeBytes
        }.takeIf { it.size in 1..256 && it.all { (parts, _) -> parts.all(RemotePaths::safeSegment) } }
    }

    /** The exact definition describes the completed layout to prove, regardless of the broken job's counter. */
    private suspend fun verify(definition: ByteArray, folder: String, full: Boolean): MappingCheck {
        val multi = TorrentMetainfoReader.preview(definition).files.isNotEmpty()
        val base = if (multi) folder.substringBeforeLast('/') else folder
        val expected = ClientTorrent(row.hash, row.name, ClientRunState.STOPPED, row.sizeBytes, row.sizeBytes,
            null, null, base)
        return RemotePathMapper.check(root, tree, expected, definition, allPieces = full,
            allPiecesLimit = MAX_PAYLOAD, current = authorized)
    }

    /** Never Start on acknowledgement, timeout, a changed registration or partial verification. */
    suspend fun restore(plan: Plan, start: Boolean, progress: (String) -> Unit = {}): RestoreResult =
        withContext(RemoteWriteOwnerFence(authorized)) { restoreReviewed(plan, start, progress) }

    private suspend fun restoreReviewed(plan: Plan, start: Boolean, progress: (String) -> Unit): RestoreResult {
        val layout = definitionLayout(plan.definition) ?: return RestoreResult("The reviewed definition changed.")
        if (!authorized() || editor.read() != plan.old ||
            !RecoveryDirectoryScan(tree, root, authorized).missingOriginal(plan.old.directory, layout) ||
            verify(plan.definition, plan.folder, full = false) !is MappingCheck.Verified)
            return RestoreResult("The original location or candidate changed. Search again.")
        // A stopped rTorrent job can still be open after a previous check. Its directory setter refuses then.
        if (!authorized() || editor.read() != plan.old) return RestoreResult("The stopped transfer changed. Search again.")
        when (remote.call("d.is_open", listOf(row.hash))) {
            0L -> Unit
            1L -> {
                if (!authorized() || editor.read() != plan.old) return RestoreResult("The stopped transfer changed. Search again.")
                progress("Closing the stopped transfer before changing its folder")
                if (remote.setStarted(row.hash, false) != LifecycleOutcome.Verified(false) ||
                    editor.read() != plan.old || remote.call("d.is_open", listOf(row.hash)) != 0L)
                    return RestoreResult("Could not confirm that the stopped transfer closed. Refresh before trying again.")
            }
            else -> return RestoreResult("Could not read the stopped transfer’s open state. Refresh before trying again.")
        }
        progress("Updating the transfer’s folder")
        val moved = when (val result = editor.set(plan.old, plan.folder, recovery = true, authorized = authorized)) {
            is SettingEditOutcome.Verified -> result.observed
            is SettingEditOutcome.Refused -> return RestoreResult(result.reason)
            is SettingEditOutcome.ChangedSinceReview -> return RestoreResult("The transfer changed. Search again.")
            else -> return RestoreResult("Folder change unconfirmed. Refresh the transfer before taking further action.")
        }
        if (!authorized()) return RestoreResult("Folder changed. File verification was interrupted.")
        // The new directory must have invalidated the old hash check before an idle bitfield can prove anything.
        val unchecked = remote.call("d.is_hash_checked", listOf(row.hash)) == 0L
        progress("Waiting for rTorrent to verify the files")
        if (!authorized()) return RestoreResult("Folder changed. File-access permission ended before recheck.")
        val submitted = remote.requestHashRecheck(row.hash, row.name, moved.directory)
        if (submitted is RemoteHashRecheckOutcome.Uncertain)
            return RestoreResult("Folder changed. Recheck outcome is uncertain. Inspect Recheck status before starting.")
        val verified = withTimeoutOrNull(120_000) {
            awaitVerifiedMap(moved, plan.pieces, unchecked || submitted is RemoteHashRecheckOutcome.HashingObserved)
        } ?: false
        if (!verified) return RestoreResult("Folder changed. Full verification is still unconfirmed. Check the transfer before starting.")
        if (!authorized()) return RestoreResult("File-access permission ended. Refresh the transfer before starting.")
        if (!start) return RestoreResult("Files verified. Transfer kept stopped.", complete = true)
        if (!authorized() || remote.transferFolder(row) != moved) return RestoreResult("Files verified. Start permission or registration changed.")
        return when (remote.setStarted(row.hash, true)) {
            LifecycleOutcome.Verified(true) -> RestoreResult("Files verified and transfer started.", complete = true)
            else -> RestoreResult("Files verified. Start is unconfirmed. Refresh before taking further action.")
        }
    }

    private suspend fun awaitVerifiedMap(moved: RTorrentFolder, pieces: Int, freshBitfield: Boolean): Boolean {
        var witnessed = freshBitfield
        while (authorized()) {
            currentCoroutineContext().ensureActive()
            when (remote.observeHashRecheck(row.hash, row.name, moved.directory)) {
                io.github.gamesbyian.chunks.rpc.RemoteHashRecheckObservation.Checking -> witnessed = true
                io.github.gamesbyian.chunks.rpc.RemoteHashRecheckObservation.Queued -> Unit
                io.github.gamesbyian.chunks.rpc.RemoteHashRecheckObservation.NotChecking -> {
                    if (witnessed && remote.transferFolder(row) == moved) {
                        val map = remote.readPieceMap(row.hash)
                        if (map != null && remote.transferFolder(row) == moved)
                            return map.pieceCount == pieces && map.ranges.all { it.downloaded == it.size }
                    }
                }
                else -> return false
            }
            delay(750)
        }
        return false
    }

    private companion object { const val MAX_PAYLOAD = 8L * 1024 * 1024 * 1024 }
}

internal class RecoveryDirectoryScan(private val tree: MappedTree, private val root: String, private val allowed: () -> Boolean) {
    private val cache = HashMap<String, Map<String, MappedTree.Node>>()
    private var rows = 20_000

    suspend fun missingOriginal(directory: String, files: List<Pair<List<String>, Long>>): Boolean {
        val relative = RemotePaths.below(root, directory) ?: return false
        val base = descend(start(), relative) ?: return true
        // Whole-folder rebind must not strand a member that is still in the old layout.
        return files.none { (parts, _) -> descend(base, parts) != null }
    }

    suspend fun candidates(job: RTorrentFolder, name: String, files: List<Pair<List<String>, Long>>): List<String> {
        val queue = ArrayDeque<Pair<MappedTree.Node, Int>>()
        queue.add(start() to 0)
        val result = ArrayList<String>()
        while (queue.isNotEmpty() && result.size < 6) {
            val (folder, depth) = queue.removeFirst()
            val children = listed(folder)
            val path = folder.id
            val matchesName = if (job.multiFile) folder.name == name else children[name]?.folder == false
            if (path != job.directory && matchesName && job.within(path) == path &&
                files.all { (parts, bytes) -> descend(folder, parts)?.let { !it.folder && it.size == bytes } == true }) result += path
            if (depth < 6) for (child in children.values) {
                if (child.folder && !child.name.startsWith('.') && queue.size < 500) queue.add(child to depth + 1)
            }
        }
        return result
    }

    private fun start(): MappedTree.Node =
        tree.root()?.takeIf { it.folder && it.id == root } ?: throw IOException("Authorized root unavailable")

    private suspend fun descend(base: MappedTree.Node, path: List<String>): MappedTree.Node? {
        var node = base
        for (segment in path) {
            if (!node.folder) return null
            node = listed(node)[segment] ?: return null
            if (node.mime == io.github.gamesbyian.chunks.storage.RECOVERY_SFTP_LINK)
                throw IOException("A symlink obstructs the expected file path")
        }
        return node
    }

    private suspend fun listed(folder: MappedTree.Node): Map<String, MappedTree.Node> {
        val job = currentCoroutineContext()
        fun checkpoint() {
            job.ensureActive()
            if (!allowed()) throw IOException("Recovery permission ended")
        }
        checkpoint()
        return cache.getOrPut(folder.id) {
            if (rows <= 0 || cache.size >= 500) throw IOException("Recovery folder limit reached")
            val page = tree.children(folder, rows, ::checkpoint)
            if (page.truncated || page.rows !in 0..rows) throw IOException("Recovery listing exceeded its bounds")
            rows -= page.rows
            val safe = page.nodes.filter { RemotePaths.safeSegment(it.name) && '/' !in it.name && it.id == folder.id + "/" + it.name }
            if (safe.map { it.name }.toSet().size != safe.size) throw IOException("Ambiguous folder listing")
            safe.associateBy { it.name }
        }
    }
}
