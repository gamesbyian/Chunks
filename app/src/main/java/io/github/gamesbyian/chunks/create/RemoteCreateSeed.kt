package io.github.gamesbyian.chunks.create

import io.github.gamesbyian.chunks.RemotePaths
import io.github.gamesbyian.chunks.rpc.ClientAddRequest
import io.github.gamesbyian.chunks.rpc.ClientAddSource
import io.github.gamesbyian.chunks.rpc.ClientCapability
import io.github.gamesbyian.chunks.rpc.ClientHashes
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence
import io.github.gamesbyian.chunks.storage.SftpSeedUpload
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Seeds a newly created torrent from a connected client: its files go into a new folder on that client's server, the
 * torrent is added there stopped, the client checks every piece, and only a complete result is started. The job never
 * runs while anything is missing, so it cannot download over the upload.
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

    /** Why this torrent cannot be handed to a typed client, or null. */
    fun unsupported(created: TorrentMetainfoBuilder.Created, request: TorrentMetainfoBuilder.Request): String? = when {
        created !is TorrentMetainfoBuilder.Result || created.infoHashV2 != null ->
            "Seeding from a connected client needs a BitTorrent v1 torrent."
        request.entries.any { entry -> entry.path.isEmpty() || !entry.path.all(RemotePaths::safeSegment) } ||
            !RemotePaths.safeSegment(request.name) -> "A file or folder name here cannot be used safely on a server."
        else -> null
    }

    /** The files as a client expects them inside its download folder. */
    fun parts(request: TorrentMetainfoBuilder.Request): List<SftpSeedUpload.Part> {
        val single = request.entries.size == 1 && request.entries[0].path == listOf(request.name)
        return request.entries.map {
            SftpSeedUpload.Part(if (single) it.path else listOf(request.name) + it.path, it.sizeBytes, it.open)
        }
    }

    suspend fun run(
        request: TorrentMetainfoBuilder.Request, created: TorrentMetainfoBuilder.Created,
        /** The client's own folder, and the new folder's name inside it. */
        clientRoot: String, name: String, connect: () -> SftpSeedUpload, operations: ClientOperations,
        current: () -> Boolean, pollMillis: Long = 2_000, checkLimitMillis: Long = 6 * 3_600_000L,
        progress: (Step, Long) -> Unit
    ): Outcome {
        var step: Step? = null
        return try {
            attempt(request, created, clientRoot, name, connect, operations, current, pollMillis, checkLimitMillis) { next, count ->
                step = next
                progress(next, count)
            }
        } catch (cancel: CancellationException) {
            currentCoroutineContext().ensureActive()
            // The owner fence ended this run, not the caller.
            interrupted(step, "$clientRoot/$name", "The connection changed or you stopped it.")
        } catch (_: Exception) {
            interrupted(step, "$clientRoot/$name", "The client could not be read.")
        }
    }

    private fun interrupted(step: Step?, folder: String, reason: String) = when (step) {
        null -> Outcome.Refused(reason)
        Step.UPLOADING -> Outcome.Refused(reason, folder)
        else -> Outcome.Review(folder, "$reason The torrent may already be there.")
    }

    private suspend fun attempt(
        request: TorrentMetainfoBuilder.Request, created: TorrentMetainfoBuilder.Created,
        clientRoot: String, name: String, connect: () -> SftpSeedUpload, operations: ClientOperations,
        current: () -> Boolean, pollMillis: Long, checkLimitMillis: Long, progress: (Step, Long) -> Unit
    ): Outcome = withContext(Dispatchers.IO + RemoteWriteOwnerFence(current)) {
        unsupported(created, request)?.let { return@withContext Outcome.Refused(it) }
        val source = try { ClientAddSource.TorrentFile(created.torrent) }
            catch (_: IllegalArgumentException) { return@withContext Outcome.Refused("This torrent could not be read back.") }
        val hash = source.infoHash
        val folder = "$clientRoot/$name"
        val before = try {
            val offered = operations.session(refresh = true).capabilities
            when {
                !offered.containsAll(NEEDED) -> "This client cannot add a stopped torrent in a chosen folder and check it."
                operations.client.torrent(hash) != null -> "This torrent is already in that client."
                else -> null
            }
        } catch (cancel: CancellationException) { throw cancel }
          catch (_: Exception) { "The client could not be read." }
        if (before != null) return@withContext Outcome.Refused(before)

        val upload = try { connect() } catch (_: IOException) {
            return@withContext Outcome.Refused("SFTP sign-in failed. Check the password and host fingerprint.")
        }
        val added = upload.use {
            fun undo(reason: String) = Outcome.Refused(reason, if (upload.discard()) null else folder)
            progress(Step.UPLOADING, 0)
            try { upload.send(parts(request)) { progress(Step.UPLOADING, it) } }
            catch (failure: IOException) { return@withContext undo(failure.message ?: "The upload failed") }
            catch (failure: SecurityException) { return@withContext undo("A source file can no longer be read") }
            if (!current()) return@withContext undo("Upload stopped")
            progress(Step.ADDING, 0)
            val result = operations.add(ClientAddRequest(source, folder, startNow = false))
            if (result is ClientOperationOutcome.Refused) return@withContext undo(result.reason)
            result
        }
        if (added is ClientOperationOutcome.Uncertain)
            return@withContext Outcome.Review(folder, "The client's reply was lost, so the torrent may be there.")
        fun here(row: ClientTorrent?) = row != null && row.hash.equals(hash, ignoreCase = true) &&
            ClientHashes.sameDirectory(row.downloadDirectory, folder)
        val registered = (added as? ClientOperationOutcome.Verified)?.observed ?: (added as? ClientOperationOutcome.Pending)?.observed
        if (!here(registered)) return@withContext Outcome.Review(folder, "The client did not confirm the torrent in this folder.")

        progress(Step.CHECKING, 0)
        val requested = operations.recheck(hash)
        if (requested is ClientOperationOutcome.Refused || requested is ClientOperationOutcome.Uncertain)
            return@withContext Outcome.Review(folder, "The torrent was added, but the client did not accept a full check.")
        val began = System.nanoTime()
        var checked = false
        var settled = 0
        while (true) {
            val row = read(operations, hash)
            if (!here(row)) return@withContext Outcome.Review(folder, "The torrent changed on the client during its check.")
            requireNotNull(row)
            if (row.runState == ClientRunState.CHECKING) { checked = true; settled = 0 } else {
                if (row.runState.started == true)
                    return@withContext Outcome.Review(folder, "The torrent was started by something else before its check finished.")
                if (whole(row, created)) break
                // A client may answer before its queued check begins, so a short wait proves nothing.
                if (++settled >= if (checked) SETTLED else UNSTARTED) return@withContext Outcome.Review(folder,
                    "The client did not confirm every piece. The torrent is stopped there and nothing was downloaded.")
            }
            progress(Step.CHECKING, row.completedBytes ?: 0)
            if (System.nanoTime() - began > checkLimitMillis * 1_000_000)
                return@withContext Outcome.Review(folder, "The client is still checking. Start the torrent there once it is complete.")
            delay(pollMillis)
        }

        progress(Step.STARTING, created.totalBytes)
        val started = operations.setStarted(hash, true, folder)
        val row = (started as? ClientOperationOutcome.Verified)?.observed
        if (!here(row) || row == null || !whole(row, created))
            return@withContext Outcome.Review(folder, "Every piece matched, but the client did not confirm Start.")
        Outcome.Started(folder, row.runState == ClientRunState.SEEDING)
    }

    /** A long check should survive a few lost replies. */
    private suspend fun read(operations: ClientOperations, hash: String): ClientTorrent? {
        repeat(READS - 1) {
            try { return operations.client.torrent(hash) }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { delay(READ_GAP_MILLIS) }
        }
        return operations.client.torrent(hash)
    }

    /** Clients may count virtual padding in both figures. */
    private fun whole(row: ClientTorrent, created: TorrentMetainfoBuilder.Created) = row.totalBytes == row.completedBytes &&
        (row.totalBytes ?: -1) in created.totalBytes..created.totalBytes + created.paddingBytes

    private val NEEDED = setOf(ClientCapability.ADD_TORRENT_FILE, ClientCapability.ADD_STOPPED,
        ClientCapability.ADD_TO_DIRECTORY, ClientCapability.RECHECK, ClientCapability.START_STOP)
    private const val SETTLED = 3
    private const val READS = 5
    private const val READ_GAP_MILLIS = 3_000L
    private const val UNSTARTED = 15
}
