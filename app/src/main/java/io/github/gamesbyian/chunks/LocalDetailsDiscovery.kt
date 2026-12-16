package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
    var expanded by rememberSaveable(infoHash) { mutableStateOf(false) }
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
    OutlinedButton(onClick = { expanded = !expanded },
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .testTag(ChunksSemantics.DETAILS_LOCAL_DISCOVERY)
            .semantics { stateDescription = if (expanded) "Expanded" else "Collapsed" }) {
        Text(if (expanded) "Hide peer discovery" else "Peer discovery…")
    }
    if (!expanded) return
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for (line in localDiscoveryLines(view)) Text(line, style = MaterialTheme.typography.bodySmall)
        val current = view ?: return@Column
        val open = current.privateTorrent == false
        fun apply(dht: Boolean = current.dhtAllowed, pex: Boolean = current.pexAllowed, lsd: Boolean = current.lsdAllowed) {
            change { port ->
                if (owner != null && port.verifiedDiscovery(owner) != current)
                    "The registration or discovery settings changed. Refresh before making a change."
                else localDiscoveryFeedback(port.setDiscovery(owner?.identity?.legacyLocator() ?: infoHash,
                    dht, pex, lsd, current))
            }
        }
        OutlinedButton(
            onClick = { apply(dht = !current.dhtAllowed) },
            enabled = !locked && (open || current.dhtAllowed),
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .testTag(ChunksSemantics.DETAILS_LOCAL_DISCOVERY_DHT)
                .semantics { stateDescription = if (current.dhtAllowed) "Allowed" else "Stopped" }
        ) { Text(if (current.dhtAllowed) "Stop DHT for this transfer" else "Allow DHT for this transfer") }
        OutlinedButton(
            onClick = { apply(pex = !current.pexAllowed) },
            enabled = !locked && ((open && !current.engineBlocksPex) || current.pexAllowed),
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .testTag(ChunksSemantics.DETAILS_LOCAL_DISCOVERY_PEX)
                .semantics { stateDescription = if (current.pexAllowed) "Allowed" else "Stopped" }
        ) { Text(if (current.pexAllowed) "Stop peer exchange for this transfer" else "Allow peer exchange for this transfer") }
        OutlinedButton(
            onClick = { apply(lsd = !current.lsdAllowed) },
            enabled = !locked && (open || current.lsdAllowed),
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .testTag(ChunksSemantics.DETAILS_LOCAL_DISCOVERY_LSD)
                .semantics { stateDescription = if (current.lsdAllowed) "Inherit device setting" else "Blocked" }
        ) { Text(if (current.lsdAllowed) "Block local network announcements" else "Use device setting for local announcements") }
    }
}

internal fun localDiscoveryLines(view: LocalTransferDiscovery?): List<String> {
    val explain = "DHT finds peers without a tracker. Peer exchange learns peers from connected peers. " +
        "Local announcements share a torrent identifier with the nearby network. Changes apply to future " +
        "announcements and connections. They do not hide your address or turn on device discovery."
    if (view == null) return listOf(explain, "Peer discovery could not be read. The local engine may not be running.")
    return buildList {
        add(explain)
        add(when (view.engineLsd) {
            false -> "Local peer discovery is off for this device."
            true -> "Local peer discovery is on for this device."
            null -> "The device setting for local peer discovery could not be confirmed."
        })
        add(if (!view.lsdAllowed) "Local network announcements are blocked for this transfer."
            else "Local announcements follow the device setting and torrent privacy rules.")
        if (view.privateTorrent != false) {
            add(if (view.privateTorrent == true) "This is a private torrent: it uses only its trackers. DHT and peer " +
                "exchange are never used for it." else "This transfer's file information has not arrived yet, so DHT " +
                "and peer exchange cannot be allowed here.")
            return@buildList
        }
        add(when {
            !view.dhtAllowed -> "DHT: stopped for this transfer."
            view.dhtInForce && view.fallbackOnly == true ->
                "DHT is allowed as fallback. A verified tracker suppresses DHT announces."
            view.dhtInForce && view.fallbackOnly == null -> "DHT is allowed. Tracker fallback policy is unavailable."
            view.dhtInForce -> "DHT is allowed by this transfer and the running engine."
            else -> "DHT: allowed for this transfer, but DHT is off for this device, so it is not in use."
        })
        add(when {
            view.engineBlocksPex -> "Peer exchange is blocked by the running engine. The extension can still appear in handshakes."
            view.pexAllowed -> "Peer exchange is allowed for this transfer."
            else -> "Peer exchange: stopped for this transfer."
        })
    }
}

internal fun localDiscoveryFeedback(outcome: LocalDiscoveryOutcome): String = when (outcome) {
    LocalDiscoveryOutcome.ENGINE_BLOCK -> "The running engine blocks peer exchange. Nothing was changed."
    LocalDiscoveryOutcome.APPLIED -> "Peer discovery for this transfer is changed and saved."
    LocalDiscoveryOutcome.APPLIED_NOT_SAVED ->
        "Peer discovery for this transfer is changed, but saving it could not be confirmed. It may not be kept after a restart."
    LocalDiscoveryOutcome.PRIVATE -> "A private torrent uses only its trackers, so DHT and peer exchange stay off. Nothing was changed."
    LocalDiscoveryOutcome.UNCONFIRMED ->
        "The engine did not confirm the peer discovery change. Refresh before another change; nothing was retried."
    LocalDiscoveryOutcome.NOT_FOUND -> "This transfer is no longer on this device. Nothing was changed."
}
