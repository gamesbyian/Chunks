package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.l10n.tr
import io.github.gamesbyian.chunks.model.MediaNameInterpreter
import io.github.gamesbyian.chunks.model.SmartRoutingPreview
import io.github.gamesbyian.chunks.rpc.LocalMetainfoPreview
import java.util.Locale

/** Advice about paths already supplied by this Add's exact account. Never changes the draft or validates a path. */
internal object AddFolderSuggestions {
    enum class Reason { SIMILAR_EPISODES, MEDIA_FOLDER, PINNED, RECENT, OBSERVED }
    data class Seen(val path: String, val name: String)
    data class Suggestion(val path: String, val reason: Reason)

    fun rank(
        preview: LocalMetainfoPreview?, selected: String?, pin: String?, recent: List<String>,
        observed: List<String> = emptyList(), named: List<Seen> = emptyList()
    ): List<Suggestion> {
        val files = preview?.files?.asSequence()?.filterNot { it.padding }?.take(2_001)?.map { it.path }?.toList().orEmpty()
        val name = preview?.name?.takeIf { it.length <= 2048 && it.none(Char::isISOControl) }
        val kind = if (name != null && files.size <= 2_000 && files.all { it.length <= 4096 && it.none(Char::isISOControl) })
            SmartRoutingPreview.classify(SmartRoutingPreview.Evidence(name, files, completeFileList = true))
                .takeIf { !it.ambiguous && it.confidence >= 85 }?.kind
        else null
        val series = seriesTitle(name) ?: files.firstNotNullOfOrNull(::seriesTitle)
        val similar = if (series == null) emptySet() else named.asSequence()
            .filter { seriesTitle(it.name) == series }.map { it.path }.toSet()
        val choices = (listOfNotNull(pin) + recent + observed + named.map { it.path }).distinct()
        return choices.asSequence().filter { it != selected }.map { path ->
            Suggestion(path, when {
                path in similar -> Reason.SIMILAR_EPISODES
                kind != null && pathMatches(path, kind) -> Reason.MEDIA_FOLDER
                path == pin -> Reason.PINNED
                path in recent -> Reason.RECENT
                else -> Reason.OBSERVED
            })
        }.sortedBy { it.reason }.take(3).toList()
    }

    private fun seriesTitle(name: String?): String? = name?.let(MediaNameInterpreter::interpret)
        ?.takeIf { it.episode != null && it.ambiguities.isEmpty() }
        ?.titleCandidate?.lowercase(Locale.ROOT)?.takeIf { it.length >= 4 }

    private fun pathMatches(path: String, kind: SmartRoutingPreview.Kind): Boolean {
        val labels = when (kind) {
            SmartRoutingPreview.Kind.MOVIE -> setOf("movies", "films")
            SmartRoutingPreview.Kind.TV -> setOf("tv", "tv shows", "series")
            SmartRoutingPreview.Kind.BOOK -> setOf("books", "ebooks")
            SmartRoutingPreview.Kind.COMIC -> setOf("comics")
            SmartRoutingPreview.Kind.MUSIC -> setOf("music")
            SmartRoutingPreview.Kind.AUDIOBOOK -> setOf("audiobooks")
            SmartRoutingPreview.Kind.PICTURE -> setOf("pictures", "photos", "images")
            SmartRoutingPreview.Kind.DOCUMENT -> setOf("documents")
            else -> return false
        }
        return path.split('/').any { it.lowercase(Locale.ROOT) in labels }
    }
}

@Composable
internal fun SuggestedRemoteAddFolders(suggestions: List<AddFolderSuggestions.Suggestion>, choose: (String) -> Unit) {
    if (suggestions.isEmpty()) return
    Text(tr("add_folder_suggestions.suggested_folders", "Suggested folders"), style = MaterialTheme.typography.titleSmall)
    Text(tr("add_folder_suggestions.check_before_adding",
        "Choose a folder for this download. Check that the client can still save there."),
        style = MaterialTheme.typography.bodySmall)
    for ((path, reason) in suggestions) {
        OutlinedButton(onClick = { choose(path) }, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(tr("add_folder_suggestions.use_folder", "Use {path}", path))
        }
        Text(when (reason) {
            AddFolderSuggestions.Reason.SIMILAR_EPISODES -> tr("add_folder_suggestions.similar_episodes", "Used for transfers with similar episode names.")
            AddFolderSuggestions.Reason.MEDIA_FOLDER -> tr("add_folder_suggestions.matching_folder_name", "The folder name matches this download’s file type.")
            AddFolderSuggestions.Reason.PINNED -> tr("add_folder_suggestions.pinned_here", "You pinned this folder for this client.")
            AddFolderSuggestions.Reason.RECENT -> tr("add_folder_suggestions.recently_used", "You recently used this folder on this client.")
            AddFolderSuggestions.Reason.OBSERVED -> tr("add_folder_suggestions.used_by_transfers", "This client reports the folder for other transfers.")
        }, style = MaterialTheme.typography.bodySmall)
    }
}
