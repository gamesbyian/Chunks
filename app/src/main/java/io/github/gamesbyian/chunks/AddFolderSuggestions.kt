package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.l10n.tr
import io.github.gamesbyian.chunks.model.MediaNameInterpreter
import io.github.gamesbyian.chunks.model.SmartRoutingPreview
import io.github.gamesbyian.chunks.rpc.LocalMetainfoPreview
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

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

/** A Local recommendation picks an already verified root, never an existing job's child folder. */
internal fun localEpisodePlaceSuggestions(
    preview: LocalMetainfoPreview?, resolution: LocalPlaceResolution?,
    inventory: List<io.github.gamesbyian.chunks.engine.LocalTransferStatus>
): Set<String> {
    if (preview == null || resolution == null || inventory.isEmpty()) return emptySet()
    val roots = resolution.choices.filter { it.verified }.map { it.place }
    val byPath = roots.associateBy { it.root.absolutePath }
    val matches = inventory.asSequence().filter { it.metadataKnown && !it.identityUnresolved }.take(512).mapNotNull { row ->
        // A nested verified root owns the observation before a more general ancestor.
        val root = byPath.keys.filter { row.savePath == it || row.savePath.startsWith(it.trimEnd('/') + "/") }
            .maxByOrNull { it.length } ?: return@mapNotNull null
        AddFolderSuggestions.Seen(root, row.name)
    }.toList()
    return AddFolderSuggestions.rank(preview, resolution.selected?.root?.absolutePath, null, emptyList(), named = matches)
        .filter { it.reason == AddFolderSuggestions.Reason.SIMILAR_EPISODES }
        .mapNotNull { byPath[it.path]?.let(LocalAddPlacePolicy::identity) }.toSet()
}

@Composable
internal fun SuggestedRemoteAddFolders(
    suggestions: List<AddFolderSuggestions.Suggestion>, owner: DetailCopyOwner, draftWitness: Any?,
    verify: (suspend (String) -> Boolean)? = null, choose: (String) -> Unit
) = key(owner.generation, draftWitness) {
    SuggestedRemoteFolderActions(suggestions, owner.current, verify, choose)
}

@Composable
private fun SuggestedRemoteFolderActions(
    suggestions: List<AddFolderSuggestions.Suggestion>, ownerCurrent: () -> Boolean,
    verify: (suspend (String) -> Boolean)?, choose: (String) -> Unit
) {
    if (suggestions.isEmpty()) return
    val scope = rememberCoroutineScope()
    val current by rememberUpdatedState(ownerCurrent)
    val apply by rememberUpdatedState(choose)
    val offered by rememberUpdatedState(suggestions)
    var checking by remember { mutableStateOf(false) }
    var couldNotConfirm by remember { mutableStateOf(false) }
    Text(tr("add_folder_suggestions.suggested_folders", "Suggested folders"), style = MaterialTheme.typography.titleSmall)
    Text(tr("add_folder_suggestions.check_before_adding",
        "Choose a folder for this download. Check that the client can still save there."),
        style = MaterialTheme.typography.bodySmall)
    if (checking) Text(tr("add_folder_suggestions.checking_folder", "Checking that this folder is still available…"))
    if (couldNotConfirm) Text(tr("add_folder_suggestions.could_not_confirm_folder",
        "Chunks couldn’t confirm that folder. Choose another location or browse the folders on this client."))
    for (suggestion in suggestions) {
        val (path, reason) = suggestion
        OutlinedButton(onClick = {
            if (!current() || checking) return@OutlinedButton
            if (verify == null) {
                apply(path)
            } else {
                checking = true
                couldNotConfirm = false
                scope.launch {
                    try {
                        val found = try {
                            withTimeoutOrNull(15_000L) { withContext(Dispatchers.IO) { verify(path) } } == true
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (_: Exception) {
                            false
                        }
                        if (current() && suggestion in offered) {
                            if (found) apply(path) else couldNotConfirm = true
                        }
                    } finally { checking = false }
                }
            }
        }, enabled = !checking, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(if (verify == null) tr("add_folder_suggestions.use_folder", "Use {path}", path)
            else tr("add_folder_suggestions.check_folder", "Check and use {path}", path))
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
