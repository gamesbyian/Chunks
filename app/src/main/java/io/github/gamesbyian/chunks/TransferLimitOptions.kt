package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.l10n.tr
import io.github.gamesbyian.chunks.seeding.PreferencesAssignmentStore
import io.github.gamesbyian.chunks.seeding.SeedingController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun TransferLimitOptions(
    local: Boolean,
    clientLabel: String,
    onClientSettings: (() -> Unit)?,
    onSeedingRules: (() -> Unit)?
) {
    val touch = Modifier.heightIn(min = 48.dp)
    if (local) {
        var open by rememberSaveable { mutableStateOf(false) }
        OutlinedButton(onClick = { open = !open }, modifier = touch) {
            Text(if (open) tr("transfer_limit_options.hide_device_speed_limits", "Hide device speed limits")
            else tr("transfer_limit_options.device_speed_limits", "Device speed limits"))
        }
        if (open) SettingsCard { LocalSpeedLimits() }
    } else if (onClientSettings != null) {
        OutlinedButton(onClick = onClientSettings, modifier = touch) {
            Text(tr("transfer_limit_options.client_wide_limits", "Open client-wide settings for {clientLabel}", clientLabel))
        }
    }
    if (onSeedingRules != null) {
        Text(tr("transfer_limit_options.rules_explanation",
            "Smart Seeding rules tell Chunks when to stop sharing. The client can also have its own limits."),
            style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick = onSeedingRules, modifier = touch) {
            Text(tr("transfer_limit_options.manage_seeding_rules", "Manage Smart Seeding rules"))
        }
    }
}

@Composable
internal fun LocalTransferSeedingSummary(identity: String) {
    val context = LocalContext.current
    val shown = LocalDetailsPartShown.current
    val assignment by produceState<SeedingController.Assignment?>(null, identity, shown) {
        if (shown) value = withContext(Dispatchers.IO) { PreferencesAssignmentStore(context).get(identity) }
    }
    assignment?.let { SeedingSnapshotSummary(identity, it) }
}
