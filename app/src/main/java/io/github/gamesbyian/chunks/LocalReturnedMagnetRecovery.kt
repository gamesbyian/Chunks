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

private const val RETURN_RECEIPT = "local-returned-magnet"

@Composable
internal fun CombinedMagnetRecovery(engine: LocalTorrentEngine, permitted: State<() -> Boolean>) {
    val receipt = LocalDetailsRuns.outcomes[RETURN_RECEIPT]
    if (engine !== LocalEngineHolder.current()) return
    if (receipt != null) {
        Text(receipt)
        OutlinedButton(onClick = { LocalDetailsRuns.outcomes.remove(RETURN_RECEIPT, receipt) },
            modifier = Modifier.heightIn(min = 48.dp)) { Text("Dismiss magnet result") }
    }
    if (engine.restoreProblems.isEmpty()) return
    Text("Some saved transfers could not be restored. If a pending magnet's folder was offline, reconnect it and check again.")
    fun current() = engine === LocalEngineHolder.current() && permitted.value()
    LocalReturnedMagnetRecovery(!LocalMutationFence.revision.blockingState.value, ::current) { source, review ->
        if (source === engine && current()) {
            LocalDetailsRuns.run(RETURN_RECEIPT) {
                if (current()) restoreReturnedMagnet(engine, review)
                else "Access changed. The pending magnet was not restored."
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
        Text(if (reading) "Checking folders…" else "Check for pending magnets after reconnecting storage")
    }
    val jobs = ready ?: return
    if (jobs.isEmpty()) {
        Text("No pending magnet could be confirmed in its original folder. Saved records were kept.")
        return
    }
    Text("Restore one saved request without starting it. Start separately to fetch metadata.")
    var first by remember(jobs) { mutableIntStateOf(0) }
    val end = minOf(jobs.size, first + 12)
    if (jobs.size > 12) Text("Pending magnets ${first + 1}–$end of ${jobs.size}")
    for (job in jobs.subList(first, end)) {
        Text("v1 · ${job.request.v1}")
        job.request.proposedV2?.let { Text("Requested v2 · $it") }
        job.request.indices?.let { Text("Requested file numbers (from 0) · $it") }
        Text(job.place.path)
        OutlinedButton(onClick = {
            if (access() && ready === jobs && engine === LocalEngineHolder.current()) {
                ready = null
                restore(engine, job)
            }
        }, enabled = enabled, modifier = touch) { Text("Restore this magnet stopped") }
    }
    ResponsiveActionGroup(maxColumns = 2) { place ->
        if (first > 0) OutlinedButton(onClick = { first = (first - 12).coerceAtLeast(0) }, modifier = place) {
            Text("Previous magnets")
        }
        if (end < jobs.size) OutlinedButton(onClick = { first = end }, modifier = place) { Text("Next magnets") }
        OutlinedButton(onClick = { ready = null }, modifier = place) { Text("Close magnet review") }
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
            LocalCommandOutcome.VERIFIED -> "Pending magnet restored stopped. Start it to fetch metadata."
            LocalCommandOutcome.REFUSED -> "Restore withheld. Check the saved request and its original folder."
            else -> "Restore unconfirmed. Check Transfers before another action. Nothing was retried."
        }
    }
