package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalFolderOwner
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import java.io.File
import kotlinx.coroutines.delay

/**
 * The second job of a cross-seed: the verified independent copy, registered through the one Local Add sequence and
 * started only after the engine itself has matched every piece. It never downloads, and never touches the first job.
 */
internal object LocalCandidateSeed {
    class Copy(val definition: ByteArray, val identity: TorrentIdentity, val folder: File)

    enum class Result(val message: String) {
        SEEDING("The second transfer matched every piece and is seeding from its own copy. The original was not changed."),
        VERIFIED("The second transfer matched every piece and is stopped. Start it in Transfers when you want."),
        HELD("The second transfer matched every piece but was not started. The queue is full or its folder needs review in Transfers."),
        INCOMPLETE("The second transfer was added stopped, but not every piece matched. Nothing was downloaded. Review it in Transfers."),
        REFUSED("The second transfer was not added. The copied files are kept."),
        UNCERTAIN("The second transfer could not be confirmed. Check Transfers before trying again.")
    }

    /** Verified copies waiting for a decision about their first registration. */
    val ready = mutableStateMapOf<LocalFolderOwner, Copy>()

    suspend fun run(engine: LocalTorrentEngine, copy: Copy, start: Boolean, timeoutMs: Long = 600_000): Result {
        val execution = LocalAddExecution.torrent(engine, copy.definition, copy.folder, skipsRequested = false,
            reviewedSkips = { null }, startNow = false, reviewedFileIdentity = copy.identity)
        val added = (execution.added as? LocalAddResult.AddedStopped)?.status ?: return Result.REFUSED
        if (added.infoHash != copy.identity.legacyLocator() || added.nativeReviewToken.isBlank()) return Result.UNCERTAIN
        val checked = try { check(engine, copy.identity, added, execution.verifyingExisting, timeoutMs) }
            catch (_: java.io.IOException) { null } ?: return Result.UNCERTAIN
        if (checked.progressPpm != 1_000_000 || checked.payloadDownloadedBytes != 0L) return Result.INCOMPLETE
        if (!start) return Result.VERIFIED
        val started = engine.setRegisteredStarted(added, true) { LocalAddExecution.addCapacityHold(engine, added) }
        return when (started.outcome) {
            LocalCommandOutcome.VERIFIED -> Result.SEEDING
            LocalCommandOutcome.REFUSED -> Result.HELD
            else -> Result.UNCERTAIN
        }
    }

    /** The stopped registration after its own piece check, or null when it changed or did not settle. */
    private suspend fun check(engine: LocalTorrentEngine, identity: TorrentIdentity, added: LocalTransferStatus,
                              checking: Boolean, timeoutMs: Long): LocalTransferStatus? {
        if (!checking) return engine.recheckRegistration(added, timeoutMs).status?.takeIf { it.stopped && added.matches(it) }
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        while (true) {
            val row = (if (identity.v2 == null) engine.exactStatus(added.infoHash) else engine.exactStatus(identity)) ?: return null
            if (!added.matches(row) || row.error != null) return null
            if (row.stopped && row.state != LocalTransferState.CHECKING && !row.stopsAfterCheck) return row
            if (System.nanoTime() >= deadline) return null
            delay(200)
        }
    }

    private fun LocalTransferStatus.matches(row: LocalTransferStatus) = nativeReviewToken == row.nativeReviewToken &&
        savePath == row.savePath && verifiedV2Identity == row.verifiedV2Identity
}

@Composable
internal fun LocalCandidateSeedReview(row: UnifiedTransferObservation, gate: DetailCopyOwner) {
    val owner = LocalFolderOwner(row.key.identity, row.localRegistration ?: return, row.reportedSaveFolder ?: return)
    val copy = LocalCandidateSeed.ready[owner] ?: return
    val touch = Modifier.heightIn(min = 48.dp)
    fun confirm(start: Boolean) {
        val engine = LocalEngineHolder.current() ?: return
        if (!gate.current() || LocalCandidateSeed.ready[owner] !== copy) return
        LocalDetailsRuns.run(row.key.infoHash, row.key.storedIdentity()) {
            // One attempt per verified copy. A repeat needs a fresh comparison.
            if (LocalCandidateSeed.ready.remove(owner) !== copy || LocalEngineHolder.current() !== engine)
                return@run LocalDetailsRuns.ENGINE_UNAVAILABLE
            LocalCandidateSeed.run(engine, copy, start).message
        }
    }
    Text("A verified copy for ${listOfNotNull(copy.identity.v1, copy.identity.v2).joinToString(" / ")} is in ${copy.folder.path}.")
    Text("Add it as a second transfer on this device. Chunks checks every piece again and never downloads here. " +
        "Seeding contacts that torrent's own trackers and peers. This transfer and its files stay as they are.")
    ResponsiveActionGroup(maxColumns = 2) { place ->
        OutlinedButton(modifier = place, onClick = { confirm(true) }) { Text("Add, verify and seed the copy") }
        OutlinedButton(modifier = place, onClick = { confirm(false) }) { Text("Add and verify, keep it stopped") }
        OutlinedButton(modifier = place, onClick = { LocalCandidateSeed.ready.remove(owner) }) { Text("Not now, keep the files") }
    }
}
