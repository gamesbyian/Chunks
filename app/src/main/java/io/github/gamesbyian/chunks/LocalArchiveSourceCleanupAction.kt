package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.privacy.rememberSensitiveActionGate
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
        Text(if (unfinished) "Finish deleting an extracted archive" else "Delete archive after extraction", style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.semantics { heading() })
        Text(if (unfinished) "You confirmed deleting this archive, but it did not finish. The transfer already skips it. For a " +
            "stopped transfer: checks what is left of it, and its extracted files in Downloads/Chunks Exports, again. " +
            "Checking changes nothing."
            else if (zip) "For a stopped transfer: checks this ZIP against Extract all having saved and verified every " +
            "file inside it in Downloads/Chunks Exports. Checking reads the ZIP and changes nothing."
            else if (sevenZip || split) "For a stopped transfer: checks every volume of this ${if (split) "split ZIP" else "7z set"} against every file inside it " +
            "having been saved and verified in Downloads/Chunks Exports. Checking reads the volumes and changes nothing."
            else "For a stopped transfer: checks every volume of this group against a verified extraction in " +
            "Downloads/Chunks Exports. Checking reads the volumes and changes nothing.",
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
                        if (flag.get()) message = "Check stopped. Nothing was deleted."
                        else when (result) {
                            null -> message = "This transfer is no longer on this device."
                            is LocalArchiveSourceCleanup.Check.NotEligible -> message = result.reason + ". Nothing was deleted."
                            is LocalArchiveSourceCleanup.Check.Eligible -> eligible = result
                        }
                    } finally { busy = false; stop = null }
                }
            },
            enabled = !busy,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(ChunksSemantics.DETAILS_ARCHIVE_CLEANUP_CHECK)
        ) { Text(if (busy && stop != null) (if (zip) "Checking the ZIP…" else "Checking archive volumes…") else "Check for a verified extraction") }
        stop?.let { flag ->
            OutlinedButton(onClick = { flag.set(true) }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text("Stop checking")
            }
        }
        eligible?.let { found ->
            origin.full?.let { full ->
                Text("${cleanupOriginLabel(origin)}\nFolder · ${origin.savePath}")
                full.v1?.let { Text("v1 · $it") }
                Text("v2 · ${full.v2}")
            }
            ArchiveSpaceReview(found)
            val count = found.volumes.size
            val what = if (unfinished) "that archive" else if (zip) "this ZIP" else if (count == 1) "this archive" else "these $count volumes"
            Text("${found.outputName} (${Units.bytes(found.outputBytes)}) in Downloads/Chunks Exports: extracted " +
                "from exactly $what and still reads back intact.",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            Text("Deleting ${if (zip) "the ZIP" else if (count == 1) "the archive" else "the $count archive volumes"} removes ${Units.bytes(found.bytes)} of logical data. Actual space freed may differ. " +
                "This transfer ${if (unfinished) "already" else "then"} skips ${if (zip) "it" else "them"} and can no longer seed ${if (zip) "it" else "them"}; pieces shared with its other files may download again. The transfer " +
                "stays stopped and its other files and the extracted output are kept. This cannot be undone.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            if (!confirming) OutlinedButton(
                onClick = { confirming = true },
                enabled = !busy,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(ChunksSemantics.DETAILS_ARCHIVE_CLEANUP_DELETE)
            ) { Text(if (zip) "Delete the ZIP…" else "Delete archive volumes…") }
            else {
                val confirmSensitive = rememberSensitiveActionGate(TransferCollectionStore.LOCAL_ENGINE_SCOPE)
                Button(
                    onClick = { confirmSensitive("Delete the extracted archive") {
                        busy = true
                        scope.launch {
                            message = try {
                                if (!LocalMutationFence.revision.beginMutation())
                                    "Another change to this device's transfers is in progress. Nothing was deleted."
                                else try {
                                    withContext(Dispatchers.IO) {
                                        val task = currentCoroutineContext()
                                        val before = DownloadsSpaceChange.archive(found)
                                        when (val done = engine()?.removeArchiveVolumes(app, found) { !task.isActive }) {
                                            null -> "This transfer is no longer on this device. Nothing was deleted."
                                            is LocalArchiveSourceCleanup.Removal.Refused -> done.reason + "."
                                            is LocalArchiveSourceCleanup.Removal.Partial -> "${done.removed} of ${done.total} " +
                                                "archive files confirmed deleted. ${done.reason}. To finish, open Remove and find archives to delete after extraction."
                                            is LocalArchiveSourceCleanup.Removal.Removed ->
                                                (if (zip) "Deleted the ZIP" else "Deleted ${done.files} archive volumes") +
                                                    " (${Units.bytes(done.bytes)}). The transfer skips " +
                                                    (if (zip) "it" else "them") + " and stays stopped. The extracted files are kept.\n" +
                                                    DownloadsSpaceChange.describe(before, DownloadsSpaceChange.archive(found), "archive source")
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
                ) { Text(if (busy) "Checking again, then deleting…" else if (zip) "Delete the ZIP" else if (count == 1) "Delete the archive" else "Delete $count archive volumes") }
                OutlinedButton(onClick = { confirming = false }, enabled = !busy,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(if (zip) "Keep the ZIP" else "Keep the archive") }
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
    var estimate by remember(found) { mutableStateOf("Checking source allocation…") }
    androidx.compose.runtime.LaunchedEffect(found) {
        val bytes = withContext(Dispatchers.IO) { archiveAllocation(found) }
        estimate = bytes?.let { "Estimated source allocation · $it bytes" } ?: "Source allocation unknown"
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
