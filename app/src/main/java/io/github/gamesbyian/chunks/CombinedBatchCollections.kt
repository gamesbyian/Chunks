package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.l10n.tr
import io.github.gamesbyian.chunks.model.CollectionMembershipRules
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Labels are saved on this device for the exact client account and transfer already shown by Combined. */
@Composable
internal fun CombinedBatchCollections(
    controls: CombinedBatchViewControls,
    scope: CombinedListScope,
    view: CombinedReviewedView,
    coroutines: CoroutineScope
) {
    val selected = controls.selected
    val reviewed = remember(selected, scope.sources, scope.aliasScopes) {
        val eligible = linkedMapOf<UnifiedTransferKey, CollectionMembershipOwner>()
        val excluded = linkedMapOf<UnifiedTransferKey, String>()
        for (source in scope.sources) {
            val owner = scope.aliasScopes[source.environment]
            for (row in source.transfers) {
                if (row.key !in selected) continue
                if (source.canClaimCompleteLiveInventory && owner != null && !row.localIdentityUnresolved && row.metadataPending != true)
                    eligible[row.key] = CollectionMembershipOwner(owner, row.key.storedIdentity())
                else excluded[row.key] = row.displayName
            }
        }
        eligible to excluded
    }
    val eligible = reviewed.first
    val latestEligible by rememberUpdatedState(eligible)
    val context = LocalContext.current.applicationContext
    val store = remember(context) { TransferCollectionStore(context) }
    var open by remember(selected) { mutableStateOf(false) }
    var draft by remember(selected) { mutableStateOf("") }
    val touch = Modifier.heightIn(min = 48.dp)
    if (!open) {
        OutlinedButton({ if (view.mayShow()) open = true }, enabled = controls.idle, modifier = touch) {
            Text(tr("combined_batch_collections.add_selected_to_collection", "Add selected to a Collection…"))
        }
        return
    }
    Text(tr("combined_batch_collections.collections_are_local",
        "Collections group transfers on this device. They don’t move any files."))
    val skipped = selected.size - eligible.size
    if (skipped > 0) {
        Text(tr("combined_batch_collections.skipping_unavailable",
            "Skipping {count} without a current, confirmed transfer.", skipped))
        reviewed.second.values.take(8).forEach { Text(it) }
    }
    OutlinedTextField(draft, { draft = it.take(128) }, enabled = controls.idle, singleLine = true,
        label = { Text(tr("common.collection_name", "Collection name")) })
    val name = CollectionMembershipRules.cleanName(draft)
    ResponsiveActionGroup(maxColumns = 2) { cell ->
        OutlinedButton(onClick = {
            if (name == null || !controls.idle || !view.mayShow() || controls.selected != selected || latestEligible != eligible)
                return@OutlinedButton
            controls.batchRunning = true
            open = false
            coroutines.launch {
                try {
                    val saved = withContext(Dispatchers.IO) {
                        store.addBatch(eligible.values, name) {
                            view.mayShow() && controls.selected == selected
                        }
                    }
                    if (view.mayShow()) controls.batchResult = listOf(if (saved)
                        tr("combined_batch_collections.collection_saved",
                            "Saved {name} for {count} selected transfers.", name, eligible.size)
                    else tr("combined_batch_collections.collection_save_unconfirmed",
                        "The save could not be confirmed. Check the current Collection before trying again."))
                } finally {
                    controls.batchRunning = false
                }
            }
        }, enabled = name != null && eligible.size in 1..512 && controls.idle, modifier = cell) {
            Text(tr("combined_batch_collections.add_selected_count", "Add {count} to Collection", eligible.size))
        }
        OutlinedButton({ open = false }, enabled = controls.idle, modifier = cell) { Text(tr("common.cancel", "Cancel")) }
    }
    if (eligible.size > 512) Text(tr("combined_batch_collections.select_fewer_transfers",
        "Select 512 transfers or fewer to add them to a Collection."))
}
