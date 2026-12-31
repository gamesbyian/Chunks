package io.github.gamesbyian.chunks

import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.github.gamesbyian.chunks.model.EnvironmentAvailability
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.rpc.ClientRunState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/** What one client just said about one transfer it is downloading. Null where it did not say. */
internal data class LiveNumbers(val hash: String, val completedBytes: Long?, val downloadBytesPerSecond: Long?,
                                val uploadBytesPerSecond: Long?, val downloading: Boolean)

/** One read-only request for exactly the given transfers. */
internal fun interface LiveProgressRead { suspend fun read(hashes: List<String>): List<LiveNumbers> }

/** [owner] changes with the account or its credentials; a reader never outlives it. */
internal class LiveProgressReader(val owner: Any, val open: () -> LiveProgressRead)

/**
 * How often the transfers that are downloading are read again between the ordinary full reads. Only the numbers
 * come from here: which transfers exist, their state and their freshness still come from the ordinary read.
 */
internal object LiveProgressCadence {
    const val PERIOD_MS = 1_000L
    /** Started but receiving nothing. */
    const val WAITING_MS = 5_000L
    const val READ_TIMEOUT_MS = 10_000L
    const val MAX_TRANSFERS = 100

    fun eligible(row: UnifiedTransferObservation): Boolean = row.started == true && row.metadataPending != true &&
        row.checkingExistingData != true && !row.hasError && row.progressPpm?.let { it < 1_000_000 } == true &&
        // Reports for a BEP 52 registration need the full list to prove which one they belong to.
        row.qbittorrentRegistration == null && row.key.identity.v2 == null

    /** Nothing is asked of a client whose ordinary read is under way, failed or out of date. */
    fun wanted(source: EnvironmentTransferSnapshot?): List<UnifiedTransferObservation> =
        if (source == null || source.availability != EnvironmentAvailability.LIVE) emptyList()
        else source.transfers.filter(::eligible).sortedByDescending { it.downloadBytesPerSecond ?: 0L }.take(MAX_TRANSFERS)

    /** Rest after a read that took [tookMillis]: a slow client is busy for at most a third of the time. */
    fun rest(tookMillis: Long, receiving: Boolean): Long =
        maxOf((if (receiving) PERIOD_MS else WAITING_MS) - tookMillis, tookMillis * 2, 0L)

    fun restAfterFailure(failures: Int): Long = minOf(60_000L, 5_000L shl (failures - 1).coerceIn(0, 4))
}

/** The newest numbers of one client. */
internal class LiveProgressFrame(val owner: Any, val observedAtEpochMillis: Long, val rows: Map<String, LiveNumbers>) {
    /** Numbers read before [source] are older than what it already shows. */
    fun over(source: EnvironmentTransferSnapshot): EnvironmentTransferSnapshot =
        if (source.observedAtEpochMillis == null || source.observedAtEpochMillis > observedAtEpochMillis) source
        else source.copy(transfers = source.transfers.map { row ->
            rows[row.key.infoHash]?.takeIf { LiveProgressCadence.eligible(row) }?.let { it.over(row) } ?: row })
}

internal fun LiveNumbers.over(row: UnifiedTransferObservation): UnifiedTransferObservation {
    val size = row.sizeBytes
    val done = completedBytes?.takeIf { size != null && size > 0 && it in 0..size }
    val before = row.completedPayloadBytes
    return row.copy(
        downloadBytesPerSecond = downloadBytesPerSecond ?: row.downloadBytesPerSecond,
        uploadBytesPerSecond = uploadBytesPerSecond ?: row.uploadBytesPerSecond,
        progressPpm = done?.let { (it.toDouble() / requireNotNull(size) * 1_000_000).toInt().coerceIn(0, 1_000_000) } ?: row.progressPpm,
        completedPayloadBytes = done ?: before,
        remainingWantedBytes = row.remainingWantedBytes?.let { left ->
            if (done == null || before == null) left else (left - (done - before)).coerceIn(0L, size) })
}

private const val REPORT_AGAIN_MS = 60_000L

/** Readers for the clients that this screen may show right now. */
@Composable
internal fun liveProgressReaders(server: CombinedServerSource?, serverId: EnvironmentId?, saved: List<CombinedSavedProfile>,
                                 protocols: List<CombinedReadOnlyProtocolProfile>): Map<EnvironmentId, LiveProgressReader> = buildMap {
    saved.forEach { profile ->
        val open = profile.liveProgress ?: return@forEach
        put(EnvironmentId(profile.id), LiveProgressReader(requireNotNull(profile.aliasScope), open))
    }
    val read = server?.liveProgress
    val session = server?.authenticatedSession
    if (serverId != null && read != null && session != null) put(serverId, LiveProgressReader(session) { read })
    protocols.forEach { profile ->
        val operations = profile.operations ?: return@forEach
        put(profile.environment, LiveProgressReader(profile.identityWitness) {
            val client = operations().client
            LiveProgressRead { hashes -> client.liveProgress(hashes).map { row ->
                LiveNumbers(row.hash.lowercase(), row.completedBytes, row.downloadBytesPerSecond, row.uploadBytesPerSecond,
                    downloading = row.runState == ClientRunState.DOWNLOADING) } }
        })
    }
}

/**
 * [sources] with the newest progress and speeds of transfers that are downloading. One request at a time per
 * client, only while the screen is started, only with the Adaptive refresh choice, and only for what is listed.
 * [reread] asks for the ordinary read when a transfer finished or changed state, or when these reads fail, so a
 * silent client is reported by the same status as always and old numbers never pass for new ones.
 */
@Composable
internal fun rememberLiveProgress(sources: List<EnvironmentTransferSnapshot>, readers: Map<EnvironmentId, LiveProgressReader>,
                                  mode: RemoteInventoryRefresh?, reread: (EnvironmentId) -> Unit): List<EnvironmentTransferSnapshot> {
    var frames by remember { mutableStateOf<Map<EnvironmentId, LiveProgressFrame>>(emptyMap()) }
    val latest by rememberUpdatedState(sources)
    val latestReaders by rememberUpdatedState(readers)
    val latestReread by rememberUpdatedState(reread)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val authorization = TransferPrivacyPolicyStore.revision to TransferPrivacyRuntime.lifecycleRevision
    val active = remember(sources, mode) {
        if (mode != RemoteInventoryRefresh.ADAPTIVE) emptySet()
        else sources.asSequence()
            .filter { it.availability == EnvironmentAvailability.LIVE && it.transfers.any(LiveProgressCadence::eligible) }
            .map { it.environment }.toSet()
    }
    readers.forEach { (id, reader) ->
        if (id !in active) return@forEach
        key(id) {
            LaunchedEffect(reader.owner, authorization, lifecycle) {
                fun current() = latestReaders[id]?.owner == reader.owner && authorization ==
                    (TransferPrivacyPolicyStore.revision to TransferPrivacyRuntime.lifecycleRevision)
                var session: LiveProgressRead? = null
                var failures = 0
                // Transfers already reported to the ordinary read, so one that both reads describe differently is not re-read for ever.
                val reported = mutableMapOf<String, Long>()
                lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                    while (true) {
                        val wanted = LiveProgressCadence.wanted(latest.firstOrNull { it.environment == id })
                        if (wanted.isEmpty() || !current()) { delay(LiveProgressCadence.PERIOD_MS); continue }
                        val began = SystemClock.elapsedRealtime()
                        val asked = System.currentTimeMillis()
                        var refused = false
                        val got = try {
                            withContext(Dispatchers.IO) { withTimeout(LiveProgressCadence.READ_TIMEOUT_MS) {
                                (session ?: reader.open().also { session = it }).read(wanted.map { it.key.infoHash }) } }
                        } catch (cancel: CancellationException) {
                            if (cancel !is TimeoutCancellationException) throw cancel
                            null
                        } catch (failure: Exception) { refused = isLoginRefused(failure); null }
                        if (!current()) continue
                        if (got == null) {
                            failures++
                            session = null
                            // A refused sign-in is never tried again from here; the ordinary read reports it.
                            if (refused || failures == 2) latestReread(id)
                            delay(LiveProgressCadence.restAfterFailure(failures))
                            continue
                        }
                        failures = 0
                        val rows = got.associateBy { it.hash.lowercase() }
                        frames = frames + (id to LiveProgressFrame(reader.owner, asked, rows))
                        val settled = wanted.filter { row -> rows[row.key.infoHash].let { now ->
                            now == null || !now.downloading || row.sizeBytes != null && now.completedBytes == row.sizeBytes } }
                        val took = SystemClock.elapsedRealtime() - began
                        val news = settled.any { began - (reported[it.key.infoHash] ?: Long.MIN_VALUE / 2) >= REPORT_AGAIN_MS }
                        settled.forEach { if (news) reported[it.key.infoHash] = began }
                        if (news) {
                            latestReread(id)
                            // The ordinary read answers this; until it does, asking again would say the same.
                            delay(LiveProgressCadence.WAITING_MS)
                        } else delay(LiveProgressCadence.rest(took, got.any { (it.downloadBytesPerSecond ?: 0L) > 0L }))
                    }
                }
            }
        }
    }
    return remember(sources, frames, readers.mapValues { it.value.owner }) {
        sources.map { source -> frames[source.environment]
            ?.takeIf { source.environment != EnvironmentSnapshots.LOCAL && it.owner == readers[source.environment]?.owner }
            ?.over(source) ?: source }
    }
}
