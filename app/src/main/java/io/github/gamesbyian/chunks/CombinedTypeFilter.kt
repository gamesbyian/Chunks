package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.media.MediaKind
import io.github.gamesbyian.chunks.media.MediaTransferKey
import io.github.gamesbyian.chunks.media.MediaTypeGroup
import io.github.gamesbyian.chunks.model.EnvironmentAvailability
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

private data class CombinedTypeLoad(
    val rows: List<Pair<UnifiedTransferKey, String>>, val chosen: Map<MediaTransferKey, MediaKind>,
    val groups: Map<UnifiedTransferKey, MediaTypeGroup>
)

/**
 * The type each shown transfer is browsed under (see [MediaTypeGroup.forTransfer]), worked out off the
 * UI thread; null until the current rows are classified. Locked clients contribute nothing. No network.
 */
@Composable
internal fun rememberCombinedMediaTypes(
    sources: List<EnvironmentTransferSnapshot>,
    chosen: Map<MediaTransferKey, MediaKind> = io.github.gamesbyian.chunks.media.rememberChosenMediaKinds().value,
    /** What a transfer's own file list showed, for the original name it was read under. */
    fileKinds: Map<MediaTransferKey, Pair<String, MediaKind>> = io.github.gamesbyian.chunks.media.rememberFileInformedKinds().value
): Map<UnifiedTransferKey, MediaTypeGroup>? {
    // Name recognition is pure but regex-heavy: remember it per original name across polls.
    val recognized = remember { ConcurrentHashMap<String, Pair<MediaTypeGroup?, Boolean>>() }
    var loaded by remember { mutableStateOf<CombinedTypeLoad?>(null) }
    // Only identity and name decide a type: progress and speed polls leave this list equal, so nothing reruns.
    val rows = remember(sources) {
        sources.filter { it.availability != EnvironmentAvailability.LOCKED }.flatMap { source ->
            source.transfers.mapNotNull { row -> row.privateRecordKey?.let { row.key to row.originalName } }
        }
    }
    LaunchedEffect(rows, chosen, fileKinds) {
        val groups = withContext(Dispatchers.Default) {
            if (recognized.size > 4_096) recognized.clear()
            buildMap<UnifiedTransferKey, MediaTypeGroup> {
                rows.forEach { (key, name) ->
                    ensureActive()
                    val mediaKey = MediaTransferKey.of(key)
                    val choice = chosen[mediaKey] ?: fileKinds[mediaKey]?.takeIf { it.first == name }?.second
                    val group = if (choice == null) recognized.getOrPut(name) {
                        MediaTypeGroup.forTransfer(name, null) to true
                    }.first else MediaTypeGroup.forTransfer(name, choice)
                    if (group != null) put(key, group)
                }
            }
        }
        loaded = CombinedTypeLoad(rows, chosen, groups)
    }
    // New file evidence refines types in place; until it is applied the previous types stay shown.
    return loaded?.takeIf { it.rows == rows && it.chosen == chosen }?.groups
}

/** Type chips for the Transfers view options; only types present among the shown transfers. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CombinedTypeChips(
    types: Map<UnifiedTransferKey, MediaTypeGroup>?,
    selected: MediaTypeGroup?,
    onSelect: (MediaTypeGroup?) -> Unit
) {
    val counts = remember(types) { types.orEmpty().values.groupingBy { it }.eachCount() }
    if (counts.size < 2 && selected == null) return
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("Type", style = MaterialTheme.typography.labelLarge)
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            FilterChip(selected = selected == null, onClick = { onSelect(null) },
                label = { Text("Any type") }, modifier = Modifier.heightIn(min = 48.dp))
            MediaTypeGroup.entries.filter { it in counts || it == selected }.forEach { group ->
                val chosen = group == selected
                FilterChip(selected = chosen, onClick = { onSelect(if (chosen) null else group) },
                    label = { Text(group.label + " · " + (counts[group] ?: 0)) },
                    modifier = Modifier.heightIn(min = 48.dp).testTag("transfers-type-chip"))
            }
        }
        Text("From the category you chose or the confirmed match, otherwise from the transfer's files or name.",
            style = MaterialTheme.typography.bodySmall)
    }
}

/** The clients' own labels among the listed transfers, most used first; hidden when no client reports one. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CombinedLabelChips(sources: List<EnvironmentTransferSnapshot>, selected: String?, onSelect: (String?) -> Unit) {
    val counts = remember(sources) {
        sources.filter { it.availability != EnvironmentAvailability.LOCKED }.flatMap { it.transfers }
            .flatMap { it.clientLabels.orEmpty() }.groupingBy { it }.eachCount()
            .entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key }).map { it.key to it.value }
    }
    if (counts.isEmpty() && selected == null) return
    var all by remember { mutableStateOf(false) }
    val listed = if (selected != null && counts.none { it.first == selected }) listOf(selected to 0) + counts else counts
    val shown = if (all) listed else listed.filterIndexed { index, (name, _) -> index < MAX_LABEL_CHIPS || name == selected }
    val button = Modifier.heightIn(min = 48.dp)
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("Client labels", style = MaterialTheme.typography.labelLarge)
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            FilterChip(selected = selected == null, onClick = { onSelect(null) }, label = { Text("Any label") }, modifier = button)
            shown.forEach { (name, count) ->
                FilterChip(selected = name == selected, onClick = { onSelect(name.takeIf { it != selected }) },
                    label = { Text("$name · $count") }, modifier = button.testTag("transfers-label-chip"))
            }
            if (shown.size < listed.size) FilterChip(selected = false, onClick = { all = true },
                label = { Text("Show ${listed.size - shown.size} more") }, modifier = button)
        }
        Text("Labels, categories and tags that the remote clients keep themselves.", style = MaterialTheme.typography.bodySmall)
    }
}

private const val MAX_LABEL_CHIPS = 20

/** "Viewing: All clients · Started · TV · in Movies / Sci-fi". */
internal fun combinedViewingLabel(scope: String, filter: String, type: MediaTypeGroup?, collection: String?, label: String? = null): String =
    "Viewing: $scope · $filter" + (type?.let { " · " + it.label } ?: "") + (collection?.let { " · in $it" } ?: "") + (label?.let { " · labelled $it" } ?: "")

/** This session's view-only choices in Transfers: never saved with a named view or shared. */
internal class CombinedSessionView(collection: String? = null, type: MediaTypeGroup? = null, byType: Boolean = false, label: String? = null) {
    var collection by mutableStateOf(collection)
    var type by mutableStateOf(type)
    var byType by mutableStateOf(byType)
    /** One of the clients' own labels. */
    var label by mutableStateOf(label)
    val narrowing: Boolean get() = collection != null || type != null || label != null

    fun showAll() {
        collection = null
        type = null
        label = null
    }

    companion object {
        val Saver = androidx.compose.runtime.saveable.listSaver<CombinedSessionView, Any?>(
            save = { listOf(it.collection, it.type?.name, it.byType, it.label) },
            restore = { saved ->
                CombinedSessionView(saved[0] as String?,
                    (saved[1] as String?)?.let { n -> MediaTypeGroup.entries.firstOrNull { it.name == n } }, saved[2] as Boolean, saved[3] as String?)
            })
    }
}
