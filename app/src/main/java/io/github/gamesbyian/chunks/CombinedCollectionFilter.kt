package io.github.gamesbyian.chunks

import android.content.Context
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
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.CollectionMembershipFilter
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.l10n.tr

/** Use the same exact authorized scopes as Combined transfer aliases. */
@Composable
internal fun rememberCombinedCollections(
    context: Context,
    sources: List<EnvironmentTransferSnapshot>,
    scopes: Map<EnvironmentId, String>
): Map<UnifiedTransferKey, List<String>>? {
    val store = remember(context) { TransferCollectionStore(context) }
    val requests = remember(sources, scopes) {
        CombinedAliasProjection.requests(sources, scopes).associate {
            it.key to CollectionMembershipOwner(it.aliasScope, it.key.storedIdentity())
        }
    }
    return rememberCollectionMemberships(store, requests)
}

/** Collection chips for the Transfers view options; hidden when no shown transfer is in a collection. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CombinedCollectionChips(
    memberships: Map<UnifiedTransferKey, List<String>>?,
    selected: String?,
    onSelect: (String?) -> Unit
) {
    val choices = remember(memberships) { CollectionMembershipFilter.choices(memberships.orEmpty().values) }
    if (choices.isEmpty() && selected == null) return
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(tr("common.collections", "Collections"), style = MaterialTheme.typography.labelLarge)
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            FilterChip(selected = selected == null, onClick = { onSelect(null) },
                label = { Text(tr("combined_collection_filter.any_collection", "Any collection")) }, modifier = Modifier.heightIn(min = 48.dp))
            val shown = if (selected != null && choices.none { it.first.equals(selected, ignoreCase = true) })
                choices + (selected to 0) else choices
            shown.forEach { (name, count) ->
                val chosen = name.equals(selected, ignoreCase = true)
                FilterChip(selected = chosen, onClick = { onSelect(if (chosen) null else name) },
                    label = { Text("$name · $count") },
                    modifier = Modifier.heightIn(min = 48.dp).testTag("transfers-collection-chip"))
            }
        }
    }
}
