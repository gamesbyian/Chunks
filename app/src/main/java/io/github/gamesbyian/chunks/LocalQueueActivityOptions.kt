package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberCoroutineScope
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalQueueActivity
import io.github.gamesbyian.chunks.rpc.ClientQueueEditor
import io.github.gamesbyian.chunks.rpc.NativeQueue
import io.github.gamesbyian.chunks.l10n.tr

@Composable
internal fun LocalQueueActivityOptions(
    modifier: Modifier = Modifier,
    read: (() -> LocalQueueActivity?)? = null
) {
    val context = LocalContext.current.applicationContext
    val client = remember(context) { LocalTorrentClient.forApp(context) }
    val editor = remember(client) { ClientQueueEditor(client) }
    var open by remember { mutableStateOf(false) }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(tr("common.queue_activity", "Queue activity"), Modifier.semantics { heading() })
        Text(tr("local_queue_activity_options.check_this_devices_running_engine_automatic_limits",
            "Check this device’s running engine. Automatic limits and manually started transfers can differ."))
        OutlinedButton(modifier = Modifier.heightIn(min = 48.dp), onClick = { open = !open }) {
            Text(if (open) tr("local_queue_activity_options.close_queue_activity", "Close queue activity") else tr("local_queue_activity_options.check_queue_activity", "Check queue activity"))
        }
        val policy = TransferPrivacyPolicyStore.revision
        val lifecycle = TransferPrivacyRuntime.lifecycleRevision
        if (open) key(policy, lifecycle) {
            if (!remember(context, policy) { LocalPayloadAccess.available(context) }) {
                Text(tr("local_queue_activity_options.queue_review_unavailable_while_this_devices_transfers",
                    "Queue review unavailable while this device’s transfers are protected."))
            } else {
                val current = {
                    policy == TransferPrivacyPolicyStore.revision && lifecycle == TransferPrivacyRuntime.lifecycleRevision &&
                        LocalPayloadAccess.available(context)
                }
                NativeQueueSettings(tr("common.this_device_2", "This device"), tr("common.this_device_2", "This device"), editor, ownerCurrent = current) {
                    if (read == null) client.nativeQueue() else read()?.asNativeQueue()
                }
                if (read == null) {
                    var policyRevision by remember { mutableStateOf(0) }
                    SlowQueueOptions(current) { policyRevision++ }
                    key(policyRevision) { QueuePolicyOptions(current) }
                }
            }
        }
    }
}

internal data class SlowQueueReview(val count: Boolean, val engine: LocalTorrentEngine?)

@Composable
private fun SlowQueueOptions(current: () -> Boolean, onChange: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var saved by remember { mutableStateOf<SlowQueueReview?>(null) }
    var confirming by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(true) }
    var result by remember { mutableStateOf("") }
    suspend fun read(before: SlowQueueReview? = null) {
        var committed = false
        saved = withContext(Dispatchers.IO) {
            try {
                if (before != null && current()) committed = LocalEngineHolder.changeSlowQueue(context, before)
                LocalEngineHolder.slowQueueReview(context)
            } catch (cancel: CancellationException) { throw cancel }
              catch (_: Exception) { null }
        }
        busy = false
        confirming = false
        if (before != null) onChange()
        result = when {
            saved == null -> tr("local_queue_activity_options.could_not_read_the_saved_queue_policy",
                "Could not read the saved queue policy.")
            before == null -> ""
            committed && saved?.count == !before.count -> tr("local_queue_activity_options.saved_for_the_next_engine_start",
                "Saved for the next engine start.")
            else -> tr("local_queue_activity_options.change_unconfirmed_check_the_saved_setting_again",
                "Change unconfirmed. Check the saved setting again.")
        }
    }
    LaunchedEffect(Unit) { read() }
    val touch = Modifier.heightIn(min = 48.dp)
    Text(SettingsRegistry.localCountSlow.label, Modifier.semantics { heading() })
    saved?.let { before ->
        Text(if (before.count) tr("local_queue_activity_options.next_start_count_slow_transfers", "Next start · Count slow transfers") else tr("local_queue_activity_options.next_start_engine_default_slow_transfers_may",
            "Next start · Engine default, slow transfers may be exempt"))
        if (confirming) {
            Text(tr("local_queue_activity_options.this_affects_automatic_downloads_and_seeds_on",
                "This affects automatic downloads and seeds on this device after the engine restarts. No transfer will be started or " +
                "paused now."))
            Text(if (before.count) tr("local_queue_activity_options.the_engine_may_admit_extra_transfers_and",
                "The engine may admit extra transfers and Queue next may become unavailable.")
                else tr("local_queue_activity_options.slow_transfers_will_occupy_slots_other_automatic",
                    "Slow transfers will occupy slots. Other automatic jobs may wait longer."))
            ResponsiveActionGroup(maxColumns = 2) { place ->
                OutlinedButton({
                    if (busy) return@OutlinedButton
                    busy = true
                    scope.launch { read(before) }
                }, place, enabled = !busy) {
                    Text(if (before.count) tr("local_queue_activity_options.use_engine_default_next_start", "Use engine default next start") else tr("local_queue_activity_options.count_slow_transfers_next_start",
                        "Count slow transfers next start"))
                }
                OutlinedButton({ confirming = false }, place, enabled = !busy) { Text(tr("local_queue_activity_options.cancel_slow_transfer_change",
                    "Cancel slow transfer change")) }
            }
        } else OutlinedButton({ confirming = true }, touch, enabled = !busy) { Text(tr("local_queue_activity_options.review_slow_transfer_policy",
            "Review slow transfer policy")) }
    }
    if (!confirming) OutlinedButton({
        busy = true
        scope.launch { read() }
    }, touch, enabled = !busy) { GlyphLabel(R.drawable.chunks_glyph_refresh, tr("local_queue_activity_options.refresh_saved_slow_transfer_policy",
        "Refresh saved slow transfer policy")) }
    if (result.isNotEmpty()) Text(result, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
}

internal fun LocalQueueActivity.asNativeQueue(): NativeQueue {
    fun limit(count: Int): NativeQueue.Limit {
        require(count >= -1)
        return NativeQueue.Limit(count >= 0, count.toLong())
    }
    return NativeQueue(null, limit(downloads), limit(seeds), limit(overall), limit(checking), this)
}
