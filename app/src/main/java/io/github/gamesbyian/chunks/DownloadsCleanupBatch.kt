package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.privacy.rememberSensitiveActionGate
import android.content.Context
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.storage.OwnedMediaStoreCopyRemoval
import io.github.gamesbyian.chunks.storage.OwnedMediaStoreCopyRemoval.Outcome
import io.github.gamesbyian.chunks.storage.OwnedMediaStorePublicationJournal
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * O104: one reviewed cleanup of several Downloads copies that Chunks published. Every copy goes
 * through [OwnedMediaStoreCopyRemoval], the same owner as a single removal: its own fresh
 * review, its own durable record and its own readback. Nothing here deletes by itself.
 */
internal object DownloadsCleanupBatch {
    const val MAX_LISTED = 100

    data class Copy(val operationId: String, val name: String, val sizeBytes: Long)
    data class Listing(val copies: List<Copy>, val limited: Boolean)
    data class Checked(val ready: List<OwnedMediaStoreCopyRemoval.Reviewed>, val kept: List<Pair<Copy, String>>) {
        /** Null when Android did not report the storage of every copy. */
        val allocated: Long? = ready.map { it.allocatedBytes }.takeIf { null !in it }?.filterNotNull()
            ?.fold(0L as Long?) { sum, next -> sum?.let { runCatching { Math.addExact(it, next) }.getOrNull() } }
    }
    data class Removed(val copy: OwnedMediaStoreCopyRemoval.Reviewed, val result: OwnedMediaStoreCopyRemoval.Result?)

    private fun copy(row: DownloadsPublicationHistory.Row, requested: (String) -> Boolean): Copy? =
        row.recorded?.takeIf {
            it.operationId == row.operationId && it.rowUri != null &&
                it.phase == OwnedMediaStorePublicationJournal.Phase.VERIFIED_PUBLISHED && !requested(row.operationId)
        }?.let { Copy(row.operationId, it.requestedName, it.expectedSize) }

    /** Published copies with no removal request yet, largest first. A requested one needs its own check first. */
    fun list(inventory: DownloadsPublicationHistory.Inventory, requested: (String) -> Boolean): Listing =
        Listing(inventory.rows.mapNotNull { copy(it, requested) }.sortedWith(compareByDescending<Copy> { it.sizeBytes }.thenBy { it.name }), inventory.limited)

    /** Copies already removed take no place in the list, so the older ones behind them can still be reached. */
    fun list(context: Context): Listing? {
        fun requested(id: String) = OwnedMediaStoreCopyRemoval.attempts(context, id)
            ?.any { it.state != OwnedMediaStoreCopyRemoval.AttemptState.PREPARED } != false
        return DownloadsPublicationHistory.recent(context, MAX_LISTED) { copy(it, ::requested) != null }
            ?.let { inventory -> list(inventory) { false } }
    }

    /** Null when [current] ended first. Two receipts of one file are both kept: neither alone explains it. */
    fun check(copies: List<Copy>, current: () -> Boolean, progress: (Int) -> Unit,
              review: (Copy) -> OwnedMediaStoreCopyRemoval.Review): Checked? {
        val ready = ArrayList<OwnedMediaStoreCopyRemoval.Reviewed>()
        val kept = ArrayList<Pair<Copy, String>>()
        copies.forEachIndexed { index, copy ->
            if (!current()) return null
            progress(index)
            when (val found = review(copy)) {
                is OwnedMediaStoreCopyRemoval.Review.Ready -> ready += found.target
                is OwnedMediaStoreCopyRemoval.Review.Blocked -> kept += copy to found.reason
            }
        }
        if (!current()) return null
        val shared = ready.groupBy { it.uri }.filterValues { it.size > 1 }.keys
        return Checked(ready.filter { it.uri !in shared }, kept + ready.filter { it.uri in shared }
            .map { Copy(it.operationId, it.name, it.sizeBytes) to "Two receipts refer to this file." })
    }

    /** One at a time. An unconfirmed removal, or leaving the screen, stops the rest; they are not sent. */
    fun remove(targets: List<OwnedMediaStoreCopyRemoval.Reviewed>, current: () -> Boolean,
               remove: (OwnedMediaStoreCopyRemoval.Reviewed) -> OwnedMediaStoreCopyRemoval.Result): List<Removed> {
        var stopped = false
        return targets.map { target ->
            if (stopped || !current()) Removed(target, null)
            else Removed(target, remove(target).also { stopped = it.outcome == Outcome.UNCERTAIN })
        }
    }

    fun report(removed: List<Removed>, space: String): String {
        val gone = removed.count { it.result?.outcome == Outcome.REMOVED }
        return buildList {
            add("Removed $gone of ${removed.size} copies.")
            removed.filter { it.result?.outcome != Outcome.REMOVED }.forEach {
                add("${it.copy.name}: ${it.result?.message ?: "Not removed. The cleanup stopped before it."}")
            }
            if (gone > 0) add(space)
        }.joinToString("\n")
    }
}

@Composable
internal fun DownloadsCleanupBatchPanel(busyElsewhere: Boolean, setBusy: (Boolean) -> Unit, current: () -> Boolean) {
    val context = LocalContext.current.applicationContext
    val allowed by rememberUpdatedState(current)
    val scope = rememberCoroutineScope()
    var listing by remember { mutableStateOf<DownloadsCleanupBatch.Listing?>(null) }
    var chosen by remember { mutableStateOf(emptySet<String>()) }
    var checked by remember { mutableStateOf<DownloadsCleanupBatch.Checked?>(null) }
    var working by remember { mutableStateOf(false) }
    // Stops between copies, so the outcome of every removal already sent is still reported.
    var stop by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }

    fun work(action: suspend (() -> Boolean) -> Unit) {
        if (working || busyElsewhere || !allowed()) return
        setBusy(true)
        working = true
        stop = false
        scope.launch {
            try { action { isActive && allowed() && !stop } } finally { working = false; setBusy(false) }
        }
    }
    fun open() = work {
        checked = null
        chosen = emptySet()
        val found = withContext(Dispatchers.IO) { DownloadsCleanupBatch.list(context) }
        listing = found
        message = when {
            found == null -> "The saved Downloads export receipts are unavailable."
            found.copies.isEmpty() -> "No published copies are listed."
            else -> null
        }
    }
    fun check(copies: List<DownloadsCleanupBatch.Copy>) = work { live ->
        val found = withContext(Dispatchers.IO) {
            val paths = DownloadsPublicationHistory.localSavePaths()
            DownloadsCleanupBatch.check(copies, live, { message = "Checking ${it + 1} of ${copies.size} · ${copies[it].name}" }) {
                OwnedMediaStoreCopyRemoval.review(context, it.operationId, paths) { !live() }
            }
        }
        checked = found
        message = if (found == null) "Stopped. Nothing was removed." else null
    }
    fun remove(found: DownloadsCleanupBatch.Checked) = work { live ->
        message = "Removing ${found.ready.size} copies…"
        val outcome = withContext(Dispatchers.IO) {
            val before = DownloadsSpaceChange.sample()
            val removed = DownloadsCleanupBatch.remove(found.ready, live) {
                OwnedMediaStoreCopyRemoval.remove(context, it, DownloadsPublicationHistory.localSavePaths())
            }
            DownloadsCleanupBatch.report(removed, DownloadsSpaceChange.describe(before, DownloadsSpaceChange.sample(), "Downloads"))
        }
        listing = null
        checked = null
        message = outcome
    }

    val enabled = !working && !busyElsewhere
    OutlinedButton(onClick = ::open, enabled = enabled, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$TAG.open")) {
        Text("Remove several Downloads copies…")
    }
    val found = checked
    if (found != null) CleanupConfirm(found, enabled, { checked = null }) { remove(found) }
    else listing?.takeIf { it.copies.isNotEmpty() }?.let { shown ->
        CleanupChoices(shown, chosen, enabled, { chosen = it }) { check(shown.copies.filter { it.operationId in chosen }) }
    }
    message?.let {
        Text(it, style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("$TAG.message"))
    }
    if (working) TextButton(onClick = { stop = true }, enabled = !stop,
        modifier = Modifier.heightIn(min = 48.dp)) { Text("Stop") }
}

@Composable
private fun CleanupChoices(listing: DownloadsCleanupBatch.Listing, chosen: Set<String>, enabled: Boolean,
                           choose: (Set<String>) -> Unit, check: () -> Unit) {
    Text("Copies Chunks saved to Downloads, largest first. Choose which to check. Nothing is removed yet.",
        style = MaterialTheme.typography.bodySmall)
    TextButton(onClick = { choose(if (chosen.size == listing.copies.size) emptySet() else listing.copies.mapTo(HashSet()) { it.operationId }) },
        enabled = enabled, modifier = Modifier.heightIn(min = 48.dp)) {
        Text(if (chosen.size == listing.copies.size) "Clear choices" else "Choose all ${listing.copies.size}")
    }
    listing.copies.forEach { copy ->
        val on = copy.operationId in chosen
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(value = on, enabled = enabled, role = Role.Checkbox) {
            choose(if (it) chosen + copy.operationId else chosen - copy.operationId)
        }.testTag("$TAG.copy.${copy.operationId}")) {
            Checkbox(checked = on, onCheckedChange = null, enabled = enabled)
            Text("${copy.name} · ${io.github.gamesbyian.chunks.model.Units.bytes(copy.sizeBytes)}", style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.exactValues { bytes("Size", copy.sizeBytes) })
        }
    }
    if (listing.limited) Text("Only the ${DownloadsCleanupBatch.MAX_LISTED} most recent copies are listed. Older ones follow once these are removed.",
        style = MaterialTheme.typography.bodySmall)
    OutlinedButton(onClick = check, enabled = enabled && chosen.isNotEmpty(),
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$TAG.check")) {
        Text(if (chosen.size == 1) "Check 1 copy" else "Check ${chosen.size} copies")
    }
}

@Composable
private fun CleanupConfirm(found: DownloadsCleanupBatch.Checked, enabled: Boolean, keep: () -> Unit, remove: () -> Unit) {
    val ready = found.ready
    if (found.kept.isNotEmpty()) {
        Text("These will be kept:", style = MaterialTheme.typography.bodyMedium)
        found.kept.forEach { (copy, reason) -> Text("${copy.name}: $reason", style = MaterialTheme.typography.bodySmall) }
    }
    if (ready.isEmpty()) Text("No chosen copy can be removed.", style = MaterialTheme.typography.bodyMedium)
    else {
        Text("Remove these from Downloads?", style = MaterialTheme.typography.bodyMedium)
        ready.forEach { copy -> Text("${copy.name} · ${io.github.gamesbyian.chunks.model.Units.bytes(copy.sizeBytes)}", style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.exactValues { bytes("Size", copy.sizeBytes) }) }
        Text("They are separate copies Chunks made. No transfer on this device saves into that folder, so sharing isn't " +
            "affected and your transfers' own files stay. " + (found.allocated?.let {
                "Together they use about ${io.github.gamesbyian.chunks.model.Units.bytes(it)}; the space freed can differ. " } ?: "") +
            "Each copy is checked again just before it is removed. Chunks can't undo this.", style = MaterialTheme.typography.bodySmall)
        val confirmSensitive = rememberSensitiveActionGate(TransferCollectionStore.LOCAL_ENGINE_SCOPE)
        Button(onClick = { confirmSensitive("Delete copies from Downloads", remove) }, enabled = enabled, colors = ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError),
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$TAG.remove")) {
            Text(if (ready.size == 1) "Remove 1 copy" else "Remove ${ready.size} copies")
        }
    }
    OutlinedButton(onClick = keep, enabled = enabled, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
        Text(if (ready.isEmpty()) "Back" else "Keep them")
    }
}

private const val TAG = "downloads.cleanup"
