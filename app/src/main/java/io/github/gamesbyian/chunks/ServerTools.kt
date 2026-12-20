package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.storage.WebDavDelivery
import io.github.gamesbyian.chunks.storage.WebDavPlace
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.runtime.key
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.CancellationException

@Composable
internal fun ServerToolsEntry(profileId: String, label: String) {
    val policy = TransferPrivacyPolicyStore.revision
    val visibility = TransferPrivacyRuntime.visibilityRevision
    val lifecycle = TransferPrivacyRuntime.lifecycleRevision
    var open by remember(profileId, label, policy, visibility, lifecycle) { mutableStateOf(false) }
    OutlinedButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
        Text("Server tools")
    }
    if (open) key(profileId, label, policy, visibility, lifecycle) {
        ServerToolsDialog(label, protocolAccountReference(profileId), {
            policy == TransferPrivacyPolicyStore.revision && visibility == TransferPrivacyRuntime.visibilityRevision &&
                lifecycle == TransferPrivacyRuntime.lifecycleRevision
        }) { open = false }
    }
}

@Composable
private fun ServerToolsDialog(label: String, account: String?, current: () -> Boolean, close: () -> Unit) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    var monit by remember { mutableStateOf(false) }
    var kind by remember { mutableStateOf(MonitStatus.Check.Process) }
    var service by remember { mutableStateOf("") }
    val provider = if (monit) "Monit" else "WebDAV"
    val traffic = if (monit) WebTraffic.LINKS else WebTraffic.DELIVERY
    val route = remember(traffic) { traffic.lease() }
    var routeRead by remember(route) { mutableStateOf(false) }
    var routeSummary by remember(route) { mutableStateOf<String?>(null) }
    LaunchedEffect(route) {
        routeSummary = withContext(Dispatchers.IO) {
            try {
                val tunnel = route.route()
                if (tunnel == null) "Direct HTTPS"
                else "Required HTTP CONNECT proxy · ${tunnel.endpoint.address.hostAddress}:${tunnel.endpoint.port}"
            } catch (_: java.net.UnknownHostException) {
                null
            }
        }
        routeRead = true
    }
    val ready = routeSummary != null && route.current()
    var address by remember { mutableStateOf("") }
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var report by remember { mutableStateOf<String?>(null) }
    fun active() = current() && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
    AlertDialog(
        onDismissRequest = close,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text("Server tools") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(label + (account?.let { " · Account $it" } ?: ""))
                Text("Use a separate read-only provider login. Confirm the HTTPS address before sending credentials. Chunks does not save them. Plan traffic allowance is unknown. Service controls are unavailable.")
                OutlinedButton(enabled = !busy, onClick = {
                    address = ""
                    username = ""
                    password = ""
                    service = ""
                    report = null
                    monit = !monit
                }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text(if (monit) "Switch to WebDAV quota" else "Switch to Monit service status")
                }
                Text(if (monit) "Choose a check on Monit 5.34.3 and enter its exact name. This does not verify the torrent account."
                    else "Check a WebDAV folder. Its quota may differ from your plan.")
                Text("Web proxy setting · ${traffic.label}")
                Text(if (!route.current() || (routeRead && routeSummary == null)) "Route changed or unavailable. Reopen Server tools."
                    else routeSummary ?: "Checking route…", Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                OutlinedTextField(address, { address = it.take(2048); password = ""; report = null }, enabled = !busy,
                    singleLine = true, label = { Text(if (monit) "Monit HTTPS root" else "HTTPS folder ending in /") },
                    modifier = Modifier.fillMaxWidth())
                if (monit) MonitStatus.Check.entries.forEach { choice ->
                    OutlinedButton(onClick = {
                        kind = choice
                        report = null
                        service = ""
                    }, enabled = !busy && choice != kind, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                        Text(if (choice == kind) "$choice · selected" else choice.name)
                    }
                }
                if (monit) OutlinedTextField(service, { service = it.take(129); report = null }, enabled = !busy,
                    singleLine = true, label = { Text("Monit $kind name") }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(username, { username = it.take(128); password = ""; report = null }, enabled = !busy,
                    singleLine = true, label = { Text("$provider username") }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(password, { password = it.take(512); report = null }, enabled = !busy,
                    singleLine = true, label = { Text("$provider password") }, modifier = Modifier.fillMaxWidth(),
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                OutlinedButton(onClick = {
                    if (!busy && active() && ready && route.current()) {
                        val secret = password
                        val endpoint = address
                        val user = username
                        val process = service
                        val monitor = monit
                        val check = kind
                        password = ""
                        busy = true
                        report = "Checking $provider…"
                        scope.launch {
                            try {
                                val observation = withContext(Dispatchers.IO) {
                                    val job = currentCoroutineContext()
                                    val valid = { job.isActive && active() && route.current() }
                                    check(valid())
                                    if (monitor) MonitStatus().read(endpoint, process, user, secret, check, valid)
                                    else {
                                        val place = requireNotNull(WebDavPlace.review(endpoint, user, secret))
                                        val quota = WebDavDelivery().quota(place, valid)
                                        "Provider report for ${place.collection}\nUsed: ${quota.used?.let { "$it bytes" } ?: "unknown"}" +
                                            "\nAvailable: ${quota.available?.let { "$it bytes" } ?: "unknown"}"
                                    }
                                }
                                if (active() && route.current()) report = "$provider responded at ${DateFormat.getDateTimeInstance().format(Date())}.\n$observation"
                            } catch (cancel: CancellationException) {
                                throw cancel
                            } catch (_: Exception) {
                                report = if (monitor) "Service status unknown. Check the Monit version, HTTPS root, exact check name and read-only login."
                                    else "Could not confirm access to this folder. Check the address, connection and read permission. Quota unknown."
                            } finally {
                                if (!route.current()) report = "Route changed. Reopen Server tools for a fresh check."
                                busy = false
                            }
                        }
                    }
                }, enabled = !busy && address.isNotBlank() && username.isNotBlank() && password.isNotEmpty() &&
                    ready && (!monit || service.isNotBlank()), modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text(if (monit) "Check Monit $kind" else "Check WebDAV quota")
                }
                report?.let { text ->
                    val clipboard = rememberInformationClipboard(text, sensitive = true) {
                        active() && report == text && !busy
                    }
                    SelectableInformation(clipboard) {
                        Text(text, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    }
                    if (!busy) OutlinedButton(onClick = { clipboard.copy(text) },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                        Text("Copy $provider result")
                    }
                }
            }
        },
        confirmButton = {
            OutlinedButton(onClick = close, modifier = Modifier.heightIn(min = 48.dp)) { Text(if (busy) "Cancel" else "Back") }
        }
    )
}
