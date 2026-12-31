package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalDiscoveryOutcome
import io.github.gamesbyian.chunks.engine.LocalTransferDiscovery
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

import io.github.gamesbyian.chunks.engine.LocalFolderOwner
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.l10n.tr

internal fun LocalDetailsPort.verifiedDiscovery(owner: LocalFolderOwner): LocalTransferDiscovery? {
    if (owner.token.isBlank() || owner.place.isBlank()) return null
    val locator = owner.identity.legacyLocator()
    val full = owner.identity.takeIf { it.v2 != null }
    fun matches() = (if (full == null) status(locator) else exactV2Status(full))?.let {
        !it.identityUnresolved && it.verifiedV2Identity == full && it.infoHash == locator &&
            it.nativeReviewToken == owner.token && it.savePath == owner.place
    } == true
    if (!matches()) return null
    return discovery(locator)?.takeIf { it.registration == owner.token && it.place == owner.place &&
        (it.identity == owner.identity || full == null && it.identity == null && it.privateTorrent == null) && matches() }
}

@Composable
internal fun VerifiedDiscoveryControl(
    expected: UnifiedTransferObservation, locked: Boolean, engine: () -> LocalDetailsPort?,
    change: (block: (LocalDetailsPort) -> String?) -> Unit
) {
    if (expected.key.environment != EnvironmentSnapshots.LOCAL ||
        expected.localIdentityUnresolved) return
    val token = expected.localRegistration?.takeIf { it.isNotBlank() } ?: return
    val place = expected.reportedSaveFolder?.takeIf { it.startsWith("/") } ?: return
    val owner = LocalFolderOwner(expected.key.identity, token, place)
    androidx.compose.runtime.key(owner) {
        LocalDetailsDiscovery(expected.key.infoHash, locked, engine, change, owner)
    }
}

/**
 * O218 per-transfer peer discovery in canonical Local Details: this transfer's own DHT and
 * peer-exchange allowance, shown beside what is actually in force (engine DHT setting, private
 * torrent). Collapsed by default; read off the main thread; every change goes through the shared
 * local change fence. It can only narrow discovery, never widen engine or private-torrent limits.
 */
@Composable
internal fun LocalDetailsDiscovery(
    infoHash: String,
    locked: Boolean,
    engine: () -> LocalDetailsPort?,
    change: (block: (LocalDetailsPort) -> String?) -> Unit,
    owner: LocalFolderOwner? = null
) {
    val startOpen = startsOpen()
    var expanded by rememberSaveable(infoHash) { mutableStateOf(startOpen) }
    var view by remember(infoHash) { mutableStateOf<LocalTransferDiscovery?>(null) }
    val revision = LocalDetailsRuns.revisions[infoHash] ?: 0
    LaunchedEffect(infoHash, expanded, revision) {
        if (!expanded) return@LaunchedEffect
        view = withContext(Dispatchers.IO) {
            try { if (owner == null) engine()?.discovery(infoHash) else engine()?.verifiedDiscovery(owner) }
            catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (_: Exception) { null }
        }
    }
    PartDisclosure(tr("common.peer_discovery", "Peer discovery"), expanded, tr("local_details_discovery.peer_discovery", "Peer discovery…"), tr("local_details_discovery.hide_peer_discovery", "Hide peer discovery"), ChunksSemantics.DETAILS_LOCAL_DISCOVERY) { expanded = !expanded }
    if (!expanded) return
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for (line in localDiscoveryLines(view)) Text(line, style = MaterialTheme.typography.bodySmall)
        val current = view ?: return@Column
        val open = current.privateTorrent == false
        fun apply(dht: Boolean = current.dhtAllowed, pex: Boolean = current.pexAllowed, lsd: Boolean = current.lsdAllowed) {
            change { port ->
                if (owner != null && port.verifiedDiscovery(owner) != current)
                    tr("local_details_discovery.the_registration_or_discovery_settings_changed_refresh",
                        "The registration or discovery settings changed. Refresh before making a change.")
                else localDiscoveryFeedback(port.setDiscovery(owner?.identity?.legacyLocator() ?: infoHash,
                    dht, pex, lsd, current))
            }
        }
        ResponsiveActionGroup { cell ->
            OutlinedButton(
                onClick = { apply(dht = !current.dhtAllowed) },
                enabled = !locked && (open || current.dhtAllowed),
                modifier = cell
                    .testTag(ChunksSemantics.DETAILS_LOCAL_DISCOVERY_DHT)
                    .semantics { stateDescription = if (current.dhtAllowed) tr("local_details_discovery.allowed", "Allowed") else tr("common.stopped_2", "Stopped") }
            ) { Text(if (current.dhtAllowed) tr("local_details_discovery.stop_dht_for_this_transfer", "Stop DHT for this transfer") else tr("local_details_discovery.allow_dht_for_this_transfer",
                "Allow DHT for this transfer")) }
            OutlinedButton(
                onClick = { apply(pex = !current.pexAllowed) },
                enabled = !locked && ((open && !current.engineBlocksPex) || current.pexAllowed),
                modifier = cell
                    .testTag(ChunksSemantics.DETAILS_LOCAL_DISCOVERY_PEX)
                    .semantics { stateDescription = if (current.pexAllowed) tr("local_details_discovery.allowed", "Allowed") else tr("common.stopped_2", "Stopped") }
            ) { Text(if (current.pexAllowed) tr("local_details_discovery.stop_peer_exchange_for_this_transfer",
                "Stop peer exchange for this transfer") else tr("local_details_discovery.allow_peer_exchange_for_this_transfer",
                "Allow peer exchange for this transfer")) }
            OutlinedButton(
                onClick = { apply(lsd = !current.lsdAllowed) },
                enabled = !locked && (open || current.lsdAllowed),
                modifier = cell
                    .testTag(ChunksSemantics.DETAILS_LOCAL_DISCOVERY_LSD)
                    .semantics { stateDescription = if (current.lsdAllowed) tr("local_details_discovery.inherit_device_setting",
                        "Inherit device setting") else tr("common.blocked", "Blocked") }
            ) { Text(if (current.lsdAllowed) tr("local_details_discovery.block_local_network_announcements",
                "Block local network announcements") else tr("local_details_discovery.use_device_setting_for_local_announcements",
                "Use device setting for local announcements")) }
        }
    }
}

internal fun localDiscoveryLines(view: LocalTransferDiscovery?): List<String> {
    val explain = tr("local_details_discovery.dht_finds_peers_without_a_tracker_peer",
        "DHT finds peers without a tracker. Peer exchange learns peers from connected peers. Local announcements share a torrent " +
        "identifier with the nearby network. Changes apply to future announcements and connections. They do not hide your address or " +
        "turn on device discovery.")
    if (view == null) return listOf(explain, tr("local_details_discovery.peer_discovery_could_not_be_read_the",
        "Peer discovery could not be read. The local engine may not be running."))
    return buildList {
        add(explain)
        add(when (view.engineLsd) {
            false -> tr("local_details_discovery.local_peer_discovery_is_off_for_this", "Local peer discovery is off for this device.")
            true -> tr("local_details_discovery.local_peer_discovery_is_on_for_this", "Local peer discovery is on for this device.")
            null -> tr("local_details_discovery.the_device_setting_for_local_peer_discovery",
                "The device setting for local peer discovery could not be confirmed.")
        })
        add(if (!view.lsdAllowed) tr("local_details_discovery.local_network_announcements_are_blocked_for_this",
            "Local network announcements are blocked for this transfer.")
            else tr("local_details_discovery.local_announcements_follow_the_device_setting_and",
                "Local announcements follow the device setting and torrent privacy rules."))
        if (view.privateTorrent != false) {
            add(if (view.privateTorrent == true) tr("local_details_discovery.this_is_a_private_torrent_it_uses",
                "This is a private torrent: it uses only its trackers. DHT and peer exchange are never used for it.") else tr("local_details_discovery.this_transfers_file_information_has_not_arrived",
                    "This transfer's file information has not arrived yet, so DHT and peer exchange cannot be allowed here."))
            return@buildList
        }
        add(when {
            !view.dhtAllowed -> tr("local_details_discovery.dht_stopped_for_this_transfer", "DHT: stopped for this transfer.")
            view.dhtInForce && view.fallbackOnly == true ->
                tr("local_details_discovery.dht_is_allowed_as_fallback_a_verified",
                    "DHT is allowed as fallback. A verified tracker suppresses DHT announces.")
            view.dhtInForce && view.fallbackOnly == null -> tr("local_details_discovery.dht_is_allowed_tracker_fallback_policy_is",
                "DHT is allowed. Tracker fallback policy is unavailable.")
            view.dhtInForce -> tr("local_details_discovery.dht_is_allowed_by_this_transfer_and",
                "DHT is allowed by this transfer and the running engine.")
            else -> tr("local_details_discovery.dht_allowed_for_this_transfer_but_dht",
                "DHT: allowed for this transfer, but DHT is off for this device, so it is not in use.")
        })
        add(when {
            view.engineBlocksPex -> tr("local_details_discovery.peer_exchange_is_blocked_by_the_running",
                "Peer exchange is blocked by the running engine. The extension can still appear in handshakes.")
            view.pexAllowed -> tr("local_details_discovery.peer_exchange_is_allowed_for_this_transfer",
                "Peer exchange is allowed for this transfer.")
            else -> tr("local_details_discovery.peer_exchange_stopped_for_this_transfer", "Peer exchange: stopped for this transfer.")
        })
    }
}

internal fun localDiscoveryFeedback(outcome: LocalDiscoveryOutcome): String = when (outcome) {
    LocalDiscoveryOutcome.ENGINE_BLOCK -> tr("local_details_discovery.the_running_engine_blocks_peer_exchange_nothing",
        "The running engine blocks peer exchange. Nothing was changed.")
    LocalDiscoveryOutcome.APPLIED -> tr("local_details_discovery.peer_discovery_for_this_transfer_is_changed",
        "Peer discovery for this transfer is changed and saved.")
    LocalDiscoveryOutcome.APPLIED_NOT_SAVED ->
        tr("local_details_discovery.peer_discovery_for_this_transfer_is_changed_2",
            "Peer discovery for this transfer is changed, but saving it could not be confirmed. It may not be kept after a restart.")
    LocalDiscoveryOutcome.PRIVATE -> tr("local_details_discovery.a_private_torrent_uses_only_its_trackers",
        "A private torrent uses only its trackers, so DHT and peer exchange stay off. Nothing was changed.")
    LocalDiscoveryOutcome.UNCONFIRMED ->
        tr("local_details_discovery.the_engine_did_not_confirm_the_peer",
            "The engine did not confirm the peer discovery change. Refresh before another change; nothing was retried.")
    LocalDiscoveryOutcome.NOT_FOUND -> tr("common.this_transfer_is_no_longer_on_this_2",
        "This transfer is no longer on this device. Nothing was changed.")
}
