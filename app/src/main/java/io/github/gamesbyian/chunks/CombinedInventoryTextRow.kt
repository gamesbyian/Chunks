package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.l10n.tr

@Composable
internal fun TransferTextSelectionButton(active: Boolean, onChange: () -> Unit) {
    OutlinedButton(onClick = onChange,
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).semantics {
            stateDescription = if (active) tr("combined_inventory_text_row.selecting_transfer_text", "Selecting transfer text") else tr("common.inactive", "Inactive")
        }) {
        Text(if (active) tr("common.done_selecting_text", "Done selecting text") else tr("common.select_transfer_text", "Select transfer text"))
    }
}

/** The inventory selection region contains only already visible facts and a clipboard action. */
@Composable
internal fun CombinedInventoryTextRow(
    row: UnifiedTransferObservation,
    label: String,
    source: EnvironmentTransferSnapshot?,
    session: State<CombinedDetailActionScope>,
    protocol: CombinedReadOnlyProtocolProfile?,
    protocolCurrent: (CombinedReadOnlyProtocolProfile) -> Boolean,
    selectionCurrent: () -> Boolean
) {
    val scope = session.value
    val environment = row.key.environment
    val localEngine = remember(row.key, scope.localMayShow) { LocalEngineHolder.current() }
    val remote = verifiedCombinedLifecycleOwner(scope.server, scope.serverId)
    val owner = when (environment) {
        EnvironmentSnapshots.LOCAL -> localEngine.takeIf { scope.localMayShow }
        scope.serverId -> remote.takeIf { scope.serverMayShow }
        else -> protocol?.identityWitness
    }
    val fresh = source?.canClaimCompleteLiveInventory == true
    val stamp = source?.observedAtEpochMillis
    val clipboard = rememberInformationClipboard(Triple(row.key, row.displayName, owner), sensitive = true) {
        owner != null && fresh && stamp != null &&
            !EnvironmentSnapshots.serverInventoryIsOutOfDate(stamp, System.currentTimeMillis()) &&
            selectionCurrent() && when (environment) {
                EnvironmentSnapshots.LOCAL -> session.value.localMayShow && LocalEngineHolder.current() === localEngine
                scope.serverId -> session.value.let {
                    it.serverMayShow && it.serverId == environment &&
                        verifiedCombinedLifecycleOwner(it.server, it.serverId) === remote
                }
                else -> protocol != null && protocolCurrent(protocol)
            }
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (fresh && owner != null) {
            SelectableInformation(clipboard) {
                Column { CombinedInventoryTextFacts(row, label, fresh) }
            }
            OutlinedButton(onClick = { clipboard.copy(row.displayName) },
                modifier = Modifier.heightIn(min = 48.dp)
                    .testTag("transfer-text-copy.${row.key.environment.value}.${row.key.infoHash}")) {
                Text(tr("combined_inventory_text_row.copy_full_transfer_name", "Copy full transfer name"))
            }
        } else {
            CombinedInventoryTextFacts(row, label, fresh)
            Text(tr("combined_inventory_text_row.connect_or_refresh_this_client_to_copy",
                "Connect or refresh this client to copy its transfer information."),
                style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun CombinedInventoryTextFacts(row: UnifiedTransferObservation, label: String, fresh: Boolean) {
    Text(row.displayName, style = MaterialTheme.typography.titleSmall)
    Text(label, style = MaterialTheme.typography.labelSmall)
    Text(combinedCompactRowFacts(row, fresh), style = MaterialTheme.typography.bodySmall)
}
