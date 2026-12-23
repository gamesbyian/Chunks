package io.github.gamesbyian.chunks.snapshots

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedButton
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
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.rememberGuardedSettingApply
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.TorrentClientKind
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * O209: names and proven v1 hashes from one unchanged reading of the client. [chosen] limits it to exactly those
 * transfers; one that changed or lost its proof fails the whole snapshot rather than narrowing it.
 */
internal suspend fun captureListedInventory(
    source: SnapshotManifestV1.Source, client: TorrentClient, chosen: Map<String, String>?, at: Instant,
    current: () -> Boolean, progress: (Int, Int) -> Unit = { _, _ -> }
): SnapshotInventoryCaptureV1.Capture {
    suspend fun read() = client.torrents().also {
        require(it.size <= SnapshotInventoryCaptureV1.MAX_CLIENT_TRANSFERS && current())
    }
    // The snapshot file is ordered by hash. A client may list the same jobs in any order.
    val before = read().sortedBy { it.hash }
    val rows = if (chosen == null) before else before.filter { chosen[it.hash] == it.name }.also {
        require(chosen.isNotEmpty() && it.size == chosen.size)
    }
    val proven = client.provenV1(rows.map { it.hash }) { done -> progress(done, rows.size) }
    val after = read().associate { it.hash to it.name }
    require(rows.all { after[it.hash] == it.name } && (chosen != null || after.size == rows.size))
    val capture = SnapshotInventoryCaptureV1.listed(source, rows, proven, at)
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
    if (source != null) {
        val guard = rememberGuardedSettingApply(client, ownerCurrent)
        key(client, TransferPrivacyPolicyStore.revision, TransferPrivacyRuntime.lifecycleRevision,
            RemoteCredentialLock.capture()) { ListedInventory(client, source, label, guard) }
    }
}

private class ListedReview(val capture: SnapshotInventoryCaptureV1.Capture, val bytes: ByteArray, val chosen: Map<String, String>?)

@Composable
private fun ListedInventory(client: TorrentClient, source: SnapshotManifestV1.Source, label: String, guard: GuardedSettingApply) {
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
            } catch (_: Exception) {
                ready = null
                notice = "Could not confirm an unchanged list of up to ${SnapshotInventoryCaptureV1.MAX_CLIENT_TRANSFERS} " +
                    "transfers. Check $label and try again."
            } finally { busy = false }
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Transfer inventory: names and v1 hashes from a fresh $label read. $label does not give out original " +
            ".torrent files, so this cannot restore transfers. Hybrid, v2 and unconfirmed jobs are left out.")
        val list = rows
        OutlinedButton(enabled = !busy, modifier = touch, onClick = {
            if (list != null) {
                rows = null
                chosen = emptyMap()
                notice = ""
            } else run("Reading available transfers…") {
                val found = client.torrents().map { it.hash to it.name }
                check(owner.current())
                rows = found
                notice = if (found.isEmpty()) "No transfers available." else ""
            }
        }) { Text(if (list == null) "Choose transfers for the inventory" else "Return to the whole client") }
        if (!list.isNullOrEmpty()) SnapshotSelection(list, chosen, !busy) { if (!busy) chosen = it }
        OutlinedButton(enabled = !busy && (list == null || chosen.isNotEmpty()), modifier = touch, onClick = {
            val subset = chosen.takeIf { list != null }
            run("Reading $label transfers…") {
                val capture = captureListedInventory(source, client, subset, Instant.now(), owner::current) { done, total ->
                    notice = "Checking hashes $done of $total…"
                }
                if (capture.inventoriedCount == 0) notice = "No transfer had a confirmed v1 hash."
                else {
                    val bytes = withContext(Dispatchers.Default) {
                        capture.toArchive().also { check(SnapshotManifestV1.decode(it).manifest == capture.manifest) }
                    }
                    check(owner.current())
                    ready = ListedReview(capture, bytes, subset)
                    notice = ""
                }
            }
        }) { Text(if (list == null) "Prepare $label inventory" else "Prepare inventory of ${chosen.size} selected transfers") }
        if (notice.isNotEmpty()) Text(notice, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
    ready?.let { review ->
        AlertDialog(onDismissRequest = { if (!busy) ready = null },
            title = { Text("Share $label inventory?") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Observed ${review.capture.sourceCount} · recorded ${review.capture.inventoriedCount} · " +
                        "left out ${review.capture.omitted.size} · ${review.bytes.size} bytes")
                    review.chosen?.forEach { (hash, name) -> Text("$name · $hash") }
                    Text("Names and hashes can reveal what you transfer. No passwords, addresses, trackers, folders or " +
                        "payloads are included. You cannot restore transfers from this file.")
                    Text("Choose a trusted app to receive the file. Older Chunks versions may not open it.")
                }
            },
            confirmButton = {
                TextButton(enabled = !busy, modifier = touch, onClick = {
                    run("Checking $label again…") {
                        fun same() = ready === review && owner.current()
                        val again = captureListedInventory(source, client, review.chosen,
                            Instant.parse(review.capture.manifest.createdAtUtc), ::same)
                        check(again == review.capture && same())
                        OwnedDiagnosticShare.shareReviewed(context, "chunks-${source.wire}-inventory.chunksnap",
                            review.bytes, "application/octet-stream", "transfer inventory", ::same)
                        ready = null
                        notice = "Opened sharing for one inventory. Saving depends on the receiving app."
                    }
                }) { Text("Share inventory file") }
            },
            dismissButton = { TextButton(enabled = !busy, onClick = { ready = null }, modifier = touch) { Text("Cancel") } })
    }
}
