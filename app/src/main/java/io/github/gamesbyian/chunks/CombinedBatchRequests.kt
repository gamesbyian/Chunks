package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.TransferActionKind
import io.github.gamesbyian.chunks.model.TransferActionOrigin
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.QBittorrentRegisteredView
import io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence
import io.github.gamesbyian.chunks.rpc.receiptHash
import io.github.gamesbyian.chunks.rpc.recordedRule
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Two requests a person can send for several remote transfers at once: more peers (O219), or a check of the files (O031). */
internal enum class BatchRequest(val button: String, val confirm: String, val explained: String) {
    PEERS("Ask trackers for peers…", "Ask trackers now",
        "Asks each client to contact the trackers of its running transfers now. Stopped transfers are passed over."),
    CHECK("Check files…", "Check files now",
        "Each client reads every downloaded byte again. This can take long, and a transfer does not download or upload " +
            "during its check.")
}

internal object BatchRequests {
    const val MAX_ROWS = 200

    /** One request for each transfer, each on its own client. The first lost reply ends the batch and nothing is retried. */
    suspend fun run(request: BatchRequest, rows: List<UnifiedTransferObservation>, connections: Map<String, ProtocolMoveTarget>,
                    current: () -> Boolean): List<String> {
        val clients = mutableMapOf<String, ClientOperations?>()
        val notes = linkedMapOf<String, MutableList<String>>()
        var sent = 0
        for ((index, row) in rows.withIndex()) {
            fun left(reason: String) { notes.getOrPut(reason) { mutableListOf() } += row.displayName }
            if (!current()) {
                notes["The connection or this view changed. ${rows.size - index} not sent."] = mutableListOf()
                break
            }
            val target = connections[row.key.environment.value]
            val operations = target?.let { found -> clients.getOrPut(found.id) { open(found) } }
            if (target == null || operations == null || !target.ownerCurrent()) { left("Its client is not connected."); continue }
            val owned = { current() && target.ownerCurrent() }
            val job = BatchLabels.jobOn(operations.client, row)
            if (job == null) { left("It has no identity that this client can be asked about."); continue }
            val lost = withContext(Dispatchers.IO) {
                when (request) {
                    BatchRequest.PEERS -> when (val result = RemoteAnnounce.ask(job.first, target.id, job.second, owned,
                        identity = row.qbittorrentRegistration?.receiptHash ?: job.second)) {
                        RemoteAnnounce.Result.Accepted -> { sent++; false }
                        else -> { left(RemoteAnnounce.describe(result, target.label)); result == RemoteAnnounce.Result.Uncertain }
                    }
                    BatchRequest.CHECK -> if (job.first is QBittorrentRegisteredView) {
                        left("Chunks cannot start a file check for a v2 or hybrid transfer on ${target.label}."); false
                    } else when (val result = recordedRule(target.id, job.second, TransferActionKind.RECHECK, TransferActionOrigin.PERSON) {
                        withContext(RemoteWriteOwnerFence(owned)) { operations.recheck(job.second) }
                    }) {
                        is ClientOperationOutcome.Verified, is ClientOperationOutcome.Pending -> { sent++; false }
                        else -> {
                            left(ProtocolOperationText.describe("Check files", result, target.label))
                            result is ClientOperationOutcome.Uncertain
                        }
                    }
                }
            }
            if (lost) {
                if (index < rows.lastIndex) notes["The batch stopped here. ${rows.lastIndex - index} not sent."] = mutableListOf()
                break
            }
        }
        val done = if (request == BatchRequest.PEERS) "The clients took $sent of ${rows.size} requests for peers."
            else "The clients took $sent of ${rows.size} file checks. Refresh to follow them."
        return listOf(done) + notes.map { (reason, names) ->
            if (names.isEmpty()) reason
            else names.take(MAX_NAMES).joinToString(", ") + (if (names.size > MAX_NAMES) " and ${names.size - MAX_NAMES} more" else "") + ": " + reason
        }
    }

    private suspend fun open(target: ProtocolMoveTarget): ClientOperations? = try {
        withContext(Dispatchers.IO) { target.createOperations() }
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        null
    }

    private const val MAX_NAMES = 5
}

/** Both requests for [selected], rows of connected remote clients only, each behind one confirmation. */
@Composable
internal fun CombinedBatchRequests(
    selected: List<UnifiedTransferObservation>, enabled: Boolean, connections: () -> List<ProtocolMoveTarget>, scope: CoroutineScope,
    current: () -> Boolean, onRunning: (Boolean) -> Unit, onDone: (List<String>, Set<String>) -> Unit
) {
    if (selected.isEmpty()) return
    val keys = selected.mapTo(mutableSetOf()) { it.key }
    var asked by remember(keys) { mutableStateOf<BatchRequest?>(null) }
    val button = Modifier.heightIn(min = 48.dp)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Peers and files", style = MaterialTheme.typography.titleSmall)
        val request = asked
        if (selected.size > BatchRequests.MAX_ROWS) Text("Select up to ${BatchRequests.MAX_ROWS} transfers to ask about them together.")
        else if (request == null) ResponsiveActionGroup { cell ->
            BatchRequest.entries.forEach { choice ->
                OutlinedButton({ asked = choice }, enabled = enabled, modifier = cell.then(button).testTag("$BATCH_REQUEST_TAG.${choice.name}")) {
                    Text(choice.button)
                }
            }
        } else {
            Text("${selected.size} transfers on connected remote clients, one at a time. " + request.explained + " The first lost reply stops the batch.")
            ResponsiveActionGroup { cell ->
                Button({
                    asked = null
                    val rows = selected
                    onRunning(true)
                    scope.launch {
                        try {
                            onDone(BatchRequests.run(request, rows, connections().associateBy { it.id }, current),
                                rows.mapTo(mutableSetOf()) { it.key.environment.value })
                        } finally { onRunning(false) }
                    }
                }, enabled = enabled, modifier = cell.then(button).testTag("$BATCH_REQUEST_TAG.confirm")) { Text(request.confirm) }
                OutlinedButton({ asked = null }, modifier = cell.then(button)) { Text("Cancel") }
            }
        }
    }
}

internal const val BATCH_REQUEST_TAG = "chunks.batch_request"
