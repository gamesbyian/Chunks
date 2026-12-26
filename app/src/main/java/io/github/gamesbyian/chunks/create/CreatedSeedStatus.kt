package io.github.gamesbyian.chunks.create

import android.app.Activity
import android.content.ContextWrapper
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

/** A sample of the original registration. Never start the engine or announce to obtain it. */
internal data class SeedReading(val summary: String, val uploaded: Long, val at: Long) {
    fun since(first: SeedReading): String {
        if (uploaded < first.uploaded || first.uploaded < 0 || at < first.at)
            return "Upload counter or clock changed. Check again."
        return "Uploaded since monitoring began · ${uploaded - first.uploaded} bytes over ${(at - first.at) / 1000} seconds"
    }
}

internal fun createdSeedStatus(engine: LocalTorrentEngine, seed: CreateSeedCopy.Outcome.Seeding) =
    createdSeedReading(engine, seed)?.summary

internal fun createdSeedReading(engine: LocalTorrentEngine, seed: CreateSeedCopy.Outcome.Seeding): SeedReading? {
    val original = seed.registration
    if (original.infoHash != seed.identity.legacyLocator() ||
        original.verifiedV2Identity != seed.identity.takeIf { it.v2 != null }) return null
    val row = engine.status(original.infoHash) ?: return null
    if (row.identityUnresolved || !row.metadataKnown || row.infoHash != original.infoHash ||
        row.nativeReviewToken != original.nativeReviewToken || row.savePath != original.savePath ||
        row.verifiedV2Identity != original.verifiedV2Identity || !engine.registrationCurrent(original)) return null
    val state = when {
        row.error != null -> "Engine error. Check Details."
        row.stopped -> "Stopped"
        row.state == LocalTransferState.CHECKING -> "Checking files"
        row.state == LocalTransferState.SEEDING && row.progressPpm == 1_000_000 -> "Seeding"
        else -> "Seed status unconfirmed"
    }
    val trackers = row.trackers
    val reports = when {
        trackers == null -> "Tracker status unavailable"
        trackers.total == 0 -> "No trackers"
        else -> "Trackers reporting success · ${trackers.working} of ${trackers.total}"
    }
    return SeedReading("Last check · $state\n$reports\nConnected peers · ${row.peers}\n" +
        "Uploaded payload · ${row.payloadUploadedBytes} bytes\n" +
        "These readings cannot confirm public reachability or a complete download by anyone else.",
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
    val activity = remember(context) {
        generateSequence(context) {
            (it as? ContextWrapper)?.baseContext?.takeIf { base -> base !== it }
        }.filterIsInstance<Activity>().firstOrNull()
    }
    key(seed, lifecycle, policy, foreground, visibility, activity) {
        var secure by remember { mutableStateOf(false) }
        val protect = secure
        DisposableEffect(activity, protect) {
            if (protect) SecureWindowFlag.acquire(activity)
            onDispose { if (protect) SecureWindowFlag.release(activity) }
        }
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
                            report = if (valid()) "Unlock Local transfers before checking." else null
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
                            report = "The original seed session could not be confirmed. Check On this device."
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
            Text(if (reading) "Checking seed…" else "Check seed and peer activity")
        }
        if (monitor == null) OutlinedButton({ checkSeed(true) }, button) {
            Text("Monitor this seed every 10 seconds while open")
        } else OutlinedButton({ monitor?.cancel() }, button) { Text("Stop checking") }
        report?.let { shown ->
            val clipboard = io.github.gamesbyian.chunks.rememberInformationClipboard(seed to shown, sensitive = true) {
                valid() && !reading && report == shown && TransferPrivacyVisibility.current(context.applicationContext,
                    activity, TransferCollectionStore.LOCAL_ENGINE_SCOPE).mayShow
            }
            io.github.gamesbyian.chunks.SelectableInformation(clipboard) {
                Text(shown, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            }
            OutlinedButton({ clipboard.copy(shown) }, Modifier.heightIn(min = 48.dp)) { Text("Copy seed status") }
        }
    }
}
