package io.github.gamesbyian.chunks.create

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import io.github.gamesbyian.chunks.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.Units
import io.github.gamesbyian.chunks.storage.WebDavDelivery
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/**
 * O109: takes down one delivered Atom snapshot. Its name carries the digest of its own bytes, so a snapshot from any earlier
 * selection or installation can be recognised, and only a file whose bytes still match its name is ever deleted.
 */
internal object AtomWithdrawal {
    data class Snapshot(val name: String, val size: Long, internal val digest: String)

    fun list(place: WebDavDelivery.ReviewedPlace, current: () -> Boolean): List<Snapshot> =
        place.owner.list(place.place, emptyList(), MAX_ROWS, current).rows.mapNotNull { row ->
            val digest = NAME.matchEntire(row.name)?.groupValues?.get(1)
            val size = row.size
            if (row.folder || digest == null || size == null || size !in 1..MAX_BYTES) null else Snapshot(row.name, size, digest)
        }

    fun remove(place: WebDavDelivery.ReviewedPlace, snapshot: Snapshot, current: () -> Boolean): WebDavDelivery.Removal =
        place.owner.removeExact(place, snapshot.name, snapshot.size, snapshot.digest, current)

    private val NAME = Regex("chunks-([0-9a-f]{64})\\.atom")
    private const val MAX_ROWS = 1_000
    private const val MAX_BYTES = 8L * 1024 * 1024
}

/** The snapshots in the reviewed folder. Each removal has its own second step. */
@Composable
internal fun AtomWithdrawalPanel(place: WebDavDelivery.ReviewedPlace, enabled: Boolean, current: () -> Boolean) {
    val scope = rememberCoroutineScope()
    val allowed by rememberUpdatedState(current)
    var found by remember(place) { mutableStateOf<List<AtomWithdrawal.Snapshot>?>(null) }
    var chosen by remember(place) { mutableStateOf<AtomWithdrawal.Snapshot?>(null) }
    var busy by remember(place) { mutableStateOf(false) }
    var message by remember(place) { mutableStateOf<String?>(null) }
    val button = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    fun work(failed: String, block: (() -> Boolean) -> String?) {
        if (busy || !allowed()) return
        busy = true
        message = null
        scope.launch {
            try { message = withContext(Dispatchers.IO) { block { scope.isActive && allowed() } } }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { message = failed }
            finally { busy = false }
        }
    }
    OutlinedButton(onClick = { chosen = null; work(tr("create.atom_withdrawal.the_folder_could_not_be_listed",
        "The folder could not be listed.")) { active ->
        AtomWithdrawal.list(place, active).also { found = it }.let { if (it.isEmpty()) tr("create.atom_withdrawal.no_chunks_atom_snapshot_is_in_this",
            "No Chunks Atom snapshot is in this folder.") else null }
    } }, enabled = enabled && !busy, modifier = button) { Text(tr("create.atom_withdrawal.take_down_a_delivered_snapshot",
        "Take down a delivered snapshot…")) }
    val target = chosen
    if (target == null) found?.forEach { snapshot ->
        OutlinedButton(onClick = { message = null; chosen = snapshot }, enabled = enabled && !busy, modifier = button) {
            Text("${snapshot.name.take(19)}… · ${Units.bytes(snapshot.size)}")
        }
    } else {
        Text(tr("create.atom_withdrawal.deletes_from_this_folder_only_if_its",
            "Deletes {targetName} from this folder, only if its content is still exactly what Chunks delivered. Its address then " +
            "stops working for everyone who follows it. Copies that people or caches already have, and the torrents, stay available.",
            target.name))
        OutlinedButton(onClick = {
            chosen = null
            // After one request the list is read again before another file can be chosen.
            found = null
            work(tr("create.atom_withdrawal.the_removal_is_not_confirmed_list_the",
                "The removal is not confirmed. List the folder again before another try.")) { active ->
                when (AtomWithdrawal.remove(place, target, active)) {
                    WebDavDelivery.Removal.REMOVED -> tr("create.atom_withdrawal.snapshot_taken_down_the_server_says_it",
                        "Snapshot taken down. The server says it is gone.")
                    WebDavDelivery.Removal.CHANGED -> tr("create.atom_withdrawal.nothing_was_deleted_the_file_is_not",
                        "Nothing was deleted: the file is not the delivered snapshot any more, or could not be read.")
                    WebDavDelivery.Removal.UNCONFIRMED -> tr("create.atom_withdrawal.the_server_still_shows_the_file_check",
                        "The server still shows the file. Check your account's permissions there.")
                }
            }
        }, enabled = enabled && !busy, modifier = button) { Text(tr("create.atom_withdrawal.delete_this_snapshot", "Delete this snapshot")) }
        OutlinedButton(onClick = { chosen = null }, enabled = !busy, modifier = button) { Text(tr("common.keep_it", "Keep it")) }
    }
    message?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
}
