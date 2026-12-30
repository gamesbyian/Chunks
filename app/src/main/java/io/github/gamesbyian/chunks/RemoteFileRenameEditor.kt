package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.media.PlexNameAnalyzer
import io.github.gamesbyian.chunks.media.SubtitlePairing
import io.github.gamesbyian.chunks.rpc.ClientFile
import io.github.gamesbyian.chunks.rpc.ClientFilePriority
import io.github.gamesbyian.chunks.rpc.ClientRename
import io.github.gamesbyian.chunks.rpc.TorrentClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** What can be renamed in one remote transfer, and which subtitles go along with a video. */
internal object RemoteFileRename {
    const val SHOWN = 12

    /** [index] is null for a folder. */
    data class Choice(val index: Int?, val path: String)

    fun choices(files: List<ClientFile>, query: String, innerFolders: Boolean = true): List<Choice> {
        val (complete, unfinished) = files.partition { it.completedBytes == it.sizeBytes }
        if (unfinished.any { it.priority != ClientFilePriority.SKIP }) return emptyList()
        val present = complete.filter { it.sizeBytes > 0 }
        val folders = ClientRename.folders(present).filter { folder ->
            (innerFolders || '/' !in folder) && unfinished.none { it.path.startsWith("$folder/") }
        }
        return (folders.map { Choice(null, it) } + present.sortedByDescending { it.sizeBytes }.map { Choice(it.index, it.path) })
            .filter { it.path.contains(query.trim(), ignoreCase = true) }
    }

    /** One video whose name Plex reads better with a small change. [certain] is false when the change needs a look. */
    data class PlexName(val choice: Choice, val changes: List<ClientRename>, val certain: Boolean)

    /** Suggested names that this transfer can take. Two suggestions for one name leave the later file out. */
    fun plexNames(files: List<ClientFile>): List<PlexName> {
        val found = mutableListOf<PlexName>()
        val subtitles = SubtitlePairing(files, ClientFile::path)
        for (choice in choices(files, "")) {
            if (choice.index == null || LocalFileRenamePlan.folderDisagrees(choice.path)) continue
            val (name, bucket) = LocalFileRenamePlan.plexLeaf(choice.path) ?: continue
            val changes = changes(subtitles, choice, name)
            val all = found.flatMap { it.changes }
            if (all.size + changes.size > ClientRename.MAX_CHANGES) break
            if (changes.any { change -> all.any { it.index == change.index } } ||
                ClientRename.problem(files, all + changes) != null) continue
            found += PlexName(choice, changes, bucket == PlexNameAnalyzer.Bucket.SAFE)
        }
        return found
    }

    /** The chosen new name first, then each subtitle of that video under the matching name. */
    fun changes(files: List<ClientFile>, choice: Choice, name: String): List<ClientRename> =
        changes(SubtitlePairing(files, ClientFile::path), choice, name)

    private fun changes(subtitles: SubtitlePairing<ClientFile>, choice: Choice, name: String): List<ClientRename> {
        val main = ClientRename.named(choice.index, choice.path, name)
        val extension = choice.path.substringAfterLast('.', "")
        if (choice.index == null || extension.isEmpty() || !name.endsWith(".$extension")) return listOf(main)
        val stem = name.removeSuffix(".$extension")
        return listOf(main) + subtitles.forVideo(choice.path).map { (file, tag) ->
            ClientRename.named(file.index, file.path, stem + tag + "." + file.path.substringAfterLast('.'))
        }.filter { it.from != it.to }
    }
}

/**
 * The way back from each transfer's last confirmed rename. Kept only while Chunks runs, so no file names are stored.
 * It grants nothing: going back is an ordinary rename, with every check made again.
 */
internal object RemoteRenameUndo {
    private const val MAX = 64
    private val last = object : LinkedHashMap<Pair<String, String>, List<ClientRename>>() {
        override fun removeEldestEntry(eldest: Map.Entry<Pair<String, String>, List<ClientRename>>) = size > MAX
    }

    @Synchronized fun confirmed(clientId: String, hash: String, changes: List<ClientRename>) {
        last.remove(clientId to hash)
        last[clientId to hash] = changes.asReversed().map { ClientRename(it.index, from = it.to, to = it.from) }
    }

    /** Empty unless [files] still has exactly the names that rename gave. */
    @Synchronized fun offer(clientId: String, hash: String, files: List<ClientFile>): List<ClientRename> =
        last[clientId to hash].orEmpty().takeIf { ClientRename.problem(files, it) == null }.orEmpty()
}

/** Choose one file or folder, review its new name, and hand the exact changes to [onRename]. Sends nothing itself. */
@Composable
internal fun RemoteFileRenameEditor(client: TorrentClient, files: List<ClientFile>, clientLabel: String,
                                    enabled: Boolean, undo: List<ClientRename> = emptyList(),
                                    onRename: (List<ClientRename>) -> Unit) {
    if (!client.renamesFiles || files.isEmpty()) return
    var open by remember(client, files) { mutableStateOf(false) }
    // Null until the client answered; empty when it can rename.
    var problem by remember(client, files) { mutableStateOf<String?>(null) }
    var chosen by remember(client, files) { mutableStateOf<RemoteFileRename.Choice?>(null) }
    var plex by remember(client, files) { mutableStateOf(false) }
    LaunchedEffect(client, files, open) {
        if (!open || problem != null) return@LaunchedEffect
        problem = try { withContext(Dispatchers.IO) { client.renameProblem() }.orEmpty() }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { "$clientLabel could not be asked whether it can rename files" }
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = { open = !open; chosen = null; plex = false }, enabled = enabled || open,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(ChunksSemantics.PROTOCOL_RENAME)) {
            Text(if (open) "Close renaming" else "Rename a file or folder")
        }
        if (open) {
            val target = chosen
            when {
                problem == null -> Text("Checking $clientLabel…")
                !problem.isNullOrEmpty() -> Text("$problem.")
                plex -> RemotePlexNames(files, clientLabel, enabled, onBack = { plex = false }, onRename = onRename)
                target == null -> {
                    if (undo.isNotEmpty()) RemoteRenameBack(undo, clientLabel, enabled) { onRename(undo) }
                    RemoteRenameChoices(files, client.renamesInnerFolders, onPlex = { plex = true }) { chosen = it }
                }
                else -> RemoteRenameReview(files, target, clientLabel, enabled, onBack = { chosen = null }, onRename = onRename)
            }
        }
    }
}

@Composable
private fun RemoteRenameBack(undo: List<ClientRename>, clientLabel: String, enabled: Boolean, onUndo: () -> Unit) {
    var review by remember(undo) { mutableStateOf(false) }
    if (!review) {
        OutlinedButton(onClick = { review = true }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            Text("Undo last rename (${undo.size})…")
        }
        return
    }
    undo.forEach { Text("${LocalFileRenamePlan.leaf(it.from)} → ${it.name}", style = MaterialTheme.typography.bodySmall) }
    Text("$clientLabel gives these names back on its own disk, after the same checks.", style = MaterialTheme.typography.bodySmall)
    ResponsiveActionGroup(maxColumns = 2) { place ->
        Button(onClick = onUndo, enabled = enabled, modifier = place
            .testTag(ChunksSemantics.PROTOCOL_RENAME_CONFIRM)) { Text("Use the earlier names") }
        TextButton(onClick = { review = false }, modifier = place) { Text("Cancel") }
    }
}

@Composable
private fun RemoteRenameChoices(files: List<ClientFile>, innerFolders: Boolean, onPlex: () -> Unit, onChoose: (RemoteFileRename.Choice) -> Unit) {
    var query by remember(files) { mutableStateOf("") }
    val found = remember(files, query) { RemoteFileRename.choices(files, query, innerFolders) }
    if (found.isEmpty() && query.isEmpty()) {
        Text("Files can be renamed when the transfer is complete.")
    } else {
        val suggested by produceState(0, files) {
            value = withContext(Dispatchers.Default) { RemoteFileRename.plexNames(files).size }
        }
        if (suggested > 0) OutlinedButton(onClick = onPlex, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            Text("Review names for Plex ($suggested)")
        }
        OutlinedTextField(value = query, onValueChange = { query = it }, singleLine = true,
            label = { Text("Find a file or folder") }, modifier = Modifier.fillMaxWidth())
        found.take(RemoteFileRename.SHOWN).forEach { choice ->
            TextButton(onClick = { onChoose(choice) }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text(if (choice.index == null) "Folder: ${choice.path}" else choice.path, modifier = Modifier.fillMaxWidth())
            }
        }
        if (found.isEmpty()) Text("No complete file or folder matches.")
        else if (found.size > RemoteFileRename.SHOWN)
            Text("${found.size - RemoteFileRename.SHOWN} more. Type part of a name to find them.",
                style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun RemotePlexNames(files: List<ClientFile>, clientLabel: String, enabled: Boolean, onBack: () -> Unit,
                            onRename: (List<ClientRename>) -> Unit) {
    val names by produceState(emptyList<RemoteFileRename.PlexName>(), files) {
        value = withContext(Dispatchers.Default) { RemoteFileRename.plexNames(files) }
    }
    var left by remember(files, names) { mutableStateOf(names.filterNot { it.certain }.toSet()) }
    val changes = names.filter { it !in left }.flatMap { it.changes }
    names.forEach { name ->
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(value = name !in left, role = Role.Checkbox,
            onValueChange = { left = if (it) left - name else left + name }), verticalAlignment = Alignment.CenterVertically) {
            Checkbox("RemoteFileRenameEditor.1", checked = name !in left, onCheckedChange = null)
            Column(Modifier.padding(start = 8.dp)) {
                name.changes.forEach { Text("${LocalFileRenamePlan.leaf(it.from)} → ${it.name}", style = MaterialTheme.typography.bodySmall) }
                if (!name.certain) Text("Check this one first.", style = MaterialTheme.typography.bodySmall)
            }
        }
    }
    Text("$clientLabel renames these files one after another on its own disk and stops at the first one that is not confirmed.",
        style = MaterialTheme.typography.bodySmall)
    ResponsiveActionGroup(maxColumns = 2) { place ->
        Button(onClick = { onRename(changes) }, enabled = enabled && changes.isNotEmpty(),
            modifier = place) { Text(renameLabel(changes.size, clientLabel)) }
        TextButton(onClick = onBack, modifier = place) { Text("Choose one file instead") }
    }
}

private fun renameLabel(count: Int, clientLabel: String) =
    if (count == 1) "Rename on $clientLabel" else "Rename $count files on $clientLabel"

@Composable
private fun RemoteRenameReview(files: List<ClientFile>, choice: RemoteFileRename.Choice, clientLabel: String,
                               enabled: Boolean, onBack: () -> Unit, onRename: (List<ClientRename>) -> Unit) {
    val current = LocalFileRenamePlan.leaf(choice.path)
    var name by remember(files, choice) { mutableStateOf(current) }
    val suggestion = remember(choice) { if (choice.index == null) null else LocalFileRenamePlan.plexLeaf(choice.path)?.first }
    val changes = remember(files, choice, name) { RemoteFileRename.changes(files, choice, name) }
    val problem = remember(files, changes) { ClientRename.problem(files, changes) }
    Text(if (choice.index == null) "Folder: ${choice.path}" else choice.path, style = MaterialTheme.typography.bodyMedium)
    OutlinedTextField(value = name, onValueChange = { name = it }, singleLine = true, label = { Text("New name") },
        isError = name != current && problem != null,
        modifier = Modifier.fillMaxWidth().testTag(ChunksSemantics.PROTOCOL_RENAME_NAME))
    if (suggestion != null && suggestion != name)
        OutlinedButton(onClick = { name = suggestion }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            Text("Use Plex name: $suggestion")
        }
    if (name != current && problem != null) Text("$problem.", color = MaterialTheme.colorScheme.error)
    if (problem == null) changes.drop(1).forEach { Text("Also: ${LocalFileRenamePlan.leaf(it.from)} → ${it.name}") }
    Text("$clientLabel renames ${if (choice.index == null) "this folder" else "the file"} on its own disk and keeps " +
        "seeding. Chunks first checks that nothing there has the new name and that no other transfer uses it. " +
        (if (choice.index == null) "Other files in this folder may move with it or stay behind. " else "") +
        "Links and libraries that use the old name stop finding it.", style = MaterialTheme.typography.bodySmall)
    ResponsiveActionGroup(maxColumns = 2) { place ->
        Button(onClick = { onRename(changes) }, enabled = enabled && problem == null,
            modifier = place.testTag(ChunksSemantics.PROTOCOL_RENAME_CONFIRM)) {
            Text(renameLabel(changes.size, clientLabel))
        }
        TextButton(onClick = onBack, modifier = place) { Text("Choose another") }
    }
}
