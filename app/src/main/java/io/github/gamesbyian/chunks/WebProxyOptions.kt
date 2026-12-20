package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun WebProxyOptions() {
    var open by remember { mutableStateOf(false) }
    val button = Modifier.heightIn(min = 48.dp)
    OutlinedButton({ open = !open }, button) { Text(if (open) "Hide web proxy settings" else "Web proxies…") }
    if (!open) return
    Text("Set a separate HTTP CONNECT proxy for each group. Only HTTPS requests to listed hosts can connect. " +
        "Use trusted IPv4 addresses. The proxy sees the destination address and may see the host name. " +
        "TLS still checks the host. No proxy sign-in or DNS lookup. Unlisted hosts and redirects are blocked.")
    Text("These settings do not cover peer traffic, SFTP, browser handoffs or remote client control. " +
        "Changes apply to new requests. Reopen the affected screen or restart Chunks to refresh existing connections.")
    WebTraffic.entries.forEach { traffic -> key(traffic) { WebRouteEditor(traffic) } }
}

@Composable
private fun WebRouteEditor(traffic: WebTraffic) {
    val scope = rememberCoroutineScope()
    val button = Modifier.heightIn(min = 48.dp)
    var saved by remember { mutableStateOf<String?>(null) }
    var editing by remember { mutableStateOf(false) }
    var draft by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(true) }
    var message by remember { mutableStateOf("") }
    LaunchedEffect(traffic) {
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
        busy -> "Checking…"
        current == null -> "Settings unavailable"
        current.isEmpty() -> "Default route"
        else -> "Proxy required"
    })
    if (current == null) return
    fun save(value: String) {
        if (busy || current != saved) return
        busy = true
        scope.launch {
            val ok = withContext(Dispatchers.IO) { traffic.save(current, value) }
            if (ok) {
                saved = value
                editing = false
            }
            message = if (ok) "Route saved." else "Could not verify the route. Check the addresses and reopen settings."
            busy = false
        }
    }
    if (editing) {
        Text("First line · proxy IPv4:port. Then one host=public IPv4 per line. Do not enter URLs, passwords or tokens.")
        OutlinedTextField(draft, { draft = it.take(8193) }, enabled = !busy, minLines = 3,
            label = { Text(traffic.label) }, placeholder = { Text("127.0.0.1:8080\nfeeds.example.org=93.184.216.34") })
        OutlinedButton({
            val tested = draft
            busy = true
            scope.launch {
                val accepted = withContext(Dispatchers.IO) {
                    try {
                        WebProxyRoute.parse(tested).probe()
                        true
                    } catch (_: java.io.IOException) { false }
                      catch (_: IllegalArgumentException) { false }
                      catch (_: SecurityException) { false }
                }
                message = if (accepted) "Proxy accepted CONNECT. No TLS or site credentials were tested."
                    else "Tunnel not confirmed. Check the route and proxy permissions."
                busy = false
            }
        }, button, enabled = !busy && draft.isNotBlank()) { Text("Test tunnel to first address on port 443") }
        OutlinedButton({ save(draft.trim()) }, button, enabled = !busy && draft.isNotBlank()) {
            Text("Require this proxy")
        }
        if (current.isNotEmpty()) OutlinedButton({ save("") }, button, enabled = !busy) {
            Text("Remove proxy and allow default routing")
        }
        OutlinedButton({ editing = false; draft = "" }, button, enabled = !busy) { Text("Cancel") }
    } else OutlinedButton({ draft = current; editing = true }, button, enabled = !busy) {
        Text("Edit route for ${traffic.label}")
    }
    if (message.isNotEmpty()) Text(message)
}
