package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalPendingRequest
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun LocalPendingRequestReview(row: UnifiedTransferObservation, owner: DetailCopyOwner) {
    val key = row.key.identity.v1 ?: return
    val token = row.localRegistration ?: return
    val place = row.reportedSaveFolder ?: return
    val engine = LocalEngineHolder.current() ?: return
    val current by rememberUpdatedState(owner.current)
    var open by remember(key, token, place, engine, owner.generation, row.started) { mutableStateOf(false) }
    OutlinedButton({ open = !open }, Modifier.heightIn(min = 48.dp)) {
        Text(if (open) "Close saved magnet review" else "Check saved magnet request")
    }
    if (!open) return
    val revision = LocalDetailsRuns.revisions[key] ?: 0
    var reading by remember(revision) { mutableStateOf(true) }
    var request by remember(revision) { mutableStateOf<LocalPendingRequest?>(null) }
    LaunchedEffect(revision) {
        val result = withContext(Dispatchers.IO) {
            try {
                if (current() && engine === LocalEngineHolder.current()) engine.pendingRequest(key, token, place)
                else null
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { null }
        }
        if (current() && engine === LocalEngineHolder.current()) request = result
        reading = false
    }
    val saved = request
    when {
        reading -> Text("Checking saved magnet…")
        saved == null -> Text("Could not confirm the saved request. Refresh the transfer to check for metadata.")
        else -> {
            Text("Requested topics at last check. Metadata must still verify these hashes.")
            Text("v1 · ${saved.v1}")
            saved.proposedV2?.let { Text("v2 · $it") }
            Text(saved.indices?.let { "Requested file numbers (starting at 0) · $it" }
                ?: "No file filter in the saved magnet")
            Text(if (saved.startRequested) "Start requested after metadata and transfer checks."
                else "No automatic Start requested after metadata.")
            if (saved.startRequested) {
                val locked by LocalMutationFence.revision.blockingState
                OutlinedButton(onClick = {
                    if (current() && engine === LocalEngineHolder.current()) LocalDetailsRuns.run(key) {
                        if (engine === LocalEngineHolder.current() && engine.cancelPendingStart(key, token, place))
                            "Automatic Start cancelled. The magnet can keep fetching metadata."
                        else "Automatic Start cancellation was not confirmed. Refresh and check this transfer."
                    }
                }, enabled = !locked && LocalDetailsRuns.running[key] != true,
                    modifier = Modifier.heightIn(min = 48.dp)) {
                    Text("Cancel automatic Start and keep fetching metadata")
                }
            }
        }
    }
}
