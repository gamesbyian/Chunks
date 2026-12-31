package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.privacy.rememberBroadChangeGate
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.TransferActionKind
import io.github.gamesbyian.chunks.model.TransferActionOrigin
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.QBittorrentClient.CapDirection
import io.github.gamesbyian.chunks.rpc.QBittorrentRegisteredView
import io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.hasOwnSpeedLimits
import io.github.gamesbyian.chunks.rpc.ownSpeedLimit
import io.github.gamesbyian.chunks.rpc.receiptHash
import io.github.gamesbyian.chunks.rpc.recordedRule
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

/**
 * What a person can send for several remote transfers at once: a request for more peers (O219), a check of the files (O031)
 * or one speed limit for each (O043).
 */
internal enum class BatchRequest(private val buttonMessage: Message, private val confirmMessage: Message, private val explainedMessage: Message, val limits: CapDirection? = null) {
    PEERS(message("combined_batch_requests.ask_trackers_for_peers", "Ask trackers for peers…"), message("combined_batch_requests.ask_trackers_now", "Ask trackers now"),
        message("combined_batch_requests.asks_each_client_to_contact_the_trackers",
            "Asks each client to contact the trackers of its running transfers now. Stopped transfers are passed over.")),
    CHECK(message("combined_batch_requests.check_files", "Check files…"), message("combined_batch_requests.check_files_now", "Check files now"),
        message("combined_batch_requests.each_client_reads_every_downloaded_byte_again",
            "Each client reads every downloaded byte again. This can take long, and a transfer does not download or upload during its " +
            "check.")),
    DOWNLOAD_LIMIT(message("combined_batch_requests.download_limit_for_each", "Download limit for each…"), message("combined_batch_requests.set_these_limits", "Set these limits"),
        message("combined_batch_requests.each_transfer_gets_this_limit_of_its",
            "Each transfer gets this limit of its own, running or stopped. The limit of the whole client does not change."),
        CapDirection.DOWNLOAD),
    UPLOAD_LIMIT(message("combined_batch_requests.upload_limit_for_each", "Upload limit for each…"), message("combined_batch_requests.set_these_limits", "Set these limits"),
        message("combined_batch_requests.each_transfer_gets_this_limit_of_its_2",
            "Each transfer gets this limit of its own, running or stopped. The limit of the whole client does not change. An active " +
            "Smart Seeding rule may set its own upload limit again."), CapDirection.UPLOAD);
    val button: String get() = buttonMessage.text
    val confirm: String get() = confirmMessage.text
    val explained: String get() = explainedMessage.text
}

internal object BatchRequests {
    const val MAX_ROWS = 200
    val KIB = 1L..2_097_151L

    /** One request for each transfer, each on its own client; [limit] is in bytes/s and 0 removes the limit. The first lost reply ends the batch and nothing is retried. */
    suspend fun run(request: BatchRequest, rows: List<UnifiedTransferObservation>, connections: Map<String, ProtocolMoveTarget>,
                    limit: Long = 0L, current: () -> Boolean): List<String> {
        val clients = mutableMapOf<String, ClientOperations?>()
        val notes = linkedMapOf<String, MutableList<String>>()
        var sent = 0
        for ((index, row) in rows.withIndex()) {
            fun left(reason: String) { notes.getOrPut(reason) { mutableListOf() } += row.displayName }
            if (!current()) {
                notes[tr("combined_batch_requests.the_connection_or_this_view_changed_not",
                    "The connection or this view changed. {rowsCount} not sent.",
                    rows.size - index)] = mutableListOf()
                break
            }
            val target = connections[row.key.environment.value]
            val operations = target?.let { found -> clients.getOrPut(found.id) { open(found) } }
            if (target == null || operations == null || !target.ownerCurrent()) { left(tr("common.its_client_is_not_connected",
                "Its client is not connected.")); continue }
            val owned = { current() && target.ownerCurrent() }
            val job = BatchLabels.jobOn(operations.client, row)
            if (job == null) { left(tr("combined_batch_requests.it_has_no_identity_that_this_client",
                "It has no identity that this client can be asked about.")); continue }
            val lost = withContext(Dispatchers.IO) {
                when (request) {
                    BatchRequest.PEERS -> when (val result = RemoteAnnounce.ask(job.first, target.id, job.second, owned,
                        identity = row.qbittorrentRegistration?.receiptHash ?: job.second)) {
                        RemoteAnnounce.Result.Accepted -> { sent++; false }
                        else -> { left(RemoteAnnounce.describe(result, target.label)); result == RemoteAnnounce.Result.Uncertain }
                    }
                    BatchRequest.DOWNLOAD_LIMIT, BatchRequest.UPLOAD_LIMIT ->
                        when (val result = setLimit(operations.client, target.id, row, job.second, requireNotNull(request.limits), limit, owned)) {
                            null, is ClientOperationOutcome.Verified -> { sent++; false }
                            else -> {
                                left(if (operations.client.hasOwnSpeedLimits)
                                    ProtocolOperationText.describe(tr("combined_batch_requests.limit",
                                        "{limitsLabel} limit",
                                        request.limits.label.replaceFirstChar(Char::uppercase)), result, target.label)
                                    else tr("combined_batch_requests.chunks_cannot_set_a_limit_for_one",
                                        "Chunks cannot set a limit for one transfer on {targetLabel}.",
                                        target.label))
                                result !is ClientOperationOutcome.Refused
                            }
                        }
                    BatchRequest.CHECK -> when (val result = recordedRule(target.id, row.qbittorrentRegistration?.receiptHash ?: job.second,
                        TransferActionKind.RECHECK, TransferActionOrigin.PERSON) {
                        withContext(RemoteWriteOwnerFence(owned)) {
                            (job.first as? QBittorrentRegisteredView)?.checkFiles() ?: operations.recheck(job.second)
                        }
                    }) {
                        is ClientOperationOutcome.Verified, is ClientOperationOutcome.Pending -> { sent++; false }
                        else -> {
                            left(ProtocolOperationText.describe(tr("combined_batch_requests.check_files_2", "Check files"), result, target.label))
                            result is ClientOperationOutcome.Uncertain
                        }
                    }
                }
            }
            if (lost) {
                if (index < rows.lastIndex) notes[tr("common.the_batch_stopped_here_not_sent",
                    "The batch stopped here. {lastIndex} not sent.",
                    rows.lastIndex - index)] = mutableListOf()
                break
            }
        }
        val done = if (request == BatchRequest.PEERS) tr("combined_batch_requests.the_clients_took_of_requests_for_peers",
            "The clients took {sent} of {rowsCount} requests for peers.",
            sent, rows.size)
            else if (request.limits != null) tr("combined_batch_requests.the_limit_is_confirmed_on_of_transfers",
                "The {limitsLabel} limit is confirmed on {sent} of {rowsCount} transfers.",
                request.limits.label, sent, rows.size)
            else tr("combined_batch_requests.the_clients_took_of_file_checks_refresh",
                "The clients took {sent} of {rowsCount} file checks. Refresh to follow them.",
                sent, rows.size)
        return listOf(done) + notes.map { (reason, names) ->
            if (names.isEmpty()) reason
            else names.take(MAX_NAMES).joinToString(", ") + (if (names.size > MAX_NAMES) tr("common.and_more",
                " and {namesCount} more",
                names.size - MAX_NAMES) else "") + ": " + reason
        }
    }

    /** [BatchRequest.CHECK] for one transfer, asked from its own card and answered in words for one. */
    suspend fun checkOne(row: UnifiedTransferObservation, connections: Map<String, ProtocolMoveTarget>, current: () -> Boolean): List<String> {
        val target = connections[row.key.environment.value]
            ?: return listOf(tr("combined_batch_requests.open_details_to_see_what_this_client",
                "Open Details to see what this client offers for its files. Nothing was sent."))
        ProtocolOperationReceipts.owner.let { receipts ->
            val hash = row.qbittorrentRegistration?.receiptHash ?: row.key.infoHash
            if (receipts.blocksWrite(ProtocolOperationReceiptOwner.Key(target.id, hash)))
                return listOf(tr("combined_batch_requests.an_earlier_change_to_this_transfer_still",
                    "An earlier change to this transfer still needs checking. Open Details first. Nothing was sent."))
        }
        val lines = run(BatchRequest.CHECK, listOf(row), connections, current = current)
        // The first line counts, and each later one starts with the transfer's own name.
        return lines.drop(1).map { it.removePrefix(row.displayName + ": ") }
            .ifEmpty { listOf(tr("combined_batch_requests.took_the_file_check_refresh_to_follow",
                "{targetLabel} took the file check. Refresh to follow it.",
                target.label)) }
    }

    /** Null when the transfer already has this limit. Reads first, writes once and reads back. */
    private suspend fun setLimit(client: TorrentClient, environment: String, row: UnifiedTransferObservation, hash: String,
                                 direction: CapDirection, limit: Long, owned: () -> Boolean): ClientOperationOutcome? =
        withContext(RemoteWriteOwnerFence(owned)) {
            fun refused() = ClientOperationOutcome.Refused(hash, tr("combined_batch_requests.its_current_limit_could_not_be_read",
                "Its current limit could not be read"))
            val own = try {
                client.ownSpeedLimit(hash, row.qbittorrentRegistration, direction)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                null
            } ?: return@withContext refused()
            val target = own.storable(limit)
            if (own.current == target) null
            else recordedRule(environment, hash, TransferActionKind.LIMIT, TransferActionOrigin.PERSON) { own.apply(target) }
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

/** Every request for [selected], rows of connected remote clients only, each behind one confirmation. */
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
        Text(tr("combined_batch_requests.peers_files_and_speed", "Peers, files and speed"), style = MaterialTheme.typography.titleSmall)
        val request = asked
        if (selected.size > BatchRequests.MAX_ROWS) Text(tr("combined_batch_requests.select_up_to_transfers_to_ask_about",
            "Select up to {maxROWS} transfers to ask about them together.",
            BatchRequests.MAX_ROWS))
        else if (request == null) ResponsiveActionGroup { cell ->
            BatchRequest.entries.forEach { choice ->
                OutlinedButton({ asked = choice }, enabled = enabled, modifier = cell.then(button).testTag("$BATCH_REQUEST_TAG.${choice.name}")) {
                    Text(choice.button)
                }
            }
        } else {
            Text(tr("combined_batch_requests.transfers_on_connected_remote_clients_one_at",
                "{selectedCount} transfers on connected remote clients, one at a time. {explained} The first lost reply stops the " +
                "batch.",
                selected.size, request.explained))
            val confirmBroadChange = rememberBroadChangeGate()
            var typed by remember(request) { mutableStateOf("") }
            val limit = when {
                request.limits == null || typed.isBlank() -> 0L
                else -> typed.toLongOrNull()?.takeIf { it in BatchRequests.KIB }?.times(1024L)
            }
            if (request.limits != null) OutlinedTextField(typed, { if (it.length <= 7 && it.all { c -> c in '0'..'9' }) typed = it },
                label = { Text(tr("combined_batch_requests.kib_s_for_each_transfer", "KiB/s for each transfer")) }, singleLine = true, isError = limit == null,
                supportingText = { Text(if (limit == null) tr("combined_batch_requests.use_1_2_097_151_or_leave",
                    "Use 1–2,097,151, or leave it empty.") else
                    tr("combined_batch_requests.leave_empty_to_remove_their_limits_transmission",
                        "Leave empty to remove their limits. Transmission stores whole kB/s and rounds down.")) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.fillMaxWidth().testTag("$BATCH_REQUEST_TAG.limit"))
            ResponsiveActionGroup { cell ->
                Button({ confirmBroadChange(selected.size) {
                    asked = null
                    val rows = selected
                    onRunning(true)
                    scope.launch {
                        try {
                            onDone(BatchRequests.run(request, rows, connections().associateBy { it.id }, limit ?: 0L, current),
                                rows.mapTo(mutableSetOf()) { it.key.environment.value })
                        } finally { onRunning(false) }
                    }
                } }, enabled = enabled && limit != null, modifier = cell.then(button).testTag("$BATCH_REQUEST_TAG.confirm")) {
                    Text(if (request.limits != null && limit == 0L) tr("combined_batch_requests.remove_these_limits", "Remove these limits") else request.confirm)
                }
                OutlinedButton({ asked = null }, modifier = cell.then(button)) { Text(tr("common.cancel", "Cancel")) }
            }
        }
    }
}

internal const val BATCH_REQUEST_TAG = "chunks.batch_request"
