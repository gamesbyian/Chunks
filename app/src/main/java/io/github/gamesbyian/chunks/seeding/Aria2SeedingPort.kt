package io.github.gamesbyian.chunks.seeding

import io.github.gamesbyian.chunks.model.TransferActionKind
import io.github.gamesbyian.chunks.model.TransferActionLog
import io.github.gamesbyian.chunks.model.TransferActionOrigin
import io.github.gamesbyian.chunks.model.TransferActionResult
import io.github.gamesbyian.chunks.model.TransferActionRule
import io.github.gamesbyian.chunks.rpc.Aria2Rpc
import io.github.gamesbyian.chunks.rpc.Aria2TransferLimit
import io.github.gamesbyian.chunks.rpc.Aria2TransferLimits
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import io.github.gamesbyian.chunks.rpc.ClientOperationWriteBoundary
import io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence
import kotlinx.coroutines.withContext

/** One authenticated inventory. A resolved magnet binds both reciprocal GIDs. */
internal class Aria2SeedingPort(
    private val read: Aria2Rpc.RuleCaps,
    private val nowMs: Long,
    private val current: () -> Boolean,
    /** Jobs whose limits the person chose at Add: aria2 enforces those itself, so rules leave them alone. */
    private val chosenAtAdd: SeedingController.AssignmentStore? = null,
    /** The exact saved client in the command history; null records nothing. */
    private val environment: String? = null,
    private val reserve: (String) -> AutoCloseable?
) : StopTrackingPort {
    private val upload = Aria2TransferLimit.UPLOAD
    // RuleCaps comes from an authenticated inventory which rejects duplicate hashes.
    private val jobs = read.snapshot.torrents.associateBy { it.infoHash }
    private var reviewed: Pair<Aria2Rpc.Torrent, Aria2TransferLimits>? = null
    override var stopAttempted = false
        private set

    private fun chosen(infoHash: String): SeedingController.Assignment? {
        val row = jobs[infoHash] ?: return null
        val store = chosenAtAdd ?: return null
        // A resolved magnet keeps the GID it was added with as its parent, until that record is cleared:
        // keep the choice under the payload job's own GID as soon as aria2 shows the link.
        val original = read.registration(row).substringBefore(':')
        val added = store.get("$infoHash:$original") ?: return null
        if (original != row.gid) {
            val payload = "$infoHash:${row.gid}"
            if (store.get(payload) == null) store.put(payload, added)
        }
        return added
    }

    /** Baseline exclusions cover the whole hash. Newly managed jobs also need the exact GID. */
    fun assignments(store: SeedingController.AssignmentStore) = object : SeedingController.AssignmentStore by store {
        private fun key(hash: String) = "$hash:${read.registration(jobs.getValue(hash))}"
        override fun get(infoHash: String) = chosen(infoHash) ?: store.get(infoHash) ?: store.get(key(infoHash))
        override fun put(infoHash: String, assignment: SeedingController.Assignment) =
            store.get(infoHash) == null && store.put(key(infoHash), assignment)
        override fun replace(infoHash: String, expected: SeedingController.Assignment?, next: SeedingController.Assignment) =
            store.get(infoHash) == null && store.replace(key(infoHash), expected, next)
    }

    override fun mayMutate() = !stopAttempted && current()
    override suspend fun withPolicyAccess(infoHash: String, work: suspend () -> Unit) {
        reserve(infoHash)?.use { work() }
    }

    override suspend fun transfers() = read.snapshot.torrents.map { row ->
        SeedingController.Facts(row.infoHash, nowMs, row.ruleHosts?.let(::hostOnlyTrackers), null)
    }

    override suspend fun uploadLimit(infoHash: String): Int? {
        reviewed = null
        val row = jobs[infoHash] ?: return null
        if (!mayMutate() || row.ruleHosts.isNullOrEmpty() || row.metadataPending ||
            row.state !in setOf(Aria2Rpc.State.ACTIVE, Aria2Rpc.State.PAUSED, Aria2Rpc.State.WAITING)) return null
        val limits = withContext(RemoteWriteOwnerFence(current)) { read.transferLimits(row) }
        reviewed = row to limits
        return limits[upload].toInt()
    }

    override suspend fun readyForCapWrite(infoHash: String) = mayMutate() && reviewed?.first?.infoHash == infoHash

    override suspend fun setUploadLimit(infoHash: String, bytesPerSecond: Long?): Boolean {
        val (row, limits) = reviewed ?: return false
        reviewed = null
        if (!mayMutate() || row.infoHash != infoHash || bytesPerSecond == null || bytesPerSecond !in 1..upload.maximum)
            return false
        // The controller has durably marked capPending. End this poll after one possible change.
        stopAttempted = true
        return withContext(RemoteWriteOwnerFence(current) + TransferActionRule(TransferActionOrigin.SEEDING)) {
            TransferActionLog.remote(environment, infoHash, TransferActionKind.LIMIT,
                { if (it) TransferActionResult.VERIFIED else TransferActionResult.UNCERTAIN }) { beforeWrite ->
                withContext(ClientOperationWriteBoundary { check(current()); beforeWrite() }) {
                    read.setUpload(row, limits, bytesPerSecond) is ClientOperationOutcome.Verified
                }
            }
        }
    }

    override suspend fun observe(infoHash: String): SeedingObservation? = null
    override suspend fun pause(infoHash: String) = false
}
