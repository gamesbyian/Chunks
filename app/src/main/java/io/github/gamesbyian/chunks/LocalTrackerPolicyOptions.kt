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
import io.github.gamesbyian.chunks.l10n.tr

internal data class LocalTrackerReview(val saved: LocalAnnouncePolicy, val running: Boolean,
    val effective: LocalAnnouncePolicy?) {
    val editable get() = !running || effective?.bits == saved.bits
    val pendingBootstrap get() = running && effective != null && effective.bootstrap != saved.bootstrap
}

internal fun LocalAnnouncePolicy.summary(): String {
    val destinations = when {
        allTiers && allTrackers -> tr("local_tracker_policy_options.all_trackers_in_every_tier", "All trackers in every tier")
        allTiers -> tr("local_tracker_policy_options.one_working_tracker_per_tier", "One working tracker per tier")
        allTrackers -> tr("local_tracker_policy_options.all_trackers_in_the_first_working_tier", "All trackers in the first working tier")
        else -> tr("local_tracker_policy_options.one_working_tracker_with_fallback", "One working tracker with fallback")
    }
    return destinations + (if (preferUdp) tr("local_tracker_policy_options.prefer_udp", " · prefer UDP") else tr("local_tracker_policy_options.no_udp_preference", " · no UDP preference")) +
        (if (dhtFallback) tr("local_tracker_policy_options.dht_fallback_only", " · DHT fallback only") else tr("local_tracker_policy_options.no_tracker_restriction_on_dht",
            " · no tracker restriction on DHT")) +
        (if (dhtReadOnly) tr("local_tracker_policy_options.read_only_dht", " · read-only DHT") else tr("local_tracker_policy_options.normal_dht_replies", " · normal DHT replies")) +
        (if (dhtPrivacyLookups) tr("local_tracker_policy_options.obscured_initial_lookups", " · obscured initial lookups") else tr("local_tracker_policy_options.ordinary_lookups",
            " · ordinary lookups"))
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
            Text(if (busy) tr("local_tracker_policy_options.reading_tracker_settings", "Reading tracker settings…") else tr("local_tracker_policy_options.tracker_settings_unavailable",
                "Tracker settings unavailable."))
        } else {
            Text(tr("local_tracker_policy_options.saved", "Saved · {summary}", observed.saved.summary()))
            Text(when {
                !observed.running -> tr("local_tracker_policy_options.engine_stopped_saved_settings_apply_at_next",
                    "Engine stopped. Saved settings apply at next start.")
                observed.effective == null -> tr("local_tracker_policy_options.running_policy_unavailable", "Running policy unavailable.")
                else -> tr("common.running_2", "Running · {summary}", observed.effective.summary())
            })
            if (observed.pendingBootstrap) Text(tr("local_tracker_policy_options.bootstrap_changes_are_pending_until_the_local",
                "Bootstrap changes are pending until the Local engine next starts."))
            TextButton(onClick = { editingNodes = !editingNodes }, enabled = !busy && !confirming) {
                Text(if (editingNodes) tr("common.hide_dht_bootstrap_nodes", "Hide DHT bootstrap nodes") else tr("local_tracker_policy_options.dht_bootstrap_nodes",
                    "DHT bootstrap nodes…"))
            }
            if (editingNodes || confirming && draft.bootstrap != observed.saved.bootstrap) {
                val report = buildList {
                    add(tr("local_tracker_policy_options.saved_bootstrap",
                        "Saved bootstrap · {bootstrap}",
                        observed.saved.bootstrap.ifEmpty { tr("local_tracker_policy_options.library_defaults",
                        "Library defaults") }))
                    if (observed.running) add(tr("local_tracker_policy_options.running_bootstrap",
                        "Running bootstrap · {bootstrap}",
                        (observed.effective?.bootstrap?.ifEmpty { tr("local_tracker_policy_options.library_defaults", "Library defaults") } ?: tr("common.unavailable", "Unavailable"))))
                }
                CopyableClientSettingValues(observed, report, tr("local_tracker_policy_options.copy_bootstrap_settings",
                    "Copy bootstrap settings")) {
                    review === observed && !busy && editingNodes && !confirming
                }
                Text(tr("local_tracker_policy_options.bootstrap_nodes_can_learn_your_network_address",
                    "Bootstrap nodes can learn your network address. This replaces the initial list at the next engine start. It does " +
                    "not enable DHT or restrict which nodes it can discover. Only enter public nodes you trust."))
                if (confirming) Text(tr("local_tracker_policy_options.next_start",
                    "Next start · {bootstrap}",
                    draft.bootstrap.ifEmpty { tr("local_tracker_policy_options.library_defaults",
                    "Library defaults") }))
                else if (observed.editable) {
                    Text(tr("local_tracker_policy_options.use_up_to_eight_distinct_public_ipv4",
                        "Use up to eight distinct public IPv4 addresses with UDP ports 1024–65535. Clear the list for library " +
                        "defaults."))
                    OutlinedTextField(value = nodes, onValueChange = {
                        nodes = it
                        notice = ""
                        LocalAnnouncePolicy.parseNodes(it)?.let { value -> draft = draft.copy(bootstrap = value) }
                    }, enabled = !busy, isError = parsed == null, minLines = 2, maxLines = 8,
                        label = { Text(tr("common.ipv4_port_one_per_line", "IPv4:port, one per line")) }, modifier = Modifier.fillMaxWidth())
                    if (parsed == null) Text(tr("local_tracker_policy_options.check_the_bootstrap_addresses_ports_and_duplicates",
                        "Check the bootstrap addresses, ports and duplicates."))
                }
            }
            if (!editingNodes && parsed == null) Text(tr("local_tracker_policy_options.open_dht_bootstrap_nodes_to_correct_the",
                "Open DHT bootstrap nodes to correct the list before review."))
            if (!observed.editable) Text(tr("local_tracker_policy_options.running_settings_could_not_be_matched_to",
                "Running settings could not be matched to the saved policy. Editing is unavailable."))
            else if (confirming) {
                Text(tr("local_tracker_policy_options.apply_to_all_local_transfers_including_private",
                    "Apply to all Local transfers, including private torrents?"), Modifier.semantics { heading() })
                Text(draft.summary())
                Text(tr("local_tracker_policy_options.more_trackers_can_learn_your_address_and",
                    "More trackers can learn your address and which torrent you use. Check tracker rules first. Changes affect future " +
                    "announces without forcing a request. Failed trackers can trigger fallback."))
                Text(tr("local_tracker_policy_options.when_lists_are_loaded_or_replaced_preferring",
                    "When lists are loaded or replaced, preferring UDP can move a UDP tracker ahead of HTTPS on the same host, even " +
                    "across tiers. UDP provides no encryption. Existing lists are not reordered now. Proxy and VPN restrictions still " +
                    "apply."))
                Text(tr("local_tracker_policy_options.dht_fallback_skips_torrent_dht_announces_while",
                    "DHT fallback skips torrent DHT announces while a tracker is marked verified. An announce can happen before a " +
                    "tracker replies. This setting never turns DHT on, overrides a private torrent or changes the transfer’s own DHT " +
                    "permission."))
                Text(tr("local_tracker_policy_options.read_only_dht_asks_other_nodes_to",
                    "Read-only DHT asks other nodes to leave you out of their routing tables and stops replies to incoming queries. " +
                    "Outgoing queries and torrent announces can still expose your address."))
                Text(tr("local_tracker_policy_options.obscuring_the_first_lookup_requests_may_cost",
                    "Obscuring the first lookup requests may cost more network traffic. Later requests can reveal the full torrent " +
                    "hash. Neither option makes you anonymous."))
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
                                tr("local_tracker_policy_options.tracker_policy_saved", "Tracker policy saved.") else tr("local_tracker_policy_options.could_not_confirm_the_change_check_the",
                                    "Could not confirm the change. Check the latest settings before trying again.")
                        }
                    }, enabled = !busy, modifier = place) { Text(tr("local_tracker_policy_options.apply_tracker_policy",
                        "Apply tracker policy")) }
                    TextButton(onClick = { confirming = false; draft = observed.saved; nodes = observed.saved.bootstrap.replace(',', '\n') }, enabled = !busy, modifier = place) { Text(tr("common.cancel",
                        "Cancel")) }
                }
            } else {
                LocalPolicySwitch(tr("local_tracker_policy_options.announce_to_every_tier", "Announce to every tier"), draft.allTiers, !busy) { draft = draft.copy(allTiers = it); notice = "" }
                LocalPolicySwitch(tr("local_tracker_policy_options.use_all_trackers_in_each_selected_tier",
                    "Use all trackers in each selected tier"), draft.allTrackers, !busy) {
                    draft = draft.copy(allTrackers = it); notice = ""
                }
                LocalPolicySwitch(tr("local_tracker_policy_options.prefer_udp_on_the_same_host", "Prefer UDP on the same host"), draft.preferUdp, !busy) {
                    draft = draft.copy(preferUdp = it); notice = ""
                }
                LocalPolicySwitch(tr("local_tracker_policy_options.only_use_dht_as_a_fallback_for",
                    "Only use DHT as a fallback for announces"), draft.dhtFallback, !busy) {
                    draft = draft.copy(dhtFallback = it); notice = ""
                }
                LocalPolicySwitch(tr("local_tracker_policy_options.use_read_only_dht", "Use read-only DHT"), draft.dhtReadOnly, !busy) {
                    draft = draft.copy(dhtReadOnly = it); notice = ""
                }
                LocalPolicySwitch(tr("local_tracker_policy_options.obscure_initial_dht_peer_lookups", "Obscure initial DHT peer lookups"), draft.dhtPrivacyLookups, !busy) {
                    draft = draft.copy(dhtPrivacyLookups = it); notice = ""
                }
                Text(tr("local_tracker_policy_options.these_dht_choices_apply_only_when_dht",
                    "These DHT choices apply only when DHT is enabled and allowed for the transfer."))
                ResponsiveActionGroup(maxColumns = 2) { place ->
                    TextButton(onClick = { draft = LocalAnnouncePolicy(); nodes = ""; notice = "" }, enabled = !busy, modifier = place) {
                        Text(tr("local_tracker_policy_options.use_tracker_defaults", "Use tracker defaults"))
                    }
                    if (draft != observed.saved) Button(onClick = { confirming = true }, enabled = !busy && parsed != null, modifier = place) {
                        Text(tr("local_tracker_policy_options.review_tracker_policy", "Review tracker policy"))
                    }
                }
            }
        }
        if (!confirming && !busy) TextButton(onClick = {
            busy = true; notice = ""; scope.launch { refresh() }
        }) { Text(tr("local_tracker_policy_options.refresh_tracker_settings", "Refresh tracker settings")) }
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
