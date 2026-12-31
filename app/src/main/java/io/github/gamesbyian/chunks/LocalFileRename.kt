package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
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
import io.github.gamesbyian.chunks.engine.LocalRenameJournal
import io.github.gamesbyian.chunks.engine.LocalRenameSource
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.media.PlexNameAnalyzer
import io.github.gamesbyian.chunks.media.SubtitlePairing
import io.github.gamesbyian.chunks.model.TorrentIdentity
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/**
 * O103/O140: rename complete files of a STOPPED Local transfer within their own folders, through
 * the engine (LocalTorrentEngine.renameFiles). The person picks one file and types its new name,
 * with its matching subtitles, or reviews a list of Plex suggestions, original names or the last
 * rename's previous names. A Plex suggestion is offered only when it changes the file name alone. Nothing is renamed until
 * the confirmation, the rename never replaces an existing file, and the transfer cannot start
 * until a stopped check has verified the renamed file.
 */
internal object LocalFileRenamePlan {
    const val MAX_CHOICES = 50

    class Review(val files: List<LocalTransferFile>, val sources: Map<Int, LocalRenameSource>,
                 val originalNames: Map<Int, String>, val query: String, val start: Int, val matches: Int,
                 val total: Int, val registration: LocalFolderOwner,
                 val companions: Map<Int, List<Companion>> = emptyMap(), val undo: List<Change> = emptyList()) {
        /** The reviewed files a list of Plex suggestions would change, each video with its subtitles. */
        val plex: List<Change> = files.mapNotNull { file ->
            val leaf = plexLeaf(file.path)?.first?.takeUnless { folderDisagrees(file.path) } ?: return@mapNotNull null
            listOf(Change(sources.getValue(file.index), leaf)) + withCompanions(this, file, leaf)
        }.flatten().distinctBy { it.source.index }.take(LocalRenameJournal.MAX_FILES)
        val originals: List<Change> = originalNames.mapNotNull { (index, name) -> sources[index]?.let { Change(it, name) } }
    }

    /** One reviewed file and the name it would get. */
    class Change(val source: LocalRenameSource, val name: String)

    /** A complete subtitle that carries exactly one video's name, and the language tag after it. */
    class Companion(val source: LocalRenameSource, val tag: String)

    /** The names the last rename replaced, kept while the app runs; used only while each file still has its new one. */
    private val last = ConcurrentHashMap<Pair<TorrentIdentity, String>, Map<Int, Pair<String, String>>>()

    fun remember(changes: List<Change>) {
        val owner = changes.firstOrNull()?.source?.owner ?: return
        last[owner.identity to owner.place] = changes.associate { change ->
            val from = change.source.path
            change.source.index to (from.dropLast(leaf(from).length) + change.name to leaf(from))
        }
    }

    fun folderDisagrees(path: String) =
        PlexNameAnalyzer.analyze(path).reasons.any { it.code.startsWith("season-folder-") }

    /** The subtitles of [review]'s [video], renamed to follow [name]; any other files are left alone. */
    fun withCompanions(review: Review, video: LocalTransferFile, name: String): List<Change> {
        val stem = name.removeSuffix("." + video.path.substringAfterLast('.'))
        return review.companions[video.index].orEmpty().map {
            Change(it.source, stem + it.tag + "." + it.source.path.substringAfterLast('.'))
        }.filter { it.name != leaf(it.source.path) }
    }

    /** The exact stopped registration whose files or folders can be renamed, or why there is none. */
    fun registration(port: LocalDetailsPort?, infoHash: String, owner: LocalFolderOwner? = null): Pair<LocalFolderOwner?, String?> {
        val status = port?.status(infoHash) ?: return null to tr("local_file_rename.the_transfer_is_not_available",
            "The transfer is not available.")
        if (owner != null && (status.nativeReviewToken != owner.token || status.savePath != owner.place ||
                status.identityUnresolved || !matches(port, infoHash, owner)))
            return null to tr("local_file_rename.the_transfer_changed_since_review", "The transfer changed since review.")
        if (!status.stopped || !status.metadataKnown) return null to tr("local_file_rename.stop_the_transfer_before_renaming_its_files",
            "Stop the transfer before renaming its files.")
        port.fileRenamePlaceProblem(status.savePath)?.let { return null to it }
        val proof = port.verifiedInfohashes(infoHash)?.takeIf {
            it.nativeRegistration == status.nativeReviewToken && it.identity.legacyLocator() == infoHash
        } ?: return null to tr("local_file_rename.the_full_transfer_identity_could_not_be",
            "The full transfer identity could not be confirmed.")
        val registration = LocalFolderOwner(proof.identity, proof.nativeRegistration, status.savePath)
        if (owner != null && owner != registration) return null to tr("local_file_rename.the_transfer_changed_since_review",
            "The transfer changed since review.")
        return registration to null
    }

    /** The complete files of a stopped transfer, largest first, or the reason there are none. */
    fun capture(port: LocalDetailsPort?, infoHash: String, owner: LocalFolderOwner? = null,
                query: String = "", offset: Int = 0): Pair<Review?, String?> {
        val (confirmed, refusal) = registration(port, infoHash, owner)
        if (port == null || confirmed == null) return null to refusal
        val registration: LocalFolderOwner = confirmed
        val roster = port.files(infoHash) ?: return null to tr("common.the_transfers_file_list_is_unavailable",
            "The transfer's file list is unavailable.")
        val files = roster.filter { it.sizeBytes > 0 && it.doneBytes == it.sizeBytes }
            .sortedWith(compareByDescending<LocalTransferFile> { it.sizeBytes }.thenBy { it.index })
        if (files.isEmpty()) return null to tr("local_file_rename.only_a_complete_file_can_be_renamed",
            "Only a complete file can be renamed, and none is complete.")
        if (files.any { it.registration != registration } || files.distinctBy { it.index }.size != files.size)
            return null to tr("common.the_file_list_changed_review_it_again", "The file list changed. Review it again.")
        val matching = files.filter { it.path.contains(query, ignoreCase = true) }
        val start = offset.takeIf { it in matching.indices && it % MAX_CHOICES == 0 } ?: 0
        val page = matching.drop(start).take(MAX_CHOICES)
        val complete = files.associateBy { it.index }
        val subtitles = SubtitlePairing(roster, LocalTransferFile::path)
        val paired = page.associate { video ->
            video.index to subtitles.forVideo(video.path).filter { (file, _) -> file.index in complete }
        }
        val originals = port.originalNamesForRename(registration)
        val previous = last[registration.identity to registration.place].orEmpty()
            .takeIf { it.isNotEmpty() && it.all { (index, names) -> complete[index]?.path == names.first } }.orEmpty()
        val wanted = page + (paired.values.flatten().map { it.first.index } +
            originals.keys.take(LocalRenameJournal.MAX_FILES) + previous.keys).mapNotNull { complete[it] }
        val sources = wanted.distinctBy { it.index }.mapNotNull { file ->
            LocalRenameSource.capture(registration, file)?.let { file.index to it }
        }.toMap()
        val undo = previous.mapNotNull { (index, names) -> sources[index]?.let { Change(it, names.second) } }
        if (sources.isEmpty() && query.isEmpty() && files.size <= MAX_CHOICES) return null to tr("local_file_rename.no_complete_file_has_an_independent_backing",
            "No complete file has an independent backing file that can be confirmed.")
        if (!matches(port, infoHash, registration)) return null to tr("local_file_rename.the_transfer_changed_since_review",
            "The transfer changed since review.")
        return Review(page.filter { it.index in sources }, sources, originals,
            query, start, matching.size, files.size, registration, paired.mapValues { (_, found) ->
                found.mapNotNull { (file, tag) -> sources[file.index]?.let { Companion(it, tag) } }
            }, undo.takeIf { it.size == previous.size }.orEmpty()) to null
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

    fun nameProblem(name: String, current: String, folder: Boolean = false): String? = when {
        name.isBlank() -> if (folder) tr("local_file_rename.enter_a_new_folder_name", "Enter a new folder name.") else tr("local_file_rename.enter_a_new_file_name",
            "Enter a new file name.")
        name.contains('/') || name.contains('\\') -> if (folder) tr("local_file_rename.enter_a_folder_name_without_folders",
            "Enter a folder name without folders.") else tr("local_file_rename.enter_a_file_name_without_folders",
            "Enter a file name without folders.")
        name == "." || name == ".." -> if (folder) tr("local_file_rename.enter_a_folder_name", "Enter a folder name.") else tr("local_file_rename.enter_a_file_name",
            "Enter a file name.")
        name == current -> tr("local_file_rename.the_new_name_is_the_current_name", "The new name is the current name.")
        name.length > 255 || name.toByteArray(Charsets.UTF_8).size > 255 -> tr("local_file_rename.the_new_name_is_too_long",
            "The new name is too long.")
        name.any { it.code < 32 || it.code == 127 } -> tr("local_file_rename.the_new_name_contains_a_control_character",
            "The new name contains a control character.")
        else -> null
    }

    fun message(result: LocalFileRelink, count: Int): String = if (count == 1) message(result) else when (result) {
        is LocalFileRelink.Relinked -> when {
            result.verified -> tr("local_file_rename.renamed_files_every_piece_of_them_was",
                "Renamed {count} files. Every piece of them was checked; the transfer can start again.",
                count)
            result.check == LocalCommandOutcome.VERIFIED ->
                tr("local_file_rename.renamed_files_but_the_check_did_not",
                    "Renamed {count} files, but the check did not verify them. The transfer stays stopped; use Recheck files.",
                    count)
            else -> tr("local_file_rename.renamed_files_the_check_is_still_running",
                "Renamed {count} files. The check is still running; the transfer stays stopped until it verifies them.",
                count)
        }
        is LocalFileRelink.Refused -> tr("local_file_rename.no_file_was_renamed",
            "No file was renamed: {trimEnd}.",
            result.reason.trimEnd('.'))
        is LocalFileRelink.Uncertain -> message(result)
    }

    fun message(result: LocalFileRelink): String = when (result) {
        is LocalFileRelink.Relinked -> when {
            result.verified -> tr("local_file_rename.renamed_every_piece_of_the_file_was",
                "Renamed. Every piece of the file was checked; the transfer can start again.")
            result.check == LocalCommandOutcome.VERIFIED ->
                tr("local_file_rename.renamed_but_the_check_did_not_verify",
                    "Renamed, but the check did not verify the file. The transfer stays stopped; use Recheck files.")
            else -> tr("local_file_rename.renamed_the_check_is_still_running_the",
                "Renamed. The check is still running; the transfer stays stopped until it verifies the file.")
        }
        is LocalFileRelink.Refused -> tr("local_file_rename.not_renamed", "Not renamed: {trimEnd}.", result.reason.trimEnd('.'))
        is LocalFileRelink.Uncertain -> tr("local_file_rename.the_rename_could_not_be_confirmed_start",
            "The rename could not be confirmed: {trimEnd}. Start stays refused until the file names are reconciled.",
            result.reason.trimEnd('.'))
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
    var subtitles by remember { mutableStateOf(true) }
    var batch by remember { mutableStateOf<Pair<String, List<LocalFileRenamePlan.Change>>?>(null) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var sampledAt by remember { mutableStateOf(0L) }

    var search by remember { mutableStateOf("") }
    fun begin(query: String = "", offset: Int = 0, expected: LocalFolderOwner? = owner) {
        if (busy) return
        confirm = false
        batch = null
        search = query
        busy = true
        message = null
        chosen = null
        scope.launch {
            try {
                sampledAt = fence.snapshot()
                val (captured, problem) = withContext(Dispatchers.IO) { LocalFileRenamePlan.capture(currentEngine(), infoHash, expected, query, offset) }
                review = captured
                message = problem
                captured?.files?.singleOrNull()?.let { chosen = it; name = LocalFileRenamePlan.leaf(it.path) }
            } finally { busy = false }
        }
    }
    fun rename(changes: List<LocalFileRenamePlan.Change>) {
        if (busy || changes.isEmpty()) return
        busy = true
        message = if (changes.size == 1) tr("local_file_rename.renaming_and_checking_the_file", "Renaming and checking the file…") else tr("local_file_rename.renaming_and_checking_the_files",
            "Renaming and checking the files…")
        scope.launch {
            try {
                message = if (!fence.isCurrent(sampledAt) || !fence.beginMutation())
                    tr("common.another_change_to_this_devices_transfers_is",
                        "Another change to this device's transfers is in progress. Nothing was renamed.")
                else try {
                    LocalFileRenamePlan.message(withContext(Dispatchers.IO) {
                        val port = currentEngine()
                        if (port == null) LocalFileRelink.Refused(tr("common.the_engine_is_not_available", "The engine is not available"))
                        else if (owner != null && !LocalFileRenamePlan.matches(port, infoHash, owner))
                            LocalFileRelink.Refused(tr("common.the_transfer_changed_since_review", "The transfer changed since review"))
                        else port.renameFiles(changes.map { it.source to it.name }).also {
                            if (it is LocalFileRelink.Relinked) LocalFileRenamePlan.remember(changes)
                        }
                    }, changes.size)
                } finally { fence.settledMutation() }
                review = null
                chosen = null
            } finally { busy = false }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.testTag(TAG)) {
        OutlinedButton(onClick = { begin() }, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp).testTag("$TAG.begin")) {
            GlyphLabel(R.drawable.chunks_glyph_rename, tr("local_file_rename.rename_a_file_on_this_device", "Rename a file on this device…"))
        }
        review?.let { reviewed ->
            Text(tr("local_file_rename.choose_a_complete_file_only_its_name",
                "Choose a complete file. Only its name changes; it stays in the same folder."),
                style = MaterialTheme.typography.bodySmall)
            if (reviewed.total > LocalFileRenamePlan.MAX_CHOICES || reviewed.query.isNotEmpty()) {
                RenamePages(reviewed, search, !busy, { search = it; chosen = null; confirm = false }) { query, offset ->
                    begin(query, offset, reviewed.registration)
                }
            }
            RenameLists(reviewed, !busy) { title, changes -> batch = title to changes }
            if (search != reviewed.query) Text(tr("local_file_rename.search_to_refresh_the_file_list", "Search to refresh the file list."))
            else if (reviewed.files.isEmpty()) Text(tr("local_file_rename.no_independently_backed_match_on_this_page",
                "No independently backed match on this page."))
            if (search == reviewed.query) reviewed.files.forEach { file ->
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .selectable(selected = chosen == file, enabled = !busy, role = Role.RadioButton) {
                        chosen = file
                        name = LocalFileRenamePlan.leaf(file.path)
                    }.testTag("$TAG.file.${file.index}"), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    RadioButton("LocalFileRename.1", selected = chosen == file, onClick = null, modifier = Modifier.padding(end = 10.dp))
                    Text(boldLeaf(file.path), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                }
            }
            chosen?.let { file ->
                val current = LocalFileRenamePlan.leaf(file.path)
                OutlinedTextField(value = name, onValueChange = { name = it }, enabled = !busy, singleLine = true,
                    label = { Text(tr("local_file_rename.new_file_name", "New file name")) }, modifier = Modifier.fillMaxWidth().testTag("$TAG.name"))
                reviewed.originalNames[file.index]?.let { original ->
                    TextButton(onClick = { name = original }, enabled = !busy && name != original,
                        modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("local_file_rename.use_original_name",
                            "Use original name · {original}",
                            original)) }
                }
                LocalFileRenamePlan.plexLeaf(file.path)?.let { (suggested, bucket) ->
                    TextButton(onClick = { name = suggested }, enabled = !busy && name != suggested,
                        modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(tr("local_file_rename.use_plex_suggestion",
                            "Use Plex suggestion ({bucketLabel}): {suggested}",
                            bucket.label, suggested))
                    }
                }
                val following = LocalFileRenamePlan.withCompanions(reviewed, file, name)
                if (following.isNotEmpty()) RenameToggle(subtitles, !busy, "$TAG.subtitles",
                    tr("local_file_rename.also_rename_its_matching_subtitles",
                        "Also rename its matching subtitles ({followingCount})",
                        following.size)) { subtitles = it }
                val problem = LocalFileRenamePlan.nameProblem(name, current)
                problem?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                RenameActions(!busy, problem == null, "$TAG.review", { confirm = true }) { review = null; chosen = null }
                if (confirm) ReviewableAlertDialog(
                    onDismissRequest = { confirm = false },
                    title = { Text(tr("local_file_rename.rename_this_file", "Rename this file?")) },
                    text = {
                        Text(tr("local_file_rename.becomes_in_the_same_folder_a_file",
                            "“{path}” becomes “{name}” in the same folder. {detail}A file that already has that name is never " +
                            "replaced; nothing changes instead. Afterwards Chunks checks every piece of the file, and the transfer " +
                            "stays stopped until the check verifies it. Apps that remember the old name, such as a media library, " +
                            "will see a new file.",
                            file.path, name, (if (subtitles) following else emptyList()).joinToString("") {
                                tr("local_file_rename.becomes",
                                    "“{path}” becomes “{name}”. ",
                                    LocalFileRenamePlan.leaf(it.source.path), it.name)
                            }))
                    },
                    confirmButton = {
                        TextButton(onClick = {
                            confirm = false
                            rename(listOf(LocalFileRenamePlan.Change(reviewed.sources.getValue(file.index), name)) +
                                if (subtitles) following else emptyList())
                        }, modifier = Modifier.testTag("$TAG.confirm")) { Text(tr("local_file_rename.rename_file", "Rename file")) }
                    },
                    dismissButton = { TextButton(onClick = { confirm = false }) { Text(tr("common.cancel", "Cancel")) } }
                )
            }
        }
        batch?.let { (title, changes) ->
            RenameListReview(title, changes, { batch = null }) { chosenChanges -> batch = null; rename(chosenChanges) }
        }
        message?.let {
            Text(it, style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("$TAG.message"))
        }
        LocalFolderRename(infoHash, owner, engine)
    }
}

/** Review leads; Cancel is its equal-sized, quiet neighbour. */
@Composable
internal fun RenameActions(enabled: Boolean, valid: Boolean, tag: String, review: () -> Unit, cancel: () -> Unit) =
    ResponsiveActionGroup(maxColumns = 2) { cell ->
        Button(onClick = review, enabled = enabled && valid, modifier = cell.testTag(tag)) {
            GlyphLabel(R.drawable.chunks_glyph_rename, tr("local_file_rename.rename", "Rename…"))
        }
        OutlinedButton(onClick = cancel, enabled = enabled, modifier = cell) { Text(tr("common.cancel", "Cancel")) }
    }

private const val TAG = "local.fileRename"

@Composable
private fun RenamePages(page: LocalFileRenamePlan.Review, search: String, enabled: Boolean,
                        edit: (String) -> Unit, load: (String, Int) -> Unit) {
    OutlinedTextField(value = search, onValueChange = edit, enabled = enabled, singleLine = true,
        label = { Text(tr("local_file_rename.find_by_file_or_folder_name", "Find by file or folder name")) }, modifier = Modifier.fillMaxWidth().testTag("$TAG.search"))
    Row {
        TextButton({ load(search, 0) }, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp)
            .testTag("$TAG.find")) { Text(tr("common.search", "Search")) }
        TextButton({ load("", 0) }, enabled = enabled && (search.isNotEmpty() || page.query.isNotEmpty()),
            modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("local_file_rename.show_all", "Show all")) }
    }
    if (search != page.query || page.matches == 0) return
    val limit = LocalFileRenamePlan.MAX_CHOICES
    val end = minOf(page.start + limit, page.matches)
    Text(tr("local_file_rename.checked_of_complete_files_only_independent_files",
        "Checked {start}–{end} of {matches} complete files. Only independent files appear below.",
        page.start + 1, end, page.matches))
    Row {
        TextButton({ load(search, page.start - limit) }, enabled = enabled && page.start > 0,
            modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.previous", "Previous")) }
        TextButton({ load(search, end) }, enabled = enabled && end < page.matches,
            modifier = Modifier.heightIn(min = 48.dp).testTag("$TAG.next")) { Text(tr("common.next", "Next")) }
    }
}

/** Offers to rename several files at once, shown only when there is something to rename. */
@Composable
private fun RenameLists(review: LocalFileRenamePlan.Review, enabled: Boolean,
                        open: (String, List<LocalFileRenamePlan.Change>) -> Unit) {
    ResponsiveActionGroup(maxColumns = 2) { place ->
        if (review.undo.isNotEmpty()) TextButton(onClick = { open(tr("local_file_rename.undo_the_last_rename", "Undo the last rename?"), review.undo) }, enabled = enabled,
            modifier = place.testTag("$TAG.undo")) { Text(tr("common.undo_last_rename", "Undo last rename ({undoCount})…", review.undo.size)) }
        if (review.plex.isNotEmpty()) TextButton(onClick = { open(tr("local_file_rename.use_these_names_plex_may_already_read",
            "Use these names? Plex may already read the current ones."), review.plex) }, enabled = enabled,
            modifier = place.testTag("$TAG.plex")) { Text(tr("local_file_rename.review_names_for_plex",
                "Review names for Plex ({plexCount})…",
                review.plex.size)) }
        if (review.originals.size > 1) TextButton(onClick = { open(tr("local_file_rename.restore_the_original_names",
            "Restore the original names?"), review.originals) }, enabled = enabled,
            modifier = place.testTag("$TAG.originals")) { Text(tr("local_file_rename.restore_original_names",
                "Restore original names ({originalsCount})…",
                review.originals.size)) }
    }
}

@Composable
private fun RenameListReview(title: String, changes: List<LocalFileRenamePlan.Change>, dismiss: () -> Unit,
                             rename: (List<LocalFileRenamePlan.Change>) -> Unit) {
    var left by remember(changes) { mutableStateOf(emptySet<Int>()) }
    val chosen = changes.filter { it.source.index !in left }
    val problem = chosen.firstNotNullOfOrNull {
        LocalFileRenamePlan.nameProblem(it.name, LocalFileRenamePlan.leaf(it.source.path))
    }
    ReviewableAlertDialog(
        onDismissRequest = dismiss,
        title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(tr("local_file_rename.each_file_stays_in_its_folder_and",
                    "Each file stays in its folder, and no existing file is replaced. If any file cannot be renamed, none is. Chunks " +
                    "then checks the transfer, which stays stopped until the check passes. Apps that remember the old names will see " +
                    "new files."))
                changes.forEach { change ->
                    val index = change.source.index
                    RenameToggle(index !in left, true, "$TAG.change.$index", "${change.source.path} → ${change.name}") { on ->
                        left = if (on) left - index else left + index
                    }
                }
                problem?.let { Text(it) }
            }
        },
        confirmButton = {
            TextButton(onClick = { rename(chosen) }, enabled = chosen.isNotEmpty() && problem == null,
                modifier = Modifier.testTag("$TAG.list.confirm")) {
                Text(if (chosen.size == 1) tr("local_file_rename.rename_1_file", "Rename 1 file") else tr("local_file_rename.rename_files",
                    "Rename {chosenCount} files",
                    chosen.size))
            }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text(tr("common.cancel", "Cancel")) } }
    )
}

@Composable
private fun RenameToggle(on: Boolean, enabled: Boolean, tag: String, label: String, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
        .toggleable(value = on, enabled = enabled, role = Role.Checkbox, onValueChange = change).testTag(tag)) {
        Checkbox("LocalFileRename.2", checked = on, onCheckedChange = null, enabled = enabled)
        Text(label, style = MaterialTheme.typography.bodySmall)
    }
}
