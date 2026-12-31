package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.SlowDownloadDiagnosis
import io.github.gamesbyian.chunks.model.TransferDetailReadState
import io.github.gamesbyian.chunks.model.UnifiedTransferDetail
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private sealed interface DiagnosisRun {
    data object Idle : DiagnosisRun
    data class Watching(
        val token: Int,
        val window: SlowDownloadDiagnosis.Window,
        val samples: List<SlowDownloadDiagnosis.Sample>
    ) : DiagnosisRun
    /** The diagnosed read and samples; findings are drawn with the free-space reading once it arrives. */
    data class Done(val token: Int, val detail: UnifiedTransferDetail, val samples: List<SlowDownloadDiagnosis.Sample>) : DiagnosisRun
    data object Cancelled : DiagnosisRun
    data class TimedOut(val reads: Int) : DiagnosisRun

    val readToken: Int?
        get() = when (this) {
            is Watching -> token
            is Done -> token
            else -> null
        }
}

/** One line per finding; the stage, evidence kind and safe next action are all in the text, not only in styling. */
internal fun diagnosisLines(findings: List<SlowDownloadDiagnosis.Finding>): List<String> = findings.map { finding ->
    "${finding.stage.label} (${finding.evidence.label.lowercase()}): ${finding.text}" +
        (finding.nextAction?.let { " Next: $it" } ?: "")
}

/**
 * F08.12: user-started, cancellable "Diagnose slow download" for the exact transfer in canonical Details. It
 * watches the CURRENT reads Details already receives. It asks a remote client once for its free space and for what its
 * transfer list leaves out.
 */
@Composable
internal fun SlowDownloadDiagnosisSection(
    detail: UnifiedTransferDetail,
    /** Asks a remote client once per check for what its transfer list leaves out. Null: nothing is asked. */
    readReported: (suspend () -> SlowDownloadDiagnosis.Reported)? = null,
    /** Reads free space where this transfer saves; run off the main thread once per check. Null: no storage stage. */
    readFreeSpace: (suspend () -> SlowDownloadDiagnosis.FreeSpace)? = null
) {
    val readOwner = Triple(detail.readContinuity?.ownerGeneration, detail.observation?.localRegistration,
        detail.observation?.reportedSaveFolder)
    var run by remember(detail.key, readOwner) { mutableStateOf<DiagnosisRun>(DiagnosisRun.Idle) }
    var nextToken by remember(detail.key, readOwner) { mutableStateOf(0) }
    var freeSpace by remember(detail.key, readOwner) { mutableStateOf<SlowDownloadDiagnosis.FreeSpace?>(null) }
    var window by rememberSaveable(detail.key.environment.value, detail.key.storedIdentity()) {
        mutableStateOf(SlowDownloadDiagnosis.Window.TEN_SECONDS)
    }
    var reported by remember(detail.key, readOwner) { mutableStateOf(SlowDownloadDiagnosis.Reported()) }
    val watching = run as? DiagnosisRun.Watching

    val activeToken = run.readToken
    // One request lifetime for both optional reads. A completed watch can still receive its evidence.
    if (activeToken != null) LaunchedEffect(detail.key, readOwner, activeToken) {
        if (readReported != null) launch {
            val observed = try {
                withContext(Dispatchers.IO) { readReported() }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                SlowDownloadDiagnosis.Reported(asked = true)
            }
            if (run.readToken == activeToken) reported = observed
        }
        if (readFreeSpace != null) launch {
            val observed = try {
                withContext(Dispatchers.IO) { readFreeSpace() }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                SlowDownloadDiagnosis.FreeSpace.Unreadable
            }
            if (run.readToken == activeToken) freeSpace = observed
        }
    }

    // Each newer current read is one watched sample; enough of them, over enough time, ends the watch.
    LaunchedEffect(detail.key, readOwner, detail.observedAtEpochMillis, detail.readState, detail.readContinuity, watching?.token) {
        val current = run as? DiagnosisRun.Watching ?: return@LaunchedEffect
        val sample = SlowDownloadDiagnosis.sample(detail)
        val samples = SlowDownloadDiagnosis.watchDetail(current.samples, detail)
        val stateExplainsDelay = sample != null && detail.observation?.let(SlowDownloadDiagnosis::conclusiveNow) == true
        run = if (stateExplainsDelay || SlowDownloadDiagnosis.enoughWatched(samples, current.window)) {
            DiagnosisRun.Done(current.token, detail, samples)
        } else {
            current.copy(samples = samples)
        }
    }
    if (watching != null) LaunchedEffect(detail.key, readOwner, watching.token) {
        delay(SlowDownloadDiagnosis.TIMEOUT_MILLIS)
        val still = run as? DiagnosisRun.Watching
        if (still?.token == watching.token) run = DiagnosisRun.TimedOut(still.samples.size)
    }

    val current = detail.readState == TransferDetailReadState.CURRENT
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Diagnose slow download", style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.semantics { heading() })
            Text("Watch this transfer's progress using the client's current reads.", style = MaterialTheme.typography.bodySmall)
            Text("Observation window", style = MaterialTheme.typography.bodyMedium)
            ResponsiveActionGroup(maxColumns = 3) { cell ->
                SlowDownloadDiagnosis.Window.entries.forEach { choice ->
                    FilterChip(
                        selected = choice == (watching?.window ?: window),
                        enabled = watching == null,
                        onClick = { window = choice },
                        label = { Text("${choice.seconds} seconds", Modifier.fillMaxWidth(), textAlign = androidx.compose.ui.text.style.TextAlign.Center) },
                        modifier = cell.heightIn(min = 48.dp)
                    )
                }
            }
            val status: List<String> = when (val state = run) {
                DiagnosisRun.Idle -> emptyList()
                is DiagnosisRun.Watching -> {
                    val span = if (state.samples.size < 2) 0
                        else (state.samples.last().atEpochMillis - state.samples.first().atEpochMillis) / 1000
                    if (current) listOf("Watching current reads: ${state.samples.size} so far, ${span}s watched.")
                    else listOf("Waiting for a current read. ${detail.readState.explanation}")
                }
                is DiagnosisRun.Done -> {
                    val context = if (current) emptyList() else listOf("Results from the last check. ${detail.readState.explanation}")
                    val findings = remember(state, freeSpace, reported) {
                        diagnosisLines(SlowDownloadDiagnosis.diagnose(state.detail, state.samples, freeSpace, reported))
                    }
                    context + findings +
                        "Tested: read from the client during this check. Inferred: a likely cause. Unknown: unavailable evidence."
                }
                DiagnosisRun.Cancelled -> listOf("Check cancelled. Nothing was changed.")
                is DiagnosisRun.TimedOut -> listOf("Stopped after ${SlowDownloadDiagnosis.TIMEOUT_MILLIS / 60_000} min: " +
                    "only ${state.reads} current reads arrived, so the check could not finish. Nothing was changed.")
            }
            if (status.isNotEmpty()) Column(Modifier.testTag("slow-download-diagnosis-status")
                .semantics { liveRegion = LiveRegionMode.Polite }, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                status.forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
            }
            if (watching != null) OutlinedButton(onClick = { run = DiagnosisRun.Cancelled },
                modifier = Modifier.heightIn(min = 48.dp).testTag("slow-download-diagnosis-cancel")) { Text("Cancel check") }
            else {
                OutlinedButton(enabled = current, modifier = Modifier.heightIn(min = 48.dp).testTag("slow-download-diagnosis-start"),
                    onClick = {
                    val observation = detail.observation
                    val first = SlowDownloadDiagnosis.sample(detail)
                    val token = ++nextToken
                    reported = SlowDownloadDiagnosis.Reported()
                    freeSpace = null
                    run = if (observation != null && first != null && SlowDownloadDiagnosis.conclusiveNow(observation))
                        DiagnosisRun.Done(token, detail, listOf(first))
                    else DiagnosisRun.Watching(token, window, listOfNotNull(first))
                }) { Text(if (run == DiagnosisRun.Idle) "Diagnose" else "Diagnose again") }
                if (!current) Text("Needs a current read: ${detail.readState.explanation}",
                    style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

/**
 * Free space on this device's volume that holds a Local transfer's engine-reported save folder. The folder must be
 * an absolute, normalized, existing directory (not a link); anything else is [SlowDownloadDiagnosis.FreeSpace.Unreadable].
 * A remote path names another machine's disk, so only that client itself is asked. Call off the main thread.
 */
internal object LocalSaveFolderFreeSpace {
    fun read(folder: String?, available: (File) -> Long = { android.os.StatFs(it.path).availableBytes }):
        SlowDownloadDiagnosis.FreeSpace {
        val file = folder?.let(::File) ?: return SlowDownloadDiagnosis.FreeSpace.Unreadable
        if (!file.isAbsolute || file.toPath().normalize() != file.toPath() ||
            !Files.isDirectory(file.toPath(), LinkOption.NOFOLLOW_LINKS)) return SlowDownloadDiagnosis.FreeSpace.Unreadable
        val bytes = available(file)
        return if (bytes >= 0) SlowDownloadDiagnosis.FreeSpace.Bytes(bytes) else SlowDownloadDiagnosis.FreeSpace.Unreadable
    }

    /** The reader Details uses: Local reads its own volume, a remote client reports its own through [remote], if connected. */
    fun readerFor(detail: UnifiedTransferDetail, remote: ProtocolMoveTarget? = null): suspend () -> SlowDownloadDiagnosis.FreeSpace =
        if (detail.key.environment != io.github.gamesbyian.chunks.model.EnvironmentSnapshots.LOCAL) {
            { remoteSpace(detail, remote) }
        } else {
            val folder = detail.observation?.reportedSaveFolder
            ({ read(folder) })
        }

    /** A v1 job, or a v2 or hybrid qBittorrent job whose exact registration is known. */
    private fun askable(detail: UnifiedTransferDetail) = detail.observation?.qbittorrentRegistration != null ||
        detail.key.identity.v1 != null && detail.key.identity.v2 == null

    /** Null for this device, whose transfer list already carries these. */
    fun reportedReaderFor(detail: UnifiedTransferDetail, remote: ProtocolMoveTarget?):
        (suspend () -> SlowDownloadDiagnosis.Reported)? {
        val row = detail.observation
        if (remote == null || row == null || !askable(detail) || remote.id != detail.key.environment.value) return null
        return {
            if (!remote.ownerCurrent()) SlowDownloadDiagnosis.Reported() else withTimeoutOrNull(15_000) {
                val (client, hash) = BatchLabels.jobOn(remote.createOperations().client, row)
                    ?: return@withTimeoutOrNull SlowDownloadDiagnosis.Reported()
                suspend fun <T> optional(read: suspend () -> T?): T? = try { read() }
                    catch (cancel: CancellationException) { throw cancel } catch (_: Exception) { null }
                val facts = SlowDownloadDiagnosis.Reported(
                    if (client.reportsTrackerStatus) optional { client.trackerStatus(hash) } else null,
                    optional { client.connectedPeerCount(hash) }, optional { client.checkingData(hash) }, asked = true)
                facts.takeIf { remote.ownerCurrent() }
            } ?: SlowDownloadDiagnosis.Reported(asked = true)
        }
    }

    /** One read from the exact connected client of this transfer. */
    private suspend fun remoteSpace(detail: UnifiedTransferDetail, remote: ProtocolMoveTarget?): SlowDownloadDiagnosis.FreeSpace {
        val row = detail.observation
        if (remote == null || row == null || !askable(detail) || remote.id != detail.key.environment.value || !remote.ownerCurrent())
            return SlowDownloadDiagnosis.FreeSpace.NotReported
        val bytes = withTimeoutOrNull(15_000) {
            BatchLabels.jobOn(remote.createOperations().client, row)?.let { (client, hash) -> client.freeSpaceFor(hash) }
        }
        return if (bytes == null || !remote.ownerCurrent()) SlowDownloadDiagnosis.FreeSpace.NotReported
            else SlowDownloadDiagnosis.FreeSpace.Bytes(bytes)
    }
}
