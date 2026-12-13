package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalFileRelink
import io.github.gamesbyian.chunks.engine.LocalFolderOwner
import io.github.gamesbyian.chunks.engine.LocalRenameSource
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.media.PlexNameAnalyzer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * O103: rename one complete file of a STOPPED Local transfer within its own folder, through the
 * engine (LocalTorrentEngine.renameFile). The person picks the file and types the new name; a
 * Plex suggestion is offered only when it changes the file name alone. Nothing is renamed until
 * the confirmation, the rename never replaces an existing file, and the transfer cannot start
 * until a stopped check has verified the renamed file.
 */
internal object LocalFileRenamePlan {
    const val MAX_CHOICES = 50

    class Review(val files: List<LocalTransferFile>, val sources: Map<Int, LocalRenameSource>,
                 val originalNames: Map<Int, String>)

    /** The complete files of a stopped transfer, largest first, or the reason there are none. */
    fun capture(port: LocalDetailsPort?, infoHash: String, owner: LocalFolderOwner? = null): Pair<Review?, String?> {
        val status = port?.status(infoHash) ?: return null to "The transfer is not available."
        if (owner != null && (status.nativeReviewToken != owner.token || status.savePath != owner.place ||
                status.identityUnresolved || !matches(port, infoHash, owner)))
            return null to "The transfer changed since review."
        if (!status.stopped || !status.metadataKnown) return null to "Stop the transfer before renaming a file."
        port.fileRenamePlaceProblem(status.savePath)?.let { return null to it }
        val proof = port.verifiedInfohashes(infoHash)?.takeIf {
            it.nativeRegistration == status.nativeReviewToken && it.identity.legacyLocator() == infoHash
        } ?: return null to "The full transfer identity could not be confirmed."
        val registration = LocalFolderOwner(proof.identity, proof.nativeRegistration, status.savePath)
        if (owner != null && owner != registration) return null to "The transfer changed since review."
        val files = port.files(infoHash)?.filter { it.sizeBytes > 0 && it.doneBytes == it.sizeBytes }
            ?.sortedByDescending { it.sizeBytes }?.take(MAX_CHOICES)
            ?: return null to "The transfer's file list is unavailable."
        if (files.isEmpty()) return null to "Only a complete file can be renamed, and none is complete."
        val sources = files.mapNotNull { file ->
            LocalRenameSource.capture(registration, file)?.let { file.index to it }
        }.toMap()
        if (sources.isEmpty()) return null to "No complete file has an independent backing file that can be confirmed."
        if (port.verifiedInfohashes(infoHash) != proof) return null to "The transfer changed since review."
        return Review(files.filter { it.index in sources }, sources, port.originalNamesForRename(registration)) to null
    }

    fun matches(port: LocalDetailsPort, infoHash: String, owner: LocalFolderOwner): Boolean {
        val proof = port.verifiedInfohashes(infoHash) ?: return false
        return proof.nativeRegistration == owner.token && proof.identity == owner.identity
    }

    fun leaf(path: String) = path.substringAfterLast('/')

    /** A Plex suggestion for the file name alone; null when it would change a folder or nothing. */
    fun plexLeaf(path: String): Pair<String, PlexNameAnalyzer.Bucket>? {
        val finding = PlexNameAnalyzer.analyze(path)
        if (!finding.changed) return null
        val proposed = finding.proposed
        if (proposed.substringBeforeLast('/', "") != path.substringBeforeLast('/', "")) return null
        return leaf(proposed).takeIf { it != leaf(path) }?.let { it to finding.bucket }
    }

    fun nameProblem(name: String, current: String): String? = when {
        name.isBlank() -> "Enter a new file name."
        name.contains('/') || name.contains('\\') -> "Enter a file name without folders."
        name == "." || name == ".." -> "Enter a file name."
        name == current -> "The new name is the current name."
        name.length > 255 || name.toByteArray(Charsets.UTF_8).size > 255 -> "The new name is too long."
        name.any { it.code < 32 || it.code == 127 } -> "The new name contains a control character."
        else -> null
    }

    fun message(result: LocalFileRelink): String = when (result) {
        is LocalFileRelink.Relinked -> when {
            result.verified -> "Renamed. Every piece of the file was checked; the transfer can start again."
            result.check == LocalCommandOutcome.VERIFIED ->
                "Renamed, but the check did not verify the file. The transfer stays stopped; use Recheck files."
            else -> "Renamed. The check is still running; the transfer stays stopped until it verifies the file."
        }
        is LocalFileRelink.Refused -> "Not renamed: ${result.reason.trimEnd('.')}."
        is LocalFileRelink.Uncertain -> "The rename could not be confirmed: ${result.reason.trimEnd('.')}. " +
            "Start stays refused until the file names are reconciled."
    }
}

@Composable
internal fun LocalFileRename(infoHash: String, owner: LocalFolderOwner? = null,
    engine: () -> LocalDetailsPort? = { LocalEngineHolder.current()?.let(::EngineLocalDetailsPort) }
) = key(infoHash, owner) {
    val scope = rememberCoroutineScope()
    val currentEngine by rememberUpdatedState(engine)
    val fence = LocalMutationFence.revision
    var review by remember { mutableStateOf<LocalFileRenamePlan.Review?>(null) }
    var chosen by remember { mutableStateOf<LocalTransferFile?>(null) }
    var name by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var sampledAt by remember { mutableStateOf(0L) }

    fun begin() {
        busy = true
        message = null
        chosen = null
        scope.launch {
            try {
                sampledAt = fence.snapshot()
                val (captured, problem) = withContext(Dispatchers.IO) { LocalFileRenamePlan.capture(currentEngine(), infoHash, owner) }
                review = captured
                message = problem
                captured?.files?.singleOrNull()?.let { chosen = it; name = LocalFileRenamePlan.leaf(it.path) }
            } finally { busy = false }
        }
    }
    fun rename() {
        val reviewed = review ?: return
        val file = chosen ?: return
        val requested = name
        confirm = false
        busy = true
        message = "Renaming and checking the file…"
        scope.launch {
            try {
                message = if (!fence.isCurrent(sampledAt) || !fence.beginMutation())
                    "Another change to this device's transfers is in progress. Nothing was renamed."
                else try {
                    LocalFileRenamePlan.message(withContext(Dispatchers.IO) {
                        val port = currentEngine()
                        if (port == null) LocalFileRelink.Refused("The engine is not available")
                        else if (owner != null && !LocalFileRenamePlan.matches(port, infoHash, owner))
                            LocalFileRelink.Refused("The transfer changed since review")
                        else port.renameFile(reviewed.sources.getValue(file.index), requested)
                    })
                } finally { fence.settledMutation() }
                review = null
                chosen = null
            } finally { busy = false }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.testTag(TAG)) {
        OutlinedButton(onClick = ::begin, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp).testTag("$TAG.begin")) {
            Text("Rename a file on this device…")
        }
        review?.let { reviewed ->
            Text("Choose a complete file. Only its name changes; it stays in the same folder.",
                style = MaterialTheme.typography.bodySmall)
            if (reviewed.files.size == LocalFileRenamePlan.MAX_CHOICES)
                Text("Showing the ${LocalFileRenamePlan.MAX_CHOICES} largest complete files.", style = MaterialTheme.typography.bodySmall)
            reviewed.files.forEach { file ->
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .selectable(selected = chosen == file, enabled = !busy, role = Role.RadioButton) {
                        chosen = file
                        name = LocalFileRenamePlan.leaf(file.path)
                    }.testTag("$TAG.file.${file.index}")) {
                    RadioButton(selected = chosen == file, onClick = null)
                    Text(file.path, style = MaterialTheme.typography.bodySmall)
                }
            }
            chosen?.let { file ->
                val current = LocalFileRenamePlan.leaf(file.path)
                OutlinedTextField(value = name, onValueChange = { name = it }, enabled = !busy, singleLine = true,
                    label = { Text("New file name") }, modifier = Modifier.fillMaxWidth().testTag("$TAG.name"))
                reviewed.originalNames[file.index]?.let { original ->
                    TextButton(onClick = { name = original }, enabled = !busy && name != original,
                        modifier = Modifier.heightIn(min = 48.dp)) { Text("Use original name · $original") }
                }
                LocalFileRenamePlan.plexLeaf(file.path)?.let { (suggested, bucket) ->
                    TextButton(onClick = { name = suggested }, enabled = !busy && name != suggested,
                        modifier = Modifier.heightIn(min = 48.dp)) {
                        Text("Use Plex suggestion (${bucket.label}): $suggested")
                    }
                }
                val problem = LocalFileRenamePlan.nameProblem(name, current)
                problem?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { confirm = true }, enabled = !busy && problem == null,
                        modifier = Modifier.heightIn(min = 48.dp).testTag("$TAG.review")) { Text("Rename…") }
                    TextButton(onClick = { review = null; chosen = null }, enabled = !busy,
                        modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") }
                }
                if (confirm) AlertDialog(
                    onDismissRequest = { confirm = false },
                    title = { Text("Rename this file?") },
                    text = {
                        Text("“$current” becomes “$name” in the same folder. A file that already has that name is " +
                            "never replaced; nothing changes instead. Afterwards Chunks checks every piece of the " +
                            "file, and the transfer stays stopped until the check verifies it. Apps that remember " +
                            "the old name, such as a media library, will see a new file.")
                    },
                    confirmButton = {
                        TextButton(onClick = ::rename, modifier = Modifier.testTag("$TAG.confirm")) { Text("Rename file") }
                    },
                    dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } }
                )
            }
        }
        message?.let {
            Text(it, style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("$TAG.message"))
        }
    }
}

private const val TAG = "local.fileRename"
