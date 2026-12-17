package io.github.gamesbyian.chunks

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
    val app = LocalContext.current.applicationContext
    var busy by remember(origin) { mutableStateOf(false) }
    var stop by remember(origin) { mutableStateOf<AtomicBoolean?>(null) }
    var eligible by remember(origin) { mutableStateOf<LocalArchiveSourceCleanup.Check.Eligible?>(null) }
    var confirming by remember(origin) { mutableStateOf(false) }
    var message by remember(origin) { mutableStateOf<String?>(null) }
    val scope = androidx.compose.runtime.key(origin) { rememberCoroutineScope() }
    Column(Modifier.fillMaxWidth().testTag(ChunksSemantics.DETAILS_ARCHIVE_CLEANUP),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("Delete archive after extraction", style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.semantics { heading() })
        Text(if (zip) "For a stopped transfer: checks this ZIP against Extract all having saved and verified every " +
            "file inside it in Downloads/Chunks Exports. Checking reads the ZIP and changes nothing."
            else if (sevenZip) "For a stopped transfer: checks every volume of this 7z set against every file inside it " +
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
                                is LocalArchiveSourceCleanup.Origin.SevenZip ->
                                    engine()?.checkSevenZipCleanup(app, origin.review, origin.group) { flag.get() || !task.isActive }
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
            if (origin is LocalArchiveSourceCleanup.Origin.Zip && origin.review.full != null) {
                Text("ZIP · ${origin.file.path}\nFolder · ${origin.savePath}")
                origin.review.full.v1?.let { Text("v1 · $it") }
                Text("v2 · ${origin.review.full.v2}")
            }
            val count = found.volumes.size
            val what = if (zip) "this ZIP" else if (count == 1) "this archive" else "these $count volumes"
            Text("${found.outputName} (${Units.bytes(found.outputBytes)}) in Downloads/Chunks Exports: extracted " +
                "from exactly $what and still reads back intact.",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            Text("Deleting ${if (zip) "the ZIP" else if (count == 1) "the archive" else "the $count archive volumes"} frees ${Units.bytes(found.bytes)}. " +
                "This transfer then skips ${if (zip) "it" else "them"} and can no longer seed ${if (zip) "it" else "them"}; pieces shared with its other files may download again. The transfer " +
                "stays stopped and its other files and the extracted output are kept. This cannot be undone.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            if (!confirming) OutlinedButton(
                onClick = { confirming = true },
                enabled = !busy,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(ChunksSemantics.DETAILS_ARCHIVE_CLEANUP_DELETE)
            ) { Text(if (zip) "Delete the ZIP…" else "Delete archive volumes…") }
            else {
                Button(
                    onClick = {
                        busy = true
                        scope.launch {
                            message = try {
                                if (!LocalMutationFence.revision.beginMutation())
                                    "Another change to this device's transfers is in progress. Nothing was deleted."
                                else try {
                                    withContext(Dispatchers.IO) {
                                        val task = currentCoroutineContext()
                                        when (val done = engine()?.removeArchiveVolumes(app, found) { !task.isActive }) {
                                            null -> "This transfer is no longer on this device. Nothing was deleted."
                                            is LocalArchiveSourceCleanup.Removal.Refused -> done.reason + "."
                                            is LocalArchiveSourceCleanup.Removal.Partial -> "${done.removed} of ${done.total} " +
                                                "archive files confirmed deleted. ${done.reason}. Check the skipped files before retrying."
                                            is LocalArchiveSourceCleanup.Removal.Removed ->
                                                (if (zip) "Deleted the ZIP" else "Deleted ${done.files} archive volumes") +
                                                    " (${Units.bytes(done.bytes)}). The transfer skips " +
                                                    (if (zip) "it" else "them") + " and stays stopped; the extracted files are kept."
                                        }
                                    }
                                } finally { LocalMutationFence.revision.settledMutation() }
                            } finally { busy = false; confirming = false; eligible = null }
                        }
                    },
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
