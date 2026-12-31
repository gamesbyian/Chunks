package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import io.github.gamesbyian.chunks.media.PlexNameAnalyzer
import io.github.gamesbyian.chunks.media.SubtitlePairing
import io.github.gamesbyian.chunks.storage.SafFolderDelivery
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/**
 * O140: the names a copied folder's files get for Plex. Only the copies are named; the transfer keeps its own names.
 * The edits are [PlexNameAnalyzer]'s, and a name it will not choose stays as it is.
 */
internal object PlexDeliveryNames {
    /** New paths for the files of [roster] that change. [roster] is the whole transfer, so a later file cannot change an earlier name. */
    fun changes(roster: List<String>, folder: String): Map<String, String> {
        val season = seasonFolders(roster)
        val subtitles = SubtitlePairing(roster) { it }
        fun placed(path: String) = path.substringBeforeLast('/', "").let { dir ->
            season[dir]?.let { it + path.substring(dir.length) } ?: path
        }
        val named = LinkedHashMap<String, String>()
        for (path in roster) if (path !in named) {
            val at = placed(path)
            // The delivery's own folder is context too: its season can disagree with a file directly in it.
            val leaf = LocalFileRenamePlan.plexLeaf(at)?.first?.takeUnless {
                LocalFileRenamePlan.folderDisagrees(at) || '/' !in at && LocalFileRenamePlan.folderDisagrees("$folder/$at") }
            if (leaf == null) { if (extension(path) !in PlexNameAnalyzer.subtitleExtensions) named[path] = at; continue }
            val dir = at.dropLast(LocalFileRenamePlan.leaf(at).length)
            named[path] = dir + leaf
            subtitles.forVideo(path).forEach { (subtitle, tag) ->
                named[subtitle] = dir + leaf.substringBeforeLast('.') + tag + "." + subtitle.substringAfterLast('.') }
        }
        val all = roster.associateWith { named[it] ?: placed(it) }
        // Two files must never want one name, on any kind of folder. Then every file keeps its own.
        val safe = all.values.distinctBy { it.lowercase() }.size == all.size &&
            all.values.all { path -> path.split('/').all { RemotePaths.safeSegment(it) && it.toByteArray(Charsets.UTF_8).size <= 255 } }
        return if (safe) all.filter { (from, to) -> from != to } else emptyMap()
    }

    /** Folders named with a season word Plex does not document, only where every episode agrees and no other folder has the new name. */
    private fun seasonFolders(roster: List<String>): Map<String, String> {
        val byFolder = roster.groupBy { it.substringBeforeLast('/', "") }
        val ancestors = mutableSetOf<String>()
        for (folder in byFolder.keys) {
            var parent = folder.substringBeforeLast('/', "")
            while (parent.isNotEmpty() && ancestors.add(parent)) {
                parent = parent.substringBeforeLast('/', "")
            }
        }
        val taken = ancestors.mapTo(HashSet()) { it.lowercase() }
        byFolder.keys.mapTo(taken) { it.lowercase() }
        return buildMap {
            for ((folder, files) in byFolder) {
                // A folder that contains another folder must retain its path.
                if (folder.isEmpty() || folder in ancestors) continue
                val name = LocalFolderRenamePlan.plexName(files) { it } ?: continue
                val next = folder.dropLast(LocalFileRenamePlan.leaf(folder).length) + name
                if (next.lowercase() !in taken) put(folder, next)
            }
        }
    }

    private fun extension(path: String) = path.substringAfterLast('.', "").lowercase()
}

/** The choice, and for a transfer whose files are known, exactly which copies get another name. */
@Composable
internal fun DeliveryNames(plex: Boolean, tag: String, folder: String = "", files: (() -> List<String>?)? = null, change: (Boolean) -> Unit) {
    FilterChip(plex, { change(!plex) }, { Text(tr("plex_delivery_names.name_the_copies_for_plex", "Name the copies for Plex")) }, modifier = Modifier.testTag("$tag.plex"))
    if (!plex) return
    Text(tr("plex_delivery_names.small_documented_changes_only_such_as_1999",
        "Small documented changes only, such as (1999) around a movie's year, s01e05 for 1x05, or Season for Staffel. Subtitles " +
        "follow their video. Names that are unclear stay as they are, and so do the names in this transfer."), style = MaterialTheme.typography.bodySmall)
    if (files == null) return
    val roster = key(files) {
        produceState<List<String>?>(null) {
            value = withContext(Dispatchers.IO) { files() }
        }.value
    } ?: return
    val shown = key(roster, folder) {
        produceState<Map<String, String>?>(null) {
            value = withContext(Dispatchers.Default) { PlexDeliveryNames.changes(roster, folder) }
        }.value
    } ?: return
    val lines = remember(shown) { shown.entries.take(SHOWN).map { "${shownPath(it.key)} → ${shownPath(it.value)}" } }
    Column(Modifier.testTag("$tag.plex_changes")) {
        if (shown.isEmpty()) Text(tr("plex_delivery_names.no_file_here_needs_another_name", "No file here needs another name."), style = MaterialTheme.typography.bodySmall)
        lines.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
        if (shown.size > SHOWN) Text(tr("plex_delivery_names.and_more", "And {shownCount} more.", shown.size - SHOWN), style = MaterialTheme.typography.bodySmall)
    }
}

private fun shownPath(path: String) = path.split('/').joinToString("/", transform = SafFolderDelivery::shown)

private const val SHOWN = 8
