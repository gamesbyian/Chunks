package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.OutlinedButton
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

@Composable
internal fun LocalReturnedMagnetRecovery(enabled: Boolean, restore: (LocalTorrentEngine, ReturningMagnet) -> Unit) {
    val engine = LocalEngineHolder.current() ?: return
    val scope = rememberCoroutineScope()
    var ready by remember(engine) { mutableStateOf<List<ReturningMagnet>?>(null) }
    var reading by remember(engine) { mutableStateOf(false) }
    val touch = Modifier.heightIn(min = 48.dp)
    OutlinedButton(onClick = {
        reading = true
        ready = null
        scope.launch {
            try {
                ready = withContext(Dispatchers.IO) { engine.returningMagnets() }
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
    for (job in jobs.take(12)) {
        Text("v1 · ${job.request.v1}")
        job.request.proposedV2?.let { Text("Requested v2 · $it") }
        job.request.indices?.let { Text("Requested file numbers (from 0) · $it") }
        Text(job.place.path)
        OutlinedButton(onClick = {
            if (ready === jobs && engine === LocalEngineHolder.current()) {
                ready = null
                restore(engine, job)
            }
        }, enabled = enabled, modifier = touch) { Text("Restore this magnet stopped") }
    }
    if (jobs.size > 12) Text("Showing 12 of ${jobs.size}. Check again after restoring a magnet.")
    OutlinedButton(onClick = { ready = null }, modifier = touch) { Text("Close magnet review") }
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
