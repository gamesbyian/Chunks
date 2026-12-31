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
import io.github.gamesbyian.chunks.l10n.tr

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
        Text(tr("remote_batch_lifecycle_panel.batch_start_stop", "Batch Start / Stop"), fontWeight = FontWeight.Bold)
        ResponsiveActionGroup { actionModifier ->
            OutlinedButton(onClick = { confirming = true; message = null },
                enabled = enabled && !running && toStart > 0,
                modifier = actionModifier) { Text(tr("common.start_2", "Start {toStart}", toStart)) }
            OutlinedButton(onClick = { confirming = false; message = null },
                enabled = enabled && !running && toStop > 0,
                modifier = actionModifier) { Text(tr("common.stop_2", "Stop {toStop}", toStop)) }
        }
        val wanted = confirming
        if (wanted != null) {
            val count = if (wanted) toStart else toStop
            Text(tr("remote_batch_lifecycle_panel.start_selected_transfers_on_this_remote_client",
                "{wanted, select, yes {Start} other {Stop}} {count} selected transfers on this remote client, one at a time. Already " +
                "{wanted, select, yes {started} other {stopped}} transfers are skipped. If any reply is lost or refused, Chunks stops " +
                "there without retrying and refreshes so you can check. No files are moved or deleted.",
                wanted, count),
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
                                    if (!it) message = tr("remote_batch_lifecycle_panel.another_remote_change_or_refresh_is_in",
                                        "Another remote change or refresh is in progress. Nothing was sent.")
                                }
                            }
                        },
                        settle = {
                            running = false
                            onSettled()
                        }
                    ) {
                        running = true
                        publish(if (wanted) tr("remote_batch_lifecycle_panel.starting_selected_transfers", "Starting selected transfers…") else tr("remote_batch_lifecycle_panel.stopping_selected_transfers",
                            "Stopping selected transfers…"), ongoing = true)
                        try {
                            val report = RemoteBatchLifecycle.run(targets, wanted, performLifecycle)
                            publish(describe(report), verified = !report.halted && report.pending.isEmpty())
                        } catch (cancel: CancellationException) {
                            publish(tr("remote_batch_lifecycle_panel.batch_interrupted_check_the_refreshed_list_before",
                                "Batch interrupted. Check the refreshed list before trying again."))
                            throw cancel
                        } catch (_: IllegalArgumentException) {
                            message = tr("remote_batch_lifecycle_panel.this_selection_cannot_be_changed_as_a",
                                "This selection cannot be changed as a batch. Nothing was sent.")
                            activity?.invoke(null)
                        }
                    }
                } }, enabled = enabled && !running && count > 0,
                    modifier = actionModifier) {
                    Text(if (wanted) tr("common.confirm_start", "Confirm Start") else tr("common.confirm_stop", "Confirm Stop"))
                }
                OutlinedButton(onClick = { confirming = null },
                    modifier = actionModifier) { Text(tr("common.cancel", "Cancel")) }
            }
        }
        if (running && activity == null) Text(tr("remote_batch_lifecycle_panel.sending_commands_one_at_a_time",
            "Sending commands one at a time…"))
        message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    }
}

private fun describe(report: RemoteBatchLifecycle.Report): String {
    val verb = if (report.requestedStarted) tr("common.started_2", "started") else tr("common.stopped_3", "stopped")
    val parts = mutableListOf(tr("remote_batch_lifecycle_panel.confirmed", "{verifiedCount} confirmed {verb}", report.verified.size, verb))
    if (report.pending.isNotEmpty())
        parts += tr("remote_batch_lifecycle_panel.accepted_but_not_yet_confirmed",
            "{pendingCount} accepted but not yet confirmed",
            report.pending.size)
    if (report.skipped.isNotEmpty()) parts += tr("remote_batch_lifecycle_panel.already",
        "{skippedCount} already {verb}",
        report.skipped.size, verb)
    var text = parts.joinToString(", ") + "."
    if (report.halted) {
        text += if (report.haltedUncertain)
            tr("remote_batch_lifecycle_panel.halted_one_commands_result_could_not_be",
                " Halted: one command's result could not be verified, so that transfer may or may not have changed.")
        else tr("remote_batch_lifecycle_panel.halted_the_remote_client_refused_one_command",
            " Halted: the remote client refused one command.")
        text += tr("remote_batch_lifecycle_panel.not_attempted_check_the_refreshed_list_before",
            " {notAttemptedCount} not attempted. Check the refreshed list before trying again.",
            report.notAttempted.size)
    }
    return text
}
