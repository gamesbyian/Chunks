package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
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
import io.github.gamesbyian.chunks.l10n.tr

@Composable
internal fun ServerToolsEntry(profileId: String, label: String) {
    val policy = TransferPrivacyPolicyStore.revision
    val visibility = TransferPrivacyRuntime.visibilityRevision
    val lifecycle = TransferPrivacyRuntime.lifecycleRevision
    var open by remember(profileId, label, policy, visibility) { mutableStateOf(false) }
    OutlinedButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
        Text(tr("server_tools.server_tools", "Server tools"))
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
    val provider = if (monit) tr("server_tools.monit", "Monit") else tr("common.webdav", "WebDAV")
    val traffic = if (monit) WebTraffic.MONIT else WebTraffic.DAV_QUOTA
    val route = remember(traffic) { traffic.lease() }
    var routeRead by remember(route) { mutableStateOf(false) }
    var routeSummary by remember(route) { mutableStateOf<String?>(null) }
    LaunchedEffect(route) {
        routeSummary = withContext(Dispatchers.IO) {
            try {
                val tunnel = route.route()
                if (tunnel == null) tr("server_tools.direct_https", "Direct HTTPS")
                else tr("server_tools.required_proxy",
                    "Required {protocol} proxy · {hostAddress}:{port}",
                    tunnel.protocol, tunnel.endpoint.address.hostAddress, tunnel.endpoint.port)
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
    ReviewableAlertDialog(
        onDismissRequest = close,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text(tr("server_tools.server_tools", "Server tools")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(label + (account?.let { tr("common.account_3", " · Account {value}", it) } ?: ""))
                Text(tr("server_tools.use_a_separate_read_only_provider_login",
                    "Use a separate read-only provider login. Confirm the HTTPS address before sending credentials. Chunks does not " +
                    "save them. Plan traffic allowance is unknown. Service controls are unavailable."))
                OutlinedButton(enabled = !busy, onClick = {
                    address = ""
                    username = ""
                    password = ""
                    service = ""
                    report = null
                    monit = !monit
                }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text(if (monit) tr("server_tools.switch_to_webdav_quota", "Switch to WebDAV quota") else tr("server_tools.switch_to_monit_service_status",
                        "Switch to Monit service status"))
                }
                Text(if (monit) tr("server_tools.choose_a_check_on_monit_5_34",
                    "Choose a check on Monit 5.34.3 and enter its exact name. This does not verify the torrent account.")
                    else tr("server_tools.check_a_webdav_folder_its_quota_may",
                        "Check a WebDAV folder. Its quota may differ from your plan."))
                Text(tr("server_tools.web_proxy_setting", "Web proxy setting · {trafficLabel}", traffic.label))
                Text(if (!route.current() || (routeRead && routeSummary == null)) tr("server_tools.route_changed_or_unavailable_reopen_server_tools",
                    "Route changed or unavailable. Reopen Server tools.")
                    else routeSummary ?: tr("server_tools.checking_route", "Checking route…"), Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                OutlinedTextField(address, { address = it.take(2048); password = ""; report = null }, enabled = !busy,
                    singleLine = true, label = { Text(if (monit) tr("server_tools.monit_https_root", "Monit HTTPS root") else tr("common.https_folder_ending_in",
                        "HTTPS folder ending in /")) },
                    modifier = Modifier.fillMaxWidth())
                if (monit) MonitStatus.Check.entries.forEach { choice ->
                    OutlinedButton(onClick = {
                        kind = choice
                        report = null
                        service = ""
                    }, enabled = !busy && choice != kind, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                        Text(if (choice == kind) tr("server_tools.selected", "{choice} · selected", choice) else choice.name)
                    }
                }
                if (monit) OutlinedTextField(service, { service = it.take(129); report = null }, enabled = !busy,
                    singleLine = true, label = { Text(tr("server_tools.monit_name", "Monit {kind} name", kind)) }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(username, { username = it.take(128); password = ""; report = null }, enabled = !busy,
                    singleLine = true, label = { Text(tr("server_tools.username", "{provider} username", provider)) }, modifier = Modifier.fillMaxWidth())
                SecurePasswordInput(password, { password = it.take(512); report = null }, enabled = !busy, label = tr("server_tools.password",
                    "{provider} password",
                    provider), modifier = Modifier.fillMaxWidth())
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
                        report = tr("server_tools.checking", "Checking {provider}…", provider)
                        scope.launch {
                            try {
                                val observation = withContext(Dispatchers.IO) {
                                    val job = currentCoroutineContext()
                                    val valid = { job.isActive && active() && route.current() }
                                    check(valid())
                                    if (monitor) MonitStatus(reviewedRoute = route).read(endpoint, process, user, secret, check, valid)
                                    else {
                                        val place = requireNotNull(WebDavPlace.review(endpoint, user, secret))
                                        val quota = WebDavDelivery(WebTraffic.DAV_QUOTA, route).quota(place, valid)
                                        tr("server_tools.provider_report_for_used_available",
                                            "Provider report for {collection}\nUsed: {used}\nAvailable: {available}",
                                            place.collection, quota.used?.let { tr("common.bytes",
                                            "{value} bytes",
                                            it) } ?: tr("common.unknown",
                                            "unknown"), quota.available?.let { tr("common.bytes", "{value} bytes", it) } ?: tr("common.unknown", "unknown"))
                                    }
                                }
                                if (active() && route.current()) report = tr("server_tools.responded_at",
                                    "{provider} responded at {getDateTimeInstanceFormat}.\n{observation}",
                                    provider, DateFormat.getDateTimeInstance().format(Date()), observation)
                            } catch (cancel: CancellationException) {
                                throw cancel
                            } catch (_: Exception) {
                                report = if (monitor) tr("server_tools.service_status_unknown_check_the_monit_version",
                                    "Service status unknown. Check the Monit version, HTTPS root, exact check name and read-only " +
                                    "login.")
                                    else tr("server_tools.could_not_confirm_access_to_this_folder",
                                        "Could not confirm access to this folder. Check the address, connection and read permission. " +
                                        "Quota unknown.")
                            } finally {
                                if (!route.current()) report = tr("server_tools.route_changed_reopen_server_tools_for_a",
                                    "Route changed. Reopen Server tools for a fresh check.")
                                busy = false
                            }
                        }
                    }
                }, enabled = !busy && address.isNotBlank() && username.isNotBlank() && password.isNotEmpty() &&
                    ready && (!monit || service.isNotBlank()), modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text(if (monit) tr("server_tools.check_monit", "Check Monit {kind}", kind) else tr("server_tools.check_webdav_quota", "Check WebDAV quota"))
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
                        Text(tr("server_tools.copy_result", "Copy {provider} result", provider))
                    }
                }
            }
        },
        confirmButton = {
            OutlinedButton(onClick = close, modifier = Modifier.heightIn(min = 48.dp)) { Text(if (busy) tr("common.cancel", "Cancel") else tr("common.back",
                "Back")) }
        }
    )
}
