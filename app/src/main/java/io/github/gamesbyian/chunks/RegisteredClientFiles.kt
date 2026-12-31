package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.rpc.Aria2LifecycleClient
import io.github.gamesbyian.chunks.rpc.Aria2Rpc
import io.github.gamesbyian.chunks.rpc.BiglyBtLifecycleClient
import io.github.gamesbyian.chunks.rpc.BiglyBtRpc
import io.github.gamesbyian.chunks.rpc.ClientFile
import io.github.gamesbyian.chunks.rpc.ClientFilePriority
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.FileSearchLimitReached
import java.io.IOException

/**
 * The files of one aria2 or BiglyBT job, through the same registration Details uses. Neither client has operations of its
 * own on the profile: a job is only addressed inside the list read that showed it.
 */
internal class RegisteredClientFiles private constructor(
    private val list: suspend () -> List<ClientFile>, val operations: () -> ClientOperations
) {
    /** Paths, sizes, bytes and choices, read twice by the client. Works while the job runs. */
    suspend fun read(max: Int): List<ClientFile> = list().also { if (it.size > max) throw FileSearchLimitReached() }

    companion object {
        fun search(
            profile: CombinedReadOnlyProtocolProfile, listing: CombinedReadOnlyProtocolListing?
        ): ((UnifiedTransferKey) -> RegisteredClientFiles?)? {
            if (listing == null || listing.witness != profile.identityWitness) return null
            val read = when (profile.backend) {
                RemoteBackendKind.ARIA2 -> listing.ariaRegistration?.let { registration ->
                    val rows = registration.snapshot.torrents.uniqueSearchRows { it.infoHash }
                    val lookup: (String) -> RegisteredClientFiles? = { hash -> rows[hash]?.let { aria2(registration, it) } }
                    lookup
                }
                RemoteBackendKind.BIGLYBT -> listing.biglyReports?.let { reports ->
                    val rows = reports.snapshot.jobs.uniqueSearchRows { it.catalogIdentity?.v1 }
                    val lookup: (String) -> RegisteredClientFiles? = { hash -> rows[hash]?.let { biglyBt(reports, it) } }
                    lookup
                }
                else -> null
            } ?: return null
            return { key ->
                if (key.environment == profile.environment && key.identity.v2 == null) read(key.infoHash) else null
            }
        }

        fun aria2(read: Aria2Rpc.RegistrationRead, hash: String): RegisteredClientFiles? =
            read.snapshot.torrents.singleOrNull { it.infoHash == hash }?.let { aria2(read, it) }

        /** Null for a magnet without metadata or a payload whose files have not been reviewed. */
        private fun aria2(read: Aria2Rpc.RegistrationRead, row: Aria2Rpc.Torrent): RegisteredClientFiles? {
            if (read.awaitsReview(row) || !read.canReadFiles(row)) return null
            // aria2 numbers files from one, and its own file changes use the same numbers.
            return RegisteredClientFiles({ read.files(row).mapIndexed { i, file ->
                ClientFile(i + 1, file.path, file.sizeBytes, file.completedBytes,
                    if (file.wanted) ClientFilePriority.NORMAL else ClientFilePriority.SKIP)
            } }) { ClientOperations(Aria2LifecycleClient(read, row)) }
        }

        fun biglyBt(reports: BiglyBtRpc.Reports, hash: String): RegisteredClientFiles? =
            reports.snapshot.jobs.singleOrNull { it.catalogIdentity?.v1 == hash }?.let { biglyBt(reports, it) }

        private fun biglyBt(reports: BiglyBtRpc.Reports, job: BiglyBtRpc.Job): RegisteredClientFiles? {
            if (job.reportedDirectory == null || reports.snapshot.instance == null) return null
            return RegisteredClientFiles({ reports.files(job).mapIndexed { i, file ->
                ClientFile(i, file.path, file.sizeBytes, file.completedBytes,
                    if (!file.wanted) ClientFilePriority.SKIP else file.priority ?: throw IOException("Unknown BiglyBT file priority"))
            } }) { ClientOperations(BiglyBtLifecycleClient(reports, job)) }
        }
    }
}

/** Keep one owner per key. A null slot records an ambiguous key, including three or more occurrences. */
internal fun <K : Any, V : Any> Iterable<V>.uniqueSearchRows(keyOf: (V) -> K?): Map<K, V?> = buildMap {
    for (row in this@uniqueSearchRows) {
        val key = keyOf(row) ?: continue
        put(key, if (key in this) null else row)
    }
}
