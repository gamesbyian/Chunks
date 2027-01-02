package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.l10n.tr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun ClientWakeSection(
    profileId: String, endpoint: String, open: Boolean, toggle: () -> Unit, connect: () -> Unit
) {
    val host = remember(endpoint) { ClientWake.localHost(endpoint) } ?: return
    val context = LocalContext.current.applicationContext
    var revision by remember(profileId) { mutableStateOf(0) }
    val saved by produceState<ClientWake.Saved?>(null, profileId, revision) {
        value = withContext(Dispatchers.IO) { ClientWake.load(context, profileId) }
    }
    val title = tr("client_wake.wake_computer", "Wake computer")
    val summary = if (saved == null) tr("client_wake.optional", "Optional · wake this computer from its local network")
        else tr("client_wake.configured", "Set up for this computer’s local network")
    ClientSettingsSection(title, summary, open, toggle) {
        val scope = rememberCoroutineScope()
        var job by remember(profileId, endpoint) { mutableStateOf<Job?>(null) }
        var edit by remember(profileId, endpoint, saved) { mutableStateOf(saved == null) }
        var address by remember(profileId, endpoint, saved) { mutableStateOf(saved?.address.orEmpty()) }
        var status by remember(profileId, endpoint) { mutableStateOf<String?>(null) }
        var sent by remember(profileId, endpoint) { mutableStateOf(false) }
        val grantNeeded = tr("client_wake.permission_needed",
            "Allow local network access before waking this computer.")
        val wrongNetwork = tr("client_wake.network_unavailable",
            "Join the computer’s local network, then try again.")
        val button = Modifier.fillMaxWidth().heightIn(min = 48.dp)
        if (edit) {
            Text(tr("client_wake.find_address",
                "Find the MAC address in the computer’s wired network settings. Turn on Wake-on-LAN on that computer."),
                style = MaterialTheme.typography.bodySmall)
            OutlinedTextField(address, { if (it.length <= 20) address = it },
                label = { Text(tr("client_wake.hardware_address", "Computer’s MAC address")) },
                singleLine = true, enabled = job == null, modifier = Modifier.fillMaxWidth())
            OutlinedButton(onClick = {
                if (job != null) return@OutlinedButton
                status = null
                sent = false
                val epoch = RemoteCredentialLock.capture()
                val reviewedAddress = address.trim()
                job = scope.launch {
                    try {
                        status = withContext(Dispatchers.IO) {
                            if (!context.canAccessLocalNetwork()) return@withContext grantNeeded
                            val path = ClientWake.path(context, host) ?: return@withContext wrongNetwork
                            val kept = synchronized(RemoteCredentialLock.monitor) {
                                RemoteCredentialLock.current(epoch) &&
                                    ClientWake.save(context, profileId, ClientWake.Saved(reviewedAddress, path.subnet.toString()))
                            }
                            if (kept) null else tr("client_wake.could_not_save", "The wake settings could not be saved.")
                        }
                        if (status == null) revision++
                    } finally { job = null }
                }
            }, enabled = ClientWake.mac(address) != null && job == null, modifier = button) { Text(tr("common.save", "Save")) }
        } else {
            OutlinedButton(onClick = {
                val reviewed = saved ?: return@OutlinedButton
                if (job != null) return@OutlinedButton
                val epoch = RemoteCredentialLock.capture()
                status = null
                sent = false
                job = scope.launch {
                    val running = coroutineContext[Job]
                    try {
                        sent = withContext(Dispatchers.IO) {
                            ClientWake.send(context, host, reviewed) {
                                running?.isActive == true && RemoteCredentialLock.current(epoch)
                            }
                        }
                        status = when {
                            sent -> tr("client_wake.sent", "Wake request sent. Connect when the computer has had time to start.")
                            !context.canAccessLocalNetwork() -> grantNeeded
                            else -> wrongNetwork
                        }
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        status = tr("client_wake.could_not_send", "Couldn’t send the wake request. Check your local network and try again.")
                    } finally { job = null }
                }
            }, enabled = job == null, modifier = button) { Text(title) }
            if (sent) OutlinedButton(connect, modifier = button) { Text(tr("client_wake.try_connecting", "Try connecting")) }
            if (job == null) {
                TextButton(onClick = { edit = true }) { Text(tr("client_wake.edit", "Edit wake settings")) }
                TextButton(onClick = {
                    job = scope.launch {
                        try {
                            val removed = withContext(Dispatchers.IO) { ClientWake.save(context, profileId, null) }
                            if (removed) {
                                sent = false
                                status = null
                                revision++
                            } else status = tr("client_wake.could_not_disable", "The wake settings could not be removed.")
                        } finally { job = null }
                    }
                }) { Text(tr("client_wake.disable", "Turn off wake")) }
            } else TextButton(onClick = {
                status = tr("client_wake.cancelled", "Stopped waiting. The wake request may already have been sent.")
                job?.cancel()
            }) { Text(tr("common.cancel", "Cancel")) }
        }
        status?.let { Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
        if (status == grantNeeded) ConnectionNetworkAccess()
    }
}
