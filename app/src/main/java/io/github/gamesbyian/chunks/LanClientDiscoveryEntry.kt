package io.github.gamesbyian.chunks

import android.Manifest
import android.net.ConnectivityManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import io.github.gamesbyian.chunks.l10n.tr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

@Composable
internal fun LanClientDiscoveryEntry(
    enabled: Boolean, saved: List<RememberedRemoteProtocolProfiles.Profile>, openManual: () -> Unit,
    select: (LanClientCandidate) -> Unit
) {
    if (Build.VERSION.SDK_INT < 34) return
    var open by remember { mutableStateOf(false) }
    OutlinedButton({ open = true }, enabled = enabled, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
        Text(tr("lan_client_discovery.find_clients", "Find clients on my network"))
    }
    if (open) LanClientDiscoveryDialog(saved, close = { open = false }, manual = {
        open = false
        openManual()
    }) { candidate ->
        open = false
        select(candidate)
    }
}

@androidx.annotation.RequiresApi(34)
@Composable
private fun LanClientDiscoveryDialog(
    saved: List<RememberedRemoteProtocolProfiles.Profile>, close: () -> Unit, manual: () -> Unit,
    select: (LanClientCandidate) -> Unit
) {
    val context = LocalContext.current
    val connectivity = remember(context) { context.getSystemService(ConnectivityManager::class.java) }
    var request by remember { mutableIntStateOf(0) }
    var candidates by remember { mutableStateOf(emptyList<LanClientCandidate>()) }
    var network by remember { mutableStateOf<android.net.Network?>(null) }
    var working by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    var selected by remember { mutableStateOf<LanClientCandidate?>(null) }
    val changed = tr("lan_client_discovery.network_changed", "Your network changed. Search again to see clients on this network.")
    val noPermission = tr("lan_client_discovery.permission_denied",
        "Android needs permission to look for clients nearby. You can allow access or enter your client’s address.")
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        if (allowed) request++ else problem = noPermission
    }
    fun scan() {
        problem = null
        selected = null
        candidates = emptyList()
        if (context.canAccessLocalNetwork()) request++
        else permission.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        if (request != 0) {
            request = 0
            candidates = emptyList()
            selected = null
            working = false
            network = null
            problem = tr("lan_client_discovery.search_paused", "Search again when you’re ready.")
        }
    }
    LaunchedEffect(request) {
        if (request == 0) return@LaunchedEffect
        val manager = connectivity
        val direct = manager?.currentDirectLan()
        if (manager == null || direct == null) {
            problem = tr("lan_client_discovery.no_network",
                "Join the same Wi-Fi or wired network as your client, then try again. You can also enter its address.")
            return@LaunchedEffect
        }
        network = direct
        working = true
        try {
            withTimeoutOrNull(12_000) { advertisedLanClients(context, manager, direct).collect { candidates = it } }
            if (manager.currentDirectLan() != direct) {
                candidates = emptyList()
                problem = changed
            } else if (candidates.isEmpty()) {
                problem = tr("lan_client_discovery.empty",
                    "No clients announced themselves. You can enter your client’s address to connect.")
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            candidates = emptyList()
            problem = when {
                !context.canAccessLocalNetwork() -> noPermission
                manager.currentDirectLan() != direct -> changed
                else -> tr("lan_client_discovery.unavailable",
                    "Android couldn’t finish looking for clients. Try again or enter your client’s address.")
            }
        } finally {
            working = false
        }
        // A result is a short-lived suggestion, not a saved address.
        if (candidates.isNotEmpty()) {
            delay(20_000)
            candidates = emptyList()
            selected = null
            problem = tr("lan_client_discovery.expired", "These results expired. Search again or enter your client’s address.")
        }
    }
    val choice = selected?.takeIf { it in candidates }
    val endpointSaved = choice?.let { candidate ->
        saved.any {
            it.backend == candidate.kind && RemoteProtocolConnect.normalizeEndpoint(it.backend, it.credentials.endpoint) ==
                RemoteProtocolConnect.normalizeEndpoint(candidate.kind, candidate.endpoint.toString())
        }
    } == true
    ChunksModal(tr("lan_client_discovery.find_clients", "Find clients on my network"), close, tall = false, footer = {
        when {
            endpointSaved || working && choice == null -> OutlinedButton(close,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(tr("common.cancel", "Cancel")) }
            choice != null -> ModalActions(tr("common.cancel", "Cancel"), close,
                tr("lan_client_discovery.review_connection", "Review connection"), true) {
                if (network != null && connectivity?.currentDirectLan() == network && context.canAccessLocalNetwork()) select(choice)
                else {
                    candidates = emptyList()
                    selected = null
                    problem = changed
                }
            }
            else -> ModalActions(tr("common.cancel", "Cancel"), close,
                if (request == 0) tr("lan_client_discovery.look_for_clients", "Look for clients")
                else tr("lan_client_discovery.search_again", "Search again"), true, ::scan)
        }
    }) { place ->
        Column(place.verticalScroll(rememberScrollState()).padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (request == 0 && problem == null) Text(tr("lan_client_discovery.scope",
                "Look for torrent clients that announce themselves on your Wi-Fi or wired network. Choose a client before signing in."))
            val status = problem ?: if (working) tr("lan_client_discovery.looking", "Looking for clients nearby…") else null
            status?.let { Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
            for (candidate in candidates) {
                val label = tr("lan_client_discovery.candidate", "{name} · {client} · {host}:{port}",
                    candidate.name, candidate.clientName, candidate.endpoint.host, candidate.endpoint.port)
                androidx.compose.material3.FilterChip(choice == candidate, { selected = candidate }, { Text(label) })
            }
            if (endpointSaved) Text(tr("lan_client_discovery.already_saved",
                "This address is already saved. Open the client from Connections."), style = MaterialTheme.typography.bodySmall)
            if (!working) OutlinedButton(manual, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(tr("lan_client_discovery.enter_address", "Enter an address"))
            }
        }
    }
}
