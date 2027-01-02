package io.github.gamesbyian.chunks.create

import io.github.gamesbyian.chunks.rpc.TorrentClientKind
import io.github.gamesbyian.chunks.rpc.recordedRule
import io.github.gamesbyian.chunks.model.TransferActionOrigin
import io.github.gamesbyian.chunks.model.TransferActionKind
import io.github.gamesbyian.chunks.RemotePaths
import io.github.gamesbyian.chunks.rpc.ClientAddRequest
import io.github.gamesbyian.chunks.rpc.ClientAddSource
import io.github.gamesbyian.chunks.rpc.ClientCapability
import io.github.gamesbyian.chunks.rpc.ClientHashes
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.ClientOperationWriteBoundary
import io.github.gamesbyian.chunks.rpc.ClientRefusedException
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import io.github.gamesbyian.chunks.rpc.FullIdentitySeedPort
import io.github.gamesbyian.chunks.rpc.QBittorrentReportedIdentity
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import io.github.gamesbyian.chunks.rpc.receiptHash
import io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence
import io.github.gamesbyian.chunks.storage.SeedUpload
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Seeds a newly created torrent from a connected client: its files go into a new folder on that client's server, the
 * torrent is added there stopped, the client checks every piece, and only a complete result is started. Chunks never
 * starts a job that misses anything; a few clients run one themselves for a moment around their check.
 */
internal object RemoteCreateSeed {
    enum class Step { UPLOADING, ADDING, CHECKING, STARTING }

    sealed interface Outcome {
        /** [seeding] is false when the client accepted Start but queued it. */
        data class Started(val folder: String, val seeding: Boolean) : Outcome
        /** Nothing was registered. [leftover] names a folder that could not be tidied up. */
        data class Refused(val reason: String, val leftover: String? = null) : Outcome
        /** A stopped job exists there, or may exist. Never repeated automatically. */
        data class Review(val folder: String, val reason: String) : Outcome
    }

    /** Why no client can take this torrent, or null. */
    fun unsupported(request: TorrentMetainfoBuilder.Request): String? =
        if (request.entries.any { entry -> entry.path.isEmpty() || !entry.path.all(RemotePaths::safeSegment) } ||
            !RemotePaths.safeSegment(request.name)) tr("create.remote_create_seed.a_file_or_folder_name_here_cannot",
                "A file or folder name here cannot be used safely on a server.") else null

    /** Whether a client can hold it: a v2 or hybrid torrent needs one that addresses it by its complete identity. */
    fun accepts(created: TorrentMetainfoBuilder.Created, client: () -> TorrentClient) =
        created.infoHashV2 == null || client() is FullIdentitySeedPort

    /** One torrent on one client. Every row it reads is this exact registration or null. */
    private interface Job {
        suspend fun refusal(folder: String): String?
        suspend fun add(folder: String): ClientOperationOutcome
        /** Asks for a full check of the bytes in place. */
        suspend fun check(): ClientOperationOutcome
        suspend fun row(): ClientTorrent?
        /** The running row, or null when Start was not confirmed. */
        suspend fun start(folder: String): ClientTorrent?
    }

    private class V1Job(private val operations: ClientOperations, private val source: ClientAddSource.TorrentFile) : Job {
        private val hash = source.infoHash
        override suspend fun refusal(folder: String) = when {
            !operations.session(refresh = true).capabilities.containsAll(NEEDED) ->
                tr("create.remote_create_seed.this_client_cannot_add_a_stopped_torrent",
                    "This client cannot add a stopped torrent in a chosen folder and check it.")
            operations.client.torrent(hash) != null -> tr("common.this_torrent_is_already_in_that_client",
                "This torrent is already in that client.")
            else -> null
        }
        private suspend fun send(kind: TransferActionKind, command: suspend () -> ClientOperationOutcome) =
            recordedRule(operations.client.actionEnvironment, hash, kind, TransferActionOrigin.PERSON, command)
        override suspend fun add(folder: String) = send(TransferActionKind.ADD) {
            operations.add(ClientAddRequest(source, folder, startNow = false)) }
        override suspend fun check() = send(TransferActionKind.RECHECK) { operations.recheck(hash) }
        override suspend fun row() = operations.client.torrent(hash)?.takeIf { it.hash.equals(hash, ignoreCase = true) }
        override suspend fun start(folder: String): ClientTorrent? {
            val outcome = send(TransferActionKind.START) { operations.setStarted(hash, true, folder) }
            // A client can accept the start and let the finished job wait for a place in its queue.
            val row = (outcome as? ClientOperationOutcome.Verified)?.observed
                ?: (outcome as? ClientOperationOutcome.Pending)?.observed?.takeIf { it.runState == ClientRunState.QUEUED }
            return row?.takeIf { it.hash.equals(hash, ignoreCase = true) }
        }
    }

    private class FullJob(private val client: FullIdentitySeedPort, private val environment: String?, private val created: TorrentMetainfoBuilder.Created) : Job {
        private val identity = TorrentMetainfoReader.inspectV2(created.torrent).identity
        private var registered: QBittorrentReportedIdentity? = null
        override suspend fun refusal(folder: String) = client.seedRefusal(folder, identity, created.torrent)
        private suspend fun send(kind: TransferActionKind, command: suspend () -> ClientOperationOutcome) =
            recordedRule(environment, if (identity.v1 == null) requireNotNull(identity.v2) else identity.encode(), kind, TransferActionOrigin.PERSON, command)
        override suspend fun add(folder: String) = send(TransferActionKind.ADD) { client.addStoppedIn(folder, identity, created.torrent) }.also {
            registered = ((it as? ClientOperationOutcome.Verified)?.observed ?: (it as? ClientOperationOutcome.Pending)?.observed)
                ?.reportedBep52?.takeIf { row -> row.identity == identity }
        }
        override suspend fun check(): ClientOperationOutcome {
            val expected = requireNotNull(registered)
            // The client checks files it finds when it registers them. A complete, stopped result needs no second check.
            val now = row()
            if (now?.runState == ClientRunState.STOPPED && whole(now, created)) return ClientOperationOutcome.Verified(expected.receiptHash, now)
            // Its own check of large files outlasts the Add; the caller waits for it instead of asking for another.
            if (now?.runState == ClientRunState.CHECKING) return ClientOperationOutcome.Pending(expected.receiptHash, now, tr("common.checking_2",
                "Checking"))
            return send(TransferActionKind.RECHECK) { client.checkExistingData(expected) }
        }
        override suspend fun row() = registered?.let { client.reportedTransfer(it) }
        override suspend fun start(folder: String): ClientTorrent? {
            val expected = requireNotNull(registered)
            val result = send(TransferActionKind.START) { client.startReported(expected, created.torrent) }
            return (result as? ClientOperationOutcome.Verified)?.observed?.takeIf { it.reportedBep52 == expected }
        }
    }

    /** The files as a client expects them inside its download folder. */
    fun parts(request: TorrentMetainfoBuilder.Request): List<SeedUpload.Part> {
        val single = request.entries.size == 1 && request.entries[0].path == listOf(request.name)
        return request.entries.map {
            SeedUpload.Part(if (single) it.path else listOf(request.name) + it.path, it.sizeBytes, it.open)
        }
    }

    suspend fun run(
        request: TorrentMetainfoBuilder.Request, created: TorrentMetainfoBuilder.Created,
        /** The client's own folder, and the new folder's name inside it. */
        clientRoot: String, name: String, connect: () -> SeedUpload, operations: ClientOperations,
        current: () -> Boolean, pollMillis: Long = 2_000, checkLimitMillis: Long = 6 * 3_600_000L,
        /** How long a client in [RUNS_TO_CHECK] may leave a job running after its check. */
        runOnLimitMillis: Long = 10_000,
        progress: (Step, Long) -> Unit
    ): Outcome {
        var step: Step? = null
        return try {
            attempt(request, created, clientRoot, name, connect, operations, current, pollMillis, checkLimitMillis, runOnLimitMillis) { next, count ->
                step = next
                progress(next, count)
            }
        } catch (cancel: CancellationException) {
            currentCoroutineContext().ensureActive()
            // The owner fence ended this run, not the caller.
            interrupted(step, "$clientRoot/$name", tr("create.remote_create_seed.the_connection_changed_or_you_stopped_it",
                "The connection changed or you stopped it."))
        } catch (_: Exception) {
            interrupted(step, "$clientRoot/$name", tr("create.remote_create_seed.the_client_could_not_be_read",
                "The client could not be read."))
        }
    }

    private fun interrupted(step: Step?, folder: String, reason: String) = when (step) {
        null -> Outcome.Refused(reason)
        Step.UPLOADING -> Outcome.Refused(reason, folder)
        else -> Outcome.Review(folder, tr("create.remote_create_seed.the_torrent_may_already_be_there",
            "{reason} The torrent may already be there.",
            reason))
    }

    private suspend fun attempt(
        request: TorrentMetainfoBuilder.Request, created: TorrentMetainfoBuilder.Created,
        clientRoot: String, name: String, connect: () -> SeedUpload, operations: ClientOperations,
        current: () -> Boolean, pollMillis: Long, checkLimitMillis: Long,
        runOnLimitMillis: Long, progress: (Step, Long) -> Unit
    ): Outcome = withContext(Dispatchers.IO + RemoteWriteOwnerFence(current) + ClientOperationWriteBoundary {
        if (!current()) throw ClientRefusedException(tr("create.remote_create_seed.the_connection_changed_or_you_stopped_it",
            "The connection changed or you stopped it."))
    }) {
        unsupported(request)?.let { return@withContext Outcome.Refused(it) }
        val client = operations.client
        val job = try { when {
            created.infoHashV2 == null -> V1Job(operations, ClientAddSource.TorrentFile(created.torrent))
            client is FullIdentitySeedPort -> FullJob(client, operations.client.actionEnvironment, created)
            else -> return@withContext Outcome.Refused(tr("create.remote_create_seed.this_client_cannot_seed_a_v2_or",
                "This client cannot seed a v2 or hybrid torrent from here."))
        } } catch (_: IllegalArgumentException) { return@withContext Outcome.Refused(tr("create.remote_create_seed.this_torrent_could_not_be_read_back",
            "This torrent could not be read back.")) }
        val folder = "$clientRoot/$name"
        val before = try { job.refusal(folder) } catch (cancel: CancellationException) { throw cancel }
          catch (_: Exception) { tr("create.remote_create_seed.the_client_could_not_be_read", "The client could not be read.") }
        if (before != null) return@withContext Outcome.Refused(before)

        val upload = try { connect() } catch (_: IOException) {
            return@withContext Outcome.Refused(tr("create.remote_create_seed.could_not_sign_in_to_the_server",
                "Could not sign in to the server. Check the saved folder's sign-in."))
        }
        val added = upload.use {
            fun undo(reason: String) = Outcome.Refused(reason, if (upload.discard()) null else folder)
            progress(Step.UPLOADING, 0)
            try { upload.send(parts(request)) { progress(Step.UPLOADING, it) } }
            catch (failure: IOException) { return@withContext undo(failure.message ?: tr("create.remote_create_seed.the_upload_failed",
                "The upload failed")) }
            catch (failure: SecurityException) { return@withContext undo(tr("create.remote_create_seed.a_source_file_can_no_longer_be",
                "A source file can no longer be read")) }
            if (!current()) return@withContext undo(tr("common.upload_stopped", "Upload stopped"))
            progress(Step.ADDING, 0)
            val result = job.add(folder)
            if (result is ClientOperationOutcome.Refused) return@withContext undo(result.reason)
            result
        }
        if (added is ClientOperationOutcome.Uncertain)
            return@withContext Outcome.Review(folder, tr("create.remote_create_seed.the_clients_reply_was_lost_so_the",
                "The client's reply was lost, so the torrent may be there."))
        fun here(row: ClientTorrent?) = row != null &&
            ClientHashes.sameDirectory(row.downloadDirectory, folder)
        val registered = (added as? ClientOperationOutcome.Verified)?.observed ?: (added as? ClientOperationOutcome.Pending)?.observed
        if (!here(registered)) return@withContext Outcome.Review(folder, tr("create.remote_create_seed.the_client_did_not_confirm_the_torrent",
            "The client did not confirm the torrent in this folder.{registered, select, yes { Some clients take no torrent without " +
            "trackers while DHT is off.} other {}}",
            registered == null && request.trackerTiers.isEmpty()))

        progress(Step.CHECKING, 0)
        val requested = job.check()
        if (requested is ClientOperationOutcome.Refused || requested is ClientOperationOutcome.Uncertain)
            return@withContext Outcome.Review(folder, tr("create.remote_create_seed.the_torrent_was_added_but_the_client",
                "The torrent was added, but the client did not accept a full check."))
        val began = System.nanoTime()
        var checked = false
        var settled = 0
        val runsToCheck = client.kind in RUNS_TO_CHECK
        var runningSince: Long? = null
        while (true) {
            val row = read(job)
            if (!here(row)) return@withContext Outcome.Review(folder, tr("create.remote_create_seed.the_torrent_changed_on_the_client_during",
                "The torrent changed on the client during its check."))
            requireNotNull(row)
            if (row.runState == ClientRunState.CHECKING) { checked = true; settled = 0; runningSince = null }
            else if (row.runState.started == true) {
                val since = runningSince ?: System.nanoTime().also { runningSince = it }
                if (!runsToCheck || System.nanoTime() - since >= runOnLimitMillis * 1_000_000)
                    return@withContext Outcome.Review(folder, tr("create.remote_create_seed.the_torrent_was_started_by_something_else",
                        "The torrent was started by something else before its check finished."))
                // It was checked to be running at all. Once stopped, its figures get their own reads to settle.
                checked = true
                settled = 0
            } else {
                runningSince = null
                if (whole(row, created)) break
                // A client may answer before its queued check begins, so a short wait proves nothing.
                if (++settled >= if (checked) SETTLED else UNSTARTED) return@withContext Outcome.Review(folder,
                    if (runsToCheck || row.runState != ClientRunState.STOPPED)
                        tr("create.remote_create_seed.the_client_did_not_confirm_every_piece_only",
                            "The client did not confirm every piece. Look at the torrent there before you start it.")
                    else tr("create.remote_create_seed.the_client_did_not_confirm_every_piece",
                        "The client did not confirm every piece. The torrent is stopped there and nothing was downloaded."))
            }
            progress(Step.CHECKING, row.completedBytes ?: 0)
            if (System.nanoTime() - began > checkLimitMillis * 1_000_000)
                return@withContext Outcome.Review(folder, tr("create.remote_create_seed.the_client_is_still_checking_start_the",
                    "The client is still checking. Start the torrent there once it is complete."))
            delay(pollMillis)
        }

        progress(Step.STARTING, created.totalBytes)
        val row = job.start(folder)
        if (!here(row) || row == null || !whole(row, created))
            return@withContext Outcome.Review(folder, tr("create.remote_create_seed.every_piece_matched_but_the_client_did",
                "Every piece matched, but the client did not confirm Start."))
        Outcome.Started(folder, row.runState == ClientRunState.SEEDING)
    }

    /** A long check should survive a few lost replies. */
    private suspend fun read(job: Job): ClientTorrent? {
        repeat(READS - 1) {
            try { return job.row() }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { delay(READ_GAP_MILLIS) }
        }
        return job.row()
    }

    /** Clients may count virtual padding in both figures. */
    private fun whole(row: ClientTorrent, created: TorrentMetainfoBuilder.Created) = row.totalBytes == row.completedBytes &&
        (row.totalBytes ?: -1) in created.totalBytes..created.totalBytes + created.paddingBytes

    private val NEEDED = setOf(ClientCapability.ADD_TORRENT_FILE, ClientCapability.ADD_STOPPED,
        ClientCapability.ADD_TO_DIRECTORY, ClientCapability.RECHECK, ClientCapability.START_STOP)
    /** These start a stopped job to check it, and stop it again only a moment after the check (`force_recheck` in both). */
    private val RUNS_TO_CHECK = setOf(TorrentClientKind.DELUGE, TorrentClientKind.QBITTORRENT)
    private const val SETTLED = 3
    private const val READS = 5
    private const val READ_GAP_MILLIS = 3_000L
    private const val UNSTARTED = 15
}
