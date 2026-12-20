package io.github.gamesbyian.chunks.create

import android.app.Activity
import android.content.ContextWrapper
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.OutlinedButton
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
internal fun createdSeedStatus(engine: LocalTorrentEngine, seed: CreateSeedCopy.Outcome.Seeding): String? {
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
    return "Last check · $state\n$reports\nConnected peers · ${row.peers}\n" +
        "Uploaded payload · ${row.payloadUploadedBytes} bytes\n" +
        "These readings cannot confirm public reachability or a complete download by anyone else."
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
        OutlinedButton(enabled = !reading, modifier = Modifier.heightIn(min = 48.dp), onClick = {
            if (valid() && !reading) {
                fun decision() = TransferPrivacyVisibility.current(context.applicationContext, activity,
                    TransferCollectionStore.LOCAL_ENGINE_SCOPE)
                secure = false
                report = null
                if (!decision().mayShow) report = "Unlock Local transfers before checking."
                else if (valid()) {
                    reading = true
                    scope.launch {
                        val engine = LocalEngineHolder.current()
                        val sample = withContext(Dispatchers.IO) {
                            try { engine?.let { createdSeedStatus(it, seed) } }
                            catch (cancel: CancellationException) { throw cancel }
                            catch (_: Exception) { null }
                        }
                        val access = if (valid()) decision() else null
                        if (access?.mayShow == true && valid() && (!access.needsSecureWindow || activity != null)) {
                            secure = access.needsSecureWindow
                            report = sample?.takeIf { LocalEngineHolder.current() === engine }
                                ?: "The original seed session could not be confirmed. Check On this device."
                        }
                        reading = false
                    }
                }
            }
        }) { Text(if (reading) "Checking seed…" else "Check seed and peer activity") }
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
