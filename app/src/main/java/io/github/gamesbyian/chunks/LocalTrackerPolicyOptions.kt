package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.material3.TextButton
import io.github.gamesbyian.chunks.engine.LocalAnnouncePolicy

internal data class LocalTrackerReview(val saved: LocalAnnouncePolicy, val running: Boolean,
    val effective: LocalAnnouncePolicy?) {
    val editable get() = !running || effective?.bits == saved.bits
    val pendingBootstrap get() = running && effective != null && effective.bootstrap != saved.bootstrap
}

internal fun LocalAnnouncePolicy.summary(): String {
    val destinations = when {
        allTiers && allTrackers -> "All trackers in every tier"
        allTiers -> "One working tracker per tier"
        allTrackers -> "All trackers in the first working tier"
        else -> "One working tracker with fallback"
    }
    return destinations + (if (preferUdp) " · prefer UDP" else " · no UDP preference") +
        (if (dhtFallback) " · DHT fallback only" else " · no tracker restriction on DHT") +
        (if (dhtReadOnly) " · read-only DHT" else " · normal DHT replies") +
        (if (dhtPrivacyLookups) " · obscured initial lookups" else " · ordinary lookups")
}

@Composable
internal fun LocalTrackerPolicyOptions(modifier: Modifier = Modifier) {
    val context = LocalContext.current.applicationContext
    TrackerPolicyEditor(modifier, { LocalEngineHolder.trackerPolicy(context) },
        { before, target -> LocalEngineHolder.changeTrackerPolicy(context, before, target) })
}

@Composable
internal fun TrackerPolicyEditor(modifier: Modifier, read: () -> LocalTrackerReview,
    write: (LocalTrackerReview, LocalAnnouncePolicy) -> Boolean) {
    val scope = rememberCoroutineScope()
    var review by remember { mutableStateOf<LocalTrackerReview?>(null) }
    var draft by remember { mutableStateOf(LocalAnnouncePolicy()) }
    var nodes by remember { mutableStateOf("") }
    var editingNodes by remember { mutableStateOf(false) }
    val parsed = LocalAnnouncePolicy.parseNodes(nodes)
    var busy by remember { mutableStateOf(true) }
    var confirming by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf("") }
    suspend fun refresh() {
        val latest = withContext(Dispatchers.IO) {
            try { read() }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { null }
        }
        review = latest
        latest?.let {
            draft = it.saved
            nodes = it.saved.bootstrap.replace(',', '\n')
        }
        busy = false
        confirming = false
    }
    LaunchedEffect(Unit) { refresh() }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(SettingsRegistry.localTrackerPolicy.label, style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
        val observed = review
        if (observed == null) {
            Text(if (busy) "Reading tracker settings…" else "Tracker settings unavailable.")
        } else {
            Text("Saved · " + observed.saved.summary())
            Text(when {
                !observed.running -> "Engine stopped. Saved settings apply at next start."
                observed.effective == null -> "Running policy unavailable."
                else -> "Running · " + observed.effective.summary()
            })
            if (observed.pendingBootstrap) Text("Bootstrap changes are pending until the Local engine next starts.")
            TextButton(onClick = { editingNodes = !editingNodes }, enabled = !busy && !confirming) {
                Text(if (editingNodes) "Hide DHT bootstrap nodes" else "DHT bootstrap nodes…")
            }
            if (editingNodes || confirming && draft.bootstrap != observed.saved.bootstrap) {
                val report = buildList {
                    add("Saved bootstrap · " + observed.saved.bootstrap.ifEmpty { "Library defaults" })
                    if (observed.running) add("Running bootstrap · " +
                        (observed.effective?.bootstrap?.ifEmpty { "Library defaults" } ?: "Unavailable"))
                }
                CopyableClientSettingValues(observed, report, "Copy bootstrap settings") {
                    review === observed && !busy && editingNodes && !confirming
                }
                Text("Bootstrap nodes can learn your network address. This replaces the initial list at the next engine start. " +
                    "It does not enable DHT or restrict which nodes it can discover. Only enter public nodes you trust.")
                if (confirming) Text("Next start · " + draft.bootstrap.ifEmpty { "Library defaults" })
                else if (observed.editable) {
                    Text("Use up to eight distinct public IPv4 addresses with UDP ports 1024–65535. Clear the list for library defaults.")
                    OutlinedTextField(value = nodes, onValueChange = {
                        nodes = it
                        notice = ""
                        LocalAnnouncePolicy.parseNodes(it)?.let { value -> draft = draft.copy(bootstrap = value) }
                    }, enabled = !busy, isError = parsed == null, minLines = 2, maxLines = 8,
                        label = { Text("IPv4:port, one per line") }, modifier = Modifier.fillMaxWidth())
                    if (parsed == null) Text("Check the bootstrap addresses, ports and duplicates.")
                }
            }
            if (!editingNodes && parsed == null) Text("Open DHT bootstrap nodes to correct the list before review.")
            if (!observed.editable) Text("Running settings could not be matched to the saved policy. Editing is unavailable.")
            else if (confirming) {
                Text("Apply to all Local transfers, including private torrents?", Modifier.semantics { heading() })
                Text(draft.summary())
                Text("More trackers can learn your address and which torrent you use. Check tracker rules first. " +
                    "Changes affect future announces without forcing a request. Failed trackers can trigger fallback.")
                Text("When lists are loaded or replaced, preferring UDP can move a UDP tracker ahead of HTTPS on " +
                    "the same host, even across tiers. UDP provides no encryption. Existing lists are not reordered now. " +
                    "Proxy and VPN restrictions still apply.")
                Text("DHT fallback skips torrent DHT announces while a tracker is marked verified. " +
                    "An announce can happen before a tracker replies. This setting never turns DHT on, " +
                    "overrides a private torrent or changes the transfer’s own DHT permission.")
                Text("Read-only DHT asks other nodes to leave you out of their routing tables and stops replies " +
                    "to incoming queries. Outgoing queries and torrent announces can still expose your address.")
                Text("Obscuring the first lookup requests may cost more network traffic. Later requests can reveal " +
                    "the full torrent hash. Neither option makes you anonymous.")
                ResponsiveActionGroup(maxColumns = 2) { place ->
                    Button(onClick = {
                        busy = true
                        val target = draft
                        scope.launch {
                            val ok = withContext(Dispatchers.IO) {
                                try { write(observed, target) }
                                catch (cancel: CancellationException) { throw cancel }
                                catch (_: Exception) { false }
                            }
                            refresh()
                            notice = if (ok && review?.saved == target && review?.editable == true)
                                "Tracker policy saved." else "Could not confirm the change. Check the latest settings before trying again."
                        }
                    }, enabled = !busy, modifier = place) { Text("Apply tracker policy") }
                    TextButton(onClick = { confirming = false; draft = observed.saved; nodes = observed.saved.bootstrap.replace(',', '\n') }, enabled = !busy, modifier = place) { Text("Cancel") }
                }
            } else {
                LocalPolicySwitch("Announce to every tier", draft.allTiers, !busy) { draft = draft.copy(allTiers = it); notice = "" }
                LocalPolicySwitch("Use all trackers in each selected tier", draft.allTrackers, !busy) {
                    draft = draft.copy(allTrackers = it); notice = ""
                }
                LocalPolicySwitch("Prefer UDP on the same host", draft.preferUdp, !busy) {
                    draft = draft.copy(preferUdp = it); notice = ""
                }
                LocalPolicySwitch("Only use DHT as a fallback for announces", draft.dhtFallback, !busy) {
                    draft = draft.copy(dhtFallback = it); notice = ""
                }
                LocalPolicySwitch("Use read-only DHT", draft.dhtReadOnly, !busy) {
                    draft = draft.copy(dhtReadOnly = it); notice = ""
                }
                LocalPolicySwitch("Obscure initial DHT peer lookups", draft.dhtPrivacyLookups, !busy) {
                    draft = draft.copy(dhtPrivacyLookups = it); notice = ""
                }
                Text("These DHT choices apply only when DHT is enabled and allowed for the transfer.")
                ResponsiveActionGroup(maxColumns = 2) { place ->
                    TextButton(onClick = { draft = LocalAnnouncePolicy(); nodes = ""; notice = "" }, enabled = !busy, modifier = place) {
                        Text("Use tracker defaults")
                    }
                    if (draft != observed.saved) Button(onClick = { confirming = true }, enabled = !busy && parsed != null, modifier = place) {
                        Text("Review tracker policy")
                    }
                }
            }
        }
        if (!confirming && !busy) TextButton(onClick = {
            busy = true; notice = ""; scope.launch { refresh() }
        }) { Text("Refresh tracker settings") }
        if (notice.isNotEmpty()) Text(notice, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
}

@Composable
internal fun LocalPolicySwitch(label: String, checked: Boolean, enabled: Boolean, update: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
        .toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = update),
        verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f).padding(end = 8.dp))
        ChunksSwitch(identity = label, checked = checked, onCheckedChange = null, enabled = enabled)
    }
}
