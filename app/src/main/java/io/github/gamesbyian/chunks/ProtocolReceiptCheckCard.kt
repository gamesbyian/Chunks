package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.rpc.ClientOperations
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/** One typed profile whose complete live inventory was just read. */
internal class ProtocolReceiptCheckSource(
    val profileId: String,
    val label: String,
    /** Exact hashes present in that complete, current inventory. */
    val listedHashes: Set<String>,
    val createOperations: (() -> ClientOperations)?,
    val isOwnerCurrent: () -> Boolean,
    val aria: io.github.gamesbyian.chunks.rpc.Aria2Rpc.RegistrationRead? = null,
    val bigly: io.github.gamesbyian.chunks.rpc.BiglyBtRpc.Reports? = null,
    val metadataOnly: Boolean = false
) {
    fun absent(owner: ProtocolOperationReceiptOwner) = absentJobReceipts(owner, profileId, listedHashes)
        .filter { !metadataOnly || it.ticket.kind.ariaMagnet }
}

/**
 * Retained receipts that Details can no longer reach because their job is not
 * in the profile's complete live inventory (for example after a Remove whose
 * reply was lost, or after process death). Each offers the same explicit
 * read-only check as Details; nothing is retried and nothing is written.
 * Receipts for listed jobs stay in that job's Details, never duplicated here.
 */
internal fun absentJobReceipts(
    owner: ProtocolOperationReceiptOwner,
    profileId: String,
    listedHashes: Set<String>
): List<ProtocolOperationReceiptOwner.Receipt> =
    owner.checkable(profileId).filter { it.ticket.key.hash !in listedHashes }

/**
 * Whether the Transfers card must be present: while any such receipt remains,
 * AND after a check released one, so its outcome stays readable instead of
 * disappearing together with the last unresolved receipt.
 */
internal fun showAbsentReceiptsCard(
    owner: ProtocolOperationReceiptOwner,
    sources: List<ProtocolReceiptCheckSource>,
    results: Map<ProtocolOperationReceiptOwner.Key, String>,
    /** Privacy: a locked profile's outcomes stay retained but are not shown. */
    resultVisible: (ProtocolOperationReceiptOwner.Key) -> Boolean = { true }
): Boolean = owner.restoreBlocked || results.keys.any(resultVisible) ||
    sources.any { it.absent(owner).isNotEmpty() }

internal fun listedHashes(transfers: List<UnifiedTransferObservation>): Set<String> =
    transfers.map {
        if (it.qbittorrentRegistration != null || it.key.environment == io.github.gamesbyian.chunks.model.EnvironmentSnapshots.LOCAL)
            it.key.storedIdentity() else it.key.infoHash.lowercase(java.util.Locale.ROOT)
    }.toSet()

@Composable
internal fun ReceiptRestoreWarning(owner: ProtocolOperationReceiptOwner) {
    if (!owner.restoreBlocked) return
    val scope = rememberCoroutineScope()
    var reading by remember(owner) { mutableStateOf(false) }
    var failed by remember(owner) { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(tr("protocol_receipt_check_card.saved_requests_could_not_be_read_transfer",
            "Saved requests could not be read. Transfer commands and automatic changes that depend on them are paused. Checking " +
            "storage will not repeat any request."))
        OutlinedButton(onClick = {
            if (reading) return@OutlinedButton
            reading = true
            failed = false
            scope.launch {
                try {
                    failed = !withContext(Dispatchers.IO) { owner.retryRestore() }
                } finally {
                    reading = false
                }
            }
        }, enabled = !reading, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(if (reading) tr("common.checking_storage", "Checking storage…") else tr("protocol_receipt_check_card.check_saved_requests_again",
                "Check saved requests again"))
        }
        if (failed) Text(tr("protocol_receipt_check_card.still_unable_to_read_saved_requests_no",
            "Still unable to read saved requests. No changes made."),
            Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
}

@Composable
internal fun ProtocolAbsentReceiptsCard(
    sources: List<ProtocolReceiptCheckSource>,
    owner: ProtocolOperationReceiptOwner = ProtocolOperationReceipts.owner,
    /** Hoisted by the caller so outcomes outlive the last unresolved receipt. */
    results: MutableMap<ProtocolOperationReceiptOwner.Key, String> =
        remember { mutableStateMapOf() },
    onChecked: (String) -> Unit = {},
    resultVisible: (ProtocolOperationReceiptOwner.Key) -> Boolean = { true }
) {
    if (owner.restoreBlocked) {
        ReceiptRestoreWarning(owner)
        return
    }
    val scope = rememberCoroutineScope()
    val context = androidx.compose.ui.platform.LocalContext.current.applicationContext
    val busy = remember { mutableStateMapOf<ProtocolOperationReceiptOwner.Key, Boolean>() }
    val current by rememberUpdatedState(sources)
    val pending = sources.flatMap { source ->
        source.absent(owner).map { source to it }
    }
    val shownResults = results.filterKeys(resultVisible)
    if (pending.isEmpty() && shownResults.isEmpty()) return
    val accounts = sources.associateBy { it.profileId }
    val visibleIds = accounts.keys + shownResults.keys.map { it.profileId }
    fun account(id: String): String {
        if (id == io.github.gamesbyian.chunks.model.EnvironmentSnapshots.LOCAL.value) return tr("common.this_device_2", "This device")
        val label = accounts[id]?.label ?: tr("common.remote_client", "Remote client")
        val reference = protocolAccountReference(id) ?: return label
        val ambiguous = visibleIds.any { it != id && protocolAccountReference(it) == reference }
        return tr("protocol_receipt_check_card.account", "{label} · Account {detail}", label, if (ambiguous) id else reference)
    }
    Card(Modifier.fillMaxWidth().testTag(ChunksSemantics.PROTOCOL_ABSENT_RECEIPTS)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(if (pending.isEmpty()) tr("protocol_receipt_check_card.earlier_request_results", "Earlier request results") else tr("protocol_receipt_check_card.earlier_requests_need_checking",
                "Earlier requests need checking"), style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.semantics { heading() })
            if (pending.isNotEmpty()) Text(tr("protocol_receipt_check_card.these_transfers_are_no_longer_listed_on",
                "These transfers are no longer listed on their client. A read-only check confirms what remains without retrying the " +
                "request."), style = MaterialTheme.typography.bodySmall)
            for ((source, receipt) in pending) {
                val key = receipt.ticket.key
                val client = account(key.profileId)
                val clipboard = rememberInformationClipboard(receipt.ticket, sensitive = true) {
                    source.isOwnerCurrent() && resultVisible(key) && owner.receipt(key)?.ticket === receipt.ticket
                }
                SelectableInformation(clipboard) {
                    Text("$client\n${key.hash}\n${receipt.description()}", style = MaterialTheme.typography.bodyMedium)
                }
                OutlinedButton(
                    onClick = {
                        if (busy[key] == true) return@OutlinedButton
                        busy[key] = true
                        scope.launch {
                            try {
                                val live = current.singleOrNull {
                                    it.profileId == source.profileId && it.bigly === source.bigly && it.metadataOnly == source.metadataOnly
                                }
                                val outcome = if (live == null) ProtocolReceiptCheck.OWNER_CHANGED else
                                    checkRetainedProtocolReceipt(owner, receipt, live.createOperations?.invoke(), live.aria, live.bigly) {
                                        live.isOwnerCurrent() &&
                                            current.any { it.profileId == source.profileId && it.aria === live.aria && it.bigly === live.bigly }
                                    }
                                results[key] = when (outcome) {
                                    ProtocolReceiptCheck.RELEASED ->
                                        owner.receipt(key)?.description() ?: tr("protocol_receipt_check_card.checked", "Checked.")
                                    ProtocolReceiptCheck.SAVE_FAILED -> RECEIPT_SAVE_FAILURE
                                    ProtocolReceiptCheck.READ_FAILED ->
                                        tr("common.could_not_read_this_transfer_the_previous",
                                            "Could not read this transfer. The previous request remains unresolved.")
                                    ProtocolReceiptCheck.OWNER_CHANGED, ProtocolReceiptCheck.NOT_CHECKABLE ->
                                        tr("protocol_receipt_check_card.the_connection_changed_nothing_was_checked_try",
                                            "The connection changed. Nothing was checked; try again.")
                                }
                                if (outcome == ProtocolReceiptCheck.RELEASED) {
                                    forgetMovesFromAbsentJob(context, owner, key)
                                    onChecked(source.profileId)
                                }
                            } finally {
                                busy.remove(key)
                            }
                        }
                    },
                    enabled = busy[key] != true,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .testTag(ChunksSemantics.PROTOCOL_ABSENT_RECEIPT_CHECK + "." + key.hash)
                        .semantics {
                            contentDescription = tr("protocol_receipt_check_card.check_transfer_on_without_changing_it",
                                "Check transfer {hash} on {client} without changing it",
                                key.hash, client)
                        }
                ) { Text(tr("protocol_receipt_check_card.check_without_changing_it", "Check without changing it")) }
            }
            for ((key, text) in shownResults) {
                val clipboard = rememberInformationClipboard(key to text, sensitive = true) {
                    resultVisible(key) && results[key] == text
                }
                SelectableInformation(clipboard) {
                    Text("${account(key.profileId)}\n${key.hash}\n$text", style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.testTag(ChunksSemantics.PROTOCOL_ABSENT_RECEIPT_RESULT + "." + key.hash)
                            .semantics { liveRegion = LiveRegionMode.Polite })
                }
            }
        }
    }
}
