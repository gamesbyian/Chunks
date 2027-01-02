package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.storage.DownloadsSpaceChange
import io.github.gamesbyian.chunks.privacy.rememberSensitiveActionGate
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.RarVolumeCandidates
import io.github.gamesbyian.chunks.model.Units
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/**
 * "Delete archive after extraction" for one reviewed RAR group of a stopped Local transfer
 * (STORAGE-AND-EXTRACTION, O054). Checking only reads. Deletion is a second, separately
 * confirmed action that runs the whole check again inside the shared Local mutation fence.
 */
@Composable
internal fun LocalArchiveSourceCleanupAction(
    review: LocalArchiveInventory.Review, candidate: RarVolumeCandidates.Candidate, engine: () -> LocalDetailsPort?
) = LocalArchiveSourceCleanupAction(LocalArchiveSourceCleanup.Origin.Rar(review, candidate), engine)

@Composable
internal fun LocalArchiveSourceCleanupAction(origin: LocalArchiveSourceCleanup.Origin, engine: () -> LocalDetailsPort?) {
    val zip = origin is LocalArchiveSourceCleanup.Origin.Zip
    val sevenZip = origin is LocalArchiveSourceCleanup.Origin.SevenZip
    val split = origin is LocalArchiveSourceCleanup.Origin.SplitZip
    val unfinished = origin is LocalArchiveSourceCleanup.Origin.Interrupted
    val app = LocalContext.current.applicationContext
    var busy by remember(origin) { mutableStateOf(false) }
    var stop by remember(origin) { mutableStateOf<AtomicBoolean?>(null) }
    var eligible by remember(origin) { mutableStateOf<LocalArchiveSourceCleanup.Check.Eligible?>(null) }
    var confirming by remember(origin) { mutableStateOf(false) }
    var message by remember(origin) { mutableStateOf<String?>(null) }
    val scope = androidx.compose.runtime.key(origin) { rememberCoroutineScope() }
    Column(Modifier.fillMaxWidth().testTag(ChunksSemantics.DETAILS_ARCHIVE_CLEANUP),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(if (unfinished) tr("local_archive_source_cleanup_action.finish_deleting_an_extracted_archive",
            "Finish deleting an extracted archive") else tr("local_archive_source_cleanup_action.delete_archive_after_extraction",
            "Delete archive after extraction"), style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.semantics { heading() })
        Text(if (unfinished) tr("local_archive_source_cleanup_action.you_confirmed_deleting_this_archive_but_it",
            "You confirmed deleting this archive, but it did not finish. The transfer already skips it. For a stopped transfer: " +
            "checks what is left of it, and its extracted files in Downloads/Chunks Exports, again. Checking changes nothing.")
            else if (zip) tr("local_archive_source_cleanup_action.for_a_stopped_transfer_checks_this_zip",
                "For a stopped transfer: checks this ZIP against Extract all having saved and verified every file inside it in " +
                "Downloads/Chunks Exports. Checking reads the ZIP and changes nothing.")
            else if (sevenZip || split) tr("local_archive_source_cleanup_action.for_a_stopped_transfer_checks_every_volume",
                "For a stopped transfer: checks every volume of this {split, select, yes {split ZIP} other {7z set}} against every " +
                "file inside it having been saved and verified in Downloads/Chunks Exports. Checking reads the volumes and changes " +
                "nothing.",
                split)
            else tr("local_archive_source_cleanup_action.for_a_stopped_transfer_checks_every_volume_2",
                "For a stopped transfer: checks every volume of this group against a verified extraction in Downloads/Chunks Exports. " +
                "Checking reads the volumes and changes nothing."),
            style = MaterialTheme.typography.bodySmall)
        OutlinedButton(
            onClick = {
                val flag = AtomicBoolean(false)
                stop = flag
                busy = true
                eligible = null
                confirming = false
                message = null
                scope.launch {
                    try {
                        val result = withContext(Dispatchers.IO) {
                            val task = currentCoroutineContext()
                            when (origin) {
                                is LocalArchiveSourceCleanup.Origin.Rar ->
                                    engine()?.checkArchiveCleanup(app, origin.review, origin.candidate) { flag.get() || !task.isActive }
                                is LocalArchiveSourceCleanup.Origin.Zip ->
                                    engine()?.checkZipCleanup(app, origin.review, origin.file) { flag.get() || !task.isActive }
                                is LocalArchiveSourceCleanup.Origin.SplitZip ->
                                    engine()?.checkSplitZipCleanup(app, origin.root) { flag.get() || !task.isActive }
                                is LocalArchiveSourceCleanup.Origin.SevenZip ->
                                    engine()?.checkSevenZipCleanup(app, origin.review, origin.group) { flag.get() || !task.isActive }
                                is LocalArchiveSourceCleanup.Origin.Interrupted ->
                                    engine()?.checkInterruptedCleanup(app, origin) { flag.get() || !task.isActive }
                            }
                        }
                        if (flag.get()) message = tr("local_archive_source_cleanup_action.check_stopped_nothing_was_deleted",
                            "Check stopped. Nothing was deleted.")
                        else when (result) {
                            null -> message = tr("common.this_transfer_is_no_longer_on_this", "This transfer is no longer on this device.")
                            is LocalArchiveSourceCleanup.Check.NotEligible -> message = tr("local_archive_source_cleanup_action.nothing_was_deleted",
                                "{reason}. Nothing was deleted.",
                                result.reason)
                            is LocalArchiveSourceCleanup.Check.Eligible -> eligible = result
                        }
                    } finally { busy = false; stop = null }
                }
            },
            enabled = !busy,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(ChunksSemantics.DETAILS_ARCHIVE_CLEANUP_CHECK)
        ) { Text(if (busy && stop != null) (if (zip) tr("local_archive_source_cleanup_action.checking_the_zip", "Checking the ZIP…") else tr("local_archive_source_cleanup_action.checking_archive_volumes",
            "Checking archive volumes…")) else tr("local_archive_source_cleanup_action.check_for_a_verified_extraction",
            "Check for a verified extraction")) }
        stop?.let { flag ->
            OutlinedButton(onClick = { flag.set(true) }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text(tr("common.stop_checking", "Stop checking"))
            }
        }
        eligible?.let { found ->
            origin.full?.let { full ->
                Text(tr("local_archive_source_cleanup_action.folder",
                    "{cleanupOriginLabel}\nFolder · {savePath}",
                    cleanupOriginLabel(origin), origin.savePath))
                full.v1?.let { Text(tr("common.v1", "v1 · {value}", it)) }
                Text(tr("common.v2", "v2 · {v2}", full.v2))
            }
            ArchiveSpaceReview(found)
            val count = found.volumes.size
            val what = if (unfinished) tr("local_archive_source_cleanup_action.that_archive", "that archive") else if (zip) tr("local_archive_source_cleanup_action.this_zip", "this ZIP") else if (count == 1) tr("local_archive_source_cleanup_action.this_archive",
                "this archive") else tr("local_archive_source_cleanup_action.these_volumes",
                "these {count} volumes",
                count)
            Text(tr("local_archive_source_cleanup_action.in_downloads_chunks_exports_extracted_from_exactly",
                "{outputName} ({outputBytes}) in Downloads/Chunks Exports: extracted from exactly {what} and still reads back intact.",
                found.outputName, Units.bytes(found.outputBytes), what),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            Text(tr("local_archive_source_cleanup_action.deleting_removes_of_logical_data_actual_space",
                "Deleting {detail} removes {foundBytes} of logical data. Actual space freed may differ. This transfer {unfinished, " +
                "select, yes {already} other {then}} skips {zip, select, yes {it} other {them}} and can no longer seed {zip, select, " +
                "yes {it} other {them}}; pieces shared with its other files may download again. The transfer stays stopped and its " +
                "other files and the extracted output are kept. This cannot be undone.",
                if (zip) tr("local_archive_source_cleanup_action.the_zip", "the ZIP") else if (count == 1) tr("local_archive_source_cleanup_action.the_archive", "the archive") else tr("local_archive_source_cleanup_action.the_archive_volumes",
                "the {count} archive volumes",
                count), Units.bytes(found.bytes), unfinished, zip),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            if (!confirming) OutlinedButton(
                onClick = { confirming = true },
                enabled = !busy,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(ChunksSemantics.DETAILS_ARCHIVE_CLEANUP_DELETE)
            ) { Text(if (zip) tr("local_archive_source_cleanup_action.delete_the_zip", "Delete the ZIP…") else tr("local_archive_source_cleanup_action.delete_archive_volumes",
                "Delete archive volumes…")) }
            else {
                val confirmSensitive = rememberSensitiveActionGate(TransferCollectionStore.LOCAL_ENGINE_SCOPE)
                Button(
                    onClick = { confirmSensitive(tr("local_archive_source_cleanup_action.delete_the_extracted_archive",
                        "Delete the extracted archive")) {
                        busy = true
                        scope.launch {
                            message = try {
                                if (!LocalMutationFence.revision.beginMutation())
                                    tr("local_archive_source_cleanup_action.another_change_to_this_devices_transfers_is",
                                        "Another change to this device's transfers is in progress. Nothing was deleted.")
                                else try {
                                    withContext(Dispatchers.IO) {
                                        val task = currentCoroutineContext()
                                        val before = sourceSpace(found)
                                        when (val done = engine()?.removeArchiveVolumes(app, found) { !task.isActive }) {
                                            null -> tr("local_archive_source_cleanup_action.this_transfer_is_no_longer_on_this",
                                                "This transfer is no longer on this device. Nothing was deleted.")
                                            is LocalArchiveSourceCleanup.Removal.Refused -> done.reason + "."
                                            is LocalArchiveSourceCleanup.Removal.Partial -> tr("local_archive_source_cleanup_action.of_archive_files_confirmed_deleted_to_finish",
                                                "{removed} of {total} archive files confirmed deleted. {reason}. To finish, open " +
                                                "Remove and find archives to delete after extraction.",
                                                done.removed, done.total, done.reason)
                                            is LocalArchiveSourceCleanup.Removal.Removed ->
                                                tr("local_archive_source_cleanup_action.the_transfer_skips_it_and_stays_stopped",
                                                    "{detail} ({doneBytes}). The transfer skips {zip, select, yes {it} other {them}} " +
                                                    "and stays stopped. The extracted files are kept.\n{before}",
                                                    (if (zip) tr("local_archive_source_cleanup_action.deleted_the_zip", "Deleted the ZIP") else tr("local_archive_source_cleanup_action.deleted_archive_volumes",
                                                    "Deleted {files} archive volumes",
                                                    done.files)), Units.bytes(done.bytes), zip, DownloadsSpaceChange.describe(before, sourceSpace(found), tr("local_archive_source_cleanup_action.archive_source",
                                                        "archive source")))
                                        }
                                    }
                                } finally { LocalMutationFence.revision.settledMutation() }
                            } finally { busy = false; confirming = false; eligible = null }
                        }
                    } },
                    enabled = !busy,
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(ChunksSemantics.DETAILS_ARCHIVE_CLEANUP_CONFIRM)
                ) { Text(if (busy) tr("local_archive_source_cleanup_action.checking_again_then_deleting", "Checking again, then deleting…") else if (zip) tr("local_archive_source_cleanup_action.delete_the_zip_2",
                    "Delete the ZIP") else if (count == 1) tr("local_archive_source_cleanup_action.delete_the_archive",
                    "Delete the archive") else tr("local_archive_source_cleanup_action.delete_archive_volumes_2",
                    "Delete {count} archive volumes",
                    count)) }
                OutlinedButton(onClick = { confirming = false }, enabled = !busy,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(if (zip) tr("local_archive_source_cleanup_action.keep_the_zip",
                        "Keep the ZIP") else tr("local_archive_source_cleanup_action.keep_the_archive",
                        "Keep the archive")) }
            }
        }
        message?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, modifier = Modifier
                .testTag(ChunksSemantics.DETAILS_ARCHIVE_CLEANUP_OUTCOME)
                .semantics { liveRegion = LiveRegionMode.Polite })
        }
    }
}

@Composable
private fun ArchiveSpaceReview(found: LocalArchiveSourceCleanup.Check.Eligible) {
    val sources = remember(found) {
        buildString {
            append(found.origin.savePath)
            found.volumes.forEach { append("\n").append(it.path).append(" · ").append(it.identity.backing.size).append(" bytes") }
        }
    }
    Text(sources, style = MaterialTheme.typography.bodySmall)
    var estimate by remember(found) { mutableStateOf(tr("local_archive_source_cleanup_action.checking_source_allocation",
        "Checking source allocation…")) }
    androidx.compose.runtime.LaunchedEffect(found) {
        val bytes = withContext(Dispatchers.IO) { archiveAllocation(found) }
        estimate = bytes?.let { tr("local_archive_source_cleanup_action.estimated_source_allocation_bytes",
            "Estimated source allocation · {value} bytes",
            it) } ?: tr("local_archive_source_cleanup_action.source_allocation_unknown",
            "Source allocation unknown")
    }
    Text(estimate, style = MaterialTheme.typography.bodySmall)
}

private fun archiveAllocation(found: LocalArchiveSourceCleanup.Check.Eligible): Long? {
    val root = java.io.File(found.origin.savePath).toPath()
    val seen = mutableSetOf<Pair<Long, Long>>()
    var total = 0L
    try {
        for (source in found.volumes) {
            val parent = source.parent ?: return null
            val folder = source.path.substringBeforeLast('/', "")
            if (io.github.gamesbyian.chunks.engine.LocalExclusiveRename.exactFolder(root, folder, parent) == null)
                return null
            val stat = android.system.Os.lstat(root.resolve(source.path).toString())
            val expected = source.identity.backing
            if (!android.system.OsConstants.S_ISREG(stat.st_mode) || stat.st_nlink != 1L ||
                stat.st_dev != expected.device || stat.st_ino != expected.inode || stat.st_size != expected.size ||
                stat.st_blocks < 0 || !seen.add(stat.st_dev to stat.st_ino)) return null
            total = Math.addExact(total, Math.multiplyExact(stat.st_blocks, 512L))
        }
    } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
    catch (_: Exception) { return null }
    return total.takeIf { seen.isNotEmpty() }
}

private fun sourceSpace(found: LocalArchiveSourceCleanup.Check.Eligible): DownloadsSpaceChange? =
    DownloadsSpaceChange.onlyOn(found.volumes.map { it.identity?.backing?.device ?: return null }, found.origin.savePath)
