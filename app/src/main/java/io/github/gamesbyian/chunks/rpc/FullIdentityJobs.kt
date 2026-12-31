package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.model.TorrentIdentity
import kotlinx.coroutines.CancellationException

/** One job holding exactly this complete identity, as one client reports it now. */
internal data class FullJob(
    val identity: TorrentIdentity,
    val name: String,
    val runState: ClientRunState,
    val directory: String?,
    /** The client's own registration witness; a same-identity re-Add must not equal it. */
    val registration: Any
) {
    override fun toString() = "Full-identity job (redacted)"
}

/**
 * The job-only operations of a client that can address a v2 or hybrid job by its
 * complete identity. A wire locator is never enough. Every outcome is reported
 * under [TorrentIdentity.storedIdentity]; nothing is ever retried.
 */
internal interface FullIdentityJobPort {
    /** The job, or null only when a complete inventory holds nothing related. Throws when unsure. */
    suspend fun fullJob(identity: TorrentIdentity): FullJob?

    /** This exact job's own verified definition, or null when it cannot be re-created faithfully. */
    suspend fun fullDefinition(job: FullJob): ByteArray?

    /** One stopped registration in this client's default folder, with exact readback. Refused if that is not [approvedFolder]. */
    suspend fun addFullStopped(identity: TorrentIdentity, definition: ByteArray, approvedFolder: String? = null,
                               beforeWrite: () -> Unit): ClientOperationOutcome

    /** Removes only the reviewed job, keeping its files. */
    suspend fun removeFullJob(job: FullJob, beforeWrite: () -> Unit): ClientOperationOutcome

    /** Whether [removeFullJobAndFiles] is offered here. This device deletes files through its own reviewed control. */
    val deletesFullJobFiles: Boolean get() = false

    /**
     * Removes only the reviewed job and asks the client to delete its files, once, after proving read-only that no
     * other job there uses them. A sent request never ends better than Pending: the files themselves are not seen.
     */
    suspend fun removeFullJobAndFiles(job: FullJob, beforeWrite: () -> Unit): ClientOperationOutcome =
        ClientOperationOutcome.Refused(job.identity.storedIdentity(), "This client cannot delete these files from here")
}

/** What seeding an uploaded v2 or hybrid torrent needs of its client. Each write is one request, never repeated. */
internal interface FullIdentitySeedPort {
    /** Why this torrent cannot be registered in [folder], checked in place and started here now, or null. Throws when unsure. */
    suspend fun seedRefusal(folder: String, identity: TorrentIdentity, definition: ByteArray): String?
    /** One stopped registration in [folder]; a verified row carries its [QBittorrentReportedIdentity]. */
    suspend fun addStoppedIn(folder: String, identity: TorrentIdentity, definition: ByteArray): ClientOperationOutcome
    /** Checks the bytes already in place for a stopped registration that holds nothing yet. */
    suspend fun checkExistingData(expected: QBittorrentReportedIdentity): ClientOperationOutcome
    suspend fun reportedTransfer(expected: QBittorrentReportedIdentity): ClientTorrent?
    /** Starts the exact stopped, complete job after checking [definition]. A verified receipt carries the observed job. */
    suspend fun startReported(expected: QBittorrentReportedIdentity, definition: ByteArray): ClientOperationOutcome
    /** Where this running job takes peers, as the client itself reports it. */
    suspend fun reportedPeerSource(identity: TorrentIdentity, label: String, host: String): RemotePeerSource
}

/**
 * The full-identity counterpart of [ClientJobTransfer]: a job-only Copy, then a
 * separately confirmed removal of the reviewed original. Payload bytes are never
 * copied, moved or deleted, and the destination is registered stopped.
 */
internal class FullIdentityJobTransfer(private val source: FullIdentityJobPort, private val target: FullIdentityJobPort) {
    sealed interface CopyResult {
        /** [source] is the original job exactly as read for this Copy. */
        data class Copied(val source: FullJob) : CopyResult
        data class NotCopied(val outcome: ClientOperationOutcome) : CopyResult
        data class Refused(val reason: String) : CopyResult
    }

    init { require(source !== target) { "Choose two different clients" } }

    /** [approve] sees the exact job and definition, once both sides were read, and returns what to register or null to stop. */
    suspend fun copy(
        identity: TorrentIdentity, beforeWrite: () -> Unit, stillAuthorized: () -> Boolean = { true },
        approvedFolder: String? = null,
        approve: suspend (FullJob, ByteArray) -> ByteArray? = { _, exported -> exported }
    ): CopyResult {
        requireNotNull(identity.v2)
        val changed = "The selected connection changed"
        if (!stillAuthorized()) return CopyResult.Refused(changed)
        val job = read(source, identity).getOrElse { return CopyResult.Refused("Could not read the source first") }
            ?: return CopyResult.Refused("Transfer is not in the source client")
        val exported = try { source.fullDefinition(job) }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { null }
            ?: return CopyResult.Refused("This job's definition cannot be copied faithfully")
        if (!stillAuthorized()) return CopyResult.Refused(changed)
        if (read(source, identity).getOrNull()?.registration != job.registration)
            return CopyResult.Refused("The source job changed; nothing was added")
        val existing = read(target, identity)
            .getOrElse { return CopyResult.Refused("The destination could not be checked; nothing was added") }
        if (existing != null) return CopyResult.Refused("The destination already has this job")
        if (!stillAuthorized()) return CopyResult.Refused(changed)
        val definition = approve(job, exported) ?: return CopyResult.Refused("This job does not match what you allowed")
        if (!stillAuthorized()) return CopyResult.Refused(changed)
        val outcome = target.addFullStopped(identity, definition, approvedFolder) {
            if (!stillAuthorized()) throw ClientRefusedException(changed)
            beforeWrite()
        }
        if (outcome !is ClientOperationOutcome.Verified) return CopyResult.NotCopied(outcome)
        if (!stillAuthorized()) return CopyResult.NotCopied(ClientOperationOutcome.Pending(identity.storedIdentity(), null,
            "Connection changed after registration. Check the original destination. The source job was kept"))
        return CopyResult.Copied(job)
    }

    /**
     * [reviewed] is the original job as just read and shown for this consent. Both
     * sides are read again. [journal] must be durable before the one removal.
     */
    suspend fun retireSource(
        reviewed: FullJob, journal: () -> Boolean, stillAuthorized: () -> Boolean = { true }
    ): ClientOperationOutcome {
        val key = reviewed.identity.storedIdentity()
        fun refused(reason: String) = ClientOperationOutcome.Refused(key, reason)
        val changed = "The selected connection changed; source job kept"
        if (!stillAuthorized()) return refused(changed)
        if (read(target, reviewed.identity).getOrNull() == null)
            return refused("The target no longer shows this job; source kept")
        val current = read(source, reviewed.identity).getOrNull()
        if (current == null || current.registration != reviewed.registration)
            return refused("The source job changed since you reviewed it; source kept")
        var journaled = false
        return source.removeFullJob(current) {
            if (!stillAuthorized()) throw ClientRefusedException(changed)
            if (!journaled && !journal().also { journaled = it })
                throw ClientRefusedException("The move could not be saved on this device; source job kept")
        }
    }

    private suspend fun read(port: FullIdentityJobPort, identity: TorrentIdentity): Result<FullJob?> = try {
        Result.success(port.fullJob(identity))
    } catch (cancel: CancellationException) { throw cancel }
      catch (failure: Exception) { Result.failure(failure) }
}
