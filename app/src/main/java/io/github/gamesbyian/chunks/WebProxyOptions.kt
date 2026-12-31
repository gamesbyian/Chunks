package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

@Composable
internal fun WebProxyOptions() {
    var open by remember { mutableStateOf(false) }
    val button = Modifier.heightIn(min = 48.dp)
    OutlinedButton({ open = !open }, button) { Text(if (open) tr("web_proxy_options.hide_web_proxy_settings", "Hide web proxy settings") else tr("web_proxy_options.web_proxies",
        "Web proxies…")) }
    if (!open) return
    Text(tr("web_proxy_options.set_a_separate_http_connect_or_socks5",
        "Set a separate HTTP CONNECT or SOCKS5 proxy for each group. Only listed HTTPS or SFTP hosts can connect through a configured " +
        "proxy. Use trusted IPv4 addresses. The proxy sees the destination address and may see the host name. TLS or the SSH key pin " +
        "still checks the host. No DNS lookup. Unlisted hosts and redirects are blocked."))
    Text(tr("web_proxy_options.these_settings_do_not_cover_peer_traffic",
        "These settings do not cover peer traffic, browser handoffs or remote client control. Set a remote client's proxy when " +
        "connecting to it, under Proxy for this client. Changes apply to new requests. Reopen the affected screen or restart Chunks " +
        "to refresh existing connections."))
    Text(tr("web_proxy_options.each_override_follows_its_named_group_until",
        "Each override follows its named group until you set a separate proxy. WebDAV sources and separately reopened history use " +
        "WebDAV. Atom snapshots, remote copy destinations and quota checks each have an override. Searches through imported indexers " +
        "use Torznab searches. Prowlarr connection checks have a separate setting."))
    WebTraffic.entries.forEach { traffic -> key(traffic) { WebRouteEditor(traffic) } }
}

@Composable
private fun WebRouteEditor(traffic: WebTraffic) {
    val scope = rememberCoroutineScope()
    val button = Modifier.heightIn(min = 48.dp)
    var saved by remember { mutableStateOf<String?>(null) }
    var lease by remember { mutableStateOf<WebTraffic.Lease?>(null) }
    var editing by remember { mutableStateOf(false) }
    var draft by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(true) }
    var message by remember { mutableStateOf("") }
    LaunchedEffect(traffic) {
        lease = traffic.lease()
        saved = withContext(Dispatchers.IO) {
            try { traffic.raw() }
            catch (_: java.io.IOException) { null }
            catch (_: IllegalArgumentException) { null }
            catch (_: SecurityException) { null }
        }
        busy = false
    }
    val current = saved
    Text(traffic.label + " · " + when {
        busy -> tr("common.checking", "Checking…")
        current == null -> tr("web_proxy_options.settings_unavailable", "Settings unavailable")
        current.isEmpty() -> traffic.parent?.let { "Uses ${it.label}" } ?: tr("web_proxy_options.default_route", "Default route")
        " via " in current -> tr("web_proxy_options.per_host_proxies_required", "Per-host proxies required")
        current.startsWith("socks5://") -> tr("web_proxy_options.socks5_required", "SOCKS5 required")
        else -> tr("web_proxy_options.http_connect_required", "HTTP CONNECT required")
    })
    if (current == null) return
    fun save(value: String) {
        if (busy || current != saved) return
        busy = true
        scope.launch {
            val confirmed = withContext(Dispatchers.IO) {
                synchronized(traffic) { if (traffic.save(current, value)) traffic.lease() else null }
            }
            val ok = confirmed != null
            if (ok) {
                lease = confirmed
                saved = value
                editing = false
            }
            message = if (ok) tr("web_proxy_options.route_saved", "Route saved.") else tr("web_proxy_options.could_not_verify_the_route_check_the",
                "Could not verify the route. Check the addresses and reopen settings.")
            busy = false
        }
    }
    val reviewed = lease
    if (!busy && !editing && current.isNotEmpty() && reviewed != null && reviewed.current() &&
        remember(current) { runCatching { traffic.parse(current) }.isSuccess }) {
        val foreground = io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime.lifecycleRevision
        val clipboard = rememberInformationClipboard(reviewed, sensitive = true) {
            !busy && !editing && lease === reviewed && reviewed.current() && current == saved &&
                foreground == io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime.lifecycleRevision
        }
        OutlinedButton({ clipboard.copy(current) }, button) { Text(tr("web_proxy_options.copy_saved_proxy_and_host_mappings_for",
            "Copy saved proxy and host mappings for {trafficLabel}",
            traffic.label)) }
    }
    if (editing) {
        val port = if (traffic == WebTraffic.SFTP) 22 else 443
        Text(tr("web_proxy_options.first_line_ipv4_port_for_http_connect",
            "First line · IPv4:port for HTTP CONNECT or socks5://127.0.0.1:1080 for SOCKS5 with your own address and port. Then one " +
            "host=public IPv4 per line. Do not enter passwords here. A proxy that needs a sign-in has its own fields below."))
        if (traffic.supportsHostRoutes) Text(tr("web_proxy_options.to_use_a_different_proxy_for_one",
            "To use a different proxy for one host, append via and its endpoint on that line. For example, " +
            "index.example=93.184.216.34 via socks5://127.0.0.1:1080. Each listed host uses its own route, including on redirects. " +
            "The test uses the first host’s route."))
        OutlinedTextField(draft, { draft = it.take(8193) }, enabled = !busy, minLines = 3,
            label = { Text(traffic.label) }, placeholder = { Text(tr("web_proxy_options.127_0_0_1_8080_feeds_example",
                "127.0.0.1:8080\nfeeds.example.org=93.184.216.34")) })
        val proxies = remember(draft) { runCatching { traffic.parse(draft).proxies }.getOrDefault(emptyList()) }
        ProxySignInSection(proxies, !busy)
        ResponsiveActionGroup(maxColumns = 2) { place ->
            OutlinedButton({
                val tested = draft
                busy = true
                scope.launch {
                    val accepted = withContext(Dispatchers.IO) {
                        try {
                            traffic.parse(tested).probe(port)
                            true
                        } catch (_: java.io.IOException) { false }
                          catch (_: IllegalArgumentException) { false }
                          catch (_: SecurityException) { false }
                    }
                    message = if (accepted) tr("web_proxy_options.proxy_accepted_the_tunnel_server_identity_and",
                        "Proxy accepted the tunnel. Server identity and credentials were not tested.")
                        else tr("web_proxy_options.tunnel_not_confirmed_check_the_route_and",
                            "Tunnel not confirmed. Check the route and proxy permissions.")
                    busy = false
                }
            }, place, enabled = !busy && draft.isNotBlank()) { Text(tr("web_proxy_options.test_tunnel_to_first_address_on_port",
                "Test tunnel to first address on port {port}",
                port)) }
            OutlinedButton({ save(draft.trim()) }, place, enabled = !busy && draft.isNotBlank()) {
                Text(tr("web_proxy_options.require_this_proxy", "Require this proxy"))
            }
            if (current.isNotEmpty()) OutlinedButton({ save("") }, place, enabled = !busy) {
                Text(traffic.parent?.let { tr("web_proxy_options.remove_override_and_use_routing_including_direct",
                    "Remove override and use {label} routing, including direct if allowed",
                    it.label) } ?: tr("web_proxy_options.remove_proxy_and_allow_default_routing",
                    "Remove proxy and allow default routing"))
            }
            OutlinedButton({ editing = false; draft = "" }, place, enabled = !busy) { Text(tr("common.cancel", "Cancel")) }
        }
    } else OutlinedButton({ draft = current; editing = true }, button, enabled = !busy) {
        Text(tr("web_proxy_options.edit_route_for", "Edit route for {trafficLabel}", traffic.label))
    }
    if (message.isNotEmpty()) Text(message)
}
