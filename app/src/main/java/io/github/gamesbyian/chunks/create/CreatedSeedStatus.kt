package io.github.gamesbyian.chunks.create

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.heightIn
import io.github.gamesbyian.chunks.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.gamesbyian.chunks.LocalEngineHolder
import io.github.gamesbyian.chunks.TransferCollectionStore
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.privacy.SecureWindowFlag
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.privacy.TransferPrivacyVisibility
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/** A sample of the original registration. Never start the engine or announce to obtain it. */
internal data class SeedReading(val summary: String, val uploaded: Long, val at: Long) {
    fun since(first: SeedReading): String {
        if (uploaded < first.uploaded || first.uploaded < 0 || at < first.at)
            return tr("create.created_seed_status.upload_counter_or_clock_changed_check_again",
                "Upload counter or clock changed. Check again.")
        return tr("create.created_seed_status.uploaded_since_monitoring_began_bytes_over_seconds",
            "Uploaded since monitoring began · {uploaded} bytes over {at} seconds",
            uploaded - first.uploaded, (at - first.at) / 1000)
    }
}

internal fun createdSeedReading(engine: LocalTorrentEngine, seed: CreateSeedCopy.Outcome.Seeding): SeedReading? {
    val original = seed.registration
    if (original.infoHash != seed.identity.legacyLocator() ||
        original.verifiedV2Identity != seed.identity.takeIf { it.v2 != null }) return null
    val row = engine.registeredStatus(original, readTrackers = true) ?: return null
    val state = when {
        row.error != null -> tr("create.created_seed_status.engine_error_check_details", "Engine error. Check Details.")
        row.stopped -> tr("common.stopped_2", "Stopped")
        row.state == LocalTransferState.CHECKING -> tr("create.created_seed_status.checking_files", "Checking files")
        row.state == LocalTransferState.SEEDING && row.progressPpm == 1_000_000 -> tr("common.seeding", "Seeding")
        else -> tr("create.created_seed_status.seed_status_unconfirmed", "Seed status unconfirmed")
    }
    val trackers = row.trackers
    val reports = when {
        trackers == null -> tr("create.created_seed_status.tracker_status_unavailable", "Tracker status unavailable")
        trackers.total == 0 -> tr("create.created_seed_status.no_trackers", "No trackers")
        else -> tr("create.created_seed_status.trackers_reporting_success_of",
            "Trackers reporting success · {working} of {total}",
            trackers.working, trackers.total)
    }
    return SeedReading(tr("create.created_seed_status.last_check_connected_peers_uploaded_payload_bytes",
        "Last check · {state}\n{reports}\nConnected peers · {peers}\nUploaded payload · {payloadUploadedBytes} bytes\nThese readings " +
        "cannot confirm public reachability or a complete download by anyone else.",
        state, reports, row.peers, row.payloadUploadedBytes),
        row.payloadUploadedBytes, System.currentTimeMillis())
}

@Composable
internal fun CreatedSeedStatus(seed: CreateSeedCopy.Outcome.Seeding, isCurrent: () -> Boolean) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val policy = TransferPrivacyPolicyStore.revision
    val foreground = TransferPrivacyRuntime.lifecycleRevision
    val visibility = TransferPrivacyRuntime.visibilityRevision
    val current by rememberUpdatedState(isCurrent)
    val activity = LocalActivity.current
    key(seed, lifecycle, policy, foreground, visibility, activity) {
        var secure by remember { mutableStateOf(false) }
        SecureWindowFlag.Protect(activity, secure)
        val scope = rememberCoroutineScope()
        var reading by remember { mutableStateOf(false) }
        var report by remember { mutableStateOf<String?>(null) }
        fun valid() = current() && lifecycle.currentState == Lifecycle.State.RESUMED &&
            policy == TransferPrivacyPolicyStore.revision && foreground == TransferPrivacyRuntime.lifecycleRevision &&
            visibility == TransferPrivacyRuntime.visibilityRevision
        var monitor by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
        androidx.lifecycle.compose.LifecycleResumeEffect(seed) {
            onPauseOrDispose {
                monitor?.cancel()
                report = null
                secure = false
            }
        }
        fun checkSeed(repeat: Boolean) {
            if (!valid() || reading || monitor != null) return
            fun decision() = TransferPrivacyVisibility.current(context.applicationContext, activity,
                TransferCollectionStore.LOCAL_ENGINE_SCOPE)
            report = null
            val engine = LocalEngineHolder.current()
            val job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                var first: SeedReading? = null
                try {
                    do {
                        if (!valid() || !decision().mayShow) {
                            report = if (valid()) tr("create.created_seed_status.unlock_local_transfers_before_checking",
                                "Unlock Local transfers before checking.") else null
                            break
                        }
                        reading = true
                        val sample = withContext(Dispatchers.IO) {
                            try { engine?.let { createdSeedReading(it, seed) } }
                            catch (cancel: CancellationException) { throw cancel }
                            catch (_: Exception) { null }
                        }
                        val access = if (valid()) decision() else null
                        if (access?.mayShow != true || !valid() || (access.needsSecureWindow && activity == null)) {
                            report = null
                            break
                        }
                        secure = access.needsSecureWindow
                        if (sample == null || LocalEngineHolder.current() !== engine) {
                            report = tr("create.created_seed_status.the_original_seed_session_could_not_be",
                                "The original seed session could not be confirmed. Check On this device.")
                            break
                        }
                        val baseline = first ?: sample
                        first = baseline
                        report = sample.summary + "\nObserved · ${java.time.Instant.ofEpochMilli(sample.at)}" +
                            if (repeat) "\n" + sample.since(baseline) else ""
                        reading = false
                        if (repeat) kotlinx.coroutines.delay(10_000)
                    } while (repeat)
                } finally {
                    reading = false
                    monitor = null
                }
            }
            monitor = job
            job.start()
        }
        val button = Modifier.heightIn(min = 48.dp)
        OutlinedButton({ checkSeed(false) }, button, enabled = monitor == null) {
            Text(if (reading) tr("create.created_seed_status.checking_seed", "Checking seed…") else tr("create.created_seed_status.check_seed_and_peer_activity",
                "Check seed and peer activity"))
        }
        if (monitor == null) OutlinedButton({ checkSeed(true) }, button) {
            Text(tr("create.created_seed_status.monitor_this_seed_every_10_seconds_while", "Monitor this seed every 10 seconds while open"))
        } else OutlinedButton({ monitor?.cancel() }, button) { Text(tr("common.stop_checking", "Stop checking")) }
        report?.let { shown ->
            val clipboard = io.github.gamesbyian.chunks.rememberInformationClipboard(seed to shown, sensitive = true) {
                valid() && !reading && report == shown && TransferPrivacyVisibility.current(context.applicationContext,
                    activity, TransferCollectionStore.LOCAL_ENGINE_SCOPE).mayShow
            }
            io.github.gamesbyian.chunks.SelectableInformation(clipboard) {
                Text(shown, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            }
            OutlinedButton({ clipboard.copy(shown) }, Modifier.heightIn(min = 48.dp)) { Text(tr("create.created_seed_status.copy_seed_status",
                "Copy seed status")) }
        }
    }
}
