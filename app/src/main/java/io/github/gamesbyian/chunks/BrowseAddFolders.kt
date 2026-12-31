package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import io.github.gamesbyian.chunks.l10n.tr

private data class FolderListing(val path: String, val children: List<String>?)

/** The folder above an absolute client path, or null at the root. */
internal fun parentFolder(path: String): String? {
    val trimmed = path.trimEnd('/')
    return if (trimmed.isEmpty()) null else trimmed.substringBeforeLast('/').ifEmpty { "/" }
}

/**
 * Browse the folders a client's own server lists and copy one into the Add draft. Reads only
 * after an explicit tap; creates nothing, and a listed folder proves no write access.
 */
@Composable
internal fun BrowseAddFolders(
    owner: DetailCopyOwner, start: String, read: suspend (String) -> List<String>, choose: (String) -> Unit
) = key(owner.generation) {
    BrowseAddFolderList(owner, start, read, choose)
}

@Composable
private fun BrowseAddFolderList(
    owner: DetailCopyOwner, start: String, read: suspend (String) -> List<String>, choose: (String) -> Unit
) {
    var target by remember { mutableStateOf<String?>(null) }
    var request by remember { mutableIntStateOf(0) }
    var listing by remember { mutableStateOf<FolderListing?>(null) }
    var query by remember(target) { mutableStateOf("") }
    var first by remember(target, query) { mutableIntStateOf(0) }
    val live by rememberUpdatedState(owner.current)
    val reader by rememberUpdatedState(read)
    LaunchedEffect(request) {
        val path = target ?: return@LaunchedEffect
        if (!live()) return@LaunchedEffect
        val children = try {
            withTimeoutOrNull(30_000L) { withContext(Dispatchers.IO) { reader(path) } }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            null
        }
        if (live()) listing = FolderListing(path, children)
    }
    val touch = Modifier.heightIn(min = 48.dp)
    fun open(path: String) {
        if (!live()) return
        listing = null
        target = path
        request++
    }
    val path = target
    if (path == null) {
        OutlinedButton(onClick = { open(start) }, modifier = touch) { GlyphLabel(R.drawable.chunks_glyph_folder, tr("common.browse_folders",
            "Browse folders")) }
        return
    }
    if (!live()) return
    val shown = listing?.takeIf { it.path == path }
    val feedback = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
    Text(tr("browse_add_folders.browsing", "Browsing {path}", path), modifier = feedback)
    ResponsiveActionGroup { cell ->
        OutlinedButton(onClick = { if (live()) { choose(path); target = null } }, modifier = cell,
            enabled = shown?.children != null) { Text(tr("common.use_this_folder", "Use this folder")) }
        parentFolder(path)?.let { up -> OutlinedButton(onClick = { open(up) }, modifier = cell) { Text(tr("browse_add_folders.up_one_folder",
            "Up one folder")) } }
        OutlinedButton(onClick = { target = null }, modifier = cell) { Text(tr("common.close", "Close")) }
    }
    if (shown == null) {
        Text(tr("browse_add_folders.reading_folders", "Reading folders…"), modifier = feedback)
        return
    }
    val children = shown.children
    if (children == null) {
        Text(tr("browse_add_folders.could_not_list_this_folder_your_draft", "Could not list this folder. Your draft is unchanged."), modifier = feedback)
        OutlinedButton(onClick = { open(path) }, modifier = touch) { Text(tr("common.try_again", "Try again")) }
        return
    }
    Text(if (children.isEmpty()) tr("browse_add_folders.no_subfolders_reported", "No subfolders reported.") else tr("browse_add_folders.write_access_has_not_been_tested",
        "Write access has not been tested."))
    if (children.size > 8) OutlinedTextField(query, { query = it.take(256) }, singleLine = true,
        label = { Text(tr("browse_add_folders.filter_folders", "Filter folders")) })
    val matches = remember(children, query) {
        children.filter { it.substringAfterLast('/').contains(query, ignoreCase = true) }
    }
    val displayed = matches.drop(first).take(8)
    if (matches.size > 8) Text(tr("browse_add_folders.showing_of_folders",
        "Showing {first}–{first2} of {matchesCount} folders",
        first + 1, first + displayed.size, matches.size),
        modifier = feedback)
    if (first > 0) OutlinedButton(onClick = { first -= 8 }, modifier = touch) { Text(tr("common.previous_folders", "Previous folders")) }
    displayed.forEach { child ->
        OutlinedButton(onClick = { open(child) }, modifier = touch) { Text(tr("browse_add_folders.open",
            "Open {substringAfterLast}",
            child.substringAfterLast('/'))) }
    }
    if (first + displayed.size < matches.size)
        OutlinedButton(onClick = { first += 8 }, modifier = touch) { Text(tr("common.more_folders", "More folders")) }
}
