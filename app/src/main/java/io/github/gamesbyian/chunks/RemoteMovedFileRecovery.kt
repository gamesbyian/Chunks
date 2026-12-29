package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.ClientFile
import io.github.gamesbyian.chunks.rpc.ClientFilePriority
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
import io.github.gamesbyian.chunks.storage.SftpReadTree
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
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
        internal val definition: ByteArray,
        internal val copy: MemberCopy? = null,
        val missingFiles: List<String> = emptyList()
    ) {
        val copyPaths get() = copy?.members.orEmpty().map { it.source.id to it.relative.joinToString("/") }
        val copyBytes get() = copy?.members.orEmpty().sumOf { it.source.size ?: 0L }
    }

    internal data class MemberCopy(val stagingRoot: String, val members: List<RecoveryMember>)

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
        val missing = scan.missingOriginalCount(stopped.directory, layout)
        if (missing == 0)
            return@withContext Search(emptyList(), "Files still exist at the reported location. Use Recheck to diagnose them.")
        val candidates = if (missing == layout.size) scan.candidates(stopped, row.name, layout) else emptyList()
        val plans = ArrayList<Plan>()
        var proofBudget = MAX_PAYLOAD
        var exhausted = false
        for ((at, folder) in candidates.withIndex()) {
            if (row.sizeBytes > proofBudget) {
                exhausted = true
                break
            }
            progress("Screening folder ${at + 1} of ${candidates.size}")
            val sample = verify(definition, folder, full = false)
            if (sample is MappingCheck.Refused && sample.reason == MappingCheck.Reason.HASH_DIFFERS) continue
            proofBudget -= row.sizeBytes
            progress("Verifying folder ${at + 1} of ${candidates.size} over SFTP")
            val check = verify(definition, folder, full = true) as? MappingCheck.Verified ?: continue
            plans += Plan(stopped, folder, check.pieces, check.files.size, definition)
        }
        val limitNotice = "The search used its full verification budget. Some possible matches remain unchecked."
        if (plans.isNotEmpty() || exhausted) return@withContext Search(plans, limitNotice.takeIf { exhausted })

        val choices = RecoveryMemberChoices(layout, scan.members())
        val sftp = tree as? SftpReadTree
        if (sftp?.supportsRecoveryCopy() != true) {
            val missingNotice = if (choices.missing.isEmpty()) "" else " No size match for ${choices.missing.size} files."
            return@withContext Search(emptyList(),
                "Renamed or scattered files require a pinned OpenSSH connection with server-side copy support.$missingNotice")
        }
        if (choices.missing.isNotEmpty()) {
            val candidatesForPartial = choices.unambiguousMembers()
            val good = mutableListOf<RecoveryMember>()
            var pieces = 0
            for (member in candidatesForPartial) {
                val size = member.source.size ?: continue
                if (size !in 1..proofBudget) continue
                proofBudget -= size
                val proof = verifyIndependentMember(stopped, definition, member) ?: continue
                pieces += proof.pieces
                good += member
            }
            if (good.isEmpty()) return@withContext Search(emptyList(),
                "No independently verified file can be restored. Missing size matches: ${choices.missing.take(5).joinToString()}.")
            val restored = good.mapTo(hashSetOf()) { it.relative }
            val missingFiles = layout.filter { it.first !in restored }.map { it.first.joinToString("/") }
            return@withContext copyPlan(stopped, definition, good, pieces, missingFiles)
        }
        val limit = minOf(16, (proofBudget / row.sizeBytes).toInt())
        if (!choices.within(limit)) return@withContext Search(emptyList(),
            "Too many size matches for a complete, bounded check. Narrow the authorized search folder.")
        var attempt = 0
        var verifiedPieces = 0
        val matched = choices.verified { members ->
            progress("Checking file combination ${++attempt}")
            val proof = verifyMembers(stopped, definition, members) as? MappingCheck.Verified
            if (proof != null) verifiedPieces = proof.pieces
            proof != null
        }
        if (matched.size > 1) return@withContext Search(emptyList(),
            "More than one complete layout passed verification. Narrow the search folder before restoring.")
        val members = matched.singleOrNull() ?: return@withContext Search(emptyList(),
            "No complete file combination matched the torrent. The size matches could not prove a restore.")
        copyPlan(stopped, definition, members, verifiedPieces)
    }

    private fun copyPlan(stopped: RTorrentFolder, definition: ByteArray, members: List<RecoveryMember>, pieces: Int,
                         missingFiles: List<String> = emptyList()): Search {
        val staging = "$root/.chunks-recovery-${UUID.randomUUID()}"
        val folder = if (stopped.multiFile) "$staging/${row.name}" else staging
        return Search(listOf(Plan(stopped, folder, pieces, members.size, definition, MemberCopy(staging, members), missingFiles)), null)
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
        return RemotePathMapper.check(root, tree, expected(base), definition, allPieces = full,
            allPiecesLimit = MAX_PAYLOAD, current = authorized)
    }

    private fun expected(base: String) = ClientTorrent(row.hash, row.name, ClientRunState.STOPPED,
        row.sizeBytes, row.sizeBytes, null, null, base)

    private suspend fun verifyMembers(stopped: RTorrentFolder, definition: ByteArray, members: List<RecoveryMember>): MappingCheck {
        val virtual = RecoveryMemberTree(root, tree, members, row.name.takeIf { stopped.multiFile })
        return RemotePathMapper.check(root, virtual, expected(root), definition, allPieces = true,
            allPiecesLimit = MAX_PAYLOAD, current = authorized)
    }

    /** A partial repair only stages files whose every byte can be verified without absent neighbours. */
    private suspend fun verifyIndependentMember(stopped: RTorrentFolder, definition: ByteArray,
                                                member: RecoveryMember): MappingCheck.Verified? {
        val size = member.source.size ?: return null
        val path = (listOfNotNull(row.name.takeIf { stopped.multiFile }) + member.relative).joinToString("/")
        val files = listOf(ClientFile(0, path, size, size, ClientFilePriority.NORMAL))
        val virtual = RecoveryMemberTree(root, tree, listOf(member), row.name.takeIf { stopped.multiFile })
        val expected = expected(root).copy(completedBytes = 0)
        val initial = RemotePathMapper.check(root, virtual, expected, definition, only = 0, files = files, current = authorized)
        val found = (initial as? MappingCheck.Verified)?.files?.singleOrNull()?.takeIf { it.unproven == 0L } ?: return null
        return RemotePathMapper.check(root, virtual, expected, definition, only = 0, selected = found,
            files = files, current = authorized) as? MappingCheck.Verified
    }

    private suspend fun copyMembers(plan: Plan, copy: MemberCopy, progress: (String) -> Unit): Boolean {
        val sftp = tree as? SftpReadTree ?: return false
        if (!sftp.supportsRecoveryCopy() ||
            (if (plan.missingFiles.isEmpty()) verifyMembers(plan.old, plan.definition, copy.members) !is MappingCheck.Verified
             else copy.members.any { verifyIndependentMember(plan.old, plan.definition, it) == null }) ||
            !authorized() || editor.read() != plan.old) return false
        // Copy into one new private directory. No replacement, deletion or retry on uncertain writes.
        val coroutine = currentCoroutineContext()
        val mayWrite = { coroutine.isActive && authorized() }
        val directories = hashSetOf(copy.stagingRoot)
        sftp.createRecoveryDirectory(copy.stagingRoot, mayWrite)
        if (plan.old.multiFile) {
            sftp.createRecoveryDirectory(plan.folder, mayWrite)
            directories += plan.folder
        }
        for ((index, member) in copy.members.withIndex()) {
            progress("Copying verified file ${index + 1} of ${copy.members.size} on the server")
            var parent = plan.folder
            for (segment in member.relative.dropLast(1)) {
                parent += "/$segment"
                if (directories.add(parent)) sftp.createRecoveryDirectory(parent, mayWrite)
            }
            sftp.copyRecoveryMember(member.source, "$parent/${member.relative.last()}", copy.stagingRoot,
                requireNotNull(member.source.size), mayWrite)
        }
        // The partial layout gets its independent full native readback in the stopped recheck below.
        return plan.missingFiles.isNotEmpty() || verify(plan.definition, plan.folder, full = true) is MappingCheck.Verified
    }

    /** Never Start on acknowledgement, timeout, a changed registration or partial verification. */
    suspend fun restore(plan: Plan, start: Boolean, progress: (String) -> Unit = {}): RestoreResult =
        withContext(RemoteWriteOwnerFence(authorized)) { restoreReviewed(plan, start, progress) }

    private suspend fun restoreReviewed(plan: Plan, start: Boolean, progress: (String) -> Unit): RestoreResult {
        val layout = definitionLayout(plan.definition) ?: return RestoreResult("The reviewed definition changed.")
        if (start && plan.missingFiles.isNotEmpty()) return RestoreResult("A partial restore must stay stopped.")
        val copy = plan.copy
        val missing = if (authorized()) RecoveryDirectoryScan(tree, root, authorized).missingOriginalCount(plan.old.directory, layout) else 0
        if (!authorized() || editor.read() != plan.old || missing == 0 ||
            copy == null && (missing != layout.size || verify(plan.definition, plan.folder, full = false) !is MappingCheck.Verified))
            return RestoreResult("The original location or candidate changed. Search again.")
        if (copy != null) {
            try {
                if (!copyMembers(plan, copy, progress))
                    return RestoreResult("Could not verify a complete copied layout. The transfer stayed in its original location. Check ${copy.stagingRoot} for any copies.")
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (_: IOException) {
                return RestoreResult("The copy did not finish. Original files were kept. Check ${copy.stagingRoot} for any copies before trying again.")
            }
        }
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
            awaitVerifiedMap(moved, plan.pieces, plan.missingFiles.isEmpty(),
                unchecked || submitted is RemoteHashRecheckOutcome.HashingObserved)
        }
        if (verified == null) return RestoreResult("Folder changed. Verification is unconfirmed. Check the transfer before starting.")
        if (!authorized()) return RestoreResult("File-access permission ended. Refresh before starting.")
        if (plan.missingFiles.isNotEmpty()) return RestoreResult(
            "Partial restore kept stopped. rTorrent verified $verified pieces. Still missing or unverified: " +
                plan.missingFiles.take(8).joinToString() + if (plan.missingFiles.size > 8) " and others." else ".")
        if (!start) return RestoreResult("Files verified. Transfer kept stopped.", complete = true)
        if (!authorized() || remote.transferFolder(row) != moved) return RestoreResult("Files verified. Start permission or registration changed.")
        return when (remote.setStarted(row.hash, true)) {
            LifecycleOutcome.Verified(true) -> RestoreResult("Files verified and transfer started.", complete = true)
            else -> RestoreResult("Files verified. Start is unconfirmed. Refresh before taking further action.")
        }
    }

    private suspend fun awaitVerifiedMap(moved: RTorrentFolder, pieces: Int, complete: Boolean, freshBitfield: Boolean): Int? {
        var witnessed = freshBitfield
        while (authorized()) {
            currentCoroutineContext().ensureActive()
            when (remote.observeHashRecheck(row.hash, row.name, moved.directory)) {
                io.github.gamesbyian.chunks.rpc.RemoteHashRecheckObservation.Checking -> witnessed = true
                io.github.gamesbyian.chunks.rpc.RemoteHashRecheckObservation.Queued -> Unit
                io.github.gamesbyian.chunks.rpc.RemoteHashRecheckObservation.NotChecking -> {
                    if (witnessed && remote.transferFolder(row) == moved) {
                        val map = remote.readPieceMap(row.hash)
                        if (map != null && remote.transferFolder(row) == moved) {
                            val downloaded = map.ranges.sumOf { it.downloaded }
                            return downloaded.takeIf { it == pieces && (!complete || map.pieceCount == pieces) }
                        }
                    }
                }
                else -> return null
            }
            delay(750)
        }
        return null
    }

    private companion object { const val MAX_PAYLOAD = 8L * 1024 * 1024 * 1024 }
}

internal class RecoveryDirectoryScan(private val tree: MappedTree, private val root: String, private val allowed: () -> Boolean) {
    private val cache = HashMap<String, Map<String, MappedTree.Node>>()
    private var rows = 20_000

    suspend fun missingOriginalCount(directory: String, files: List<Pair<List<String>, Long>>): Int {
        val relative = RemotePaths.below(root, directory) ?: return 0
        val base = descend(start(), relative) ?: return files.size
        return files.count { (parts, _) -> descend(base, parts) == null }
    }

    suspend fun members(): List<MappedTree.Node> {
        val queue = ArrayDeque<Pair<MappedTree.Node, Int>>()
        queue.add(start() to 0)
        val files = ArrayList<MappedTree.Node>()
        while (queue.isNotEmpty()) {
            val (folder, depth) = queue.removeFirst()
            for (child in listed(folder).values) {
                if (child.name.startsWith(".chunks-recovery-") || child.mime == io.github.gamesbyian.chunks.storage.RECOVERY_SFTP_LINK)
                    continue
                if (child.folder && depth < 6) queue.add(child to depth + 1)
                else if (!child.folder && child.size != null) files += child
            }
        }
        return files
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
            if (depth < 6) for (child in children.values.sortedBy { it.name }) {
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
