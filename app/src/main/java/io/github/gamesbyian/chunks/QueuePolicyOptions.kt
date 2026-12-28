package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalQueuePolicy
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class QueuePolicyReview(
    val saved: LocalQueuePolicy, val countSlow: Boolean,
    val engine: LocalTorrentEngine?, val running: LocalQueuePolicy?
)

internal data class QueuePolicyDraft(
    val seeds: Boolean, val down: String, val up: String, val delay: String, val interval: String = "30",
    val blocks: String = "256"
) {
    constructor(policy: LocalQueuePolicy) : this(policy.preferSeeds, policy.downloadBytes.toString(),
        policy.uploadBytes.toString(), policy.delaySeconds.toString(), policy.intervalSeconds.toString(),
        policy.checkingBlocks.toString())

    fun target(): LocalQueuePolicy? {
        return LocalQueuePolicy(seeds,
            down.validNativeNumber(LocalQueuePolicy.rates) ?: return null,
            up.validNativeNumber(LocalQueuePolicy.rates) ?: return null,
            delay.validNativeNumber(LocalQueuePolicy.delays) ?: return null,
            interval.validNativeNumber(LocalQueuePolicy.intervals) ?: return null,
            blocks.validNativeNumber(LocalQueuePolicy.blocks) ?: return null)
    }
}

internal fun String.validNativeNumber(range: IntRange) = toIntOrNull()?.takeIf { it in range && it.toString() == this }

private fun LocalQueuePolicy.summary() =
    (if (preferSeeds) "Seeds first" else "Downloads first") +
        " · download below $downloadBytes B/s · upload below $uploadBytes B/s · delay $delaySeconds seconds · queue interval $intervalSeconds seconds" +
        " · file checking $checkingBlocks blocks (${checkingBlocks * 16} KiB)"

@Composable
internal fun NativeSettingNumber(label: String, value: String, range: IntRange, enabled: Boolean, edit: (String) -> Unit) {
    OutlinedTextField(value, edit, Modifier.fillMaxWidth(), enabled = enabled, singleLine = true,
        label = { Text(label) }, supportingText = { Text("${range.first} to ${range.last}") },
        isError = value.validNativeNumber(range) == null, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
}

@Composable
internal fun QueuePolicyOptions(current: () -> Boolean) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var review by remember { mutableStateOf<QueuePolicyReview?>(null) }
    var draft by remember { mutableStateOf(QueuePolicyDraft(LocalQueuePolicy())) }
    var pending by remember { mutableStateOf<LocalQueuePolicy?>(null) }
    var busy by remember { mutableStateOf(true) }
    var notice by remember { mutableStateOf("") }
    fun refresh(before: QueuePolicyReview? = null, target: LocalQueuePolicy? = null) {
        busy = true
        scope.launch {
            var saved = false
            val latest = withContext(Dispatchers.IO) {
                try {
                    if (before != null && target != null && current())
                        saved = LocalEngineHolder.saveQueuePolicy(context, before, target)
                    if (current()) LocalEngineHolder.queuePolicyReview(context) else null
                } catch (cancel: CancellationException) { throw cancel }
                  catch (_: Exception) { null }
            }
            review = latest
            latest?.let { draft = QueuePolicyDraft(it.saved) }
            pending = null
            busy = false
            notice = when {
                target != null && saved && latest?.saved == target -> "Queue settings saved for the next engine start."
                target != null -> "Save unconfirmed. Refresh and review again."
                latest == null -> "Queue settings unavailable."
                else -> ""
            }
        }
    }
    LaunchedEffect(context) { refresh() }
    val touch = Modifier.heightIn(min = 48.dp)
    Text("Queue priority and slow thresholds", Modifier.semantics { heading() })
    review?.let { before ->
        Text("Next start · ${before.saved.summary()}")
        Text(when {
            before.engine == null -> "Engine stopped."
            before.running == null -> "Running settings unavailable."
            else -> "Running · ${before.running.summary()}"
        })
        Text("When automatic downloads and seeds compete for the overall limit, the preferred group gets slots first. The other group may wait longer.")
        Text("If slow transfers are exempt, the engine checks download speed for unfinished jobs and upload speed for finished jobs. After the delay, slow jobs may free a category slot but still count toward the overall limit. Zero disables that speed exemption.")
        Text("The queue interval controls how often the engine revisits automatic slots while running. Changes can also trigger earlier checks. Short intervals increase work on this device.")
        if (pending == null && before.running != null && before.running != before.saved) {
            Text("Changes waiting for the next engine start", Modifier.semantics { heading() })
            before.running.changesTo(before.saved).forEach { Text(it) }
            OutlinedButton({ pending = before.running }, touch, enabled = !busy) {
                Text("Review restoring running values")
            }
        }
        val proposed = pending
        if (proposed != null) {
            Text("Proposed changes to saved settings", Modifier.semantics { heading() })
            before.saved.changesTo(proposed).forEach { Text(it) }
            Text("Queue changes apply to automatic transfers. File checking applies to all transfers. Changes take effect at the next engine start.")
            ResponsiveActionGroup(maxColumns = 2) { place ->
                OutlinedButton({ if (!busy) refresh(before, proposed) }, place, enabled = !busy) { Text("Save queue settings") }
                OutlinedButton({ pending = null }, place, enabled = !busy) { Text("Cancel queue settings") }
            }
        } else if (before.engine == null || before.running != null) {
            fun edit(next: QueuePolicyDraft) { draft = next; notice = "" }
            OutlinedButton({ edit(draft.copy(seeds = !draft.seeds)) }, touch, enabled = !busy) {
                Text(if (draft.seeds) "Seeds first · Switch to downloads" else "Downloads first · Switch to seeds")
            }
            NativeSettingNumber(SettingsRegistry.downloadThreshold.label, draft.down, LocalQueuePolicy.rates, !busy) { edit(draft.copy(down = it)) }
            NativeSettingNumber(SettingsRegistry.uploadThreshold.label, draft.up, LocalQueuePolicy.rates, !busy) { edit(draft.copy(up = it)) }
            NativeSettingNumber(SettingsRegistry.startupDelay.label, draft.delay, LocalQueuePolicy.delays, !busy) { edit(draft.copy(delay = it)) }
            NativeSettingNumber(SettingsRegistry.queueInterval.label, draft.interval, LocalQueuePolicy.intervals, !busy) { edit(draft.copy(interval = it)) }
            Text("File checking targets this many 16 KiB blocks per transfer. Higher values can speed up rechecks and use more memory. Whole pieces and minimum read counts can exceed the target.")
            NativeSettingNumber(SettingsRegistry.checkingTarget.label, draft.blocks, LocalQueuePolicy.blocks, !busy) {
                edit(draft.copy(blocks = it))
            }
            OutlinedButton({ edit(QueuePolicyDraft(LocalQueuePolicy())) }, touch, enabled = !busy) { Text("Use default queue and checking settings") }
            val target = draft.target()
            OutlinedButton({ pending = target }, touch, enabled = !busy && target != null && target != before.saved) {
                Text("Review queue and checking settings")
            }
        }
    }
    if (pending == null) OutlinedButton({ refresh() }, touch, enabled = !busy) { GlyphLabel(R.drawable.chunks_glyph_refresh, "Refresh priority and thresholds") }
    if (notice.isNotEmpty()) Text(notice, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
}
