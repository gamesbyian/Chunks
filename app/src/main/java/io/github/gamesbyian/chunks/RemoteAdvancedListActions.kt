package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Advanced remote-list actions belong to its persistent Options destination.
 * When batch selection is already active, keep Exit selection available even
 * after Options closes. This is presentation only; the owning screen retains
 * every exact-session, stale-read and command-confirmation gate.
 */
@Composable
internal fun RemoteAdvancedListActions(
    optionsOpen: Boolean,
    selecting: Boolean,
    toolsOpen: Boolean,
    enabled: Boolean,
    onToggleSelection: () -> Unit,
    onToggleTools: () -> Unit
) {
    if (!optionsOpen && !selecting) return
    val wideText = LocalDensity.current.fontScale >= 1.5f
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        ResponsiveActionGroup(maxColumns = 2) { place ->
            OutlinedButton(
                onClick = onToggleSelection,
                enabled = enabled,
                modifier = place) {
                Text(if (selecting) tr("remote_advanced_list_actions.exit_batch_selection", "Exit batch selection") else tr("remote_advanced_list_actions.select_transfers_for_a_batch",
                    "Select transfers for a batch"))
            }
            if (optionsOpen) OutlinedButton(
                onClick = onToggleTools,
                modifier = place.semantics { stateDescription = if (toolsOpen) tr("common.expanded", "Expanded") else tr("common.collapsed", "Collapsed") }) { Text(if (toolsOpen) tr("remote_advanced_list_actions.hide_tools",
                    "Hide tools") else tr("remote_advanced_list_actions.more_tools",
                    "More tools")) }
        }
    }
}
