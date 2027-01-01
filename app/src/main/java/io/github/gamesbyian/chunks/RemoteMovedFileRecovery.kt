package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.Units
import java.io.InputStream
import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.ClientFile
import io.github.gamesbyian.chunks.rpc.ClientFilePriority
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.rpc.RemoteTransfer
import io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence
import io.github.gamesbyian.chunks.storage.SftpReadTree
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import io.github.gamesbyian.chunks.l10n.tr
import io.github.gamesbyian.chunks.model.RecoveryFrontier
import io.github.gamesbyian.chunks.model.RecoveryHints
import io.github.gamesbyian.chunks.model.RecoveryRanking

/** Bounded, read-only search in a freshly authorized filesystem root. No guessed provider paths. */
internal class RemoteMovedFileRecovery(
    private val binding: RemoteRecoveryBinding, private val hash: String, private val name: String, private val sizeBytes: Long,
    private val root: String, private val tree: MappedTree, private val budget: Budget = Budget.STANDARD,
    /** What may say where to look first. It changes no limit, proof or permission. */
    private val hints: RecoveryHints = RecoveryHints(),
    private val authorized: () -> Boolean
) {
    constructor(remote: RTorrentRemote, row: RemoteTransfer, root: String, tree: MappedTree, authorized: () -> Boolean) :
        this(RTorrentRecoveryBinding(remote, row), row.hash, row.name, row.sizeBytes, root, tree, Budget.STANDARD, RecoveryHints(), authorized)

    enum class Budget(gib: Long, val timeMillis: Long) {
        STANDARD(8, 180_000), EXTENDED(32, 1_800_000);
        val bytes = gib * 1024 * 1024 * 1024
    }

    class Plan internal constructor(
        val old: RecoveryRegistration, val folder: String, val pieces: Int, val files: Int,
        internal val definition: ByteArray,
        internal val copy: MemberCopy? = null,
        val missingFiles: List<String> = emptyList()
    ) {
        /** The folder that held what was found: a hint for the next search, never for this one. */
        val foundIn: String get() = copy?.members?.firstOrNull()?.source?.id?.substringBeforeLast('/')
            ?: if (old.multiFile) folder.substringBeforeLast('/') else folder
        val copyPaths get() = copy?.members.orEmpty().map { it.source.id to it.relative.joinToString("/") }
        val copyBytes get() = copy?.members.orEmpty().sumOf { it.source.size ?: 0L }
    }

    internal data class MemberCopy(val stagingRoot: String, val members: List<RecoveryMember>)

    data class Search(val plans: List<Plan>, val message: String?)
    data class RestoreResult(val message: String, val complete: Boolean = false, val partial: Boolean = false)

    suspend fun search(progress: (String) -> Unit = {}): Search = withContext(Dispatchers.IO) {
        if (!authorized() || !tree.listed)
            return@withContext Search(emptyList(), tr("remote_moved_file_recovery.this_file_connection_cannot_search_for_moved",
                "This file connection cannot search for moved files."))
        val definition = binding.definition()
            ?: return@withContext Search(emptyList(), tr("remote_moved_file_recovery.the_original_torrent_definition_is_unavailable",
                "The original torrent definition is unavailable."))
        val reviewed = reviewDefinition(definition)
            ?: return@withContext Search(emptyList(), tr("remote_moved_file_recovery.this_torrents_layout_is_outside_the_supported",
                "This torrent’s layout is outside the supported recovery limits."))
        val layout = reviewed.layout
        val stopped = binding.stopped(reviewed.multiFile, name)?.takeIf {
            it.multiFile == reviewed.multiFile && RemotePaths.contains(root, it.directory) &&
                binding.layoutMatches(it, name, layout)
        } ?: return@withContext Search(emptyList(), tr("remote_moved_file_recovery.the_client_could_not_confirm_the_exact",
            "The client could not confirm the exact stopped transfer and its file layout in this authorized folder."))
        val ranking = RecoveryRanking(hints.copy(names = hints.names + name, original = stopped.directory,
            files = layout.map { (parts, size) -> parts.joinToString("/") to size }))
        val scan = RecoveryDirectoryScan(tree, root, authorized, ranking, progress)
        val missing = scan.missingOriginalCount(stopped.directory, layout)
        if (missing == 0)
            return@withContext Search(emptyList(), tr("remote_moved_file_recovery.files_still_exist_at_the_reported_location",
                "Files still exist at the reported location. Use Recheck to diagnose them."))
        val sampleCost = minOf(sizeBytes, reviewed.pieceLength * RemotePathMapper.MAX_PIECES,
            RemotePathMapper.MAX_SAMPLE_BYTES)
        val candidates = if (missing == layout.size) scan.candidates(stopped, name, layout) else emptyList()
        val plans = ArrayList<Plan>()
        var proofBudget = budget.bytes
        var exhausted = false
        for ((at, folder) in candidates.withIndex()) {
            if (sampleCost > proofBudget) {
                exhausted = true
                break
            }
            progress(tr("remote_moved_file_recovery.screening_folder_of",
                "Screening folder {at} of {candidatesCount}",
                at + 1, candidates.size))
            proofBudget -= sampleCost
            val sample = verify(stopped, reviewed.pieces, folder, full = false)
            if (sample is MappingCheck.Refused && sample.reason == MappingCheck.Reason.HASH_DIFFERS) continue
            if (sizeBytes > proofBudget) {
                exhausted = true
                continue
            }
            proofBudget -= sizeBytes
            progress(tr("remote_moved_file_recovery.verifying_folder_of_over_sftp",
                "Verifying folder {at} of {candidatesCount} over SFTP",
                at + 1, candidates.size))
            val check = verify(stopped, reviewed.pieces, folder, full = true, counted(tree, sizeBytes, progress,
                at + 1, candidates.size)) as? MappingCheck.Verified ?: continue
            plans += Plan(stopped, folder, check.pieces, check.files.size, definition)
        }
        val limitNotice = tr("remote_moved_file_recovery.the_search_reached_its_limits_some_possible",
            "The search reached its limits. Some possible matches remain unchecked.")
        if (plans.isNotEmpty() || exhausted)
            return@withContext Search(plans, limitNotice.takeIf { exhausted || scan.limitReached })

        if (scan.limitReached) return@withContext Search(emptyList(), limitNotice)
        val members = scan.members()
        if (scan.limitReached) return@withContext Search(emptyList(), limitNotice)
        val choices = RecoveryMemberChoices(layout, members, ranking)
        val sftp = tree as? SftpReadTree
        if (sftp?.supportsRecoveryCopy() != true) {
            val missingNotice = if (choices.missing.isEmpty()) "" else tr("remote_moved_file_recovery.no_size_match_for_files",
                " No size match for {missingCount} files.",
                choices.missing.size)
            return@withContext Search(emptyList(),
                tr("remote_moved_file_recovery.renamed_or_scattered_files_require_a_pinned",
                    "Renamed or scattered files require a pinned OpenSSH connection with server-side copy support.{missingNotice}",
                    missingNotice))
        }
        if (choices.missing.isNotEmpty()) {
            val candidatesForPartial = choices.unambiguousMembers()
            val good = mutableListOf<RecoveryMember>()
            var pieces = 0
            for (member in candidatesForPartial) {
                val size = member.source.size ?: continue
                if (size !in 1..proofBudget) {
                    if (size > proofBudget) exhausted = true
                    continue
                }
                proofBudget -= size
                val proof = verifyIndependentMember(stopped, reviewed.pieces, member) ?: continue
                pieces += proof.pieces
                good += member
            }
            if (good.isEmpty()) return@withContext Search(emptyList(),
                if (exhausted) limitNotice else
                    tr("remote_moved_file_recovery.no_independently_verified_file_can_be_restored",
                        "No independently verified file can be restored. Missing size matches: {missing}.",
                        choices.missing.take(5).joinToString()))
            val restored = good.mapTo(hashSetOf()) { it.relative }
            val missingFiles = layout.filter { it.first !in restored }.map { it.first.joinToString("/") }
            return@withContext copyPlan(stopped, definition, good, pieces, missingFiles)
                .copy(message = limitNotice.takeIf { exhausted })
        }
        var attempt = 0
        var verifiedPieces = 0
        val checked = choices.search searchCandidates@{ members ->
            if (sampleCost > proofBudget) return@searchCandidates null
            progress(tr("remote_moved_file_recovery.screening_file_combination", "Screening file combination {attempt}", ++attempt))
            proofBudget -= sampleCost
            val sample = verifyMembers(stopped, reviewed.pieces, members, full = false)
            if (sample is MappingCheck.Refused && sample.reason == MappingCheck.Reason.HASH_DIFFERS) return@searchCandidates false
            if (proofBudget < sizeBytes) return@searchCandidates null
            proofBudget -= sizeBytes
            progress(tr("remote_moved_file_recovery.verifying_file_combination_over_sftp",
                "Verifying file combination {attempt} over SFTP",
                attempt))
            val proof = verifyMembers(stopped, reviewed.pieces, members) as? MappingCheck.Verified
            if (proof != null) verifiedPieces = proof.pieces
            proof != null
        }
        if (checked.matches.size > 1) return@withContext Search(emptyList(),
            tr("remote_moved_file_recovery.more_than_one_complete_layout_passed_verification",
                "More than one complete layout passed verification. Narrow the search folder before restoring."))
        if (checked.exhausted) return@withContext Search(emptyList(), limitNotice)
        val matched = checked.matches.singleOrNull() ?: return@withContext Search(emptyList(),
            tr("remote_moved_file_recovery.no_complete_file_combination_matched_the_torrent",
                "No complete file combination matched the torrent. The size matches could not prove a restore."))
        copyPlan(stopped, definition, matched, verifiedPieces)
    }

    private fun copyPlan(stopped: RecoveryRegistration, definition: ByteArray, members: List<RecoveryMember>, pieces: Int,
                         missingFiles: List<String> = emptyList()): Search {
        val staging = "$root/.chunks-recovery-${UUID.randomUUID()}"
        val folder = if (stopped.multiFile) "$staging/${name}" else staging
        return Search(listOf(Plan(stopped, folder, pieces, members.size, definition, MemberCopy(staging, members), missingFiles)), null)
    }

    private data class DefinitionReview(val layout: List<Pair<List<String>, Long>>, val multiFile: Boolean,
                                        val pieces: MappedPieces.V1Review) {
        val pieceLength: Long get() = pieces.preview.pieceLength
    }

    private fun reviewDefinition(definition: ByteArray): DefinitionReview? {
        val pieces = MappedPieces.V1Review.read(definition, hash) ?: return null
        val preview = pieces.preview
        if (preview.name != name ||
            preview.sizeBytes != sizeBytes || preview.sizeBytes !in 1..budget.bytes) return null
        if (preview.files.isEmpty())
            return DefinitionReview(listOf(listOf(preview.name) to preview.sizeBytes), false, pieces)
        val layout = preview.files.filterNot { it.padding }.map {
            it.path.substringAfter('/').split('/') to it.sizeBytes
        }
        if (layout.size !in 1..512 || layout.any { (parts, _) -> !parts.all(RemotePaths::safeSegment) }) return null
        return DefinitionReview(layout, true, pieces)
    }

    /** The exact definition describes the completed layout to prove, regardless of the broken job's counter. */
    private suspend fun verify(stopped: RecoveryRegistration, definition: MappedPieces.V1Review, folder: String, full: Boolean,
                               source: MappedTree = tree): MappingCheck {
        val base = if (stopped.multiFile) folder.substringBeforeLast('/') else folder
        return RemotePathMapper.checkRecovery(root, source, expected(base), definition, allPieces = full,
            allPiecesLimit = budget.bytes, current = authorized)
    }

    private fun expected(base: String) = ClientTorrent(hash, name, ClientRunState.STOPPED,
        sizeBytes, sizeBytes, null, null, base)

    private suspend fun verifyMembers(stopped: RecoveryRegistration, definition: MappedPieces.V1Review, members: List<RecoveryMember>,
                                      full: Boolean = true): MappingCheck {
        val virtual = RecoveryMemberTree(root, tree, members, name.takeIf { stopped.multiFile })
        return RemotePathMapper.checkRecovery(root, virtual, expected(root), definition, allPieces = full,
            allPiecesLimit = budget.bytes, current = authorized)
    }

    /** Reports what a full verification has actually read of [total], in steps coarse enough to be readable. */
    private fun counted(source: MappedTree, total: Long, progress: (String) -> Unit, at: Int, of: Int): MappedTree {
        val step = maxOf(total / 20, 1L shl 20)
        val read = java.util.concurrent.atomic.AtomicLong()
        fun add(count: Long) {
            val now = read.addAndGet(count)
            if (now / step != (now - count) / step) progress(tr("remote_moved_file_recovery.verifying_folder_read",
                "Verifying folder {at} of {candidatesCount} · {read} of {total} read",
                at, of, Units.bytes(minOf(now, total)), Units.bytes(total)))
        }
        return object : MappedTree by source {
            override fun open(file: MappedTree.Node, offset: Long, length: Long): InputStream =
                object : java.io.FilterInputStream(source.open(file, offset, length)) {
                    override fun read(): Int = super.read().also { if (it >= 0) add(1) }
                    override fun read(target: ByteArray, from: Int, count: Int): Int =
                        super.read(target, from, count).also { if (it > 0) add(it.toLong()) }
                }
        }
    }

    /** A partial repair only stages files whose every byte can be verified without absent neighbours. */
    private suspend fun verifyIndependentMember(stopped: RecoveryRegistration, definition: MappedPieces.V1Review,
                                                member: RecoveryMember): MappingCheck.Verified? {
        val size = member.source.size ?: return null
        val path = (listOfNotNull(name.takeIf { stopped.multiFile }) + member.relative).joinToString("/")
        val files = listOf(ClientFile(0, path, size, size, ClientFilePriority.NORMAL))
        val virtual = RecoveryMemberTree(root, tree, listOf(member), name.takeIf { stopped.multiFile })
        val expected = expected(root).copy(completedBytes = 0)
        val initial = RemotePathMapper.checkRecovery(root, virtual, expected, definition, only = 0, files = files, current = authorized)
        val found = (initial as? MappingCheck.Verified)?.files?.singleOrNull()?.takeIf { it.unproven == 0L } ?: return null
        return RemotePathMapper.checkRecovery(root, virtual, expected, definition, only = 0, selected = found,
            files = files, allPiecesLimit = budget.bytes, current = authorized) as? MappingCheck.Verified
    }

    private suspend fun copyMembers(
        plan: Plan, copy: MemberCopy, definition: MappedPieces.V1Review, progress: (String) -> Unit
    ): Boolean {
        val sftp = tree as? SftpReadTree ?: return false
        if (!sftp.supportsRecoveryCopy() ||
            (if (plan.missingFiles.isEmpty()) verifyMembers(plan.old, definition, copy.members) !is MappingCheck.Verified
             else copy.members.any { verifyIndependentMember(plan.old, definition, it) == null }) ||
            !authorized() || binding.stopped(plan.old.multiFile, name) != plan.old) return false
        // Copy into one new private directory. No replacement, deletion or retry on uncertain writes.
        val coroutine = currentCoroutineContext()
        val mayWrite = { coroutine.isActive && authorized() }
        val directories = hashSetOf(copy.stagingRoot)
        sftp.createRecoveryDirectory(copy.stagingRoot, mayWrite)
        if (plan.old.multiFile) {
            sftp.createRecoveryDirectory(plan.folder, mayWrite)
            directories += plan.folder
        }
        val staged = mutableListOf<RecoveryMember>()
        for ((index, member) in copy.members.withIndex()) {
            progress(tr("remote_moved_file_recovery.copying_verified_file_of_on_the_server",
                "Copying verified file {index} of {membersCount} on the server",
                index + 1, copy.members.size))
            var parent = plan.folder
            for (segment in member.relative.dropLast(1)) {
                parent += "/$segment"
                if (directories.add(parent)) sftp.createRecoveryDirectory(parent, mayWrite)
            }
            val target = "$parent/${member.relative.last()}"
            sftp.copyRecoveryMember(member.source, target, copy.stagingRoot, requireNotNull(member.source.size), mayWrite)
            staged += member.copy(source = member.source.copy(id = target))
        }
        if (plan.missingFiles.isEmpty()) return verify(plan.old, definition, plan.folder, full = true) is MappingCheck.Verified
        progress(tr("remote_moved_file_recovery.verifying_copied_files_before_updating_the_transfer",
            "Verifying copied files before updating the transfer"))
        return staged.all { verifyIndependentMember(plan.old, definition, it) != null }
    }

    /** Never Start on acknowledgement, timeout, a changed registration or partial verification. */
    suspend fun restore(plan: Plan, start: Boolean, beginWrite: () -> Boolean = { true },
                        progress: (String) -> Unit = {}): RestoreResult =
        withContext(RemoteWriteOwnerFence(authorized)) { restoreReviewed(plan, start, beginWrite, progress) }

    private suspend fun restoreReviewed(plan: Plan, start: Boolean, beginWrite: () -> Boolean,
                                       progress: (String) -> Unit): RestoreResult {
        val blocked = withTimeoutOrNull(budget.timeMillis) { prepareRestore(plan, start, beginWrite, progress) }
            ?: return RestoreResult(tr("remote_moved_file_recovery.recovery_preparation_timed_out_check_the_transfer",
                "Recovery preparation timed out. Check the transfer and any staging files before retrying."))
        if (blocked.isNotEmpty()) return RestoreResult(blocked)
        return binding.restore(plan.old, plan.folder, plan.pieces, plan.missingFiles, start, authorized, progress)
    }

    private suspend fun prepareRestore(plan: Plan, start: Boolean, beginWrite: () -> Boolean,
                                       progress: (String) -> Unit): String {
        val reviewed = reviewDefinition(plan.definition)?.takeIf { it.multiFile == plan.old.multiFile }
            ?: return tr("remote_moved_file_recovery.the_reviewed_definition_changed", "The reviewed definition changed.")
        val layout = reviewed.layout
        if (start && plan.missingFiles.isNotEmpty()) return tr("remote_moved_file_recovery.a_partial_restore_must_stay_stopped",
            "A partial restore must stay stopped.")
        val copy = plan.copy
        val missing = if (authorized()) RecoveryDirectoryScan(tree, root, authorized).missingOriginalCount(plan.old.directory, layout) else 0
        if (!authorized() || binding.stopped(plan.old.multiFile, name) != plan.old || missing == 0 ||
            copy == null && (missing != layout.size || verify(plan.old, reviewed.pieces, plan.folder, full = false) !is MappingCheck.Verified))
            return tr("remote_moved_file_recovery.the_original_location_or_candidate_changed_search",
                "The original location or candidate changed. Search again.")
        if (!authorized() || !beginWrite()) return tr("remote_moved_file_recovery.permission_to_restore_ended_search_again",
            "Permission to restore ended. Search again.")
        if (copy != null) {
            try {
                if (!copyMembers(plan, copy, reviewed.pieces, progress))
                    return tr("remote_moved_file_recovery.could_not_verify_a_complete_copied_layout",
                        "Could not verify a complete copied layout. The transfer stayed in its original location. Check {stagingRoot} " +
                        "for any copies.",
                        copy.stagingRoot)
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (_: IOException) {
                return tr("remote_moved_file_recovery.the_copy_did_not_finish_original_files",
                    "The copy did not finish. Original files were kept. Check {stagingRoot} for any copies before trying again.",
                    copy.stagingRoot)
            }
        }
        return ""
    }

}

internal class RecoveryDirectoryScan(private val tree: MappedTree, private val root: String, private val allowed: () -> Boolean,
                                     private val ranking: RecoveryRanking = RecoveryRanking(RecoveryHints()),
                                     private val progress: (String) -> Unit = {}) {
    private var folders = 0
    private var seen = 0
    private val rootNode by lazy(LazyThreadSafetyMode.NONE) {
        tree.root()?.takeIf { it.folder && it.id == root } ?: throw IOException(tr("remote_moved_file_recovery.authorized_root_unavailable",
            "Authorized root unavailable"))
    }
    private val cache = HashMap<String, Map<String, MappedTree.Node>>()
    private var rows = 20_000
    var limitReached = false
        private set

    suspend fun missingOriginalCount(directory: String, files: List<Pair<List<String>, Long>>): Int {
        val relative = RemotePaths.below(root, directory) ?: return 0
        val base = descend(start(), relative) ?: return files.size
        return files.count { (parts, size) -> descend(base, parts)?.let { !it.folder && it.size == size } != true }
    }

    suspend fun members(): List<MappedTree.Node> {
        val queue = first(Int.MAX_VALUE)
        val files = ArrayList<MappedTree.Node>()
        while (queue.isNotEmpty()) {
            val (folder, depth, score) = queue.next()
            val children = try { listed(folder) } catch (_: MappedTree.Limit) {
                limitReached = true
                return files
            }
            for (child in children.values.sortedBy { it.name }) {
                if (child.name.startsWith(".chunks-recovery-") || child.mime == io.github.gamesbyian.chunks.storage.RECOVERY_SFTP_LINK)
                    continue
                if (child.folder) {
                    if (depth < 6) queue.add(child, depth + 1, score) else limitReached = true
                } else if (child.size != null) files += child
            }
        }
        return files
    }

    suspend fun candidates(job: RecoveryRegistration, name: String, files: List<Pair<List<String>, Long>>): List<String> {
        val queue = first(500)
        val result = ArrayList<String>()
        while (queue.isNotEmpty() && result.size < 6) {
            val (folder, depth, score) = queue.next()
            val path = folder.id
            val children = try {
                listed(folder).also { children ->
                    val matchesName = if (job.multiFile) folder.name == name else children[name]?.folder == false
                    if (path != job.directory && matchesName &&
                        files.all { (parts, bytes) -> descend(folder, parts)?.let { !it.folder && it.size == bytes } == true }) result += path
                }
            } catch (_: MappedTree.Limit) {
                // Folders already found are still worth checking; the result says the search was not complete.
                limitReached = true
                return result
            }
            for (child in children.values.sortedBy { it.name }) {
                if (!child.folder || child.name.startsWith('.')) continue
                if (depth >= 6 || !queue.add(child, depth + 1, score)) limitReached = true
            }
        }
        if (queue.isNotEmpty()) limitReached = true
        return result
    }

    private data class Waiting(val folder: MappedTree.Node, val depth: Int, val score: Int)

    private suspend fun first(limit: Int) = RecoveryFrontier<Waiting>(limit).apply { start().let { add(Waiting(it, 0, ranking.folder(it.id)), 0) } }

    private fun RecoveryFrontier<Waiting>.add(child: MappedTree.Node, depth: Int, above: Int): Boolean =
        ranking.folder(child.id, above, child.modified).let { add(Waiting(child, depth, it), it) }

    private suspend fun start(): MappedTree.Node {
        currentCoroutineContext().ensureActive()
        if (!allowed()) throw IOException(tr("remote_moved_file_recovery.recovery_permission_ended", "Recovery permission ended"))
        return rootNode
    }

    private suspend fun descend(base: MappedTree.Node, path: List<String>): MappedTree.Node? {
        var node = base
        for (segment in path) {
            if (!node.folder) return null
            node = listed(node)[segment] ?: return null
            if (node.mime == io.github.gamesbyian.chunks.storage.RECOVERY_SFTP_LINK)
                throw IOException(tr("remote_moved_file_recovery.a_symlink_obstructs_the_expected_file_path",
                    "A symlink obstructs the expected file path"))
        }
        return node
    }

    private suspend fun listed(folder: MappedTree.Node): Map<String, MappedTree.Node> {
        val job = currentCoroutineContext()
        fun checkpoint() {
            job.ensureActive()
            if (!allowed()) throw IOException(tr("remote_moved_file_recovery.recovery_permission_ended", "Recovery permission ended"))
        }
        checkpoint()
        return cache.getOrPut(folder.id) {
            if (rows <= 0 || cache.size >= 500) throw MappedTree.Limit(tr("remote_moved_file_recovery.recovery_folder_limit_reached",
                "Recovery folder limit reached"))
            val page = tree.children(folder, rows, ::checkpoint)
            if (page.truncated || page.rows !in 0..rows) throw MappedTree.Limit(tr("remote_moved_file_recovery.recovery_listing_exceeded_its_bounds",
                "Recovery listing exceeded its bounds"))
            rows -= page.rows
            seen += page.nodes.size
            if (folders++ % 5 == 0) progress(tr("remote_moved_file_recovery.looking_through_folders",
                "Looking through folders · folders read: {folders}, entries seen: {entries}", folders, seen))
            val safe = page.nodes.filter { RemotePaths.safeSegment(it.name) && '/' !in it.name && it.id == folder.id + "/" + it.name }
            if (safe.map { it.name }.toSet().size != safe.size) throw IOException(tr("remote_moved_file_recovery.ambiguous_folder_listing",
                "Ambiguous folder listing"))
            safe.associateBy { it.name }
        }
    }
}
