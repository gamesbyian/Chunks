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
import io.github.gamesbyian.chunks.GuardedSettingApply
import io.github.gamesbyian.chunks.RemoteCredentialLock
import io.github.gamesbyian.chunks.exports.OwnedDiagnosticShare
import io.github.gamesbyian.chunks.exports.SaveFile
import io.github.gamesbyian.chunks.exports.SaveFileNotice
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.rememberGuardedSettingApply
import io.github.gamesbyian.chunks.rpc.Aria2Rpc
import io.github.gamesbyian.chunks.rpc.BiglyBtRpc
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.TorrentClientKind
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import io.github.gamesbyian.chunks.l10n.tr

internal data class InventoryEntry(val hash: String, val name: String, val unresolved: Boolean = false)

/** What one client can say about all its jobs: their names and hashes, and which hashes it shows to be v1. */
internal class InventoryRoster(
    val source: SnapshotManifestV1.Source, val read: suspend () -> List<InventoryEntry>,
    /** What this client's inventory leaves out or cannot tell apart. */
    val limits: String = tr("snapshots.listed_client_inventory.hybrid_v2_and_unconfirmed_jobs_are_left",
        "Hybrid, v2 and unconfirmed jobs are left out."),
    val proven: suspend (List<InventoryEntry>, (Int) -> Unit) -> Set<String>
) {
    companion object {
        fun of(source: SnapshotManifestV1.Source, client: TorrentClient) = InventoryRoster(source,
            { client.torrents().map { InventoryEntry(it.hash, it.name, it.reportedBep52 != null) } }) { rows, progress ->
            client.provenV1(rows.map { it.hash }, progress)
        }

        /** aria2 supports v1 alone. A magnet still waiting for its metadata is not a confirmed torrent. */
        fun of(rpc: Aria2Rpc): InventoryRoster {
            suspend fun jobs() = rpc.inspectForCatalog().snapshot.torrents
            return InventoryRoster(SnapshotManifestV1.Source.ARIA2, { jobs().map { InventoryEntry(it.infoHash, it.name, it.metadataPending) } },
                tr("snapshots.listed_client_inventory.aria2_reports_only_v1_hashes_so_a",
                    "aria2 reports only v1 hashes, so a hybrid torrent looks like an ordinary one here. Magnets without metadata and " +
                    "downloads that are not torrents are left out.")) { rows, _ ->
                rows.asSequence().filterNot { it.unresolved }.map { it.hash }.toSet()
            }
        }

        fun of(rpc: BiglyBtRpc) = InventoryRoster(SnapshotManifestV1.Source.BIGLYBT,
            { rpc.inspect().jobs.map { InventoryEntry(it.reportedHash.lowercase(), it.name) } }) { rows, _ -> rpc.provenV1(rows.map { it.hash }) }
    }
}

internal class TooManyForOneSnapshot(val count: Int) : IllegalArgumentException(tr("snapshots.listed_client_inventory.too_many_transfers_for_one_snapshot",
    "Too many transfers for one snapshot"))

/**
 * O209: names and proven v1 hashes from one unchanged reading of the client. [chosen] limits it to exactly those
 * transfers; one that changed or lost its proof fails the whole snapshot rather than narrowing it.
 */
internal suspend fun captureListedInventory(
    roster: InventoryRoster, chosen: Map<String, String>?, at: Instant,
    current: () -> Boolean, progress: (Int, Int) -> Unit = { _, _ -> }
): SnapshotInventoryCaptureV1.Capture {
    suspend fun selectedRows(): List<InventoryEntry> {
        val rows = roster.read()
        require(rows.size <= SnapshotInventoryCaptureV1.MAX_LISTED && current())
        return if (chosen == null) rows else rows.filter { it.hash in chosen }
    }

    val before = selectedRows()
    if (chosen != null) require(chosen.isNotEmpty() && before.size == chosen.size && before.all { chosen[it.hash] == it.name })
    if (before.size > SnapshotInventoryCaptureV1.MAX_CLIENT_TRANSFERS) throw TooManyForOneSnapshot(before.size)
    val expected = before.associateBy { it.hash }
    require(expected.size == before.size)

    // Keep the file and the proof request in hash order, independent of the client's list order.
    val rows = before.sortedBy { it.hash }
    val proven = roster.proven(rows) { done -> progress(done, rows.size) }
    val after = selectedRows()
    require(after.size == before.size && after.associateBy { it.hash } == expected)
    val capture = SnapshotInventoryCaptureV1.listed(roster.source, rows, proven, at)
    require(chosen == null || capture.omitted.isEmpty())
    return capture
}

/** A whole-client or selected inventory for a client whose API gives no original definitions. */
@Composable
internal fun ListedClientInventory(client: TorrentClient, label: String, ownerCurrent: () -> Boolean) {
    val source = when (client.kind) {
        TorrentClientKind.TRANSMISSION -> SnapshotManifestV1.Source.TRANSMISSION
        TorrentClientKind.DELUGE -> SnapshotManifestV1.Source.DELUGE
        else -> null
    }
    if (source != null) ListedClientInventory(remember(client) { InventoryRoster.of(source, client) }, label, ownerCurrent)
}

/** [roster] must be the same object for as long as it is the same client. */
@Composable
internal fun ListedClientInventory(roster: InventoryRoster, label: String, ownerCurrent: () -> Boolean) {
    val guard = rememberGuardedSettingApply(roster, ownerCurrent)
    key(roster, TransferPrivacyPolicyStore.revision, TransferPrivacyRuntime.lifecycleRevision,
        RemoteCredentialLock.capture()) { ListedInventory(roster, label, guard) }
}

private class ListedReview(val capture: SnapshotInventoryCaptureV1.Capture, val bytes: ByteArray, val chosen: Map<String, String>?)

@Composable
private fun ListedInventory(roster: InventoryRoster, label: String, guard: GuardedSettingApply) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val owner = remember(guard) { guard.capture() }
    var rows by remember { mutableStateOf<List<Pair<String, String>>?>(null) }
    var chosen by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf("") }
    var ready by remember { mutableStateOf<ListedReview?>(null) }
    val touch = Modifier.heightIn(min = 48.dp)
    fun run(start: String, block: suspend () -> Unit) {
        if (busy || !owner.current()) return
        busy = true
        notice = start
        scope.launch {
            try {
                check(withTimeoutOrNull(300_000) { block() } != null)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (many: TooManyForOneSnapshot) {
                ready = null
                notice = tr("snapshots.listed_client_inventory.reports_transfers",
                    "{label} reports {manyCount} transfers. {snapshotPARTS}",
                    label, many.count, SNAPSHOT_PARTS)
            } catch (_: Exception) {
                ready = null
                notice = tr("snapshots.listed_client_inventory.could_not_confirm_an_unchanged_list_of",
                    "Could not confirm an unchanged list of up to {maxLISTED} transfers. Check {label} and try again.",
                    SnapshotInventoryCaptureV1.MAX_LISTED, label)
            } finally { busy = false }
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(tr("snapshots.listed_client_inventory.transfer_inventory_names_and_v1_hashes_from",
            "Transfer inventory: names and v1 hashes from a fresh {label} read. {label} does not give out original .torrent files, so " +
            "this cannot restore transfers. {limits}",
            label, roster.limits))
        val list = rows
        OutlinedButton(enabled = !busy, modifier = touch, onClick = {
            if (list != null) {
                rows = null
                chosen = emptyMap()
                notice = ""
            } else run(tr("common.reading_available_transfers", "Reading available transfers…")) {
                val found = roster.read().map { it.hash to it.name }
                check(owner.current())
                rows = found
                notice = if (found.isEmpty()) tr("common.no_transfers_available", "No transfers available.") else ""
            }
        }) { Text(if (list == null) tr("snapshots.listed_client_inventory.choose_transfers_for_the_inventory",
            "Choose transfers for the inventory") else tr("snapshots.listed_client_inventory.return_to_the_whole_client",
            "Return to the whole client")) }
        if (!list.isNullOrEmpty()) SnapshotSelection(list, chosen, !busy, parts = true) { if (!busy) chosen = it }
        OutlinedButton(enabled = !busy && (list == null || chosen.isNotEmpty()), modifier = touch, onClick = {
            val subset = chosen.takeIf { list != null }
            run(tr("snapshots.listed_client_inventory.reading_transfers", "Reading {label} transfers…", label)) {
                val capture = captureListedInventory(roster, subset, Instant.now(), owner::current) { done, total ->
                    notice = tr("snapshots.listed_client_inventory.checking_hashes_of", "Checking hashes {done} of {total}…", done, total)
                }
                if (capture.inventoriedCount == 0) notice = tr("snapshots.listed_client_inventory.no_transfer_had_a_confirmed_v1_hash",
                    "No transfer had a confirmed v1 hash.")
                else {
                    val bytes = withContext(Dispatchers.Default) {
                        capture.toArchive().also { check(SnapshotManifestV1.decode(it).manifest == capture.manifest) }
                    }
                    check(owner.current())
                    ready = ListedReview(capture, bytes, subset)
                    notice = ""
                }
            }
        }) { Text(if (list == null) tr("snapshots.listed_client_inventory.prepare_inventory", "Prepare {label} inventory", label) else tr("snapshots.listed_client_inventory.prepare_inventory_of_selected_transfers",
            "Prepare inventory of {chosenCount} selected transfers",
            chosen.size)) }
        if (notice.isNotEmpty()) Text(notice, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
    val file = "chunks-${roster.source.wire}-inventory.chunksnap"
    SaveFileNotice(file)
    ready?.let { review ->
        ReviewableAlertDialog(onDismissRequest = { if (!busy) ready = null },
            title = { Text(tr("snapshots.listed_client_inventory.export_inventory", "Export {label} inventory?", label)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(tr("snapshots.listed_client_inventory.observed_recorded_left_out_bytes",
                        "Observed {sourceCount} · recorded {inventoriedCount} · left out {omittedCount} · {reviewBytesCount} bytes",
                        review.capture.sourceCount, review.capture.inventoriedCount, review.capture.omitted.size, review.bytes.size))
                    review.chosen?.forEach { (hash, name) -> Text("$name · $hash") }
                    Text(tr("snapshots.listed_client_inventory.names_and_hashes_can_reveal_what_you",
                        "Names and hashes can reveal what you transfer. No passwords, addresses, trackers, folders or payloads are " +
                        "included. You cannot restore transfers from this file."))
                    Text(tr("snapshots.listed_client_inventory.choose_a_trusted_place_or_app_for",
                        "Choose a trusted place or app for the file. Older Chunks versions may not open it."))
                }
            },
            confirmButton = {
                for (toFile in listOf(true, false)) TextButton(enabled = !busy, modifier = touch, onClick = {
                    run(tr("snapshots.listed_client_inventory.checking_again", "Checking {label} again…", label)) {
                        fun same() = ready === review && owner.current()
                        val again = captureListedInventory(roster, review.chosen,
                            Instant.parse(review.capture.manifest.createdAtUtc), ::same)
                        check(again == review.capture && same())
                        if (toFile) SaveFile.start(context, file, "application/octet-stream", review.bytes)
                        else OwnedDiagnosticShare.shareReviewed(context, file, review.bytes, "application/octet-stream", tr("common.transfer_inventory",
                            "transfer inventory"), ::same)
                        ready = null
                        notice = if (toFile) "" else tr("snapshots.listed_client_inventory.opened_sharing_for_one_inventory_saving_depends",
                            "Opened sharing for one inventory. Saving depends on the receiving app.")
                    }
                }) { Text(if (toFile) tr("common.save_file", "Save file") else tr("common.share_inventory_file", "Share inventory file")) }
            },
            dismissButton = { TextButton(enabled = !busy, onClick = { ready = null }, modifier = touch) { Text(tr("common.cancel", "Cancel")) } })
    }
}
