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
        fun of(profile: CombinedReadOnlyProtocolProfile, listing: CombinedReadOnlyProtocolListing?, key: UnifiedTransferKey): RegisteredClientFiles? {
            if (listing == null || listing.witness != profile.identityWitness || key.environment != profile.environment ||
                key.identity.v2 != null) return null
            return when (profile.backend) {
                RemoteBackendKind.ARIA2 -> listing.ariaRegistration?.let { aria2(it, key.infoHash) }
                RemoteBackendKind.BIGLYBT -> listing.biglyReports?.let { biglyBt(it, key.infoHash) }
                else -> null
            }
        }

        /** Null for a magnet without metadata or a payload whose files were not reviewed yet, or when it does not say where the files are. */
        fun aria2(read: Aria2Rpc.RegistrationRead, hash: String): RegisteredClientFiles? {
            val row = read.snapshot.torrents.singleOrNull { it.infoHash == hash }?.takeIf { !read.awaitsReview(it) && read.canReadFiles(it) } ?: return null
            // aria2 numbers files from one, and its own file changes use the same numbers.
            return RegisteredClientFiles({ read.files(row).mapIndexed { i, file ->
                ClientFile(i + 1, file.path, file.sizeBytes, file.completedBytes,
                    if (file.wanted) ClientFilePriority.NORMAL else ClientFilePriority.SKIP)
            } }) { ClientOperations(Aria2LifecycleClient(read, row)) }
        }

        fun biglyBt(reports: BiglyBtRpc.Reports, hash: String): RegisteredClientFiles? {
            val job = reports.snapshot.jobs.singleOrNull { it.catalogIdentity?.v1 == hash }
                ?.takeIf { it.reportedDirectory != null && reports.snapshot.instance != null } ?: return null
            return RegisteredClientFiles({ reports.files(job).mapIndexed { i, file ->
                ClientFile(i, file.path, file.sizeBytes, file.completedBytes,
                    if (!file.wanted) ClientFilePriority.SKIP else file.priority ?: throw IOException("Unknown BiglyBT file priority"))
            } }) { ClientOperations(BiglyBtLifecycleClient(reports, job)) }
        }
    }
}
