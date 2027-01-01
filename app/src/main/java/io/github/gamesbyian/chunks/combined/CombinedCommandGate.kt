package io.github.gamesbyian.chunks.combined

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import io.github.gamesbyian.chunks.ActionTile
import io.github.gamesbyian.chunks.ChunksColors
import io.github.gamesbyian.chunks.CombinedBatchViewControls
import io.github.gamesbyian.chunks.CombinedLifecycleEligibility
import io.github.gamesbyian.chunks.CombinedServerSource
import io.github.gamesbyian.chunks.R
import io.github.gamesbyian.chunks.RemovalPhase
import io.github.gamesbyian.chunks.TransferRemovals
import io.github.gamesbyian.chunks.l10n.tr
import io.github.gamesbyian.chunks.model.EnvironmentAvailability
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.verifiedCombinedLifecycleOwner

/**
 * The one rule for offering Start and Stop, used by a list row, its swipe, Details and the tile colour. It only says
 * what to offer. The command path checks the account, the lock and the job again before it sends anything.
 */
internal class CombinedCommandGate(
    private val access: CombinedAccess,
    private val localRunning: Boolean,
    private val server: CombinedServerSource?,
    private val sources: Map<EnvironmentId, EnvironmentTransferSnapshot>,
    /** This client of another protocol has a verified session that may change transfers now. */
    private val protocolReady: (EnvironmentId) -> Boolean
) {
    private fun live(key: UnifiedTransferKey) = sources[key.environment]?.availability == EnvironmentAvailability.LIVE

    /** The device or the signed-in rTorrent server, from a read of this exact job in the current frame. */
    fun lifecycleEligible(key: UnifiedTransferKey, readCurrent: Boolean): Boolean {
        val isServer = key.environment == access.serverId
        return CombinedLifecycleEligibility.eligible(CombinedLifecycleEligibility.Facts(
            readCurrent = readCurrent,
            completeLiveInventory = sources[key.environment]?.canClaimCompleteLiveInventory == true,
            isLocal = key.environment == EnvironmentSnapshots.LOCAL,
            localPrivacyMayShow = access.localVisible,
            localRunning = localRunning,
            isAuthenticatedServer = isServer,
            serverLifecyclePresent = server?.lifecycle != null,
            verifiedServerOwner = isServer && verifiedCombinedLifecycleOwner(server, access.serverId) != null,
            serverPrivacyMayShow = access.serverVisible == true,
            serverStale = server?.stale,
            infoHash = key.infoHash))
    }

    private fun protocolReady(key: UnifiedTransferKey) =
        live(key) && sources[key.environment]?.canClaimCompleteLiveInventory == true && protocolReady(key.environment)

    /** Whether this row's own client can take a command now. */
    fun ready(key: UnifiedTransferKey): Boolean = protocolReady(key) || lifecycleEligible(key, live(key))

    /** Why Start and Stop are not offered for [row], or null when they are. */
    fun blocked(row: UnifiedTransferObservation): String? = when {
        row.started == null -> tr("combined_transfers_screen.this_transfers_running_state_is_not_known",
            "This transfer's running state is not known yet. Refresh before changing it.")
        ready(row.key) -> null
        row.key.environment != EnvironmentSnapshots.LOCAL && row.key.environment != access.serverId ->
            tr("combined_transfers_screen.connect_to_this_remote_client_in_connections",
                "Connect to this remote client in Connections to control its transfers.")
        row.key.environment == EnvironmentSnapshots.LOCAL && !localRunning ->
            tr("combined_transfers_screen.open_transfers_on_this_device_to_start",
                "Open transfers on this device to start the local client.")
        else -> tr("combined_transfers_screen.this_transfer_list_is_out_of_date",
            "This transfer list is out of date. Refresh or reconnect before making changes.")
    }
}

/** One exact transfer's Start or Stop, the same in its list row and in Details. */
@Composable
internal fun QuickStartStop(row: UnifiedTransferObservation, modifier: Modifier, compact: Boolean, gate: CombinedCommandGate,
                            controls: CombinedBatchViewControls, run: (UnifiedTransferKey, Boolean) -> Unit) {
    val started = row.started == true
    val running = controls.quickRunning == row.key && !controls.quickRecheck
    val label = if (started) tr("common.stop", "Stop") else tr("common.start", "Start")
    ActionTile(when {
        !running -> label
        started -> tr("common.stopping", "Stopping…")
        else -> tr("combined_transfers_screen.starting", "Starting…")
    }, if (started) ChunksColors.Purple else ChunksColors.Green, onClick = { run(row.key, !started) },
        enabled = gate.blocked(row) == null && controls.idle &&
            TransferRemovals.run(row.key)?.phase != RemovalPhase.RUNNING,
        modifier = modifier.semantics { contentDescription = "$label ${row.displayName}" },
        icon = if (started) R.drawable.chunks_glyph_stop else R.drawable.chunks_glyph_play,
        stacked = compact, compact = compact, identity = tr("common.start_stop", "Start/Stop"))
}
