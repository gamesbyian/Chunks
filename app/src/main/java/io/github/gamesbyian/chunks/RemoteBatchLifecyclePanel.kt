package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.privacy.rememberBroadChangeGate
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.RemoteBatchLifecycle
import io.github.gamesbyian.chunks.rpc.LifecycleOutcome
import io.github.gamesbyian.chunks.rpc.RemoteTransfer
import kotlinx.coroutines.CancellationException

/**
 * Reviewed Start/Stop for the selected rTorrent transfers. One exact-hash
 * command at a time under a single mutation lease; the first uncertain reply
 * or failure halts the batch, and nothing is ever retried automatically.
 */
@Composable
internal fun RemoteBatchLifecyclePanel(
    selected: List<RemoteTransfer>,
    enabled: Boolean,
    onMutationStarted: () -> Boolean,
    onSettled: () -> Unit,
    performLifecycle: suspend (String, Boolean) -> LifecycleOutcome,
    activity: ((StripItem?) -> Unit)? = null
) {
    val scope = rememberCoroutineScope()
    val targets = remember(selected) { selected.map { RemoteBatchLifecycle.Target(it.hash, it.started) } }
    var confirming by remember(targets) { mutableStateOf<Boolean?>(null) }
    val currentReview by rememberUpdatedState(targets.takeIf { enabled })
    var running by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    val toStop = targets.count { it.started }
    val toStart = targets.size - toStop
    fun publish(text: String, ongoing: Boolean = false, verified: Boolean = false) {
        if (activity == null) {
            if (!ongoing) message = text
            return
        }
        activity(StripItem("legacy-remote-batch-lifecycle", text, ongoing, problem = !ongoing && !verified,
            justNow = verified, details = listOf(text).filter { it.length > 70 },
            dismiss = if (ongoing || verified) null else ({ activity(null) })))
    }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Batch Start / Stop", fontWeight = FontWeight.Bold)
        ResponsiveActionGroup { actionModifier ->
            OutlinedButton(onClick = { confirming = true; message = null },
                enabled = enabled && !running && toStart > 0,
                modifier = actionModifier) { Text("Start $toStart") }
            OutlinedButton(onClick = { confirming = false; message = null },
                enabled = enabled && !running && toStop > 0,
                modifier = actionModifier) { Text("Stop $toStop") }
        }
        val wanted = confirming
        if (wanted != null) {
            val count = if (wanted) toStart else toStop
            Text("${if (wanted) "Start" else "Stop"} $count selected transfers on this remote client, one " +
                "at a time. Already ${if (wanted) "started" else "stopped"} transfers are skipped. If " +
                "any reply is lost or refused, Chunks stops there without retrying and refreshes " +
                "so you can check. No files are moved or deleted.",
                style = MaterialTheme.typography.bodySmall)
            val confirmBroadChange = rememberBroadChangeGate()
            ResponsiveActionGroup { actionModifier ->
                Button(onClick = { confirmBroadChange(count) {
                    scope.launchMutation(
                        admit = {
                            if (currentReview != targets) false
                            else {
                                confirming = null
                                onMutationStarted().also {
                                    if (!it) message = "Another remote change or refresh is in progress. Nothing was sent."
                                }
                            }
                        },
                        settle = {
                            running = false
                            onSettled()
                        }
                    ) {
                        running = true
                        publish(if (wanted) "Starting selected transfers…" else "Stopping selected transfers…", ongoing = true)
                        try {
                            val report = RemoteBatchLifecycle.run(targets, wanted, performLifecycle)
                            publish(describe(report), verified = !report.halted && report.pending.isEmpty())
                        } catch (cancel: CancellationException) {
                            publish("Batch interrupted. Check the refreshed list before trying again.")
                            throw cancel
                        } catch (_: IllegalArgumentException) {
                            message = "This selection cannot be changed as a batch. Nothing was sent."
                            activity?.invoke(null)
                        }
                    }
                } }, enabled = enabled && !running && count > 0,
                    modifier = actionModifier) {
                    Text(if (wanted) "Confirm Start" else "Confirm Stop")
                }
                OutlinedButton(onClick = { confirming = null },
                    modifier = actionModifier) { Text("Cancel") }
            }
        }
        if (running && activity == null) Text("Sending commands one at a time…")
        message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    }
}

private fun describe(report: RemoteBatchLifecycle.Report): String {
    val verb = if (report.requestedStarted) "started" else "stopped"
    val parts = mutableListOf("${report.verified.size} confirmed $verb")
    if (report.pending.isNotEmpty())
        parts += "${report.pending.size} accepted but not yet confirmed"
    if (report.skipped.isNotEmpty()) parts += "${report.skipped.size} already $verb"
    var text = parts.joinToString(", ") + "."
    if (report.halted) {
        text += if (report.haltedUncertain)
            " Halted: one command's result could not be verified, so that transfer may or may not have changed."
        else " Halted: the remote client refused one command."
        text += " ${report.notAttempted.size} not attempted. Check the refreshed list before trying again."
    }
    return text
}
