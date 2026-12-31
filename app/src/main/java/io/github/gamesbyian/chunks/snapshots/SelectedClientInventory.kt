package io.github.gamesbyian.chunks.snapshots

import io.github.gamesbyian.chunks.ReviewableAlertDialog
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import io.github.gamesbyian.chunks.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.exports.OwnedDiagnosticShare
import io.github.gamesbyian.chunks.exports.SaveFile
import io.github.gamesbyian.chunks.exports.SaveFileNotice
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import io.github.gamesbyian.chunks.l10n.tr

/** Lives inside the selected registration's credential, lifecycle and privacy scope. */
@Composable
internal fun SelectedClientInventory(
    source: SnapshotManifestV1.Source, client: String, name: String, hash: String, enabled: Boolean,
    authorized: () -> Boolean, verifyRegistration: suspend () -> Boolean
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var prepared by remember { mutableStateOf<ByteArray?>(null) }
    var sharing by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf("") }
    val current by rememberUpdatedState(authorized)
    val checkRegistration by rememberUpdatedState(verifyRegistration)
    OutlinedButton(onClick = {
        if (!current() || sharing) return@OutlinedButton
        sharing = true
        notice = tr("snapshots.selected_client_inventory.checking_this_registration", "Checking this registration…")
        scope.launch {
            val refusal = tr("snapshots.selected_client_inventory.cannot_confirm_the_selected_registration_refresh_details",
                "Cannot confirm the selected registration. Refresh Details before exporting.")
            try {
                check(current() && withTimeout(45_000) { checkRegistration() } && current())
                val bytes = withContext(Dispatchers.Default) {
                    val capture = SnapshotInventoryCaptureV1.selectedClient(source, hash, name, Instant.now())
                    capture.toArchive().also { check(SnapshotManifestV1.decode(it).manifest == capture.manifest) }
                }
                check(current())
                prepared = bytes
                notice = ""
            } catch (_: TimeoutCancellationException) {
                notice = refusal
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                notice = refusal
            } finally {
                sharing = false
            }
        }
    }, enabled = enabled && !sharing, modifier = Modifier.heightIn(min = 48.dp)) {
        Text(tr("snapshots.selected_client_inventory.review_inventory_snapshot", "Review {client} inventory snapshot", client))
    }
    val bytes = prepared
    if (bytes != null) ReviewableAlertDialog(
        onDismissRequest = { prepared = null },
        title = { Text(tr("snapshots.selected_client_inventory.export_one_inventory_record", "Export one inventory record?")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(tr("snapshots.selected_client_inventory.verified_inventory_bytes",
                    "Verified {client} inventory · {bytesCount} bytes",
                    client, bytes.size))
                Text(tr("snapshots.selected_client_inventory.this_chunksnap_includes_the_time_name_and",
                    "This .chunksnap includes the time, name and v1 hash below. These can reveal what you transfer."))
                Text(name)
                Text(hash.lowercase())
                Text(tr("snapshots.selected_client_inventory.inventory_only_no_passwords_account_addresses_folder",
                    "Inventory only. No passwords, account addresses, folder fields, metadata files or payloads. You cannot restore " +
                    "the transfer from this record."))
                Text(tr("common.choose_a_trusted_place_or_app_for",
                    "Choose a trusted place or app for the file. Older Chunks versions may not recognize this source."))
                if (sharing) Text(tr("snapshots.selected_client_inventory.checking_this_registration_again",
                    "Checking this registration again…"))
            }
        },
        confirmButton = {
            for (toFile in listOf(true, false)) TextButton(enabled = !sharing, modifier = Modifier.heightIn(min = 48.dp), onClick = {
                if (sharing || !current()) return@TextButton
                sharing = true
                scope.launch {
                    val refusal = tr("snapshots.selected_client_inventory.could_not_verify_this_snapshot_refresh_details",
                        "Could not verify this snapshot. Refresh Details before sharing again.")
                    try {
                        fun ready() = prepared === bytes && current()
                        check(ready() && withTimeout(45_000) { checkRegistration() } && ready())
                        if (toFile) SaveFile.start(context, "chunks-${source.wire}-inventory.chunksnap", "application/octet-stream", bytes)
                        else OwnedDiagnosticShare.shareReviewed(context, "chunks-${source.wire}-inventory.chunksnap",
                            bytes, "application/octet-stream", tr("common.transfer_inventory", "transfer inventory"), ::ready)
                        notice = if (toFile) "" else tr("snapshots.selected_client_inventory.opened_sharing_for_one_inventory_record_saving",
                            "Opened sharing for one inventory record. Saving depends on the receiving app.")
                    } catch (_: TimeoutCancellationException) {
                        notice = refusal
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        if (prepared != null) notice = refusal
                    } finally {
                        sharing = false
                        prepared = null
                    }
                }
            }) { Text(if (toFile) tr("common.save_file", "Save file") else tr("common.share_inventory_file", "Share inventory file")) }
        },
        dismissButton = {
            TextButton(onClick = { prepared = null }, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("snapshots.selected_client_inventory.cancel_inventory_share",
                "Cancel inventory share")) }
        }
    )
    SaveFileNotice("chunks-${source.wire}-inventory.chunksnap")
    if (notice.isNotEmpty()) Text(notice, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
}
