package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine.ReturningMagnet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

private const val RETURN_RECEIPT = "local-returned-magnet"

@Composable
internal fun CombinedMagnetRecovery(engine: LocalTorrentEngine, permitted: State<() -> Boolean>) {
    val receipt = LocalDetailsRuns.outcomes[RETURN_RECEIPT]
    if (engine !== LocalEngineHolder.current()) return
    if (receipt != null) {
        Text(receipt)
        OutlinedButton(onClick = { LocalDetailsRuns.outcomes.remove(RETURN_RECEIPT, receipt) },
            modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("local_returned_magnet_recovery.dismiss_magnet_result",
                "Dismiss magnet result")) }
    }
    if (engine.restoreProblems.isEmpty()) return
    Text(tr("local_returned_magnet_recovery.some_saved_transfers_could_not_be_restored",
        "Some saved transfers could not be restored. If a pending magnet's folder was offline, reconnect it and check again."))
    fun current() = engine === LocalEngineHolder.current() && permitted.value()
    LocalReturnedMagnetRecovery(!LocalMutationFence.revision.blockingState.value, ::current) { source, review ->
        if (source === engine && current()) {
            LocalDetailsRuns.run(RETURN_RECEIPT) {
                if (current()) restoreReturnedMagnet(engine, review)
                else tr("local_returned_magnet_recovery.access_changed_the_pending_magnet_was_not",
                    "Access changed. The pending magnet was not restored.")
            }
        }
    }
}

@Composable
internal fun LocalReturnedMagnetRecovery(enabled: Boolean, allowed: () -> Boolean = { true }, restore: (LocalTorrentEngine, ReturningMagnet) -> Unit) {
    val engine = LocalEngineHolder.current() ?: return
    val scope = rememberCoroutineScope()
    val access by rememberUpdatedState(allowed)
    var ready by remember(engine) { mutableStateOf<List<ReturningMagnet>?>(null) }
    var reading by remember(engine) { mutableStateOf(false) }
    val touch = Modifier.heightIn(min = 48.dp)
    OutlinedButton(onClick = {
        if (!access()) return@OutlinedButton
        reading = true
        ready = null
        scope.launch {
            try {
                val found = withContext(Dispatchers.IO) { if (access()) engine.returningMagnets() else null }
                if (access() && engine === LocalEngineHolder.current()) ready = found
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { ready = emptyList() }
            finally { reading = false }
        }
    }, enabled = enabled && !reading, modifier = touch) {
        Text(if (reading) tr("local_returned_magnet_recovery.checking_folders", "Checking folders…") else tr("local_returned_magnet_recovery.check_for_pending_magnets_after_reconnecting_storage",
            "Check for pending magnets after reconnecting storage"))
    }
    val jobs = ready ?: return
    if (jobs.isEmpty()) {
        Text(tr("local_returned_magnet_recovery.no_pending_magnet_could_be_confirmed_in",
            "No pending magnet could be confirmed in its original folder. Saved records were kept."))
        return
    }
    Text(tr("local_returned_magnet_recovery.restore_one_saved_request_without_starting_it",
        "Restore one saved request without starting it. Start separately to fetch metadata."))
    var first by remember(jobs) { mutableIntStateOf(0) }
    val end = minOf(jobs.size, first + 12)
    if (jobs.size > 12) Text(tr("local_returned_magnet_recovery.pending_magnets_of",
        "Pending magnets {first}–{end} of {jobsCount}",
        first + 1, end, jobs.size))
    for (job in jobs.subList(first, end)) {
        Text(tr("common.v1_2", "v1 · {v1}", job.request.v1))
        job.request.proposedV2?.let { Text(tr("common.requested_v2", "Requested v2 · {value}", it)) }
        job.request.indices?.let { Text(tr("local_returned_magnet_recovery.requested_file_numbers_from_0",
            "Requested file numbers (from 0) · {value}",
            it)) }
        Text(job.place.path)
        OutlinedButton(onClick = {
            if (access() && ready === jobs && engine === LocalEngineHolder.current()) {
                ready = null
                restore(engine, job)
            }
        }, enabled = enabled, modifier = touch) { Text(tr("local_returned_magnet_recovery.restore_this_magnet_stopped",
            "Restore this magnet stopped")) }
    }
    ResponsiveActionGroup(maxColumns = 2) { place ->
        if (first > 0) OutlinedButton(onClick = { first = (first - 12).coerceAtLeast(0) }, modifier = place) {
            Text(tr("local_returned_magnet_recovery.previous_magnets", "Previous magnets"))
        }
        if (end < jobs.size) OutlinedButton(onClick = { first = end }, modifier = place) { Text(tr("local_returned_magnet_recovery.next_magnets",
            "Next magnets")) }
        OutlinedButton(onClick = { ready = null }, modifier = place) { Text(tr("local_returned_magnet_recovery.close_magnet_review",
            "Close magnet review")) }
    }
}

internal suspend fun restoreReturnedMagnet(engine: LocalTorrentEngine, review: ReturningMagnet): String =
    withContext(Dispatchers.IO) {
        val result = try {
            if (engine !== LocalEngineHolder.current()) LocalCommandOutcome.REFUSED
            else engine.registerReturnedMagnet(review)
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { LocalCommandOutcome.UNCERTAIN }
        when (result) {
            LocalCommandOutcome.VERIFIED -> tr("local_returned_magnet_recovery.pending_magnet_restored_stopped_start_it_to",
                "Pending magnet restored stopped. Start it to fetch metadata.")
            LocalCommandOutcome.REFUSED -> tr("local_returned_magnet_recovery.restore_withheld_check_the_saved_request_and",
                "Restore withheld. Check the saved request and its original folder.")
            else -> tr("local_returned_magnet_recovery.restore_unconfirmed_check_transfers_before_another_actio",
                "Restore unconfirmed. Check Transfers before another action. Nothing was retried.")
        }
    }
