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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.model.Units
import io.github.gamesbyian.chunks.privacy.ProtocolTransferPrivacyGate
import io.github.gamesbyian.chunks.privacy.RemoteTransferPrivacyGate
import io.github.gamesbyian.chunks.privacy.RemoteTransferPrivacyScope
import io.github.gamesbyian.chunks.rpc.EffectiveBandwidth
import io.github.gamesbyian.chunks.rpc.NativeBandwidth
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.rpc.RemoteReadAuthEvidence
import io.github.gamesbyian.chunks.rpc.RemoteTorrentClients
import io.github.gamesbyian.chunks.rpc.TransmissionClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

@Composable
internal fun RTorrentBandwidthSettingsEntry(
    label: String, profileId: String?, remote: RTorrentRemote
) {
    val accountScope = remote.addAccountScope()
    val identity = EnvironmentSnapshots.serverIdOfAliasScope(accountScope) ?: return
    if ((profileId != null && profileId != identity.value) ||
        remote.readAuthenticationEvidence() != RemoteReadAuthEvidence.READ_CHALLENGE_ACCEPTED) return
    val privacyScope = RemoteTransferPrivacyScope.fromAuthenticatedAliasScope(accountScope) ?: return
    var opened by remember(privacyScope, remote) { mutableStateOf(false) }
    BandwidthSettingsToggle(opened) { opened = !opened }
    if (opened) RemoteTransferPrivacyGate(privacyScope, onBack = { opened = false }, controlsInContent = true) {
        NativeBandwidthSettings(label, "rTorrent", identity) {
            remote.nativeBandwidth()?.let(::configuredBandwidthLines)
        }
    }
}

@Composable
internal fun ProtocolBandwidthSettingsEntry(profile: RememberedRemoteProtocolProfiles.Profile) {
    val privacyScope = CombinedReadOnlyProtocolAdmission.privacyScope(
        profile.backend, profile.id, profile.lastVerifiedAtMillis) ?: return
    val kind = when (profile.backend) {
        RemoteBackendKind.TRANSMISSION -> "Transmission"
        RemoteBackendKind.QBITTORRENT -> "qBittorrent"
        RemoteBackendKind.DELUGE -> "Deluge"
        RemoteBackendKind.RTORRENT -> return
    }
    var opened by remember(profile) { mutableStateOf(false) }
    BandwidthSettingsToggle(opened) { opened = !opened }
    if (opened) ProtocolTransferPrivacyGate(privacyScope, kind, onBack = { opened = false }, controlsInContent = true) {
        NativeBandwidthSettings(profile.label, kind, EnvironmentId(profile.id)) {
            if (profile.backend == RemoteBackendKind.TRANSMISSION) {
                TransmissionClient(profile.credentials).authenticatedNativeBandwidth()?.let(::configuredBandwidthLines)
            } else {
                val client = RemoteTorrentClients.create(profile.backend, profile.credentials, profile.delugeDaemonHostId)
                // qBittorrent's configured rates are corroborated against its effective ones. A
                // client that refuses that read can still report the active mode's effective rates.
                client.nativeBandwidth()?.let(::configuredBandwidthLines)
                    ?: if (profile.backend == RemoteBackendKind.QBITTORRENT)
                        client.effectiveBandwidth()?.let(::effectiveBandwidthLines) else null
            }
        }
    }
}

@Composable
private fun BandwidthSettingsToggle(opened: Boolean, onToggle: () -> Unit) {
    OutlinedButton(onClick = onToggle, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
        Text(if (opened) "Close client settings" else "Client settings")
    }
}

@Composable
private fun NativeBandwidthSettings(
    label: String, kind: String, identity: EnvironmentId?, load: suspend () -> List<String>?
) {
    var refresh by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(true) }
    var values by remember { mutableStateOf<List<String>?>(null) }
    LaunchedEffect(refresh) {
        loading = true
        values = null
        try {
            values = withTimeoutOrNull(45_000) { load() }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // The response may contain private endpoint or account information.
            values = null
        } finally {
            loading = false
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        EnvironmentBadge(label, server = true, environment = identity)
        Text("$kind · Speed & bandwidth", style = MaterialTheme.typography.titleMedium)
        Text(when {
            loading -> "Reading this client's bandwidth limits…"
            values != null -> "Read-only limits confirmed by this client."
            else -> "Could not confirm bandwidth limits for this client."
        }, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        values.orEmpty().forEach { Text(it) }
        OutlinedButton(onClick = { loading = true; refresh++ }, enabled = !loading,
            modifier = Modifier.heightIn(min = 48.dp)) { Text("Refresh bandwidth limits") }
    }
}

private fun rate(bytes: Long): String = "${Units.bytes(bytes)}/s"

private fun configuredBandwidthLines(value: NativeBandwidth): List<String> = buildList {
    fun limit(label: String, limit: NativeBandwidth.Limit): String = when {
        limit.enabled -> "$label limit · ${rate(limit.bytesPerSecond)}"
        limit.bytesPerSecond > 0 -> "$label limit off · saved ${rate(limit.bytesPerSecond)}"
        else -> "$label limit off"
    }
    add(limit("Download", value.download))
    add(limit("Upload", value.upload))
    value.alternate?.let {
        add(if (it.enabled) "Alternative limits active" else "Alternative limits inactive")
        fun alternate(bytes: Long) = if (it.zeroIsUnlimited && bytes == 0L) "Unlimited" else rate(bytes)
        add("Alternative download · ${alternate(it.downloadBytesPerSecond)}")
        add("Alternative upload · ${alternate(it.uploadBytesPerSecond)}")
    }
}

private fun effectiveBandwidthLines(value: EffectiveBandwidth): List<String> = listOf(
    if (value.alternateMode) "Alternative limits active" else "Normal limits active",
    "Effective download · ${effectiveRate(value.downloadBytesPerSecond)}",
    "Effective upload · ${effectiveRate(value.uploadBytesPerSecond)}",
    "Saved limits for the inactive mode are unavailable from this client."
)

private fun effectiveRate(bytes: Long): String = if (bytes == 0L) "Unlimited" else rate(bytes)
