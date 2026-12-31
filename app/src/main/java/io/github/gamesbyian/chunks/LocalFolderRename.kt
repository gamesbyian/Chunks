package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.selectable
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalFileRelink
import io.github.gamesbyian.chunks.engine.LocalFolderOwner
import io.github.gamesbyian.chunks.engine.LocalRenameFolderSource
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.media.PlexNameAnalyzer
import io.github.gamesbyian.chunks.model.TorrentIdentity
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/** O103: the folders of a stopped Local transfer that can be renamed in place, and suggested names for them. */
internal object LocalFolderRenamePlan {
    const val MAX_LISTED = 100

    /** [suggestions] are labels and names: the previous name, the torrent's own name, or Plex's season folder. */
    class Choice(val path: String, val files: List<LocalTransferFile>, val suggestions: List<Pair<String, String>>)
    class Review(val folders: List<Choice>, val total: Int, val registration: LocalFolderOwner)

    /** The last folder rename of each transfer while the app runs: its current path and previous name. */
    private val last = ConcurrentHashMap<Pair<TorrentIdentity, String>, Pair<String, String>>()

    fun remember(source: LocalRenameFolderSource, name: String) {
        val leaf = LocalFileRenamePlan.leaf(source.path)
        last[source.owner.identity to source.owner.place] = source.path.dropLast(leaf.length) + name to leaf
    }

    fun capture(port: LocalDetailsPort?, infoHash: String, owner: LocalFolderOwner? = null): Pair<Review?, String?> {
        val (registration, refusal) = LocalFileRenamePlan.registration(port, infoHash, owner)
        if (port == null || registration == null) return null to refusal
        val roster = port.files(infoHash) ?: return null to tr("common.the_transfers_file_list_is_unavailable",
            "The transfer's file list is unavailable.")
        if (roster.any { it.registration != registration }) return null to tr("common.the_file_list_changed_review_it_again",
            "The file list changed. Review it again.")
        val ready = folders(roster)
        if (ready.isEmpty()) return null to tr("local_folder_rename.only_a_folder_whose_files_are_all",
            "Only a folder whose files are all complete can be renamed, and there is none.")
        val declared = port.declaredRelinkRoster(registration, roster)?.associate { it.index to it.path }.orEmpty()
        val previous = last[registration.identity to registration.place]
        val choices = ready.entries.take(MAX_LISTED).map { (path, files) ->
            Choice(path, files, listOfNotNull(
                previous?.takeIf { it.first == path }?.let { tr("local_folder_rename.undo_last_rename", "Undo last rename") to it.second },
                originalName(path, files, declared)?.let { tr("common.use_original_name", "Use original name") to it },
                plexName(files)?.let { tr("local_folder_rename.use_plex_suggestion",
                    "Use Plex suggestion ({safeLabel})",
                    PlexNameAnalyzer.Bucket.SAFE.label) to it }
            ).distinctBy { it.second })
        }
        return Review(choices, ready.size, registration) to null
    }

    /** Every folder, at any depth, whose files are all complete, in path order. */
    fun folders(roster: List<LocalTransferFile>): Map<String, List<LocalTransferFile>> {
        // A null value is a review refusal. An incomplete or oversized folder cannot become eligible
        // later in this roster, so keep only its path and release any accumulated members.
        val under = mutableMapOf<String, MutableList<LocalTransferFile>?>()
        for (file in roster) {
            val complete = file.sizeBytes > 0 && file.doneBytes == file.sizeBytes
            var folder = file.path.substringBeforeLast('/', "")
            while (folder.isNotEmpty()) {
                val members = under[folder]
                if (!complete || members?.size == LocalRenameFolderSource.MAX_FILES) under[folder] = null
                else if (members != null) members.add(file)
                else if (folder !in under) under[folder] = mutableListOf(file)
                folder = folder.substringBeforeLast('/', "")
            }
        }
        return under.entries.asSequence()
            .filter { it.value != null }
            .sortedBy { it.key }
            .associate { (path, members) -> path to requireNotNull(members) }
    }

    /** The torrent's own name for this folder, only when that alone would put every file back where it was. */
    fun originalName(path: String, files: List<LocalTransferFile>, declared: Map<Int, String>): String? {
        val above = path.dropLast(LocalFileRenamePlan.leaf(path).length)
        val name = files.map { file ->
            val rest = file.path.removePrefix(path)
            declared[file.index]?.takeIf { it.startsWith(above) && it.endsWith(rest) && it.length > above.length + rest.length }
                ?.let { it.substring(above.length, it.length - rest.length) }
        }.distinct().singleOrNull()
        return name?.takeUnless { '/' in it || it == LocalFileRenamePlan.leaf(path) }
    }

    /** "Season" for a season-folder word Plex does not document, only when every episode agrees with the folder. */
    fun plexName(files: List<LocalTransferFile>): String? = plexName(files) { it.path }

    fun <T> plexName(files: List<T>, path: (T) -> String): String? = files.mapNotNull { file ->
        val finding = PlexNameAnalyzer.analyze(path(file))
        if (finding.kind != PlexNameAnalyzer.Kind.TV_EPISODE) null
        else if (finding.reasons.any { it.code == "season-folder-mismatch" }) ""
        else if (finding.reasons.none { it.code == "season-folder-word" }) ""
        else LocalFileRenamePlan.leaf(finding.proposed.substringBeforeLast('/'))
    }.distinct().singleOrNull()?.takeIf { it.isNotEmpty() }

    fun message(result: LocalFileRelink): String = when (result) {
        is LocalFileRelink.Relinked -> when {
            result.verified -> tr("local_folder_rename.folder_renamed_every_piece_of_its_files",
                "Folder renamed. Every piece of its files was checked; the transfer can start again.")
            result.check == LocalCommandOutcome.VERIFIED ->
                tr("local_folder_rename.folder_renamed_but_the_check_did_not",
                    "Folder renamed, but the check did not verify its files. The transfer stays stopped; use Recheck files.")
            else -> tr("local_folder_rename.folder_renamed_the_check_is_still_running",
                "Folder renamed. The check is still running; the transfer stays stopped until it verifies the files.")
        }
        is LocalFileRelink.Refused -> tr("local_folder_rename.folder_not_renamed",
            "Folder not renamed: {trimEnd}.",
            result.reason.trimEnd('.'))
        is LocalFileRelink.Uncertain -> LocalFileRenamePlan.message(result)
    }
}

@Composable
internal fun LocalFolderRename(infoHash: String, owner: LocalFolderOwner?, engine: () -> LocalDetailsPort?) {
    val scope = rememberCoroutineScope()
    val currentEngine by rememberUpdatedState(engine)
    val fence = LocalMutationFence.revision
    var review by remember { mutableStateOf<LocalFolderRenamePlan.Review?>(null) }
    var chosen by remember { mutableStateOf<Pair<LocalFolderRenamePlan.Choice, LocalRenameFolderSource>?>(null) }
    var name by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var sampledAt by remember { mutableStateOf(0L) }

    fun work(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch { try { action() } finally { busy = false } }
    }
    fun begin() = work {
        message = null
        chosen = null
        sampledAt = fence.snapshot()
        val (captured, problem) = withContext(Dispatchers.IO) { LocalFolderRenamePlan.capture(currentEngine(), infoHash, owner) }
        review = captured
        message = problem
    }
    fun choose(reviewed: LocalFolderRenamePlan.Review, choice: LocalFolderRenamePlan.Choice) = work {
        val (source, problem) = withContext(Dispatchers.IO) {
            LocalRenameFolderSource.capture(reviewed.registration, choice.path, choice.files)
        }
        chosen = source?.let { choice to it }
        name = LocalFileRenamePlan.leaf(choice.path)
        message = problem?.let { tr("local_folder_rename.this_folder_cannot_be_renamed", "This folder cannot be renamed: {value}.", it) }
    }
    fun rename(source: LocalRenameFolderSource, requested: String) = work {
        message = tr("local_folder_rename.renaming_the_folder_and_checking_its_files", "Renaming the folder and checking its files…")
        message = if (!fence.isCurrent(sampledAt) || !fence.beginMutation())
            tr("common.another_change_to_this_devices_transfers_is",
                "Another change to this device's transfers is in progress. Nothing was renamed.")
        else try {
            LocalFolderRenamePlan.message(withContext(Dispatchers.IO) {
                val port = currentEngine()
                if (port == null) LocalFileRelink.Refused(tr("common.the_engine_is_not_available", "The engine is not available"))
                else port.renameFolder(source, requested).also {
                    if (it is LocalFileRelink.Relinked) LocalFolderRenamePlan.remember(source, requested)
                }
            })
        } finally { fence.settledMutation() }
        review = null
        chosen = null
    }

    Column(verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.testTag(TAG)) {
        OutlinedButton(onClick = ::begin, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp).testTag("$TAG.begin")) {
            GlyphLabel(R.drawable.chunks_glyph_rename, tr("local_folder_rename.rename_a_folder_on_this_device",
                "Rename a folder on this device…"))
        }
        review?.let { reviewed -> FolderChoices(reviewed, chosen?.first, !busy) { choose(reviewed, it) } }
        chosen?.let { (choice, source) ->
            FolderName(choice, name, !busy, { name = it }, { chosen = null }) { rename(source, name) }
        }
        message?.let {
            Text(it, style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("$TAG.message"))
        }
    }
}

@Composable
internal fun FolderChoices(review: LocalFolderRenamePlan.Review, chosen: LocalFolderRenamePlan.Choice?, enabled: Boolean,
                          choose: (LocalFolderRenamePlan.Choice) -> Unit) {
    Text(tr("local_folder_rename.choose_a_folder_whose_files_are_all",
        "Choose a folder whose files are all complete. It must hold only this transfer's files."),
        style = MaterialTheme.typography.bodySmall)
    review.folders.forEachIndexed { index, folder ->
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .selectable(selected = chosen == folder, enabled = enabled, role = Role.RadioButton) { choose(folder) }
            .testTag("$TAG.folder.$index"), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            RadioButton("LocalFolderRename.1", selected = chosen == folder, onClick = null, modifier = Modifier.padding(end = 10.dp))
            androidx.compose.foundation.Image(androidx.compose.ui.res.painterResource(R.drawable.chunks_ic_folder_yellow), null,
                Modifier.padding(end = 10.dp).size(28.dp))
            Text(boldLeaf(folder.path, if (folder.files.size == 1) " · 1 file" else tr("local_folder_rename.files",
                " · {filesCount} files",
                folder.files.size)),
                style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        }
    }
    if (review.total > review.folders.size) Text(tr("local_folder_rename.showing_of_folders",
        "Showing {foldersCount} of {total} folders.",
        review.folders.size, review.total),
        style = MaterialTheme.typography.bodySmall)
}

@Composable
internal fun FolderName(choice: LocalFolderRenamePlan.Choice, name: String, enabled: Boolean, edit: (String) -> Unit,
                       cancel: () -> Unit, rename: () -> Unit) {
    var confirm by remember(choice) { mutableStateOf(false) }
    val problem = LocalFileRenamePlan.nameProblem(name, LocalFileRenamePlan.leaf(choice.path), folder = true)
    OutlinedTextField(value = name, onValueChange = edit, enabled = enabled, singleLine = true,
        label = { Text(tr("common.new_folder_name", "New folder name")) }, modifier = Modifier.fillMaxWidth().testTag("$TAG.name"))
    choice.suggestions.forEach { (label, suggested) ->
        TextButton(onClick = { edit(suggested) }, enabled = enabled && name != suggested,
            modifier = Modifier.heightIn(min = 48.dp)) { Text("$label · $suggested") }
    }
    problem?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    RenameActions(enabled, problem == null, "$TAG.review", { confirm = true }, cancel)
    if (confirm) ReviewableAlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text(tr("local_folder_rename.rename_this_folder", "Rename this folder?")) },
        text = {
            Text(tr("local_folder_rename.becomes_in_the_same_place_with_the",
                "“{path}” becomes “{name}” in the same place, with the files inside it unchanged. An existing file or folder with " +
                "that name is never replaced; nothing changes instead. Afterwards Chunks checks every piece, and the transfer stays " +
                "stopped until the check passes. Apps that remember the old folder, such as a media library, will see new files.",
                choice.path, name))
        },
        confirmButton = {
            TextButton(onClick = { confirm = false; rename() }, modifier = Modifier.testTag("$TAG.confirm")) { Text(tr("local_folder_rename.rename_folder",
                "Rename folder")) }
        },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text(tr("common.cancel", "Cancel")) } }
    )
}

private const val TAG = "local.folderRename"
