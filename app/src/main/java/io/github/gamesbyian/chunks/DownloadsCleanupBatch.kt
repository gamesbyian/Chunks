package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.storage.DownloadsSpaceChange
import io.github.gamesbyian.chunks.privacy.rememberSensitiveActionGate
import android.content.Context
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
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
import io.github.gamesbyian.chunks.model.checkedByteTotal
import io.github.gamesbyian.chunks.storage.OwnedMediaStoreCopyRemoval
import io.github.gamesbyian.chunks.storage.OwnedMediaStoreCopyRemoval.Outcome
import io.github.gamesbyian.chunks.storage.OwnedMediaStorePublicationJournal
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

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
        val allocated: Long? = ready.checkedByteTotal { it.allocatedBytes }
    }
    data class Removed(val copy: OwnedMediaStoreCopyRemoval.Reviewed, val result: OwnedMediaStoreCopyRemoval.Result?)

    private fun copy(row: DownloadsPublicationHistory.Row, requested: (String) -> Boolean): Copy? =
        row.recorded?.takeIf {
            it.operationId == row.operationId && it.rowUri != null &&
                it.phase == OwnedMediaStorePublicationJournal.Phase.VERIFIED_PUBLISHED && !requested(row.operationId)
        }?.let { Copy(row.operationId, it.requestedName, it.expectedSize) }

    /** Copies with an earlier request need their own check. They take no place in the newest eligible page. */
    fun list(context: Context, current: () -> Boolean = { true }): Listing? {
        fun requested(id: String) = OwnedMediaStoreCopyRemoval.attempts(context, id)
            ?.any { it.state != OwnedMediaStoreCopyRemoval.AttemptState.PREPARED } != false
        return DownloadsPublicationHistory.recentMatching(context, MAX_LISTED, current) { copy(it, ::requested) }
            ?.let { (copies, limited) ->
                Listing(copies.sortedWith(compareByDescending<Copy> { it.sizeBytes }.thenBy { it.name }), limited)
            }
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
            .map { Copy(it.operationId, it.name, it.sizeBytes) to tr("downloads_cleanup_batch.two_receipts_refer_to_this_file",
                "Two receipts refer to this file.") })
    }

    /** One at a time. An unconfirmed removal, or leaving the screen, stops the rest; they are not sent. */
    fun remove(targets: List<OwnedMediaStoreCopyRemoval.Reviewed>, current: () -> Boolean,
               remove: (OwnedMediaStoreCopyRemoval.Reviewed) -> OwnedMediaStoreCopyRemoval.Result): List<Removed> {
        var stopped = false
        return targets.map { target ->
            if (stopped || !current()) {
                stopped = true
                Removed(target, null)
            } else Removed(target, remove(target).also { stopped = it.outcome == Outcome.UNCERTAIN })
        }
    }

    fun report(removed: List<Removed>, space: String): String {
        val gone = removed.count { it.result?.outcome == Outcome.REMOVED }
        return buildList {
            add(tr("downloads_cleanup_batch.removed_of_copies", "Removed {gone} of {removedCount} copies.", gone, removed.size))
            removed.filter { it.result?.outcome != Outcome.REMOVED }.forEach {
                add("${it.copy.name}: ${it.result?.message ?: tr("downloads_cleanup_batch.not_removed_the_cleanup_stopped_before_it",
                    "Not removed. The cleanup stopped before it.")}")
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
    fun open() = work { live ->
        checked = null
        chosen = emptySet()
        val found = withContext(Dispatchers.IO) { DownloadsCleanupBatch.list(context, live) }
        if (!live()) return@work
        listing = found
        message = when {
            found == null -> tr("common.the_saved_downloads_export_receipts_are_unavailable",
                "The saved Downloads export receipts are unavailable.")
            found.copies.isEmpty() -> tr("downloads_cleanup_batch.no_published_copies_are_listed", "No published copies are listed.")
            else -> null
        }
    }
    fun check(copies: List<DownloadsCleanupBatch.Copy>) = work { live ->
        val found = withContext(Dispatchers.IO) {
            val paths = DownloadsPublicationHistory.localSavePaths()
            DownloadsCleanupBatch.check(copies, live, { message = tr("downloads_cleanup_batch.checking_of",
                "Checking {value} of {copiesCount} · {copiesName}",
                it + 1, copies.size, copies[it].name) }) {
                OwnedMediaStoreCopyRemoval.review(context, it.operationId, paths) { !live() }
            }
        }
        checked = found
        message = if (found == null) tr("downloads_cleanup_batch.stopped_nothing_was_removed", "Stopped. Nothing was removed.") else null
    }
    fun remove(found: DownloadsCleanupBatch.Checked) = work { live ->
        message = tr("downloads_cleanup_batch.removing_copies", "Removing {readyCount} copies…", found.ready.size)
        val outcome = withContext(Dispatchers.IO) {
            val before = DownloadsSpaceChange.sample()
            val removed = DownloadsCleanupBatch.remove(found.ready, live) {
                OwnedMediaStoreCopyRemoval.remove(context, it, DownloadsPublicationHistory.localSavePaths(), current = live)
            }
            DownloadsCleanupBatch.report(removed, DownloadsSpaceChange.describe(before, DownloadsSpaceChange.sample(), tr("common.downloads",
                "Downloads")))
        }
        listing = null
        checked = null
        message = outcome
    }

    val enabled = !working && !busyElsewhere
    OutlinedButton(onClick = ::open, enabled = enabled, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$TAG.open")) {
        Text(tr("downloads_cleanup_batch.remove_several_downloads_copies", "Remove several Downloads copies…"))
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
        modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.stop", "Stop")) }
}

@Composable
private fun CleanupChoices(listing: DownloadsCleanupBatch.Listing, chosen: Set<String>, enabled: Boolean,
                           choose: (Set<String>) -> Unit, check: () -> Unit) {
    Text(tr("downloads_cleanup_batch.copies_chunks_saved_to_downloads_largest_first",
        "Copies Chunks saved to Downloads, largest first. Choose which to check. Nothing is removed yet."),
        style = MaterialTheme.typography.bodySmall)
    TextButton(onClick = { choose(if (chosen.size == listing.copies.size) emptySet() else listing.copies.mapTo(HashSet()) { it.operationId }) },
        enabled = enabled, modifier = Modifier.heightIn(min = 48.dp)) {
        Text(if (chosen.size == listing.copies.size) tr("downloads_cleanup_batch.clear_choices", "Clear choices") else tr("downloads_cleanup_batch.choose_all",
            "Choose all {copiesCount}",
            listing.copies.size))
    }
    listing.copies.forEach { copy ->
        val on = copy.operationId in chosen
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(value = on, enabled = enabled, role = Role.Checkbox) {
            choose(if (it) chosen + copy.operationId else chosen - copy.operationId)
        }.testTag("$TAG.copy.${copy.operationId}")) {
            Checkbox("DownloadsCleanupBatch.1", checked = on, onCheckedChange = null, enabled = enabled)
            Text("${copy.name} · ${io.github.gamesbyian.chunks.model.Units.bytes(copy.sizeBytes)}", style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.exactValues { bytes(tr("common.size", "Size"), copy.sizeBytes) })
        }
    }
    if (listing.limited) Text(tr("downloads_cleanup_batch.only_the_most_recent_copies_are_listed",
        "Only the {maxLISTED} most recent copies are listed. Older ones follow once these are removed.",
        DownloadsCleanupBatch.MAX_LISTED),
        style = MaterialTheme.typography.bodySmall)
    OutlinedButton(onClick = check, enabled = enabled && chosen.isNotEmpty(),
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$TAG.check")) {
        Text(if (chosen.size == 1) tr("downloads_cleanup_batch.check_1_copy", "Check 1 copy") else tr("downloads_cleanup_batch.check_copies", "Check {chosenCount} copies", chosen.size))
    }
}

@Composable
private fun CleanupConfirm(found: DownloadsCleanupBatch.Checked, enabled: Boolean, keep: () -> Unit, remove: () -> Unit) {
    val ready = found.ready
    if (found.kept.isNotEmpty()) {
        Text(tr("downloads_cleanup_batch.these_will_be_kept", "These will be kept:"), style = MaterialTheme.typography.bodyMedium)
        found.kept.forEach { (copy, reason) -> Text("${copy.name}: $reason", style = MaterialTheme.typography.bodySmall) }
    }
    if (ready.isEmpty()) Text(tr("downloads_cleanup_batch.no_chosen_copy_can_be_removed", "No chosen copy can be removed."), style = MaterialTheme.typography.bodyMedium)
    else {
        Text(tr("downloads_cleanup_batch.remove_these_from_downloads", "Remove these from Downloads?"), style = MaterialTheme.typography.bodyMedium)
        ready.forEach { copy -> Text("${copy.name} · ${io.github.gamesbyian.chunks.model.Units.bytes(copy.sizeBytes)}", style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.exactValues { bytes(tr("common.size", "Size"), copy.sizeBytes) }) }
        Text(tr("downloads_cleanup_batch.they_are_separate_copies_chunks_made_no",
            "They are separate copies Chunks made. No transfer on this device saves into that folder, so sharing isn't affected and " +
            "your transfers' own files stay. {allocated}Each copy is checked again just before it is removed. Chunks can't undo this.",
            (found.allocated?.let {
                tr("downloads_cleanup_batch.together_they_use_about_the_space_freed",
                    "Together they use about {unitsBytes}; the space freed can differ. ",
                    io.github.gamesbyian.chunks.model.Units.bytes(it)) } ?: "")), style = MaterialTheme.typography.bodySmall)
        val confirmSensitive = rememberSensitiveActionGate(TransferCollectionStore.LOCAL_ENGINE_SCOPE)
        Button(onClick = { confirmSensitive(tr("downloads_cleanup_batch.delete_copies_from_downloads", "Delete copies from Downloads"), remove) }, enabled = enabled, colors = ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError),
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$TAG.remove")) {
            Text(if (ready.size == 1) tr("downloads_cleanup_batch.remove_1_copy", "Remove 1 copy") else tr("downloads_cleanup_batch.remove_copies",
                "Remove {readyCount} copies",
                ready.size))
        }
    }
    OutlinedButton(onClick = keep, enabled = enabled, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
        Text(if (ready.isEmpty()) tr("common.back", "Back") else tr("common.keep_them", "Keep them"))
    }
}

private const val TAG = "downloads.cleanup"
